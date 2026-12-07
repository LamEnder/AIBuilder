"""Geometry checks shared by data.py (quality filter, part labels) and the evaluation script. numpy only.

Grids are [y, z, x] arrays of shape class ids (the VoxelExporter.Shape order, see SHAPES).
"Indoors" = an air cell with a block somewhere above it and a block somewhere along each of the four horizontal
directions. That tolerates the gaps many builds have between wall tops and roof, and matches GridCleanup.java.
"""
import numpy as np

SHAPES = ("AIR STAIRS SLAB FENCE FENCE_GATE WALL PANE DOOR TRAPDOOR CARPET SIGN BANNER BED LEAVES CHAIN_ROD PILLAR LADDER "
          "TORCH LANTERN CONTAINER WORKSTATION DECOR REDSTONE_INPUT REDSTONE PLANT LIQUID SNOW_LAYER SCAFFOLDING FULL OTHER").split()
S = {s: i for i, s in enumerate(SHAPES)}
FURNITURE = [S["BED"], S["CONTAINER"], S["WORKSTATION"]]
OPENINGS = [S["DOOR"], S["PANE"], S["TRAPDOOR"], S["FENCE_GATE"]]
DECOR = [S["BED"], S["CONTAINER"], S["WORKSTATION"], S["TORCH"], S["LANTERN"], S["DECOR"], S["CARPET"], S["SIGN"], S["BANNER"],
         S["LADDER"], S["PLANT"], S["CHAIN_ROD"], S["REDSTONE"], S["REDSTONE_INPUT"], S["OTHER"]]

# part labels (the fourth channel)
PARTS = ["air", "wall", "roof", "floor", "indoor_item", "outdoor_item", "opening", "indoor_air"]
P = {p: i for i, p in enumerate(PARTS)}

JUNK_BLOCKS = ("_ore", "bedrock", "spawner", "command_block", "barrier", "structure_", "jigsaw", "end_portal", "nether_portal", "infested_")


def indoor_air(shape):
    f = shape != 0
    covered = np.zeros_like(f)
    covered[:-1] = np.flip(np.cumsum(np.flip(f[1:], 0), 0), 0) > 0

    def ray(axis, rev):
        g = np.flip(f, axis) if rev else f
        c = (np.cumsum(g, axis) - g) > 0
        return np.flip(c, axis) if rev else c

    return covered & ray(1, False) & ray(1, True) & ray(2, False) & ray(2, True) & ~f


def neighbours6(mask):
    """Cells with at least one 6-neighbour in mask (the box edge counts as not in mask)."""
    n = np.zeros_like(mask)
    n[1:] |= mask[:-1]; n[:-1] |= mask[1:]
    n[:, 1:] |= mask[:, :-1]; n[:, :-1] |= mask[:, 1:]
    n[:, :, 1:] |= mask[:, :, :-1]; n[:, :, :-1] |= mask[:, :, 1:]
    return n


def outdoor_touch(shape, inside):
    """Cells next to outdoor air, the open sides or the top of the box (the bottom is ground)."""
    out = (shape == 0) & ~inside
    t = neighbours6(out)
    t[:, 0, :] = t[:, -1, :] = True
    t[:, :, 0] = t[:, :, -1] = True
    t[-1] = True
    return t


def grounded(shape, max_iter=200):
    """Blocks 26-connected to the lowest non-empty layer (iterative dilation)."""
    f = shape != 0
    ys = np.nonzero(f.any(axis=(1, 2)))[0]
    if not len(ys):
        return f
    cur = np.zeros_like(f)
    cur[ys[0]] = f[ys[0]]
    for _ in range(max_iter):
        p = np.pad(cur, 1)
        d = np.zeros_like(p)
        for dy in (-1, 0, 1):
            for dz in (-1, 0, 1):
                for dx in (-1, 0, 1):
                    d |= np.roll(np.roll(np.roll(p, dy, 0), dz, 1), dx, 2)
        nxt = d[1:-1, 1:-1, 1:-1] & f
        if (nxt == cur).all():
            break
        cur = nxt
    return cur


def score(shape, palette_blocks=()):
    """Quality numbers for one build (any rotation; they don't depend on it)."""
    f = shape != 0
    n = max(int(f.sum()), 1)
    inside = indoor_air(shape)
    furn = np.isin(shape, FURNITURE)
    touch = outdoor_touch(shape, inside)
    return {
        "blocks": int(f.sum()),
        "indoor_cells": int(inside.sum()),
        "floating": float((f & ~grounded(shape)).sum() / n),
        "furniture": int(furn.sum()),
        "furniture_outdoors": float((furn & touch).sum() / furn.sum()) if furn.any() else 0.0,
        "junk": sum(1 for b in palette_blocks if any(j in b for j in JUNK_BLOCKS)),
        "doors": int((shape == S["DOOR"]).sum()),
    }


def needs_room(o):
    """Only houses must have a closed room: towers, farms, pools, bridges and pieces of big builds need not."""
    tags = (o.get("cond") or {}).get("tags") or []
    if "part" in tags:
        return False
    if o["group"].startswith("lm:"):
        return "house" in tags
    return True


def keep(q, rules, room=True):
    """rules: data.quality in config.json. room=False skips the closed-room rule (see needs_room)."""
    if q["blocks"] < rules.get("min_blocks", 64):
        return False
    if room and q["indoor_cells"] < rules.get("min_indoor_cells", 4):
        return False
    if q["floating"] > rules.get("max_floating", 0.10):
        return False
    if q["furniture"] and q["furniture_outdoors"] > rules.get("max_furniture_outdoors", 0.6):
        return False
    if q["junk"] > rules.get("max_junk_blocks", 0):
        return False
    return True


def parts(shape):
    """Part label per voxel, from geometry only."""
    f = shape != 0
    out = np.zeros(shape.shape, np.uint8)
    if not f.any():
        return out
    inside = indoor_air(shape)
    touch = outdoor_touch(shape, inside)
    ys = np.nonzero(f.any(axis=(1, 2)))[0]
    y0, y1 = ys[0], ys[-1]
    yy = np.arange(shape.shape[0])[:, None, None]
    above_empty = np.ones_like(f)  # nothing filled above this cell
    above_empty[:-1] = np.flip(np.cumsum(np.flip(f[1:], 0), 0), 0) == 0
    above_inside = np.zeros_like(f)
    above_inside[:-1] = inside[1:]
    below_inside = np.zeros_like(f)
    below_inside[1:] = inside[:-1]
    deco = np.isin(shape, DECOR)
    out[f] = P["wall"]
    out[f & (above_inside | ((yy == y0) & ~below_inside))] = P["floor"]
    out[f & above_empty & (yy >= y0 + (y1 - y0) * 0.4) & ~(yy == y0)] = P["roof"]
    out[f & below_inside & ~above_inside & (yy > y0)] = P["roof"]  # ceilings count as roof
    out[np.isin(shape, OPENINGS)] = P["opening"]
    out[deco & ~touch] = P["indoor_item"]
    out[deco & touch] = P["outdoor_item"]
    out[inside] = P["indoor_air"]
    return out
