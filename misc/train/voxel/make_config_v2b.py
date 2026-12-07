"""Write config_v2b.json from config_v2.json (round 2: lower stair/furniture weights, fewer procedural houses, more litematics, wider TF)."""
import json, os
here = os.path.dirname(os.path.abspath(__file__))
c = json.load(open(os.path.join(here, "config_v2.json"), encoding="utf-8"))
c["data"]["source_weights"].update({"gen": 0.5, "lm": 2})
v = c["vqvae"]
v["shape_weights"] = {"STAIRS": 1.5, "SLAB": 1.25, "DOOR": 2, "BED": 2, "CONTAINER": 1.5, "WORKSTATION": 1.5, "LANTERN": 1.5, "TORCH": 1.5}
v["orient_shape_weights"] = {"STAIRS": 3}
c["transformer"].update({"d_model": 448, "layers": 10, "heads": 7})
c["train"]["out_dir"] = "runs/voxel-v2b"
json.dump(c, open(os.path.join(here, "config_v2b.json"), "w", encoding="utf-8"), indent=2)
print(json.dumps({k: c[k] for k in ("vqvae", "transformer")}, indent=1)[:1500])
