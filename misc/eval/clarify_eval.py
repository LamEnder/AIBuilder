"""Clarify eval (task D design question, 6 Dec 2026): how does Jen notice that a build request is too vague, and
which rule decides when she asks?

Detection variants (how Java learns which spec fields the player really gave):
  J  today's prompt and schema; Java matches words in the player's message (size, material, floors, roof, features,
     kind). No extra model output.
  G  the spec gets "given": the fields the player said or clearly meant; plus an optional top-level "clarify"
     {question, field, options} the model may write. Java decides with the rule.
  M  the model decides: a new action "clarify" with {question, field, options}; no rule.
Rules (J and G):
  strict   required fields per kind as in NEXT_TASKS: house-like kinds and castle need size and style; tower,
           lighthouse, windmill need style; bridge and wall need size; redstone needs logic or modules; "other" needs kind
  words    (J only) like lenient, but decided from the player's words alone, not from the kind the model picked: no kind
           word -> kind; only generic kind words (house, home, building, castle, tower, base, place) and no detail word ->
           size, style; "redstone" with no circuit word (door, lamp, clock, lever, ...) -> logic. Added after the first run
           showed the model's kind hides vague requests ("build a home" -> cottage, "build a castle" -> gate).
           Run it on saved J answers with --rescore (no model calls).
  lenient  only generic requests ask: kind "other" -> kind; house, tower, castle -> at least one of size, style, floors,
           roof, features; redstone -> logic or modules; every other kind is specific enough by itself
Items: clarify_utterances.jsonl (10 vague, must ask) and the build items of planner_utterances.jsonl (clear, must
not ask; b22 needs chat history and is skipped).
Scores: vague_asked, clear_asked (false questions), right_field (asked field is one of the expected), action_acc on
clear items (regressions), median latency and output tokens. Standard library only. Example:
  D:/lamco/miniconda3/envs/aibuilder/python.exe clarify_eval.py --variant G --repeats 3
Results: results/clarify_<variant>_<model>.jsonl and a line per variant x rule in results/clarify_summary.csv.
Never edit the numbers by hand; rerun instead.
"""
import argparse
import copy
import csv
import json
import os
import re
import statistics

from planner_eval import ACTIONS, GAME_STATE, extract_object, load_jsonl
from layout_eval import call

HERE = os.path.dirname(os.path.abspath(__file__))
FIELDS = ["kind", "size", "floors", "roof", "style", "features", "logic"]
HOUSE_LIKE = {"house", "cabin", "cottage", "shop", "barn", "church", "temple", "shelter"}

CLARIFY_SCHEMA = {"type": "object", "additionalProperties": False, "required": ["question", "field", "options"], "properties": {
    "question": {"type": "string"},
    "field": {"type": "string", "enum": FIELDS},
    "options": {"type": "array", "minItems": 2, "maxItems": 4, "items": {"type": "string"}},
}}
CLARIFY_TEXT = '"clarify": {"question": "<one short question>", "field": one of kind, size, floors, roof, style, features, logic, "options": [2 to 4 short answers the player can click]}'
G_TEXT = """
In the spec, "given" lists the fields the player actually said or clearly meant (any of kind, size, floors, roof, style, features, logic; "size" also covers words like small or huge). Fields you filled in yourself are not given.
If the player left out something important, also add """ + CLARIFY_TEXT + """ next to "spec" (Jen decides whether to ask it).
"""
M_TEXT = """
Use action "clarify" instead of "build" only when a build request is too vague to build well (for example no kind of building at all, or a plain "a house" with nothing about its size or look); then add """ + CLARIFY_TEXT + """ and leave out "spec". Clear requests are built right away without questions.
"""


def build_variant(variant, system, schema):
    system, schema = system, copy.deepcopy(schema)
    if variant == "G":
        spec = schema["properties"]["spec"]
        spec["properties"]["given"] = {"type": "array", "items": {"type": "string", "enum": FIELDS}}
        spec["required"].append("given")
        schema["properties"]["clarify"] = CLARIFY_SCHEMA
        system += G_TEXT
    elif variant == "M":
        schema["properties"]["action"]["enum"].append("clarify")
        schema["properties"]["clarify"] = CLARIFY_SCHEMA
        system += M_TEXT
    return system, schema


