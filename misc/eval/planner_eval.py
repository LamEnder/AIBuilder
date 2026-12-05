"""Planner eval (roadmap Phase D): which small model makes a good talk + spec planner for Jen?

Sends every utterance in planner_utterances.jsonl to an OpenAI-compatible server (LM Studio) with Jen's real talk
prompt (talk_system.md) and, with --schema, the reply JSON schema (talk_schema.json). Both files are generated from
the mod (PlannerSpec.writeEvalFiles), so they match what Jen sends.

Scores per model:
  valid_json   answer is a JSON object with a string "reply" and an "action" from Jen's eight actions
  action_acc   action == label
  spec_acc     for utterances labelled "build": share of labelled spec fields that match (a missing spec fails them all)
  latency      median and 90th percentile seconds per call; completion tokens

Standard library only (no pip installs). Example:
  python planner_eval.py --model qwen/qwen3.5-9b --schema --reasoning none
  python planner_eval.py --model google/gemma-4-e4b --schema --out results/gemma4-e4b.jsonl
Results: one JSONL line per call in --out, and a summary line appended to results/summary.csv.
Never edit the numbers by hand; rerun instead.
"""
import argparse
import csv
import json
import os
import statistics
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ACTIONS = ["none", "follow", "stay", "come", "stop", "undo", "build", "edit"]
# A fixed game-state note, so every model sees the same context Jen would add (TalkManager.userMessage).
GAME_STATE = ("[Game state]\nDaytime. Clear weather. Biome: plains. Player Steve has 20 health. "
              "Jen is idle, 3 blocks from the player. Last build: small oak cabin.\n"
              "Nearby / known: small oak cabin, cow, sheep")


