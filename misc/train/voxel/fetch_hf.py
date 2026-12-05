"""Fetch building schematics from the Hugging Face dataset Hack337/Minecraft-Schematics for voxel training (Phase C).

Steps:
 1. reads the dataset's licence field and the size of its schematics/ folder (stops unless the licence is in --licences)
 2. reads the dataset's name/description mapping and its short English prompts
 3. picks buildings by name (house, tower, bridge, ...), skips farms/redstone/franchise builds and any build whose
    description claims "all rights reserved" (unless --include-reserved: decided 5 Dec 2026, private training only)
 4. downloads each candidate into a cache, parses it (.litematic, Sponge .schem v2/v3), drops air, and keeps it only if
    it fits --max-size (32) on every axis, has at least --min-blocks blocks and no redstone circuitry
 5. copies kept files to run/config/aibuilder/training/voxel_sources/hf/ and writes index.jsonl there
    ({file, name, prompt, size, blocks}), which /aibuild train voxels uses as the prompt text

Standard library only. --dry-run stops after step 3. Run from anywhere:
  python fetch_hf.py --dry-run
  python fetch_hf.py
Files are for local training only: the original builders' rights are unclear, so never publish them, nor a model
trained on them.
"""
import argparse
import collections
import gzip
import io
import json
import os
import re
import shutil
import struct
import sys
import time
import urllib.parse
import urllib.request

REPO = "Hack337/Minecraft-Schematics"
API = f"https://huggingface.co/api/datasets/{REPO}"
RESOLVE = f"https://huggingface.co/datasets/{REPO}/resolve/main/"
HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
OUT = os.path.join(ROOT, "run", "config", "aibuilder", "training", "voxel_sources", "hf")
CACHE = os.path.join(HERE, "cache", "hf")

BUILDING = re.compile(r"house|home|cottage|cabin|hut|tower|bridge|barn|stable|church|chapel|temple|shrine|shop|store|market|inn|tavern|"
                      r"bakery|smith|forge|library|castle|keep|fort|gate|wall|well|windmill|mill|lighthouse|gazebo|pavilion|pagoda|"
                      r"villa|mansion|manor|townhall|town hall|hall|warehouse|storage|shed|tent|camp|dock|pier|boat ?house|greenhouse|"
                      r"station|outpost|watchtower|fountain|statue|arch|ruin|building|base|treehouse|igloo|bunker|palace|school|"
                      r"hospital|bank|cafe|coffee|restaurant|hotel|apartment|stall|kiosk|silo|lodge|chalet|bungalow|skyscraper|hobbit hole|"
                      r"saloon|big ben|office|museum|dome|mine entrance|mineshaft|room|stadium|nether hub|laborator|gallow|"
                      r"animal pen|greek|portal", re.I)
EXCLUDE = re.compile(r"farm(?! ?house)|redstone|debug|sorter|trap|machine|clock|cannon|tnt|elevator|piston|door\b|flying|grinder|xp|"
                     r"converter|spawner|abfielder|falcon|eiffel|hyrule|star ?wars|pokemon|mario|zelda|disney|marvel|lego|"
                     r"pixel ?art|map ?art|ship\b|plane|car\b|train|rocket|portal sword|sword portal|ghast|shulker|megabase|mega base", re.I)
RIGHTS = re.compile(r"all rights reserved|©|\(c\) ?\d{4}|copyright", re.I)
AIR = {"minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:structure_void"}
CIRCUIT = {"redstone_wire", "repeater", "comparator", "redstone_torch", "redstone_wall_torch", "piston", "sticky_piston", "observer"}


