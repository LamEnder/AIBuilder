"""Convert .litematic files (e.g. a collection of downloaded builds) into voxel training samples (JSONL like the mod's export).

Python stand-in for VoxelExporter when the files are many and the game is not needed: block names and states are
classified into the same shape classes, orientation strings and material slots. Each build is trimmed to its
blocks, natural ground under it is stripped, and it is kept only if it fits the grid (32 by default). Four rotations
are written per build (group lm:<name>), like the mod's augmentation without the mirrored half.

  python -I convert_litematic.py --zip NamedSchematicFiles.zip --names house,cottage,cabin --out ../../../run/config/aibuilder/training/voxels/litematics.jsonl
Private use only: these builds come from other people and are not ours to publish.
"""
import argparse
import gzip
import io
import json
import os
import re
import sys
import zipfile

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from quality import S  # noqa: E402
from procgen import packed  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
ORIENT_PROPS = {"facing", "axis", "half", "type", "part", "hinge", "face", "rotation", "hanging", "vertical_direction"}
NATURAL = {"grass_block", "dirt", "coarse_dirt", "podzol", "rooted_dirt", "mycelium", "dirt_path", "mud", "sand", "red_sand", "gravel", "clay",
           "snow", "snow_block", "stone", "bedrock", "water", "lava", "deepslate", "netherrack", "end_stone", "granite", "diorite", "andesite",
           "short_grass", "grass", "tall_grass", "fern", "large_fern", "farmland", "moss_block"}
WOODS = ("oak", "spruce", "birch", "jungle", "acacia", "dark_oak", "mangrove", "cherry", "pale_oak", "bamboo", "crimson", "warped")
REDSTONE = ("redstone", "repeater", "comparator", "piston", "observer", "dispenser", "dropper", "hopper", "rail", "target", "note_block",
            "daylight_detector", "lever", "button", "pressure_plate", "tripwire", "copper_bulb", "sculk_sensor", "tnt")
WORKSTATIONS = ("crafting_table", "furnace", "blast_furnace", "smoker", "stonecutter", "loom", "cartography_table", "smithing_table",
                "fletching_table", "grindstone", "brewing_stand", "enchanting_table", "lectern", "anvil", "cauldron", "composter", "crafter")
PLANTS = ("flower", "sapling", "tulip", "poppy", "dandelion", "orchid", "allium", "bluet", "daisy", "cornflower", "lily", "rose", "peony",
          "lilac", "sunflower", "bush", "vine", "kelp", "seagrass", "mushroom", "wheat", "carrots", "potatoes", "beetroots", "melon_stem",
          "pumpkin_stem", "sugar_cane", "cactus", "bamboo_sapling", "sweet_berry", "azalea", "dripleaf", "fern", "grass", "petals", "roots")


def shape_of(name, props):
    n = name
    if n in ("air", "cave_air", "void_air", "structure_void", "barrier", "light"):
        return "AIR"
    if n.endswith("_stairs"):
        return "STAIRS"
    if n.endswith("_slab"):
        return "SLAB"
    if n.endswith("_fence_gate"):
        return "FENCE_GATE"
    if n.endswith("_fence"):
        return "FENCE"
    if n.endswith("_wall") and not any(n.endswith(s) for s in ("_wall_torch", "_wall_sign", "_wall_banner", "_wall_head", "_wall_skull", "_wall_hanging_sign", "_wall_fan")):
        return "WALL"
    if n.endswith("_pane") or n == "iron_bars" or n.endswith("_bars"):
        return "PANE"
    if n.endswith("_trapdoor"):
        return "TRAPDOOR"
    if n.endswith("_door"):
        return "DOOR"
    if n.endswith("_carpet"):
        return "CARPET"
    if n.endswith("_sign"):
        return "SIGN"
    if n.endswith("_banner"):
        return "BANNER"
    if n.endswith("_bed"):
        return "BED"
    if n.endswith("_leaves"):
        return "LEAVES"
    if n in ("chain", "iron_chain", "end_rod", "lightning_rod") or n.endswith("_chain"):
        return "CHAIN_ROD"
    if n == "ladder":
        return "LADDER"
    if any(r in n for r in REDSTONE) and n not in ("redstone_block", "redstone_lamp") or n == "redstone_torch" or n == "redstone_wall_torch":
        return "REDSTONE"
    if n == "redstone_lamp":
        return "REDSTONE"
    if n.endswith("torch"):
        return "TORCH"
    if n.endswith("lantern"):
        return "LANTERN"
    if n.endswith("chest") or n == "barrel" or n.endswith("shulker_box"):
        return "CONTAINER"
    if n in WORKSTATIONS or n.endswith("_anvil"):
        return "WORKSTATION"
    if n in ("water", "lava", "bubble_column"):
        return "LIQUID"
    if n == "snow":
        return "SNOW_LAYER"
    if n == "scaffolding":
        return "SCAFFOLDING"
    if n.startswith("potted_") or n in ("flower_pot", "candle", "skeleton_skull", "player_head", "bell", "decorated_pot", "campfire",
                                        "soul_campfire") or n.endswith("_candle") or n.endswith("_head") or n.endswith("_skull"):
        return "DECOR"
    if any(p in n for p in PLANTS) and not n.endswith("_block") and n != "moss_block":
        return "PLANT"
    if "axis" in props and n not in ("nether_portal",):
        return "PILLAR"
    if n in ("cobweb", "fire", "soul_fire", "nether_portal", "end_portal", "end_gateway", "spawner", "command_block", "jigsaw", "structure_block"):
        return "OTHER"
    return "FULL"


