# Voxel generator (roadmap Phase C)

Trains a small model that turns a request (hashed prompt words plus target size) into a 32×32×32 build of
shape / orientation / material-slot classes. The mod later maps slots to blocks with the spec's style palette.
Training runs outside Minecraft, in the conda env `aibuilder` (`D:/lamco/miniconda3/envs/aibuilder`).

| File | What it does |
|---|---|
| `fetch_hf.py` | Downloads buildings from the Hugging Face dataset `Hack337/Minecraft-Schematics`. It checks the licence field first, skips builds the dataset marks "All rights reserved" unless `--include-reserved` (used since 5 Dec 2026: private model), and anything larger than 32 on any side or containing redstone circuitry, and writes kept files plus `index.jsonl` (prompts) to `run/config/aibuilder/training/voxel_sources/hf/`. Downloads are cached in `cache/` (gitignored). |
| `fetch_craftassist.py` | Converts the CraftAssist / 3D-Craft house dataset (`cache/craftassist/house_data.tar.gz`, 563 MB, from `https://craftassist.s3-us-west-2.amazonaws.com/pubr/house_data.tar.gz`) into legacy `.schematic` files plus `index.jsonl` in `voxel_sources/craftassist/`. Reads the `.npy` arrays straight from the archive with `allow_pickle=False`; keeps houses that fit 32, have 64+ blocks, no circuitry, no duplicates (1,914 of 2,537). |
| `data.py` | Reads `training/voxels/*.jsonl`. It unpacks the channels like `VoxelCheck`, strips natural ground (grass, dirt, sand…) from the bottom layers, centres x/z in the grid, starts y at 0, caps orient at 256 and slot at 16 classes, and splits train/test by `group` (crc32 % 10 == 0 → test). `python data.py` prints a summary. |
| `model.py` | `VQVAE`: embeddings → 3D conv encoder 32³ → 8³ → EMA codebook (512 codes) → decoder with three heads. `MaskGIT`: transformer over the 512 codes plus conditioning tokens; cosine masking; parallel decoding with classifier-free guidance. |
| `train.py` | `--smoke` (tiny model, CPU, a few steps), `--estimate` (parameter count, measured GPU memory and step time), `--stage vq\|tf\|both` (real training). Writes `runs/<name>/vqvae.pt`, `maskgit.pt`, `metrics.csv`. |
| `export_onnx.py` | Exports `maskgit_step.onnx` and `vq_decoder.onnx` plus `generator.json` (sizes, the shape and orientation vocabularies from the export's `vocab.json`, and a text-hash check the Java side verifies on load), and checks ONNX Runtime against PyTorch. `--install <dir>` copies the three files there. |
| `quality.py` | Geometry checks (numpy only): indoor air, floating blocks, furniture touching outdoor air, junk blocks. Gives the quality filter (`data.quality` in the config) and the fourth "part" channel (wall, roof, floor, indoor/outdoor item, opening, indoor air) when `data.part_channel` is on. |
| `procgen.py` | Procedural houses (closed shells, gable/hip/flat roofs with correct stairs, doors, windows, ladders, furnished rooms) written in the mod's JSONL format to `training/voxels/procgen.jsonl`. `--count 10000`; `--preview` prints layers. |
| `config.json` | Every size and hyperparameter (voxel-v1). |
| `config_v2.json` | voxel-v2 demo: quality filter, part channel, per-source sampling weights, extra loss weight on stairs/doors/furniture, checkpoint picked by accuracy and stair recall, bigger VQ-VAE and transformer. Train with `--config config_v2.json`. Metrics go to `metrics_vq.csv` and `metrics_tf.csv`. |

Typical run (unload LM Studio's model first, so the GPU is free):

```
D:/lamco/miniconda3/envs/aibuilder/python.exe -I train.py --estimate
D:/lamco/miniconda3/envs/aibuilder/python.exe -I train.py --stage vq
D:/lamco/miniconda3/envs/aibuilder/python.exe -I train.py --stage tf
D:/lamco/miniconda3/envs/aibuilder/python.exe -I export_onnx.py --run runs/voxel-v1 --install ../../../run/config/aibuilder/generator
```

Then `/aibuild reload` in the game and try `/aibuild generate 11x9x9 small spruce cabin`. The Java side is `builder/gen/`
(`VoxelGenerator` runs the same decoding loop as `MaskGIT.generate`; `VoxelDecoder` turns slots into blocks with the style palette).

Data first: in the game run `/aibuild train voxels`, then `/aibuild train voxels check`.
Never publish the downloaded schematics, `training/voxels/sources.jsonl` or a model trained on them: some builders reserved all rights and the CraftAssist data licence is not stated. The model is for private use only.
