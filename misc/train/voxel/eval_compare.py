"""Compare trained voxel generator runs on the same measurements (numpy + torch only).

For each run: (1) VQ-VAE reconstruction of the same held-out real builds (voxel-v1's test split of sources.jsonl, one
rotation each, no quality filter), and (2) 30 generated samples (5 house prompts x 6 seeds, temperature 0.7, guidance 2).

  python -I eval_compare.py --runs runs/voxel-v1 runs/voxel-v2-demo
"""
import argparse
import json
import os
import sys

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import quality  # noqa: E402
from data import VoxelSamples, text_tokens  # noqa: E402
from model import VQVAE, MaskGIT  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
PROMPTS = [("small oak cabin", [11, 9, 9]), ("cozy spruce house with a bed and chest", [11, 9, 11]), ("medium stone house", [15, 11, 13]),
           ("small cottage", [9, 8, 9]), ("house", [13, 10, 13])]
ST, SL = quality.S["STAIRS"], quality.S["SLAB"]


def measures(shape):
    f = shape != 0
    n = max(int(f.sum()), 1)
    st = shape == ST
    ss = np.isin(shape, [ST, SL])
    nb = quality.neighbours6(ss)
    inside = quality.indoor_air(shape)
    furn = np.isin(shape, quality.FURNITURE)
    touch = quality.outdoor_touch(shape, inside)
    return {
        "stairs_share": st.sum() / n,
        "isolated_stairs": (st & ~nb).sum() / max(st.sum(), 1),
        "floating": (f & ~quality.grounded(shape)).sum() / n,
        "furniture_per_build": float(furn.sum()),
        "furniture_outdoors": (furn & touch).sum() / furn.sum() if furn.any() else np.nan,
        "has_interior": float(inside.sum() >= 4),
    }


def mean(rows):
    return {k: round(float(np.nanmean([r[k] for r in rows])), 3) for k in rows[0]}


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--runs", nargs="+", required=True)
    p.add_argument("--voxels", default=os.path.join(HERE, "../../../run/config/aibuilder/training/voxels"))
    args = p.parse_args()
    torch.set_num_threads(max(1, os.cpu_count() // 2))
    results = {}
    for run in args.runs:
        rd = os.path.join(HERE, run)
        vck = torch.load(os.path.join(rd, "vqvae.pt"), map_location="cpu", weights_only=False)
        tck = torch.load(os.path.join(rd, "maskgit.pt"), map_location="cpu", weights_only=False)
        cfg = vck["cfg"]
        cfg["data"]["voxels_dir"] = os.path.abspath(args.voxels)
        cfg["data"]["quality"] = None
        vq, tf = VQVAE(cfg).eval(), MaskGIT(cfg).eval()
        vq.load_state_dict(vck["model"])
        tf.load_state_dict(tck["model"])
        # (1) reconstruction of real held-out builds
        test = VoxelSamples(cfg, "test", files=[os.path.join(args.voxels, "sources.jsonl")])
        idx = [i for i, x in enumerate(test.ids) if x.endswith("#r0")]
        tp = fp = fn = 0
        orient_ok = 0
        gt_rows, rc_rows = [], []
        for b in range(0, len(idx), 16):
            g = torch.from_numpy(test.grids[idx[b:b + 16]].astype(np.int64))
            with torch.no_grad():
                out = vq.decode_codes(vq.encode(g))
            pred, pred_o = out[0].argmax(1).numpy(), out[1].argmax(1).numpy()
            t, t_o = g[:, 0].numpy(), g[:, 1].numpy()
            tp += int(((pred == ST) & (t == ST)).sum())
            fp += int(((pred == ST) & (t != ST)).sum())
            fn += int(((pred != ST) & (t == ST)).sum())
            orient_ok += int(((t == ST) & (pred_o == t_o)).sum())  # facing right on true stairs
            for k in range(len(pred)):
                gt_rows.append(measures(t[k]))
                rc_rows.append(measures(pred[k]))
        recon = mean(rc_rows)
        recon.update(stairs_recall=round(tp / max(tp + fn, 1), 3), stairs_precision=round(tp / max(tp + fp, 1), 3),
                     stairs_orient_acc=round(orient_ok / max(tp + fn, 1), 3), builds=len(idx))
        # (2) generation
        gen_rows = []
        for prompt, size in PROMPTS:
            text = torch.tensor([text_tokens({"prompt": prompt}, cfg["data"]["text_buckets"], cfg["data"]["text_tokens"])] * 6)
            sz = torch.tensor([size] * 6)
            codes = tf.generate(text, sz, temperature=0.7, guidance=2.0, generator=torch.Generator().manual_seed(1000))
            with torch.no_grad():
                s = vq.decode_codes(codes)[0].argmax(1).numpy()
            gen_rows += [measures(s[k]) for k in range(len(s))]
        results[run] = {"real_builds": mean(gt_rows), "vq_reconstruction": recon, "generated": mean(gen_rows)}
        print(run, json.dumps(results[run], indent=1), flush=True)
    out = os.path.join(HERE, "runs", "compare.json")
    json.dump(results, open(out, "w"), indent=1)
    print("written", out)


if __name__ == "__main__":
    main()
