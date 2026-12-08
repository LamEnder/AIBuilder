"""Dataset for the voxel generator: reads training/voxels/*.jsonl written by the mod (VoxelExporter).

Each line holds a build as three packed channels (shape, orient, slot) like .litematic; see misc/docs/AIBUILDER.md.
This module unpacks them exactly like VoxelCheck.unpack, places the build in a fixed grid (x/z centred, y from 0,
cropped if larger), caps the orientation and slot vocabularies, optionally strips natural terrain that schematics
often carry, and splits train/test by `group`, so all 8 augmentations of a build land in the same split.
"""
import glob
import json
import os
import re
import zlib

import numpy as np

import quality

# Natural blocks stripped from the lowest layers when strip_terrain is on (ground that came with a schematic).
NATURAL = {"grass_block", "dirt", "coarse_dirt", "podzol", "rooted_dirt", "mycelium", "dirt_path", "mud", "sand", "red_sand", "gravel",
           "clay", "snow", "snow_block", "short_grass", "tall_grass", "fern", "large_fern", "dandelion", "poppy", "azure_bluet", "oxeye_daisy",
           "cornflower", "pink_petals", "moss_carpet", "moss_block", "water"}  # not stone: often a deliberate foundation
WATER_BUILD = re.compile(r"\b(water|pool|fountain|pond|well|aquarium|bath|basin|moat)s?\b", re.I)
WORD = re.compile(r"[a-z0-9]+")


def unpack(packed, n):
    """Inverse of VoxelExporter.packed: bits per value, values may span two little-endian longs."""
    bits = packed["bits"]
    data = [v & 0xFFFFFFFFFFFFFFFF for v in packed["data"]]
    mask = (1 << bits) - 1
    out = np.empty(n, dtype=np.int32)
    for i in range(n):
        start = i * bits
        idx, off = start >> 6, start & 63
        v = data[idx] >> off
        if off + bits > 64:
            v |= data[idx + 1] << (64 - off)
        out[i] = v & mask
    return out


def text_tokens(cond, buckets, max_tokens):
    """Hashed bag of words from prompt, tags and features (no tokenizer needed). 0 = padding."""
    words = WORD.findall((cond.get("prompt") or "").lower())
    words += [t.lower() for t in cond.get("tags") or []]
    for k, v in (cond.get("features") or {}).items():
        words.append(f"feature_{k}" if v < 4 else f"many_{k}")
    seen, ids = set(), []
    for w in words:
        if w in seen:
            continue
        seen.add(w)
        ids.append(1 + zlib.crc32(w.encode()) % (buckets - 1))
        if len(ids) == max_tokens:
            break
    return ids + [0] * (max_tokens - len(ids))


def source_weight(group, weights):
    """Sampling weight by where a build came from: the group prefix before ':' (lib, ver, src, gen...), with src:ca_ split out."""
    key = "ca" if group.startswith("src:ca_") else group.split(":")[0]
    return float(weights.get(key, 1.0))


def is_test(group, every):
    return zlib.crc32(group.encode()) % every == 0


