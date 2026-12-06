"""Layout eval (task C design question, 6 Dec 2026): how should the planner describe builds bigger than one
voxel-generator part (32 blocks)?

Variants (0 = today's prompt and schema without any layout, the baseline for ordinary turns; the parts/layout object is the same in all three; only how it gets into the answer differs):
  A  optional "layout" inside the normal reply spec (the model decides when to write it)
  B  required "layout" inside the spec, template "none" for a single build
  D  today's reply unchanged; Java decides "big" (footprint over 32, or words like castle, village, manor, courtyard,
     L-/U-shaped, row of) and a second call with the layout-only prompt and schema plans the parts
  C  the normal reply, with footprint allowed up to 96; when a side is over 32 (the generator's part size),
     a second call with a layout-only prompt and schema plans the parts
  F  like D, but the second call has no templates: template is always "free" and the model lists every part with
     attach/near anchors (task C item 6: "template + anchors" (D) against "free anchors only" (F))
Run D and F with --big-only for that comparison, then layout_compare.py: it resolves every layout with the mod's
Java resolver (Layout.writeResolveEval) and scores the structure the same way for both.

Every variant runs the same utterances: planner_utterances.jsonl (ordinary talk and builds, to catch regressions
and false "big" answers) plus layout_utterances.jsonl (big builds with the expected template and part changes).
The base prompt and schema are talk_system.md / talk_schema.json (generated from the mod); the layout parts are
added here, so this compares designs before any Java is written.

Scores per variant (big = layout_utterances, ordinary builds = the "build" items of planner_utterances):
  valid_json      reply has a string "reply" and an "action" from Jen's actions (first call)
  action_acc      action == label, over all items
  spec_acc        labelled spec fields that match (ordinary builds)
  big_detected    big items that got a layout with a template other than "none" (C: footprint > 32 and a valid 2nd call)
  false_big       ordinary build items that got a layout (A/B) or a footprint over 32 (C)
  template_acc    big items whose template is one of the expected ones
  layout_valid    big items whose layout checks out: unique ids, <= 12 parts, anchors refer to known parts, no cycles
  changes_acc     requested part changes present (remove / modify / add)
  latency         median and p90 s per utterance (C: both calls), separately for ordinary items and big items
Standard library only. Example:
  D:/lamco/miniconda3/envs/aibuilder/python.exe layout_eval.py --model qwen/qwen3.5-9b --variant A --repeats 3
Results: one JSONL line per call in results/layout_<variant>.jsonl, a summary line in results/layout_summary.csv.
Never edit the numbers by hand; rerun instead.
"""
import argparse
import copy
import csv
import json
import os
import statistics
import time
import urllib.error
import urllib.request

from planner_eval import ACTIONS, GAME_STATE, extract_object, load_jsonl, score_spec

HERE = os.path.dirname(os.path.abspath(__file__))
PART_SIZE = 32
TEMPLATES = ["castle", "winged_house", "village_row", "courtyard", "free"]
TEMPLATE_PARTS = {
    "castle": ["keep", "tower_nw", "tower_ne", "tower_sw", "tower_se", "wall_north", "wall_east", "wall_south", "wall_west", "gate"],
    "winged_house": ["main", "wing_east", "wing_west"],
    "village_row": ["path"] + [f"house_{i}" for i in range(1, 7)],
    "courtyard": ["wall", "gate", "main", "well", "side_east", "side_west"],
    "free": [],
}
KINDS = ["house", "cabin", "cottage", "tower", "bridge", "barn", "shop", "church", "temple", "castle", "wall", "gate", "well",
         "windmill", "lighthouse", "shelter", "garden", "path", "keep", "other"]
ROOFS = ["gable", "hip", "flat", "dome", "pyramid", "none"]

LAYOUT_TEXT = """A build bigger than 32 blocks on a side is made of parts. Describe it with "layout":
- template: castle, winged_house, village_row, courtyard or free. The template places its parts itself:
  castle: keep, tower_nw, tower_ne, tower_sw, tower_se, wall_north, wall_east, wall_south, wall_west, gate (in the south wall)
  winged_house: main (east-west), wing_east, wing_west (wings 2 = L shape, 3 = U shape open to the south)
  village_row: path (east-west) and house_1 ... house_6 along it
  courtyard: wall, gate (south), main (north side), well (centre), side_east, side_west
  free: no template; list every part, the first one is the centre
- params: size (small, medium, large), towers (0-4, castle), wings (2-3), houses (2-6), floors (1-4); leave out what doesn't apply
- parts: only what differs from the template (for free: every part). Each part: {"id", and only the fields that change:
  "kind", "size" (small/medium/large), "rotation" (0/90/180/270), "floors", "roof", "features",
  "attach_to" (id) with "side" (north/south/east/west/up), or "near" (id), "remove": true to leave a template part out}.
  New parts need a new id and attach_to or near. At most 12 parts in total. Never write coordinates."""


