"""Procedural houses for voxel training data: clean shells, correct roofs and furnished interiors, in the mod's JSONL format.

Every house is built from the same parts a builder would use: a base, a floor, walls with log corners, windows, a door
(with a step or porch outside), storey floors and a ladder, a roof (gable, hip or flat with a parapet, optional
overhang and eave trim), sometimes a chimney, and a furnished room (bed, chest, crafting table, furnace, lights,
carpet). Materials, sizes and positions are random, so no two houses are the same.

  python -I procgen.py --count 10000 --out ../../../run/config/aibuilder/training/voxels/procgen.jsonl
  python -I procgen.py --count 4 --preview      # prints layers as text

Each house is one sample with its own group (gen:house_NNNNN), so data.py splits them like any other build. Orientation
strings are looked up in the export's vocab.json, so the ids match the mod's exporter.
"""
import argparse
import json
import os
import random
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from quality import S  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
DIRS = {"north": (0, -1), "south": (0, 1), "west": (-1, 0), "east": (1, 0)}  # dx, dz
OPP = {"north": "south", "south": "north", "west": "east", "east": "west"}

WOODS = ["oak", "spruce", "birch", "dark_oak", "jungle", "acacia", "mangrove", "cherry"]
WALLS = [("{w}_planks", 6), ("stone_bricks", 2), ("bricks", 1), ("cobblestone", 1), ("white_terracotta", 1), ("sandstone", 1),
         ("mud_bricks", 1), ("deepslate_bricks", 1), ("smooth_stone", 1)]
BASES = ["cobblestone", "stone_bricks", "mossy_cobblestone", "andesite", "deepslate_tiles", "{w}_planks"]
ROOFS = ["{w2}_planks", "{w}_planks", "stone_bricks", "bricks", "deepslate_tiles", "mud_bricks", "cobblestone"]
BEDS = ["red", "white", "blue", "light_blue", "yellow", "green", "brown", "orange", "purple", "gray"]
SIZE_WORD = [(60, "tiny"), (110, "small"), (220, "medium"), (10 ** 9, "large")]
KIND_WORDS = ["house", "cabin", "cottage", "home", "hut", "starter house", "farmhouse", "lodge"]


class House:
    def __init__(self, sx, sy, sz):
        self.sx, self.sy, self.sz = sx, sy, sz
        self.shape = np.zeros((sy, sz, sx), np.int16)
        self.orient = [[[""] * sx for _ in range(sz)] for _ in range(sy)]
        self.block = [[[""] * sx for _ in range(sz)] for _ in range(sy)]
        self.features = {}

    def inside(self, x, y, z):
        return 0 <= x < self.sx and 0 <= y < self.sy and 0 <= z < self.sz

    def put(self, x, y, z, shape, block, orient="", replace=True):
        if not self.inside(x, y, z):
            return False
        if not replace and self.shape[y, z, x] != 0:
            return False
        self.shape[y, z, x] = S[shape]
        self.block[y][z][x] = block
        self.orient[y][z][x] = orient
        return True

    def get(self, x, y, z):
        return int(self.shape[y, z, x]) if self.inside(x, y, z) else 0

    def count(self, key):
        self.features[key] = self.features.get(key, 0) + 1


def pick(r, weighted):
    items, weights = zip(*weighted)
    return r.choices(items, weights=weights)[0]