class VoxelSamples:
    """All samples in memory as uint8 grids [N, 3, G, G, G] (channel 0 shape, 1 orient, 2 slot) plus conditioning."""

    def __init__(self, cfg, split="train", files=None, limit=0):
        d = cfg["data"]
        g = d["grid"]
        here = os.path.dirname(os.path.abspath(__file__))
        vdir = os.path.normpath(os.path.join(here, d["voxels_dir"]))
        files = files or sorted(glob.glob(os.path.join(vdir, "*.jsonl")))
        self.grids, self.text, self.size, self.ids, self.groups, self.weights = [], [], [], [], [], []
        self.cropped = 0
        self.dropped = {}  # group -> reason numbers, for builds the quality filter left out
        rules = d.get("quality")
        verdict = {}
        for path in files:
            with open(path, encoding="utf-8") as f:
                for line in f:
                    if not line.strip():
                        continue
                    o = json.loads(line)
                    if is_test(o["group"], d["test_every"]) != (split == "test"):
                        continue
                    grid, size, cropped = self._grid(o, cfg)
                    # pieces of a big build are judged one by one, whole builds once per group
                    key = o["id"] if "part" in ((o.get("cond") or {}).get("tags") or []) else o["group"]
                    if rules and key not in verdict:
                        q = quality.score(grid[0], [p["block"] for p in o.get("palette") or []])
                        verdict[key] = quality.keep(q, rules, room=quality.needs_room(o))
                        if not verdict[key]:
                            self.dropped[key] = q
                    if rules and not verdict[key]:
                        continue
                    if d.get("part_channel"):
                        grid = np.concatenate([grid, quality.parts(grid[0])[None]], axis=0)
                    self.cropped += cropped
                    self.weights.append(source_weight(o["group"], d.get("source_weights") or {}))
                    self.grids.append(grid)
                    self.size.append(size)
                    self.text.append(text_tokens(o.get("cond") or {}, d["text_buckets"], d["text_tokens"]))
                    self.ids.append(o["id"])
                    self.groups.append(o["group"])
                    if limit and len(self.ids) >= limit:
                        break
            if limit and len(self.ids) >= limit:
                break
        self.grids = np.stack(self.grids) if self.grids else np.zeros((0, 4 if d.get("part_channel") else 3, g, g, g), np.uint8)
        self.weights = np.asarray(self.weights, dtype=np.float64)
        self.text = np.asarray(self.text, dtype=np.int64)
        self.size = np.asarray(self.size, dtype=np.int64)

    @staticmethod
    def _grid(o, cfg):
        d = cfg["data"]
        g = d["grid"]
        sx, sy, sz = o["size"]
        n = sx * sy * sz
        shape = unpack(o["shape"], n).reshape(sy, sz, sx)  # index = (y*sz + z)*sx + x
        orient = unpack(o["orient"], n).reshape(sy, sz, sx)
        slot = unpack(o["slot"], n).reshape(sy, sz, sx)
        if d.get("strip_terrain"):
            cond = o.get("cond") or {}
            text = (cond.get("prompt") or "") + " " + " ".join(cond.get("tags") or [])
            keep_water = bool(WATER_BUILD.search(text))
            natural_slots = {p["slot"] for p in o["palette"] if p["block"] in NATURAL and not (keep_water and p["block"] == "water")}
            if natural_slots:
                ground = np.isin(slot, list(natural_slots))
                # strip natural blocks in the bottom layers that are mostly natural ground
                for y in range(sy):
                    layer = slot[y] != 0
                    if layer.sum() == 0 or ground[y][layer].mean() < 0.5:
                        break
                    shape[y][ground[y]] = 0
                    orient[y][ground[y]] = 0
                    slot[y][ground[y]] = 0
        # move the lowest non-air layer to y = 0
        nonempty = np.nonzero(shape.reshape(sy, -1).any(axis=1))[0]
        if len(nonempty):
            y0 = nonempty[0]
            shape, orient, slot = shape[y0:], orient[y0:], slot[y0:]
        sy = shape.shape[0]
        cropped = int(sx > g or sy > g or sz > g)
        ox, oz = max(0, (g - sx) // 2), max(0, (g - sz) // 2)
        cx, cz = max(0, (sx - g) // 2), max(0, (sz - g) // 2)
        wx, wy, wz = min(sx, g), min(sy, g), min(sz, g)
        out = np.zeros((3, g, g, g), dtype=np.uint8)  # [channel, y, z, x]
        out[0, :wy, oz:oz + wz, ox:ox + wx] = shape[:wy, cz:cz + wz, cx:cx + wx]
        out[1, :wy, oz:oz + wz, ox:ox + wx] = np.minimum(orient[:wy, cz:cz + wz, cx:cx + wx], d["orient_classes"] - 1)
        out[2, :wy, oz:oz + wz, ox:ox + wx] = np.minimum(slot[:wy, cz:cz + wz, cx:cx + wx], d["slot_classes"] - 1)
        return out, [wx, wy, wz], cropped

    def __len__(self):
        return len(self.ids)

    def summary(self):
        if not len(self):
            return "0 samples"
        filled = (self.grids[:, 0] != 0).mean()
        return (f"{len(self)} samples from {len(set(self.groups))} builds ({len(self.dropped)} builds dropped by the quality filter), "
                f"{self.cropped} cropped to the grid, "
                f"{filled:.1%} of voxels filled, mean size {self.size.mean(axis=0).round(1).tolist()} (x, y, z)")


def torch_dataset(samples):
    import torch

    class _DS(torch.utils.data.Dataset):
        def __len__(self):
            return len(samples)

        def __getitem__(self, i):
            return (torch.from_numpy(samples.grids[i].astype(np.int64)), torch.from_numpy(samples.text[i]),
                    torch.from_numpy(samples.size[i]))

    return _DS()


if __name__ == "__main__":
    import sys
    cfg = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "config.json")))
    if len(sys.argv) > 1:
        cfg["data"]["voxels_dir"] = sys.argv[1]
    for split in ("train", "test"):
        s = VoxelSamples(cfg, split)
        print(split, s.summary())