def layout_schema(allow_none):
    size = {"type": "string", "enum": ["small", "medium", "large"]}
    part = {"type": "object", "additionalProperties": False, "required": ["id"], "properties": {
        "id": {"type": "string"},
        "kind": {"type": "string", "enum": KINDS},
        "size": size,
        "rotation": {"type": "integer", "enum": [0, 90, 180, 270]},
        "floors": {"type": "integer", "minimum": 1, "maximum": 4},
        "roof": {"type": "string", "enum": ROOFS},
        "features": {"type": "array", "items": {"type": "string"}},
        "attach_to": {"type": "string"},
        "side": {"type": "string", "enum": ["north", "south", "east", "west", "up"]},
        "near": {"type": "string"},
        "remove": {"type": "boolean"},
    }}
    params = {"type": "object", "additionalProperties": False, "properties": {
        "size": size,
        "towers": {"type": "integer", "minimum": 0, "maximum": 4},
        "wings": {"type": "integer", "minimum": 2, "maximum": 3},
        "houses": {"type": "integer", "minimum": 2, "maximum": 6},
        "floors": {"type": "integer", "minimum": 1, "maximum": 4},
    }}
    return {"type": "object", "additionalProperties": False, "required": ["template", "params", "parts"], "properties": {
        "template": {"type": "string", "enum": ["free"] if allow_none == "free" else (["none"] if allow_none else []) + TEMPLATES},
        "params": params,
        "parts": {"type": "array", "maxItems": 12, "items": part},
    }}


def build_variant(variant, base_system, base_schema):
    """(system prompt, schema) of the first call."""
    system, schema = base_system, copy.deepcopy(base_schema)
    if variant in ("0", "D", "F"):
        return system, schema
    spec = schema["properties"]["spec"]
    if variant in ("A", "B"):
        spec["properties"]["layout"] = layout_schema(allow_none=variant == "B")
        extra = "\n" + LAYOUT_TEXT + "\n"
        if variant == "A":
            extra += 'Add "layout" to the spec only for such big builds; leave it out otherwise.\n'
        else:
            spec["required"].append("layout")
            extra += 'Always add "layout" to the spec; for an ordinary single build use {"template": "none", "params": {}, "parts": []}.\n'
        system = system + extra
    else:  # C
        spec["properties"]["footprint"]["items"]["maximum"] = 96
        old = "- footprint: [width, depth] in blocks, 3 to 32 each;"  # the mod's prompt now says 96 itself (task C)
        system = system.replace(old, "- footprint: [width, depth] in blocks, 3 to 96 each (over 32 on a side is built from several parts, planned later);")
    return system, schema


FREE_TEXT = """A build bigger than 32 blocks on a side is made of parts. Describe it with "layout":
- template: always "free". List every part of the build; the first one is the centre.
- params: size (small, medium, large), floors (1-4); leave out what doesn't apply
- parts: every part. Each part: {"id", "kind", "size" (small/medium/large), "rotation" (0/90/180/270), "floors", "roof",
  "features", and for every part after the first "attach_to" (id) with "side" (north/south/east/west/up), or "near" (id)}.
  Walls are parts too (kind "wall", attached to the side they close); a gate is a part attached to a wall.
  At most 12 parts in total. Never write coordinates."""

SECOND_SYSTEM_FREE = """You are Jen, a Minecraft builder. The player asked for a build that is too big for one part, so you plan
how it is split into parts. Answer with JSON {"layout": ...} only.
""" + FREE_TEXT

SECOND_SYSTEM = """You are Jen, a Minecraft builder. The player asked for a build that is too big for one part, so you plan
how it is split into parts. Answer with JSON {"layout": ...} only.
""" + LAYOUT_TEXT