def make_house(r):
    w = r.choice(WOODS)
    w2 = r.choice([x for x in WOODS if x != w])
    mat = {
        "wall": pick(r, WALLS).format(w=w),
        "frame": f"{w}_log" if r.random() < 0.8 else "stripped_" + f"{w}_log",
        "base": r.choice(BASES).format(w=w),
        "floor": r.choice(["{w}_planks", "{w2}_planks", "spruce_planks"]).format(w=w, w2=w2),
        "roof": r.choice(ROOFS).format(w=w, w2=w2),
        "glass": r.choice(["glass", "glass", "white_stained_glass", "light_gray_stained_glass"]),
        "door": w, "bed": r.choice(BEDS), "fence": w,
    }
    if mat["wall"] == mat["roof"]:
        mat["roof"] = f"{w2}_planks"
    W, D = r.randint(5, 17), r.randint(5, 15)  # outer wall footprint
    storeys = 1 if W * D < 50 or r.random() < 0.6 else (2 if r.random() < 0.85 else 3)
    wall_h = r.choice([3, 4, 4, 5])  # air height of a storey
    roof = r.choices(["gable", "hip", "flat"], weights=[6, 3, 1])[0]
    overhang = 1 if r.random() < 0.6 and roof != "flat" else 0
    porch = 2 if r.random() < 0.3 else 0
    ridge_x = W >= D if r.random() < 0.8 else W < D  # gable ridge runs along x
    span = (D if ridge_x else W) + 2 * overhang
    roof_h = (span + 1) // 2 + 1 if roof != "flat" else 2
    body_h = 1 + storeys * (wall_h + 1)  # base layer, then per storey: air storey + floor/ceiling layer
    sx, sz = W + 2 * overhang, D + 2 * overhang + porch
    sy = body_h + roof_h + 1
    if sx > 32 or sz > 32 or sy > 32:
        return None
    h = House(sx, sy, sz)
    ox, oz = overhang, overhang  # wall box origin
    x0, x1, z0, z1 = ox, ox + W - 1, oz, oz + D - 1

    # base / floor
    for x in range(x0, x1 + 1):
        for z in range(z0, z1 + 1):
            edge = x in (x0, x1) or z in (z0, z1)
            h.put(x, 0, z, "FULL", mat["base"] if edge else mat["floor"])
    # walls and storey floors
    y = 1
    for s in range(storeys):
        for yy in range(y, y + wall_h):
            for x in range(x0, x1 + 1):
                for z in range(z0, z1 + 1):
                    if x in (x0, x1) or z in (z0, z1):
                        corner = x in (x0, x1) and z in (z0, z1)
                        if corner:
                            h.put(x, yy, z, "PILLAR", mat["frame"], "axis=y")
                        else:
                            h.put(x, yy, z, "FULL", mat["wall"])
        ytop = y + wall_h  # ceiling / next floor
        for x in range(x0, x1 + 1):
            for z in range(z0, z1 + 1):
                edge = x in (x0, x1) or z in (z0, z1)
                if edge and r.random() < 0.0:
                    continue
                if edge:
                    axis = "axis=x" if z in (z0, z1) and x not in (x0, x1) else ("axis=z" if x in (x0, x1) and z not in (z0, z1) else "axis=y")
                    h.put(x, ytop, z, "PILLAR", mat["frame"], axis)
                else:
                    h.put(x, ytop, z, "FULL", mat["floor"])
        windows(r, h, mat, x0, x1, z0, z1, y, wall_h)
        y = ytop + 1
    roof_y = body_h  # first layer above the top ceiling
    # door on a long side, front = south (+z) or random
    front = r.choice(["south", "north", "east", "west"])
    door_pos = door(r, h, mat, x0, x1, z0, z1, front, porch)
    # second storeys: ladder up through a hole
    if storeys > 1:
        ladder(r, h, x0, x1, z0, z1, wall_h, storeys, door_pos)
    # roof
    if roof == "gable":
        gable(r, h, mat, x0, x1, z0, z1, roof_y, overhang, ridge_x)
    elif roof == "hip":
        hip(r, h, mat, x0, x1, z0, z1, roof_y, overhang)
    else:
        flat(r, h, mat, x0, x1, z0, z1, roof_y)
    if r.random() < 0.3 and roof != "flat":
        chimney(r, h, x0, x1, z0, z1, roof_y)
    furnish(r, h, mat, x0, x1, z0, z1, wall_h, storeys, door_pos)
    if r.random() < 0.5:
        outdoor_lights(r, h, door_pos, front)
    return h, mat, dict(W=W, D=D, storeys=storeys, roof=roof, porch=porch > 0, wood=w)