def get(url, binary=False, timeout=60):
    req = urllib.request.Request(url, headers={"User-Agent": "aibuilder-fetch/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        data = r.read()
    return data if binary else data.decode("utf-8")


# ------------------------------------------------------------------ minimal NBT reader

def read_nbt(raw):
    if raw[:2] == b"\x1f\x8b":
        raw = gzip.decompress(raw)
    f = io.BytesIO(raw)
    tag = f.read(1)[0]
    _name(f)
    return _payload(f, tag)


def _name(f):
    (n,) = struct.unpack(">H", f.read(2))
    return f.read(n).decode("utf-8", "replace")


def _payload(f, tag):
    if tag == 1:
        return struct.unpack(">b", f.read(1))[0]
    if tag == 2:
        return struct.unpack(">h", f.read(2))[0]
    if tag == 3:
        return struct.unpack(">i", f.read(4))[0]
    if tag == 4:
        return struct.unpack(">q", f.read(8))[0]
    if tag == 5:
        return struct.unpack(">f", f.read(4))[0]
    if tag == 6:
        return struct.unpack(">d", f.read(8))[0]
    if tag == 7:
        (n,) = struct.unpack(">i", f.read(4))
        return f.read(n)
    if tag == 8:
        return _name(f)
    if tag == 9:
        t = f.read(1)[0]
        (n,) = struct.unpack(">i", f.read(4))
        return [_payload(f, t) for _ in range(n)]
    if tag == 10:
        out = {}
        while True:
            t = f.read(1)[0]
            if t == 0:
                return out
            key = _name(f)  # must be read before the value (a[k()] = v() evaluates v() first)
            out[key] = _payload(f, t)
    if tag == 11:
        (n,) = struct.unpack(">i", f.read(4))
        return list(struct.unpack(f">{n}i", f.read(4 * n)))
    if tag == 12:
        (n,) = struct.unpack(">i", f.read(4))
        return list(struct.unpack(f">{n}q", f.read(8 * n)))
    raise ValueError(f"bad NBT tag {tag}")


# ------------------------------------------------------------------ schematic -> {(x,y,z): block name}

def unpack_tight(longs, bits, count):
    """Litematica packing: values may span two longs."""
    mask = (1 << bits) - 1
    u = [v & 0xFFFFFFFFFFFFFFFF for v in longs]
    out = []
    for i in range(count):
        start = i * bits
        idx, off = start >> 6, start & 63
        v = u[idx] >> off
        if off + bits > 64:
            v |= u[idx + 1] << (64 - off)
        out.append(v & mask)
    return out


def blocks_litematic(nbt):
    blocks = {}
    for region in nbt["Regions"].values():
        pos, size = region["Position"], region["Size"]
        sx, sy, sz = abs(size["x"]), abs(size["y"]), abs(size["z"])
        ox = pos["x"] + min(0, size["x"] + 1)
        oy = pos["y"] + min(0, size["y"] + 1)
        oz = pos["z"] + min(0, size["z"] + 1)
        palette = [p["Name"] for p in region["BlockStatePalette"]]
        bits = max(2, (len(palette) - 1).bit_length())
        vals = unpack_tight(region["BlockStates"], bits, sx * sy * sz)
        for i, v in enumerate(vals):
            name = palette[v] if v < len(palette) else "minecraft:air"
            if name in AIR:
                continue
            x = i % sx
            z = (i // sx) % sz
            y = i // (sx * sz)
            blocks[(ox + x, oy + y, oz + z)] = name
    return blocks


def varints(data, count):
    out, i = [], 0
    b = bytes((x & 0xFF) for x in data) if isinstance(data, list) else data
    while len(out) < count and i < len(b):
        v = shift = 0
        while True:
            byte = b[i]
            i += 1
            v |= (byte & 0x7F) << shift
            if not byte & 0x80:
                break
            shift += 7
        out.append(v)
    return out


def blocks_schem(nbt):
    root = nbt.get("Schematic", nbt)
    w, h, l = root["Width"], root["Height"], root["Length"]
    if "Blocks" in root:  # v3
        palette, data = root["Blocks"]["Palette"], root["Blocks"]["Data"]
    else:  # v2
        palette, data = root["Palette"], root["BlockData"]
    names = {v: re.sub(r"\[.*", "", k) for k, v in palette.items()}
    blocks = {}
    for i, v in enumerate(varints(data, w * h * l)):
        name = names.get(v, "minecraft:air")
        if name in AIR:
            continue
        x = i % w
        z = (i // w) % l
        y = i // (w * l)
        blocks[(x, y, z)] = name
    return blocks


def analyse(path):
    nbt = read_nbt(open(path, "rb").read())
    if "Regions" in nbt:
        blocks = blocks_litematic(nbt)
    elif "Schematic" in nbt or "Width" in nbt:
        blocks = blocks_schem(nbt)
    else:
        raise ValueError("neither Litematica nor Sponge format, top-level tags: " + ", ".join(list(nbt)[:6]))
    if not blocks:
        return None
    xs, ys, zs = zip(*blocks.keys())
    size = [max(xs) - min(xs) + 1, max(ys) - min(ys) + 1, max(zs) - min(zs) + 1]
    circuit = any(n.split(":")[-1] in CIRCUIT for n in blocks.values())
    return {"size": size, "blocks": len(blocks), "circuit": circuit}


# ------------------------------------------------------------------ main

def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--max-size", type=int, default=32)
    p.add_argument("--min-blocks", type=int, default=30)
    p.add_argument("--licences", default="mit,cc-by-4.0,cc0-1.0,apache-2.0", help="accepted licence ids (comma separated)")
    p.add_argument("--dry-run", action="store_true", help="only report licence, size and the candidate list")
    p.add_argument("--limit", type=int, default=0)
    p.add_argument("--include-reserved", action="store_true",
                   help="also keep builds whose description says \"all rights reserved\" (private training only: the model and data are never published)")
    args = p.parse_args()
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")  # file names with non-Latin characters

    info = json.loads(get(API))
    licence = (info.get("cardData") or {}).get("license", "not stated")
    tree = json.loads(get(API + "/tree/main/schematics"))
    files = [t for t in tree if t.get("type") == "file"]
    print(f"Dataset {REPO}: licence '{licence}', schematics/ has {len(files)} files, {sum(t['size'] for t in files) / 1e6:.1f} MB")
    if licence.lower() not in args.licences.split(","):
        sys.exit(f"Licence '{licence}' is not in --licences; stopping.")

    mapping = {m["file"]: m for m in json.loads(get(RESOLVE + "schematics_mapping.json"))}
    prompts = {}
    for line in get(RESOLVE + "blueprints_mapping.jsonl", timeout=300).splitlines():
        if line.strip():
            o = json.loads(line)
            prompts[os.path.splitext(o["filename"])[0]] = o.get("short_name_en", "")

    reasons = collections.Counter()
    candidates = []
    for t in files:
        fn = t["path"].split("/", 1)[1]
        if not fn.endswith((".litematic", ".schem")):
            reasons["format"] += 1
            continue
        stem = os.path.splitext(fn)[0]
        m = mapping.get(fn, {})
        readable = urllib.parse.unquote(stem)
        text = " ".join([readable, m.get("name", ""), prompts.get(stem, "")])
        reserved = bool(RIGHTS.search(m.get("description", "")))
        if reserved and not args.include_reserved:
            reasons["rights reserved"] += 1
        elif EXCLUDE.search(text):
            reasons["excluded kind"] += 1
        elif not BUILDING.search(text):
            reasons["not a building"] += 1
        else:
            candidates.append((fn, t["size"], m.get("name") or re.sub(r"^[0-9A-Za-z]{10,12}[-_]", "", readable), prompts.get(stem, ""), reserved))
    print(f"Candidates by name: {len(candidates)} ({sum(c[1] for c in candidates) / 1e6:.2f} MB); skipped {dict(reasons)}")
    if args.dry_run:
        return
    if args.limit:
        candidates = candidates[:args.limit]

    os.makedirs(CACHE, exist_ok=True)
    os.makedirs(OUT, exist_ok=True)
    kept, dims = [], []
    for i, (fn, _, name, prompt, reserved) in enumerate(candidates, 1):
        local = urllib.parse.unquote(fn)
        cached = os.path.join(CACHE, local)
        try:
            if not os.path.exists(cached):
                url = RESOLVE + "schematics/" + urllib.parse.quote(fn)  # '%' in names is literal, so it is quoted again
                with open(cached, "wb") as f:
                    f.write(get(url, binary=True))
                time.sleep(0.05)
            a = analyse(cached)
        except Exception as e:  # unreadable file: report and go on
            reasons["unreadable"] += 1
            print(f"  [{i}/{len(candidates)}] {local}: unreadable ({e})")
            continue
        if a is None or a["blocks"] < args.min_blocks:
            reasons["too few blocks"] += 1
        elif a["circuit"]:
            reasons["redstone circuitry"] += 1
        elif max(a["size"]) > args.max_size:
            reasons[f"larger than {args.max_size}"] += 1
            dims.append(("rejected", a["size"]))
        else:
            shutil.copyfile(cached, os.path.join(OUT, local))
            kept.append({"file": local, "name": name, "prompt": prompt or f"build a {name.lower()}", "size": a["size"], "blocks": a["blocks"], "reserved": reserved})
            dims.append(("kept", a["size"]))
        if i % 25 == 0:
            print(f"  {i}/{len(candidates)} checked, {len(kept)} kept")

    with open(os.path.join(OUT, "index.jsonl"), "w", encoding="utf-8") as f:
        for k in kept:
            f.write(json.dumps(k) + "\n")

    print(f"\nKept {len(kept)} builds in {OUT} ({sum(k['reserved'] for k in kept)} marked all rights reserved)")
    print(f"Skipped: {dict(reasons)}")
    if kept:
        buckets = collections.Counter()
        for k in kept:
            m = max(k["size"])
            buckets["<=8" if m <= 8 else "9-16" if m <= 16 else "17-24" if m <= 24 else "25-32"] += 1
        print("Largest side of kept builds:", {b: buckets[b] for b in ["<=8", "9-16", "17-24", "25-32"]})
        vol = sorted(k["size"][0] * k["size"][1] * k["size"][2] for k in kept)
        bl = sorted(k["blocks"] for k in kept)
        print(f"Bounding-box volume: min {vol[0]}, median {vol[len(vol) // 2]}, max {vol[-1]}")
        print(f"Blocks per build:    min {bl[0]}, median {bl[len(bl) // 2]}, max {bl[-1]}")
        heights = collections.Counter(min(k["size"][1], 32) // 8 * 8 for k in kept)
        print("Height buckets (start of 8-block bucket):", dict(sorted(heights.items())))


if __name__ == "__main__":
    main()
