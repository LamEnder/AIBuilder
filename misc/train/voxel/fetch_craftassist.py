"""Convert the CraftAssist / 3D-Craft house dataset (about 2,500 player-built houses, Meta AI 2019) into legacy MCEdit
.schematic files for voxel training (Phase C).

The archive house_data.tar.gz (563 MB) comes from
  https://craftassist.s3-us-west-2.amazonaws.com/pubr/house_data.tar.gz
and is kept in cache/craftassist/ (gitignored). Download it once, then run:
  python -I fetch_craftassist.py [--archive cache/craftassist/house_data.tar.gz]

Each house is houses/<dir>/schematic.npy, uint8 of shape (y, z, x, 2): pre-1.13 block id and data value. That is the
same index order as MCEdit's Blocks/Data arrays, so the mod's legacy reader (SchematicReader.readLegacy, which uses the
game's own flattening table) converts them. Arrays are read straight from the archive with allow_pickle=False.

Kept: fits 32 on every side after trimming air, at least --min-blocks blocks, no redstone circuitry, not a duplicate.
Writes run/config/aibuilder/training/voxel_sources/craftassist/ca_<n>.schematic plus index.jsonl (prompt "build a
<small|medium|large> house"). Then run /aibuild train voxels in the game.

Private training only: the data licence is not stated, so never publish the files or a model trained on them.
"""
import argparse
import collections
import gzip
import hashlib
import io
import json
import os
import shutil
import struct
import sys
import tarfile

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
OUT = os.path.join(ROOT, "run", "config", "aibuilder", "training", "voxel_sources", "craftassist")
# redstone wire, repeaters, comparators, redstone torches, pistons, observer, TNT
CIRCUIT = {55, 93, 94, 149, 150, 75, 76, 29, 33, 34, 218, 46}


def nbt_schematic(blocks, data):
    """Gzipped MCEdit .schematic: root compound "Schematic" with Width/Height/Length, Materials, Blocks, Data."""
    h, l, w = blocks.shape
    out = io.BytesIO()

    def name(s):
        b = s.encode("utf-8")
        out.write(struct.pack(">H", len(b)) + b)

    def short(n, v):
        out.write(b"\x02"); name(n); out.write(struct.pack(">h", v))

    def string(n, v):
        out.write(b"\x08"); name(n); name(v)

    def bytes_(n, arr):
        b = arr.astype(np.uint8).tobytes()  # C order = (y, z, x), i.e. index (y * l + z) * w + x
        out.write(b"\x07"); name(n); out.write(struct.pack(">i", len(b)) + b)

    def empty_list(n):
        out.write(b"\x09"); name(n); out.write(b"\x0a" + struct.pack(">i", 0))

    out.write(b"\x0a"); name("Schematic")
    short("Width", w); short("Height", h); short("Length", l)
    string("Materials", "Alpha")
    bytes_("Blocks", blocks); bytes_("Data", data & 0x0F)
    empty_list("Entities"); empty_list("TileEntities")
    out.write(b"\x00")
    return gzip.compress(out.getvalue())


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--archive", default=os.path.join(HERE, "cache", "craftassist", "house_data.tar.gz"))
    p.add_argument("--max-size", type=int, default=32)
    p.add_argument("--min-blocks", type=int, default=64)
    args = p.parse_args()
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

    if os.path.isdir(OUT):
        shutil.rmtree(OUT)
    os.makedirs(OUT)
    reasons = collections.Counter()
    seen, kept = set(), []
    with tarfile.open(args.archive, "r:gz") as tar:
        for m in tar:
            if not m.isfile() or not m.name.endswith("/schematic.npy"):
                continue
            reasons["houses"] += 1
            try:
                a = np.load(io.BytesIO(tar.extractfile(m).read()), allow_pickle=False)
                if a.ndim != 4 or a.shape[3] != 2:
                    raise ValueError(f"shape {a.shape}")
            except Exception as e:
                reasons["unreadable"] += 1
                print(f"  {m.name}: unreadable ({e})")
                continue
            ids, meta = a[..., 0], a[..., 1]
            occ = np.argwhere(ids > 0)
            if len(occ) < args.min_blocks:
                reasons["too few blocks"] += 1
                continue
            lo, hi = occ.min(0), occ.max(0) + 1
            ids, meta = ids[lo[0]:hi[0], lo[1]:hi[1], lo[2]:hi[2]], meta[lo[0]:hi[0], lo[1]:hi[1], lo[2]:hi[2]]
            if max(ids.shape) > args.max_size:
                reasons[f"larger than {args.max_size}"] += 1
                continue
            if np.isin(ids, list(CIRCUIT)).any():
                reasons["redstone circuitry"] += 1
                continue
            digest = hashlib.sha1(ids.tobytes() + meta.tobytes() + bytes(ids.shape)).hexdigest()
            if digest in seen:
                reasons["duplicate"] += 1
                continue
            seen.add(digest)
            n = len(occ)
            size_word = "small" if n < 400 else "medium" if n < 1500 else "large"
            fn = f"ca_{len(kept):04d}.schematic"
            with open(os.path.join(OUT, fn), "wb") as f:
                f.write(nbt_schematic(ids, meta))
            h, l, w = ids.shape
            kept.append({"file": fn, "name": f"{size_word} house", "prompt": f"build a {size_word} house", "size": [int(w), int(h), int(l)],
                         "blocks": int(n), "source": m.name.split("/")[1]})
            if len(kept) % 250 == 0:
                print(f"  {len(kept)} kept, {reasons['houses']} read")

    with open(os.path.join(OUT, "index.jsonl"), "w", encoding="utf-8") as f:
        for k in kept:
            f.write(json.dumps(k) + "\n")
    print(f"\nKept {len(kept)} houses in {OUT}")
    print(f"Counts: {dict(reasons)}")
    if kept:
        print("Size words:", dict(collections.Counter(k["name"] for k in kept)))
        bl = sorted(k["blocks"] for k in kept)
        print(f"Blocks per house: min {bl[0]}, median {bl[len(bl) // 2]}, max {bl[-1]}")
        heights = collections.Counter(min(k["size"][1], 32) // 8 * 8 for k in kept)
        print("Height buckets (start of 8-block bucket):", dict(sorted(heights.items())))


if __name__ == "__main__":
    main()