SUFFIXES = ("_wall_hanging_sign", "_hanging_sign", "_wall_sign", "_wall_banner", "_fence_gate", "_stairs", "_slab", "_wall", "_fence",
            "_trapdoor", "_door", "_pane", "_carpet", "_banner", "_sign")


def material_of(name, shape):
    """Material key for slots: shape variants share one slot with their full block (oak_stairs -> oak_planks)."""
    if shape in ("FULL", "PILLAR", "LEAVES", "AIR"):
        return name
    if shape in ("BED", "TORCH", "LANTERN", "CONTAINER", "WORKSTATION", "DECOR", "PLANT", "REDSTONE", "LIQUID", "OTHER", "LADDER",
                 "CHAIN_ROD", "SCAFFOLDING", "SNOW_LAYER"):
        return name
    base = name
    for s in SUFFIXES:
        if base.endswith(s):
            base = base[: -len(s)]
            break
    if base in WOODS:
        return base + "_planks"
    if base.endswith("brick") or base.endswith("tile"):
        return base + "s"
    return base


def orient_of(props):
    return ",".join(f"{k}={props[k]}" for k in sorted(props) if k in ORIENT_PROPS)


ROT = {"north": "east", "east": "south", "south": "west", "west": "north"}


def rotate_orient(o, k):
    if not o or k == 0:
        return o
    parts = []
    for kv in o.split(","):
        key, v = kv.split("=")
        for _ in range(k):
            if key == "facing" and v in ROT:
                v = ROT[v]
            elif key == "axis" and v in ("x", "z"):
                v = "z" if v == "x" else "x"
            elif key == "rotation":
                v = str((int(v) + 4) % 16)
        parts.append(f"{key}={v}")
    return ",".join(parts)


def read_litematic(data):
    import nbtlib
    f = nbtlib.File.parse(io.BytesIO(gzip.decompress(data)))
    regions = list(f["Regions"].values())
    if len(regions) != 1:
        return None  # multi-region files: skip (rare in converted builds)
    r = regions[0]
    sx, sy, sz = (abs(int(r["Size"][k])) for k in "xyz")
    pal = [(str(p["Name"]).replace("minecraft:", ""), {str(k): str(v) for k, v in p.get("Properties", {}).items()}) for p in r["BlockStatePalette"]]
    bits = max(2, (len(pal) - 1).bit_length())
    longs = np.array([int(v) & 0xFFFFFFFFFFFFFFFF for v in r["BlockStates"]] + [0], dtype=np.uint64)
    n = sx * sy * sz
    i = np.arange(n, dtype=np.uint64) * np.uint64(bits)
    idx = (i >> np.uint64(6)).astype(np.int64)
    off = i & np.uint64(63)
    lo = longs[idx] >> off
    spill = off + np.uint64(bits) > np.uint64(64)
    hi = np.where(spill, longs[np.minimum(idx + 1, len(longs) - 1)] << ((np.uint64(64) - off) % np.uint64(64)), np.uint64(0))
    vals = ((lo | hi) & np.uint64((1 << bits) - 1)).astype(np.int32).reshape(sy, sz, sx)
    return vals, pal


def trim(vals, pal):
    """Crop to the blocks, strip natural ground layers from the bottom, crop again."""
    air = np.array([shape_of(nm, pr) == "AIR" for nm, pr in pal])
    natural = np.array([nm in NATURAL or shape_of(nm, pr) == "PLANT" for nm, pr in pal])
    filled = ~air[vals]
    if not filled.any():
        return None
    nat = natural[vals] & filled
    y = 0
    sy = vals.shape[0]
    while y < sy:
        layer = filled[y]
        if layer.sum() == 0:
            y += 1
            continue
        if nat[y][layer].mean() < 0.5:
            break
        vals = vals.copy()
        vals[y][nat[y]] = 0 if air[0] else int(np.nonzero(air)[0][0])
        filled[y][nat[y]] = False
        y += 1
    if not filled.any():
        return None
    ys, zs, xs = (np.nonzero(filled.any(axis=a))[0] for a in ((1, 2), (0, 2), (0, 1)))
    v = vals[ys[0]:ys[-1] + 1, zs[0]:zs[-1] + 1, xs[0]:xs[-1] + 1]
    f = filled[ys[0]:ys[-1] + 1, zs[0]:zs[-1] + 1, xs[0]:xs[-1] + 1]
    return v, f