import re
BIG_WORDS = re.compile(r"\b(castle|fortress|fort|village|town|hamlet|manor|mansion|palace|courtyard|compound|farmstead|estate|"
                       r"l[- ]shaped|u[- ]shaped|row of|wings?)\b", re.I)


# kinds that stay one part even when the words mention a castle or village ("a castle gate", "a well in the village")
# (until 6 Dec 2026 this also held "farm" and exempted these kinds even when the player never named them; results made
# before then used that rule. Now it matches Layout.isBig in the mod.)
SINGLE_KINDS = {"well", "gate", "wall", "garden", "bridge", "redstone", "statue"}


def java_big(utterance, spec):
    """Variant D's rule (= Layout.isBig): footprint over the part size, or the player's words name a multi-part build;
    a single-part kind ("a castle gate", "a well in the village") stays one part only if the player names it."""
    fp = spec.get("footprint") if spec else None
    if isinstance(fp, list) and any(isinstance(v, int) and v > PART_SIZE for v in fp):
        return True
    if not BIG_WORDS.search(utterance):
        return False
    kind = str((spec or {}).get("kind", "")).lower()
    if kind not in SINGLE_KINDS:
        return True
    if kind in ("redstone", "statue"):
        return False
    return not re.search(r"\b" + re.escape(kind) + r"s?\b", utterance, re.I)