def windows(r, h, mat, x0, x1, z0, z1, y, wall_h):
    gap = r.choice([2, 3, 3, 4])
    height = 2 if wall_h >= 4 and r.random() < 0.6 else 1
    wy = y + 1
    for side in ("north", "south", "east", "west"):
        if side in ("north", "south"):
            z = z0 if side == "north" else z1
            cells = [(x, z) for x in range(x0 + 2, x1 - 1)]
        else:
            x = x0 if side == "west" else x1
            cells = [(x, z) for z in range(z0 + 2, z1 - 1)]
        for i, (x, z) in enumerate(cells):
            if i % gap == 1:
                for k in range(height):
                    h.put(x, wy + k, z, "PANE", mat["glass"] + "_pane" if "glass" in mat["glass"] else "glass_pane")


def door(r, h, mat, x0, x1, z0, z1, front, porch):
    dx, dz = DIRS[front]
    if front in ("north", "south"):
        z = z0 if front == "north" else z1
        x = r.randint(x0 + 1, x1 - 1)
    else:
        x = x0 if front == "west" else x1
        z = r.randint(z0 + 1, z1 - 1)
    facing = OPP[front]  # door blocks face into the house when you walk in
    h.put(x, 1, z, "DOOR", mat["door"] + "_door", f"facing={facing},half=lower,hinge=left")
    h.put(x, 2, z, "DOOR", mat["door"] + "_door", f"facing={facing},half=upper,hinge=left")
    h.count("doors")
    # a step in front of the door: a stair climbing toward the door
    sx_, sz_ = x + dx, z + dz
    if h.inside(sx_, 0, sz_) and h.get(sx_, 0, sz_) == 0 and r.random() < 0.7:
        h.put(sx_, 0, sz_, "STAIRS", mat["base"].replace("_planks", "") + "_stairs" if True else "", f"facing={facing},half=bottom")
    if porch and front == "south":
        for k in (-1, 1):
            px = x + 2 * k
            for yy in range(0, 3):
                h.put(px, yy, z + porch, "FENCE", mat["fence"] + "_fence")
        for px in range(x - 2, x + 3):
            for pz in range(z + 1, z + porch + 1):
                h.put(px, 3, pz, "SLAB", mat["roof"].replace("_planks", "") + "_slab", "type=bottom", replace=False)
    return (x, z, front)


def ladder(r, h, x0, x1, z0, z1, wall_h, storeys, door_pos):
    # a corner away from the door
    dx, dz, _ = door_pos
    cands = [(x0 + 1, z0 + 1, "south"), (x1 - 1, z0 + 1, "south"), (x0 + 1, z1 - 1, "north"), (x1 - 1, z1 - 1, "north")]
    cands.sort(key=lambda c: -(abs(c[0] - dx) + abs(c[1] - dz)))
    x, z, facing = cands[0]
    top = 1 + storeys * (wall_h + 1) - wall_h - 1  # the floor of the top storey
    for y in range(1, top + 1):
        h.put(x, y, z, "LADDER", "ladder", f"facing={facing}")