def samples(name, vals, filled, pal, orients, unknown):
    shape_ids = np.array([S[shape_of(nm, pr)] for nm, pr in pal])
    o_str = [orient_of(pr) for nm, pr in pal]
    mats = [material_of(nm, shape_of(nm, pr)) for nm, pr in pal]
    shape = np.where(filled, shape_ids[vals], 0)
    counts = {}
    for p, c in zip(*np.unique(vals[filled], return_counts=True)):
        counts[mats[p]] = counts.get(mats[p], 0) + int(c)
    order = sorted(counts, key=lambda k: -counts[k])
    slot_of = {m: j + 1 for j, m in enumerate(order)}
    slot = np.where(filled, np.array([slot_of.get(m, 0) for m in mats])[vals], 0)
    words = re.sub(r"^\d+\s*-\s*", "", os.path.splitext(os.path.basename(name))[0]).replace("_", " ").strip()
    group = "lm:" + re.sub(r"[^a-z0-9]+", "_", os.path.basename(name).lower()).strip("_")
    feats = {}
    for key, cls in (("beds", "BED"), ("doors", "DOOR"), ("containers", "CONTAINER"), ("workstations", "WORKSTATION"), ("lights", "LANTERN")):
        c = int((shape == S[cls]).sum())
        if cls == "LANTERN":
            c += int((shape == S["TORCH"]).sum())
        if c:
            feats[key] = c
    out = []
    for k in range(4):
        sh, sl, vv = (np.rot90(a, k=-k, axes=(1, 2)) for a in (shape, slot, vals))  # rotate (z, x) clockwise seen from above
        o_ids = []
        for p, s_ in zip(vv.ravel(), sh.ravel()):
            o = rotate_orient(o_str[p], k) if s_ else ""
            if o and o not in orients:
                unknown[o] = unknown.get(o, 0) + 1
                o = ""
            o_ids.append(orients.index(o) if o else 0)
        sy, sz, sx = sh.shape
        out.append({
            "id": f"{group}#r{k}", "group": group, "aug": {"rot": k, "mirror": False}, "size": [sx, sy, sz],
            "shape": packed(sh.ravel().tolist(), len(S)), "orient": packed(o_ids, len(orients)), "slot": packed(sl.ravel().tolist(), len(order) + 1),
            "palette": [{"slot": slot_of[m], "block": m, "count": counts[m]} for m in order],
            "cond": {"prompt": words, "tier": "source", "tags": ["litematic"], "source": "litematic:" + os.path.basename(name), "features": feats},
            "warnings": [],
        })
    return out


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--zip", required=True)
    p.add_argument("--names", default="", help="comma-separated words; keep only files whose name contains one (empty = all)")
    p.add_argument("--grid", type=int, default=32)
    p.add_argument("--vocab", default=os.path.join(HERE, "../../../run/config/aibuilder/training/voxels/vocab.json"))
    p.add_argument("--out", default=os.path.join(HERE, "../../../run/config/aibuilder/training/voxels/litematics.jsonl"))
    args = p.parse_args()
    orients = json.load(open(args.vocab, encoding="utf-8"))["orientations"]
    words = [w.strip().lower() for w in args.names.split(",") if w.strip()]
    pat = re.compile(r"\b(" + "|".join(map(re.escape, words)) + r")s?\b", re.I) if words else None
    z = zipfile.ZipFile(args.zip)
    names = [x for x in z.namelist() if x.lower().endswith(".litematic") and (pat is None or pat.search(os.path.basename(x)))]
    stats = {"files": len(names), "kept": 0, "too_big": 0, "empty": 0, "multi_region": 0, "error": 0}
    unknown = {}
    with open(args.out, "w", encoding="utf-8") as out:
        for i, name in enumerate(names):
            try:
                res = read_litematic(z.read(name))
                if res is None:
                    stats["multi_region"] += 1
                    continue
                t = trim(*res)
                if t is None:
                    stats["empty"] += 1
                    continue
                vals, filled = t
                if max(vals.shape) > args.grid:
                    stats["too_big"] += 1
                    continue
                for line in samples(name, vals, filled, res[1], orients, unknown):
                    out.write(json.dumps(line, separators=(",", ":")) + "\n")
                stats["kept"] += 1
            except Exception as e:  # a broken file should not stop the batch
                stats["error"] += 1
                print(f"skip {name}: {e}", file=sys.stderr)
            if (i + 1) % 200 == 0:
                print(f"{i + 1}/{len(names)} {stats}", flush=True)
    print(stats)
    if unknown:
        print("orientation strings not in vocab.json (written as none):", sorted(unknown.items(), key=lambda kv: -kv[1])[:15])


if __name__ == "__main__":
    main()