W = lambda s: re.compile(r"\b(" + s + r")\b", re.I)
J_WORDS = {
    "size": W(r"small|little|tiny|big|large|huge|giant|massive|tall|short|wide|long|compact|tiny|\d+\s*(x|by)\s*\d+|\d+\s*blocks?"),
    "style": W(r"oak|spruce|birch|jungle|acacia|dark oak|mangrove|cherry|bamboo|crimson|warped|stone|cobble\w*|mossy|brick\w*|sandstone|deepslate|"
               r"blackstone|quartz|prismarine|terracotta|concrete|wood|wooden|log|logs|glass|red|white|black|gr[ae]y|blue|green|yellow|"
               r"medieval|modern|rustic|japanese|nordic|desert|fantasy|gothic"),
    "floors": W(r"story|stories|storey|storeys|floors?|levels?"),
    "roof": W(r"roof|roofs"),
    "features": W(r"door|windows?|chimney|porch|balcony|fence|garden|path|bed|storage|chests?|crafting|furnace|lights?|lamps?|torches|stairs|"
                  r"basement|bell|water|counter"),
    "kind": re.compile(r"\b((?:house|home|cabin|watchtower|towers|cottage|hut|tower|bridge|barn|shop|market|church|chapel|temple|castle|fort|"
                       r"fortress|wall|gate|well|windmill|lighthouse|shelter|farm|garden|statue|mansion|manor|villa|village|keep)(?:e?s)?)\b", re.I),
}


def given_j(utterance, spec):
    g = {f for f, rx in J_WORDS.items() if rx.search(utterance)}
    if spec and (spec.get("logic") or spec.get("modules")):
        g.add("logic")
    return g


def given_g(spec):
    g = set(spec.get("given") or []) if spec else set()
    if spec and (spec.get("logic") or spec.get("modules")):
        g.add("logic")
    return g


GENERIC = W(r"house|houses|home|building|castle|tower|base|place|something|thing")
CIRCUIT = W(r"door|doors|lamp|lamps|light|lights|clock|lever|levers|button|flip[- ]?flop|pulse|sorter|piston|pistons|elevator|farm|"
            r"and|or|xor|not|gate|gates|counter|lock|tnt|dispenser|trapdoor")
REDSTONE_ONLY = W(r"lamp|lamps|lever|levers|piston|pistons|clock|flip[- ]?flop|pulse|sorter|redstone")


def missing_words(utterance):
    """Rule "words": what to ask about, from the player's words only."""
    if re.search(r"\bredstone\b", utterance, re.I):
        return [] if CIRCUIT.search(utterance) else ["logic"]
    if REDSTONE_ONLY.search(utterance):
        return []
    if not J_WORDS["kind"].search(utterance):
        return ["kind"]
    details = any(J_WORDS[f].search(utterance) for f in ("size", "style", "floors", "roof", "features"))
    rest = GENERIC.sub("", utterance)
    specific = bool(J_WORDS["kind"].search(rest))
    return [] if details or specific else ["size", "style"]