def gable(r, h, mat, x0, x1, z0, z1, y0, ov, ridge_x):
    rm = mat["roof"].replace("_planks", "").replace("bricks", "brick").replace("tiles", "tile")
    stairs, slab, full = rm + "_stairs", rm + "_slab", mat["roof"]
    trim = r.random() < 0.5
    if ridge_x:
        lo, hi, a0, a1 = z0 - ov, z1 + ov, x0 - ov, x1 + ov
    else:
        lo, hi, a0, a1 = x0 - ov, x1 + ov, z0 - ov, z1 + ov
    k = 0
    while lo + k <= hi - k:
        y = y0 + k - (1 if ov else 0)
        for a in range(a0, a1 + 1):
            for c, facing in ((lo + k, "south" if ridge_x else "east"), (hi - k, "north" if ridge_x else "west")):
                x, z = (a, c) if ridge_x else (c, a)
                if lo + k == hi - k:
                    h.put(x, y, z, "SLAB" if r.random() < 0.5 else "FULL", slab if True else full, "type=bottom")
                else:
                    h.put(x, y, z, "STAIRS", stairs, f"facing={facing},half=bottom")
        # gable end walls under this roof row
        if k > 0:
            for c in range(lo + k, hi - k + 1):
                for a in ((x0, x1) if ridge_x else (z0, z1)):
                    x, z = (a, c) if ridge_x else (c, a)
                    if x0 <= x <= x1 and z0 <= z <= z1 and y - 1 >= y0:
                        for yy in range(y0, y):
                            if h.get(x, yy, z) == 0:
                                h.put(x, yy, z, "FULL", mat["wall"])
        k += 1
    if trim and ov:  # upside-down stairs under the eaves
        for a in range(a0, a1 + 1):
            for c, facing in ((lo, "north" if ridge_x else "west"), (hi, "south" if ridge_x else "east")):
                x, z = (a, c) if ridge_x else (c, a)
                h.put(x, y0 - 2, z, "STAIRS", stairs, f"facing={OPP[facing]},half=top", replace=False)


def hip(r, h, mat, x0, x1, z0, z1, y0, ov):
    rm = mat["roof"].replace("_planks", "").replace("bricks", "brick").replace("tiles", "tile")
    stairs, slab = rm + "_stairs", rm + "_slab"
    ax0, ax1, az0, az1 = x0 - ov, x1 + ov, z0 - ov, z1 + ov
    k = 0
    while ax0 + k <= ax1 - k and az0 + k <= az1 - k:
        y = y0 + k - (1 if ov else 0)
        xa, xb, za, zb = ax0 + k, ax1 - k, az0 + k, az1 - k
        for x in range(xa, xb + 1):
            for z in range(za, zb + 1):
                if x in (xa, xb) or z in (za, zb):
                    if xa == xb or za == zb:
                        h.put(x, y, z, "SLAB", slab, "type=bottom")
                        continue
                    facing = "south" if z == za else "north" if z == zb else "east" if x == xa else "west"
                    h.put(x, y, z, "STAIRS", stairs, f"facing={facing},half=bottom")
                elif k == 0 or True:
                    pass
        k += 1
    # close the attic floor: the ceiling below already does; nothing more needed


def flat(r, h, mat, x0, x1, z0, z1, y0):
    rm = mat["roof"].replace("_planks", "").replace("bricks", "brick").replace("tiles", "tile")
    for x in range(x0, x1 + 1):
        for z in range(z0, z1 + 1):
            if x in (x0, x1) or z in (z0, z1):
                h.put(x, y0, z, "SLAB", rm + "_slab", "type=bottom")


def chimney(r, h, x0, x1, z0, z1, y0):
    x, z = r.choice([(x0 + 1, z0 + 1), (x1 - 1, z1 - 1), (x0 + 1, z1 - 1), (x1 - 1, z0 + 1)])
    top = y0
    while top < h.sy - 1 and h.get(x, top, z) != 0:
        top += 1
    for y in range(y0, min(h.sy, top + 2)):
        h.put(x, y, z, "FULL", "bricks")