def load_jsonl(path):
    with open(path, encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def extract_object(text):
    """First balanced {...} in the text (models sometimes add prose or code fences), parsed, or None."""
    start = text.find("{")
    while start >= 0:
        depth, in_str, esc = 0, False, False
        for i in range(start, len(text)):
            c = text[i]
            if in_str:
                if esc:
                    esc = False
                elif c == "\\":
                    esc = True
                elif c == '"':
                    in_str = False
            elif c == '"':
                in_str = True
            elif c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
                if depth == 0:
                    try:
                        o = json.loads(text[start:i + 1])
                        return o if isinstance(o, dict) else None
                    except json.JSONDecodeError:
                        break
        start = text.find("{", start + 1)
    return None


def norm(s):
    return str(s).lower().replace("minecraft:", "").replace(" ", "_").replace("-", "_")


def score_spec(label, spec):
    """Returns (matched, total) over the labelled fields."""
    total = matched = 0
    spec = spec if isinstance(spec, dict) else {}
    for field, want in label.items():
        if field == "style":
            for slot, frag in want.items():
                total += 1
                got = (spec.get("style") or {}).get(slot, "") if isinstance(spec.get("style"), dict) else ""
                matched += norm(frag) in norm(got)
        elif field in ("features", "modules"):
            got = [norm(x) for x in spec.get(field, [])] if isinstance(spec.get(field), list) else []
            for item in want:
                total += 1
                matched += any(norm(item) in g for g in got)
        elif field == "kind":
            total += 1
            matched += norm(spec.get("kind", "")) in [norm(k) for k in want]
        else:  # floors, roof, footprint: exact
            total += 1
            matched += spec.get(field) == want
    return matched, total


def call(args, system, schema, utterance):
    body = {
        "model": args.model,
        "temperature": args.temperature,
        "max_tokens": args.max_tokens,
        "stream": False,
        "seed": args.seed,
        "messages": [
            {"role": "system", "content": system},
            {"role": "user", "content": f"Steve says: {utterance}\n\n{GAME_STATE}"},
        ],
    }
    if args.reasoning:
        body["reasoning_effort"] = args.reasoning
    if schema is not None:
        body["response_format"] = {"type": "json_schema", "json_schema": {"name": "jen_reply", "strict": True, "schema": schema}}
    req = urllib.request.Request(args.base_url.rstrip("/") + "/chat/completions", data=json.dumps(body).encode("utf-8"),
                                 headers={"Content-Type": "application/json"})
    t0 = time.perf_counter()
    with urllib.request.urlopen(req, timeout=args.timeout) as r:
        data = json.loads(r.read().decode("utf-8"))
    dt = time.perf_counter() - t0
    choice = data["choices"][0]
    usage = data.get("usage") or {}
    return choice["message"].get("content") or "", choice.get("finish_reason"), dt, usage.get("completion_tokens"), data.get("model")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--model", required=True, help="model id exactly as GET /v1/models lists it")
    p.add_argument("--base-url", default="http://127.0.0.1:1234/v1")
    p.add_argument("--schema", action="store_true", help="send talk_schema.json as response_format json_schema (S5 on)")
    p.add_argument("--reasoning", default="", help='sent as reasoning_effort, e.g. "none" (empty = not sent)')
    p.add_argument("--temperature", type=float, default=0.7, help="Jen's talkTemperature default")
    p.add_argument("--max-tokens", type=int, default=800)
    p.add_argument("--seed", type=int, default=1000)
    p.add_argument("--timeout", type=float, default=300)
    p.add_argument("--limit", type=int, default=0, help="only the first N utterances (0 = all)")
    p.add_argument("--utterances", default=os.path.join(HERE, "planner_utterances.jsonl"))
    p.add_argument("--out", default="")
    args = p.parse_args()

    with open(os.path.join(HERE, "talk_system.md"), encoding="utf-8") as f:
        system = f.read()
    schema = None
    if args.schema:
        with open(os.path.join(HERE, "talk_schema.json"), encoding="utf-8") as f:
            schema = json.load(f)
    items = load_jsonl(args.utterances)
    if args.limit:
        items = items[:args.limit]
    out_path = args.out or os.path.join(HERE, "results", args.model.replace("/", "_") + ("_schema" if args.schema else "") + ".jsonl")
    os.makedirs(os.path.dirname(out_path), exist_ok=True)

    valid = correct = spec_m = spec_t = spec_present = builds = errors = 0
    latencies, tokens, served = [], [], None
    with open(out_path, "w", encoding="utf-8") as out:
        for it in items:
            rec = {"id": it["id"], "utterance": it["utterance"], "label": it["action"]}
            try:
                text, finish, dt, ntok, served = call(args, system, schema, it["utterance"])
            except (urllib.error.URLError, TimeoutError, KeyError, json.JSONDecodeError) as e:
                errors += 1
                rec.update(error=repr(e))
                out.write(json.dumps(rec) + "\n")
                print(f"{it['id']}: ERROR {e!r}")
                continue
            latencies.append(dt)
            if ntok is not None:
                tokens.append(ntok)
            o = extract_object(text)
            ok = o is not None and isinstance(o.get("reply"), str) and o.get("action") in ACTIONS
            pred = o.get("action") if ok else "none"
            valid += ok
            correct += pred == it["action"]
            rec.update(raw=text, finish=finish, latency_s=round(dt, 3), completion_tokens=ntok, valid=ok, pred=pred)
            if it["action"] == "build" and "spec" in it:
                builds += 1
                spec = o.get("spec") if (ok and pred == "build") else None
                spec_present += isinstance(spec, dict)
                m, t = score_spec(it["spec"], spec)
                spec_m += m
                spec_t += t
                rec.update(spec_matched=m, spec_fields=t)
            out.write(json.dumps(rec) + "\n")
            print(f"{it['id']}: {pred:6} (label {it['action']:6}) valid={ok} {dt:6.2f}s")

    n = len(items)
    answered = n - errors
    q90 = statistics.quantiles(latencies, n=10)[-1] if len(latencies) >= 2 else (latencies[0] if latencies else float("nan"))
    summary = {
        "model": args.model, "served_model": served, "schema": args.schema, "reasoning": args.reasoning or "-",
        "n": n, "errors": errors,
        "valid_json": round(valid / answered, 3) if answered else 0,
        "action_acc": round(correct / answered, 3) if answered else 0,
        "spec_acc": round(spec_m / spec_t, 3) if spec_t else 0,
        "spec_present": f"{spec_present}/{builds}",
        "median_s": round(statistics.median(latencies), 2) if latencies else None,
        "p90_s": round(q90, 2) if latencies else None,
        "median_tokens": statistics.median(tokens) if tokens else None,
        "results": os.path.relpath(out_path, HERE),
    }
    print(json.dumps(summary, indent=2))
    summary_path = os.path.join(HERE, "results", "summary.csv")
    new = not os.path.exists(summary_path)
    with open(summary_path, "a", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(summary.keys()))
        if new:
            w.writeheader()
        w.writerow(summary)


if __name__ == "__main__":
    main()