def missing(rule, kind, given):
    """Fields to ask about, most important first (at most 2 are asked)."""
    if kind == "redstone":
        return [] if "logic" in given else ["logic"]
    if kind in ("other", "", None) or "kind" not in given:
        return ["kind"]
    if rule == "strict":
        need = ["size", "style"] if kind in HOUSE_LIKE or kind == "castle" else ["style"] if kind in ("tower", "lighthouse", "windmill") \
            else ["size"] if kind in ("bridge", "wall") else []
        return [f for f in need if f not in given]
    if kind in ("house", "tower", "castle"):
        return [] if given & {"size", "style", "floors", "roof", "features"} else ["size", "style"]
    return []


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--model", default="qwen/qwen3.5-9b")
    p.add_argument("--variant", required=True, choices=["J", "G", "M"])
    p.add_argument("--base-url", default="http://127.0.0.1:1234/v1")
    p.add_argument("--reasoning", default="none")
    p.add_argument("--temperature", type=float, default=0.7)
    p.add_argument("--max-tokens", type=int, default=800)
    p.add_argument("--repeats", type=int, default=1, help="seeds 1000, 1001, ...")
    p.add_argument("--timeout", type=float, default=300)
    p.add_argument("--rescore", action="store_true", help="J only: score the saved answers again (rules added later), no model calls")
    args = p.parse_args()

    with open(os.path.join(HERE, "talk_system.md"), encoding="utf-8") as f:
        system = f.read()
    with open(os.path.join(HERE, "talk_schema.json"), encoding="utf-8") as f:
        schema = json.load(f)
    system, schema = build_variant(args.variant, system, schema)
    actions = ACTIONS + (["clarify"] if args.variant == "M" else [])
    vague = load_jsonl(os.path.join(HERE, "clarify_utterances.jsonl"))
    clear = [it for it in load_jsonl(os.path.join(HERE, "planner_utterances.jsonl")) if it["action"] == "build" and it["id"] != "b22"]
    out_path = os.path.join(HERE, "results", f"clarify_{args.variant}_{args.model.replace('/', '_')}.jsonl")
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    rules = ["model"] if args.variant == "M" else ["strict", "lenient", "words"] if args.variant == "J" else ["strict", "lenient"]
    saved = {}
    if args.rescore:
        assert args.variant == "J", "--rescore is for the Java-only rules"
        for line in open(out_path, encoding="utf-8"):
            r = json.loads(line)
            saved[(r["id"], r["seed"])] = r
        out_path = out_path.replace(".jsonl", "_rescored.jsonl")
    c = {r: dict(v_n=0, v_ask=0, v_field=0, c_n=0, c_ask=0) for r in rules}
    act_ok = act_n = errors = 0
    c_prose = {True: 0, False: 0}
    lat, tok = [], []
    with open(out_path, "w", encoding="utf-8") as out:
        for rep in range(args.repeats):
            args.seed = 1000 + rep
            for it in vague + clear:
                rec = {"id": it["id"], "seed": args.seed, "utterance": it["utterance"]}
                try:
                    if args.rescore:
                        r0 = saved[(it["id"], args.seed)]
                        text, dt, ntok = r0["raw"], r0["latency_s"], r0["tokens"]
                    else:
                        text, dt, ntok, _ = call(args, system, schema, f"Steve says: {it['utterance']}\n\n{GAME_STATE}", "jen_reply")
                except Exception as e:  # noqa: BLE001 - logged and counted
                    errors += 1
                    rec["error"] = repr(e)
                    out.write(json.dumps(rec) + "\n")
                    print(f"{it['id']}: ERROR {e!r}")
                    continue
                o = extract_object(text) or {}
                pred = o.get("action") if o.get("action") in actions else "none"
                spec = o.get("spec") if isinstance(o.get("spec"), dict) else None
                kind = (spec or {}).get("kind", "other") if pred == "build" else None
                lat.append(dt)
                tok.append(ntok or 0)
                is_vague = bool(it.get("vague"))
                if not is_vague:
                    act_n += 1
                    act_ok += pred == "build"
                # the model asked in its own words instead of building (no options to click)
                prose_q = pred != "build" and "?" in str(o.get("reply", ""))
                rec.update(raw=text, pred=pred, latency_s=round(dt, 3), tokens=ntok, prose_question=prose_q)
                c_prose[is_vague] += prose_q
                for r in rules:
                    if r == "model":
                        asked = pred == "clarify"
                        fields = [(o.get("clarify") or {}).get("field")] if asked else []
                    else:
                        if pred != "build":
                            asked, fields = False, []
                        elif r == "words":
                            fields = missing_words(it["utterance"])[:2]
                            asked = bool(fields)
                        else:
                            g = given_j(it["utterance"], spec) if args.variant == "J" else given_g(spec)
                            fields = missing(r, kind, g)[:2]
                            asked = bool(fields)
                    rec[r] = {"asked": asked, "fields": fields}
                    k = c[r]
                    if is_vague:
                        k["v_n"] += 1
                        k["v_ask"] += asked
                        k["v_field"] += asked and bool(set(fields) & set(it["ask"]))
                    else:
                        k["c_n"] += 1
                        k["c_ask"] += asked
                out.write(json.dumps(rec) + "\n")
                print(f"{it['id']} s{args.seed}: {pred:7} " + " ".join(f"{r}={rec[r]['fields']}" for r in rules) + f" {dt:5.2f}s")
    path = os.path.join(HERE, "results", "clarify_summary.csv")
    new = not os.path.exists(path)
    with open(path, "a", newline="", encoding="utf-8") as f:
        w = None
        for r in rules:
            k = c[r]
            row = {"model": args.model, "variant": args.variant + ("_rescored" if args.rescore else ""), "rule": r, "repeats": args.repeats, "errors": errors,
                   "vague_asked": f"{k['v_ask']}/{k['v_n']}", "right_field": f"{k['v_field']}/{k['v_n']}", "clear_asked": f"{k['c_ask']}/{k['c_n']}",
                   "action_acc_clear": f"{act_ok}/{act_n}",
                   "prose_question_vague": f"{c_prose[True]}/{k['v_n']}", "prose_question_clear": f"{c_prose[False]}/{k['c_n']}", "median_s": round(statistics.median(lat), 2) if lat else None,
                   "median_tokens": statistics.median(tok) if tok else None, "results": os.path.relpath(out_path, HERE)}
            print(json.dumps(row))
            if w is None:
                w = csv.DictWriter(f, fieldnames=list(row.keys()))
                if new:
                    w.writeheader()
            w.writerow(row)


if __name__ == "__main__":
    main()