def furnish(r, h, mat, x0, x1, z0, z1, wall_h, storeys, door_pos):
    """Furniture on the ground storey (and the top storey for a bedroom), against walls, never in front of the door."""
    dx, dz, front = door_pos
    want = ["bed", "chest", "crafting_table", "furnace", "lantern"]
    r.shuffle(want)
    want += [x for x in ("chest", "barrel", "torch", "carpet", "bookshelf") if r.random() < 0.4]
    floors = [1 + s * (wall_h + 1) for s in range(storeys)]
    cells = []
    for fy in floors:
        for x in range(x0 + 1, x1):
            for z in range(z0 + 1, z1):
                if abs(x - dx) + abs(z - dz) <= 2 or h.get(x, fy, z) != 0:
                    continue
                walls = [d for d, (ddx, ddz) in DIRS.items() if x + ddx in (x0, x1) or z + ddz in (z0, z1)]
                walls = [d for d in walls if (x + DIRS[d][0] in (x0, x1) and DIRS[d][0]) or (z + DIRS[d][1] in (z0, z1) and DIRS[d][1])]
                if walls:
                    cells.append((x, fy, z, walls[0]))
    r.shuffle(cells)
    used = set()
    for item in want:
        for x, y, z, wall in cells:
            if (x, y, z) in used or h.get(x, y, z) != 0:
                continue
            away = OPP[wall]
            if item == "bed":
                fx, fz = x + DIRS[away][0], z + DIRS[away][1]
                if not (x0 < fx < x1 and z0 < fz < z1) or h.get(fx, y, fz) != 0 or (fx, y, fz) in used or abs(fx - dx) + abs(fz - dz) <= 2:
                    continue
                h.put(x, y, z, "BED", mat["bed"] + "_bed", f"facing={wall},part=head")
                h.put(fx, y, fz, "BED", mat["bed"] + "_bed", f"facing={wall},part=foot")
                used |= {(x, y, z), (fx, y, fz)}
                h.count("beds")
            elif item in ("chest", "barrel"):
                h.put(x, y, z, "CONTAINER", item, f"facing={away},type=single" if item == "chest" else "facing=up")
                h.count("containers")
            elif item == "furnace":
                h.put(x, y, z, "WORKSTATION", "furnace", f"facing={away}")
                h.count("workstations")
            elif item == "crafting_table":
                h.put(x, y, z, "WORKSTATION", "crafting_table")
                h.count("workstations")
            elif item == "lantern":
                h.put(x, y, z, "LANTERN", "lantern", "hanging=false")
                h.count("lights")
            elif item == "torch":
                h.put(x, y + 1, z, "TORCH", "wall_torch", f"facing={away}", replace=False)
                h.count("lights")
            elif item == "bookshelf":
                h.put(x, y, z, "FULL", "bookshelf")
            elif item == "carpet":
                h.put(x, y, z, "CARPET", mat["bed"] + "_carpet")
            used.add((x, y, z))
            break


def outdoor_lights(r, h, door_pos, front):
    x, z, _ = door_pos
    dx, dz = DIRS[front]
    for k in (-1, 1):
        lx, lz = (x + k, z) if front in ("north", "south") else (x, z + k)
        if h.get(lx, 2, lz) != 0:
            h.put(lx + dx, 2, lz + dz, "TORCH", "wall_torch", f"facing={front}", replace=False)
            h.count("lights")


# ------------------------------------------------------------------ output

