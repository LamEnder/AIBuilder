"""Task C item 6: "template + anchors" (layout_eval variant D) against "free anchors only" (variant F).

Run first (big builds only, same seeds):
  D:/lamco/miniconda3/envs/aibuilder/python.exe layout_eval.py --variant D --big-only --repeats 3
  D:/lamco/miniconda3/envs/aibuilder/python.exe layout_eval.py --variant F --big-only --repeats 3
then resolve every layout with the mod's own resolver (Layout.writeResolveEval, run from a small Java main with the mod
on the classpath) into results/layout_<variant>_big_<model>.resolved.jsonl, and run this script.

Scores per variant, all on the RESOLVED parts (what Jen would really build), so both designs are judged the same way:
  resolved     layouts the Java resolver accepts (parts <= 12, inside maxSize, anchors usable)
  expect       structural expectations met (the "expect" list of layout_utterances.jsonl): part counts by kind,
               floors of a part, "touches" (attached on a side), towers only in the south half, overall span
  items_full   items whose expectations are all met
plus latency (both calls) and output tokens from the layout_eval results. Standard library only.
Never edit the numbers by hand; rerun instead.
"""
import argparse
import csv
import json
import os
import statistics

HERE = os.path.dirname(os.path.abspath(__file__))


def rects(p):
    """Footprint rectangles (x0, z0, x1, z1), inclusive."""
    if p.get("runs"):
        return [tuple(r[:4]) for r in p["runs"]]
    x, _, z, w, d = p["box"]
    return [(x, z, x + w - 1, z + d - 1)]


def gap(a, b):
    dx = max(b[0] - a[2], a[0] - b[2], 0)
    dz = max(b[1] - a[3], a[1] - b[3], 0)
    return max(dx, dz)


def centre(p):
    rs = rects(p)
    return (sum((r[0] + r[2]) / 2 for r in rs) / len(rs), sum((r[1] + r[3]) / 2 for r in rs) / len(rs))


def check(e, parts):
    if "count" in e:
        c = e["count"]
        n = sum(p["kind"] in c["kinds"] for p in parts)
        return n >= c.get("min", 0) and n <= c.get("max", 99)
    if "floors" in e:
        f = e["floors"]
        return any(p["kind"] in f["kinds"] and p["floors"] == f["value"] for p in parts)
    if "touch" in e:
        t = e["touch"]
        for a in parts:
            if a["kind"] not in t["kind"]:
                continue
            for b in parts:
                if b is a or b["kind"] not in t["to"]:
                    continue
                if min(gap(r, s) for r in rects(a) for s in rects(b)) > 1:
                    continue
                side = t.get("side")
                (ax, az), (bx, bz) = centre(a), centre(b)
                if side is None or {"east": ax > bx, "west": ax < bx, "south": az > bz, "north": az < bz}[side]:
                    return True
        return False
    if "south_half" in e:
        all_r = [r for p in parts for r in rects(p)]
        mid = (min(r[1] for r in all_r) + max(r[3] for r in all_r)) / 2
        sel = [p for p in parts if p["kind"] in e["south_half"]]
        return bool(sel) and all(centre(p)[1] > mid for p in sel)
    if "span_min" in e:
        all_r = [r for p in parts for r in rects(p)]
        return max(max(r[2] for r in all_r) - min(r[0] for r in all_r), max(r[3] for r in all_r) - min(r[1] for r in all_r)) + 1 >= e["span_min"]
    raise ValueError(e)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--model", default="qwen/qwen3.5-9b")
    ap.add_argument("--variants", nargs="+", default=["D", "F"])
    args = ap.parse_args()
    labels = {json.loads(l)["id"]: json.loads(l) for l in open(os.path.join(HERE, "layout_utterances.jsonl"), encoding="utf-8") if l.strip()}
    m = args.model.replace("/", "_")
    rows = []
    for v in args.variants:
        base = os.path.join(HERE, "results", f"layout_{v}_big_{m}")
        raw = [json.loads(l) for l in open(base + ".jsonl", encoding="utf-8") if l.strip()]
        res = {(r["id"], r["seed"]): r for r in (json.loads(l) for l in open(base + ".resolved.jsonl", encoding="utf-8") if l.strip())}
        n = ok = em = et = full = 0
        per_item = {}
        lat, tok = [], []
        for r in raw:
            n += 1
            if "latency_s" in r:
                lat.append(r["latency_s"])
                tok.append(r.get("tokens") or 0)
            rr = res.get((r["id"], r["seed"]), {})
            exp = labels[r["id"]]["expect"]
            got = [check(e, rr["parts"]) for e in exp] if rr.get("ok") else [False] * len(exp)
            ok += bool(rr.get("ok"))
            em += sum(got)
            et += len(exp)
            full += all(got)
            per_item.setdefault(r["id"], []).append(f"{sum(got)}/{len(exp)}" + ("" if rr.get("ok") else " (" + str(rr.get("error", "?"))[:40] + ")"))
        rows.append({"model": args.model, "variant": v, "n": n, "resolved": f"{ok}/{n}", "expect": f"{em}/{et}", "items_full": f"{full}/{n}",
                     "median_s": round(statistics.median(lat), 2) if lat else None, "median_tokens": statistics.median(tok) if tok else None})
        print(f"== {v}")
        for k in sorted(per_item):
            print(f"  {k}: {'  '.join(per_item[k])}")
    for r in rows:
        print(json.dumps(r))
    path = os.path.join(HERE, "results", "layout_compare.csv")
    new = not os.path.exists(path)
    with open(path, "a", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        if new:
            w.writeheader()
        w.writerows(rows)


if __name__ == "__main__":
    main()