def call(args, system, schema, user, name):
    body = {"model": args.model, "temperature": args.temperature, "max_tokens": args.max_tokens, "stream": False, "seed": args.seed,
            "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}]}
    if args.reasoning:
        body["reasoning_effort"] = args.reasoning
    body["response_format"] = {"type": "json_schema", "json_schema": {"name": name, "strict": True, "schema": schema}}
    req = urllib.request.Request(args.base_url.rstrip("/") + "/chat/completions", data=json.dumps(body).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    t0 = time.perf_counter()
    with urllib.request.urlopen(req, timeout=args.timeout) as r:
        data = json.loads(r.read().decode("utf-8"))
    dt = time.perf_counter() - t0
    usage = data.get("usage") or {}
    return data["choices"][0]["message"].get("content") or "", dt, usage.get("completion_tokens"), usage.get("prompt_tokens")


def check_layout(layout):
    """(valid, problems): unique ids, <= 12 parts in total, anchors known, no cycles."""
    problems = []
    if not isinstance(layout, dict) or layout.get("template") not in TEMPLATES:
        return False, ["no template"]
    base = list(TEMPLATE_PARTS[layout["template"]])
    if layout["template"] == "castle":
        towers = (layout.get("params") or {}).get("towers")
        if isinstance(towers, int) and towers < 4:
            base = [p for p in base if not p.startswith("tower_")] + ["tower_nw", "tower_ne", "tower_sw", "tower_se"][:towers]
    if layout["template"] == "village_row":
        n = (layout.get("params") or {}).get("houses", 3)
        base = ["path"] + [f"house_{i}" for i in range(1, (n if isinstance(n, int) else 3) + 1)]
    if layout["template"] == "winged_house" and (layout.get("params") or {}).get("wings") == 2:
        base = ["main", "wing_east"]
    parts = layout.get("parts") or []
    ids = [p.get("id") for p in parts if isinstance(p, dict)]
    if len(ids) != len(set(ids)):
        problems.append("duplicate ids")
    known = set(base) | set(ids)
    removed = {p["id"] for p in parts if p.get("remove")}
    final = (set(base) | set(ids)) - removed
    if len(final) > 12:
        problems.append(f"{len(final)} parts")
    if layout["template"] == "free" and not parts:
        problems.append("free layout without parts")
    edges = {}
    for i, p in enumerate(parts):
        anchor = p.get("attach_to") or p.get("near")
        new = p["id"] not in base
        if anchor:
            if anchor not in known or anchor in removed:
                problems.append(f"{p['id']}: unknown anchor {anchor}")
            edges[p["id"]] = anchor
            if p.get("attach_to") and not p.get("side"):
                problems.append(f"{p['id']}: attach_to without side")
        elif new and not (layout["template"] == "free" and i == 0) and not p.get("remove"):
            problems.append(f"{p['id']}: new part without anchor")
    for start in edges:  # cycles
        seen, cur = set(), start
        while cur in edges:
            if cur in seen:
                problems.append(f"anchor cycle at {start}")
                break
            seen.add(cur)
            cur = edges[cur]
    return not problems, problems


def score_changes(label, layout):
    """(matched, total) for remove / modify / add / params expectations."""
    m = t = 0
    layout = layout if isinstance(layout, dict) else {}
    parts = {p.get("id"): p for p in (layout.get("parts") or []) if isinstance(p, dict)}
    params = layout.get("params") or {}
    if "remove" in label:
        t += 1
        alt = label.get("alt_params", {})
        m += all(parts.get(i, {}).get("remove") for i in label["remove"]) or (bool(alt) and all(params.get(k) == v for k, v in alt.items()))
    for pid, fields in label.get("modify", {}).items():
        for k, v in fields.items():
            t += 1
            m += parts.get(pid, {}).get(k) == v
    if "add" in label:
        t += 1
        base = set(TEMPLATE_PARTS.get(layout.get("template"), []))
        m += sum(1 for i in parts if i not in base) >= label["add"]
    for k, v in label.get("params", {}).items():
        t += 1
        m += params.get(k) == v
    if "min_parts" in label:
        t += 1
        m += len(parts) >= label["min_parts"] or layout.get("template") not in (None, "free")
    return m, t


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--model", default="qwen/qwen3.5-9b")
    p.add_argument("--variant", required=True, choices=["0", "A", "B", "C", "D", "F"])
    p.add_argument("--big-only", action="store_true", help="only layout_utterances.jsonl (the D vs F comparison)")
    p.add_argument("--base-url", default="http://127.0.0.1:1234/v1")
    p.add_argument("--reasoning", default="none")
    p.add_argument("--temperature", type=float, default=0.7)
    p.add_argument("--max-tokens", type=int, default=800)
    p.add_argument("--repeats", type=int, default=1, help="seeds 1000, 1001, ...")
    p.add_argument("--timeout", type=float, default=300)
    args = p.parse_args()

    with open(os.path.join(HERE, "talk_system.md"), encoding="utf-8") as f:
        base_system = f.read()
    with open(os.path.join(HERE, "talk_schema.json"), encoding="utf-8") as f:
        base_schema = json.load(f)
    system, schema = build_variant(args.variant, base_system, base_schema)
    second_schema = {"type": "object", "additionalProperties": False, "required": ["layout"],
                     "properties": {"layout": layout_schema("free" if args.variant == "F" else False)}}
    second_system = SECOND_SYSTEM_FREE if args.variant == "F" else SECOND_SYSTEM
    ordinary = [] if args.big_only else load_jsonl(os.path.join(HERE, "planner_utterances.jsonl"))
    big = load_jsonl(os.path.join(HERE, "layout_utterances.jsonl"))
    out_path = os.path.join(HERE, "results", f"layout_{args.variant}{'_big' if args.big_only else ''}_{args.model.replace('/', '_')}.jsonl")
    os.makedirs(os.path.dirname(out_path), exist_ok=True)

    c = dict(n=0, errors=0, valid=0, action=0, spec_m=0, spec_t=0, big_n=0, big_det=0, ord_builds=0, false_big=0, tmpl=0, lay_valid=0, ch_m=0, ch_t=0)
    lat_ord, lat_big, tok_ord, tok_big, prompt_tok = [], [], [], [], []
    with open(out_path, "w", encoding="utf-8") as out:
        for rep in range(args.repeats):
            args.seed = 1000 + rep
            for it in ordinary + big:
                is_big = "layout" in it
                rec = {"id": it["id"], "seed": args.seed, "utterance": it["utterance"], "label": it["action"]}
                c["n"] += 1
                try:
                    text, dt, ntok, ptok = call(args, system, schema, f"Steve says: {it['utterance']}\n\n{GAME_STATE}", "jen_reply")
                    o = extract_object(text)
                    ok = o is not None and isinstance(o.get("reply"), str) and o.get("action") in ACTIONS
                    pred = o.get("action") if ok else "none"
                    spec = o.get("spec") if ok and isinstance(o.get("spec"), dict) else None
                    total_dt, total_tok = dt, (ntok or 0)
                    layout, second = None, None
                    if args.variant == "0":
                        got_big = False
                    elif args.variant in ("A", "B"):
                        layout = spec.get("layout") if spec else None
                        if isinstance(layout, dict) and layout.get("template") == "none":
                            layout = None
                        got_big = layout is not None
                    else:
                        fp = spec.get("footprint") if spec else None
                        if args.variant in ("D", "F"):
                            got_big = pred == "build" and java_big(it["utterance"], spec)
                        else:
                            got_big = pred == "build" and isinstance(fp, list) and any(isinstance(v, int) and v > PART_SIZE for v in fp)
                        if got_big:
                            user = f"The player said: {it['utterance']}\nYour build spec: {json.dumps(spec)}"
                            t2, dt2, ntok2, _ = call(args, second_system, second_schema, user, "jen_layout")
                            o2 = extract_object(t2)
                            layout = o2.get("layout") if o2 else None
                            second = t2
                            total_dt += dt2
                            total_tok += ntok2 or 0
                except (urllib.error.URLError, TimeoutError, KeyError, json.JSONDecodeError, OSError) as e:
                    c["errors"] += 1
                    rec.update(error=repr(e))
                    out.write(json.dumps(rec) + "\n")
                    print(f"{it['id']}: ERROR {e!r}")
                    continue
                c["valid"] += ok
                c["action"] += pred == it["action"]
                prompt_tok.append(ptok or 0)
                rec.update(raw=text, second=second, valid=ok, pred=pred, latency_s=round(total_dt, 3), tokens=total_tok, big=got_big)
                if is_big:
                    lab = it["layout"]
                    c["big_n"] += 1
                    lat_big.append(total_dt)
                    tok_big.append(total_tok)
                    good, problems = check_layout(layout) if layout is not None else (False, ["no layout"])
                    det = got_big and isinstance(layout, dict) and layout.get("template") in TEMPLATES
                    c["big_det"] += det
                    c["tmpl"] += det and layout.get("template") in lab["template"]
                    c["lay_valid"] += det and good
                    m, t = score_changes(lab, layout if det else None)
                    c["ch_m"] += m
                    c["ch_t"] += t
                    rec.update(layout=layout, layout_problems=problems, changes=f"{m}/{t}", spec=spec)
                else:
                    lat_ord.append(total_dt)
                    tok_ord.append(total_tok)
                    if it["action"] == "build":
                        c["ord_builds"] += 1
                        c["false_big"] += got_big
                        if "spec" in it:
                            m, t = score_spec(it["spec"], spec if pred == "build" else None)
                            c["spec_m"] += m
                            c["spec_t"] += t
                out.write(json.dumps(rec) + "\n")
                print(f"{it['id']} s{args.seed}: {pred:6} big={str(got_big):5} {total_dt:6.2f}s" + (f" layout={rec.get('layout_problems')}" if is_big else ""))

    def q(xs, k):
        if not xs:
            return None
        return round(statistics.median(xs), 2) if k == 50 else round(statistics.quantiles(xs, n=10)[-1], 2) if len(xs) >= 2 else round(xs[0], 2)

    answered = c["n"] - c["errors"]
    summary = {
        "model": args.model, "variant": args.variant + ("_big" if args.big_only else ""), "repeats": args.repeats, "n": c["n"], "errors": c["errors"],
        "valid_json": round(c["valid"] / answered, 3) if answered else 0,
        "action_acc": round(c["action"] / answered, 3) if answered else 0,
        "spec_acc": round(c["spec_m"] / c["spec_t"], 3) if c["spec_t"] else 0,
        "big_detected": f"{c['big_det']}/{c['big_n']}",
        "false_big": f"{c['false_big']}/{c['ord_builds']}",
        "template_acc": f"{c['tmpl']}/{c['big_n']}",
        "layout_valid": f"{c['lay_valid']}/{c['big_n']}",
        "changes_acc": f"{c['ch_m']}/{c['ch_t']}",
        "median_s_ordinary": q(lat_ord, 50), "p90_s_ordinary": q(lat_ord, 90),
        "median_s_big": q(lat_big, 50), "p90_s_big": q(lat_big, 90),
        "median_tokens_ordinary": statistics.median(tok_ord) if tok_ord else None,
        "median_tokens_big": statistics.median(tok_big) if tok_big else None,
        "median_prompt_tokens": statistics.median(prompt_tok) if prompt_tok else None,
        "results": os.path.relpath(out_path, HERE),
    }
    print(json.dumps(summary, indent=2))
    path = os.path.join(HERE, "results", "layout_summary.csv")
    new = not os.path.exists(path)
    with open(path, "a", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(summary.keys()))
        if new:
            w.writeheader()
        w.writerow(summary)


if __name__ == "__main__":
    main()