def packed(values, vocab_size):
    bits = max(2, int(vocab_size - 1).bit_length())
    n = len(values)
    data = [0] * ((n * bits + 63) // 64)
    mask = (1 << bits) - 1
    for i, v in enumerate(values):
        start = i * bits
        idx, off = start >> 6, start & 63
        v &= mask
        data[idx] |= (v << off) & 0xFFFFFFFFFFFFFFFF
        if off + bits > 64:
            data[idx + 1] |= v >> (64 - off)
    return {"bits": bits, "data": [d - (1 << 64) if d >= 1 << 63 else d for d in data]}


def prompt_for(r, h, mat, info):
    area = info["W"] * info["D"]
    size = next(word for lim, word in SIZE_WORD if area <= lim)
    kind = r.choice(KIND_WORDS)
    wall = mat["wall"].replace("_planks", "").replace("_", " ")
    roofm = mat["roof"].replace("_planks", "").replace("_", " ")
    inside = []
    for key, word in (("beds", "a bed"), ("containers", "storage"), ("workstations", "a crafting table and furnace"), ("lights", "lights")):
        if h.features.get(key):
            inside.append(word)
    storeys = {1: "one storey", 2: "two storeys", 3: "three storeys"}[info["storeys"]]
    short = r.choice([f"{size} {wall} {kind}", f"{size} {kind}", f"{wall} {kind} with a {info['roof']} roof", f"{size} {info['wood']} {kind}"])
    long_ = (f"{short[0].upper() + short[1:]}: {info['W']}x{info['D']} footprint, {h.sy} blocks tall, {storeys}. {mat['base'].replace('_', ' ')} base, "
             f"{wall} walls, {roofm} {info['roof']} roof, glass pane windows{', a porch' if info['porch'] else ''}. Inside: {', '.join(inside)}.")
    tags = ["house", "home", kind.split()[-1], size, info["roof"] + "_roof", info["wood"]] + (["porch"] if info["porch"] else [])
    return (long_ if r.random() < 0.5 else short), tags


def to_line(i, h, mat, info, orients, r):
    o_ids = []
    for y in range(h.sy):
        for z in range(h.sz):
            for x in range(h.sx):
                o = h.orient[y][z][x]
                o_ids.append(orients.index(o) if o in orients else 0)
    # material slots by block count (1 = most common), like VoxelExporter
    counts = {}
    for y in range(h.sy):
        for z in range(h.sz):
            for x in range(h.sx):
                if h.shape[y, z, x]:
                    key = material_key(h.block[y][z][x])
                    counts[key] = counts.get(key, 0) + 1
    order = sorted(counts, key=lambda k: -counts[k])
    slot_of = {k: j + 1 for j, k in enumerate(order)}
    slots = [slot_of[material_key(h.block[y][z][x])] if h.shape[y, z, x] else 0 for y in range(h.sy) for z in range(h.sz) for x in range(h.sx)]
    prompt, tags = prompt_for(r, h, mat, info)
    return {
        "id": f"gen:house_{i:05d}#r0", "group": f"gen:house_{i:05d}", "aug": {"rot": 0, "mirror": False}, "size": [h.sx, h.sy, h.sz],
        "shape": packed(h.shape.ravel().tolist(), len(S)), "orient": packed(o_ids, len(orients)), "slot": packed(slots, len(order) + 1),
        "palette": [{"slot": slot_of[k], "block": k, "count": counts[k]} for k in order],
        "cond": {"prompt": prompt, "tier": "procedural", "tags": tags, "source": "procgen.py", "features": h.features}, "warnings": [],
    }


SUFFIXES = ("_stairs", "_slab", "_fence", "_door", "_pane", "_carpet")


def material_key(block):
    for s in SUFFIXES:
        if block.endswith(s):
            base = block[: -len(s)]
            return base + "_planks" if base in WOODS else base
    return block


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--count", type=int, default=10000)
    p.add_argument("--seed", type=int, default=7)
    p.add_argument("--vocab", default=os.path.join(HERE, "../../../run/config/aibuilder/training/voxels/vocab.json"))
    p.add_argument("--out", default=os.path.join(HERE, "../../../run/config/aibuilder/training/voxels/procgen.jsonl"))
    p.add_argument("--preview", action="store_true")
    args = p.parse_args()
    orients = json.load(open(args.vocab, encoding="utf-8"))["orientations"]
    r = random.Random(args.seed)
    made, tries = 0, 0
    out = None if args.preview else open(args.out, "w", encoding="utf-8")
    while made < args.count and tries < args.count * 5:
        tries += 1
        res = make_house(r)
        if res is None:
            continue
        h, mat, info = res
        line = to_line(made, h, mat, info, orients, r)
        missing = {h.orient[y][z][x] for y in range(h.sy) for z in range(h.sz) for x in range(h.sx)} - set(orients)
        if missing:
            raise SystemExit(f"orientation strings not in vocab.json: {missing}")
        if args.preview:
            print(line["cond"]["prompt"], line["size"])
            for y in range(h.sy):
                print("\n".join("".join(".SsFgWpDtcnbBLhPlTlCwdrRPLnxFO"[v] if v else "." for v in row) for row in h.shape[y]))
                print()
        else:
            out.write(json.dumps(line, separators=(",", ":")) + "\n")
        made += 1
    if out:
        out.close()
    print(f"{made} houses written" + ("" if args.preview else f" to {os.path.abspath(args.out)}"))


if __name__ == "__main__":
    main()
