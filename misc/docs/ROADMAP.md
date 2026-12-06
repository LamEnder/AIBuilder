# AIBuilder post-study roadmap (20 Nov 2026)

Plan for Jen **after the study's data collection ends**. Nothing here changes Jen's behaviour while the version is
frozen. The one exception is Phase A, the data export, because it lives in `builder/train/`, and `DistillGenerator`
already refuses to run during a benchmark.

**Focus (user, 20 Nov): creative building first. Survival tasks come much later (see "Deferred").**

## Status (6 Dec 2026)

- Phase A (data export) and Phase C (voxel generator, `voxel-v1` installed) are done. Phase E has the redstone
  compiler for lever-to-lamp logic (`misc/docs/REDSTONE.md`).
- **The block-plan path is removed** (task A of `NEXT_TASKS.md`): every build is one planner call (qwen3.5-9b,
  schema-constrained reply + spec) routed to a library design, the redstone compiler or the voxel generator. Edits
  are spec edits. The repair loop, library examples in the prompt, `SystemPrompt`, `DistillGenerator` and the
  chat-format training export are gone; the study version is the tag `study-v1`. Bench v2 measures the new pipeline.
- The planner stays the 9B (decided 5 Dec 2026); a smaller planner is no longer planned for now.
- Talk autocompact (B) is done: old turns fold into a memory note stored on Jen.
- Big builds from parts (C) are done: a second planner call (`layout`) picks a template (castle, winged house, village row,
  courtyard, free) and Java composes up to 12 generated 32^3 parts into builds up to 96 wide. Chosen from a comparison of
  four ways to describe the parts (`misc/eval/layout_eval.py`, variant D: Java decides "big", then a layout call).
- Clarifying questions (D) are done: Java asks up to 2 clickable questions when the player's words leave the kind, or the
  size and material of a generic house/castle/tower, open (`misc/eval/clarify_eval.py` chose the rule and Java-written questions).
- All of `NEXT_TASKS.md` (A-D) is done; big builds and questions still need an in-game test.

## Goal

Stop asking the LLM to write every block. Split the work:

| job | who does it |
|---|---|
| conversation + deciding what to build | a small LLM (2–4B), one short schema-constrained call |
| geometry of houses and structures | a small voxel generator (or WFC baseline), run inside the mod |
| materials / style | a palette remap, no model |
| redstone | verified library modules + a deterministic wiring router + `RedstoneTester` (as now) |

Expected gains: much shorter LLM outputs, so the 24–147 s calls and the 300 s timeouts from the 9 Nov pilot should mostly go away.
No undefined-palette-key failures (e.g. "T"), because the generator outputs palette indices. Less VRAM, and local training
measured in hours rather than days. These are expectations to verify, not results.

```
utterance ─► small LLM ─► {reply, action:"build", spec:{kind, footprint, floors, roof, style, features, modules}}
                             └─► VoxelGenerator (ONNX) / WFC ─► palette remap ─► PlanValidator ─► BuildJob ─► RedstoneTester
                             └─► module ops (library) + WiringRouter for redstone
```

## Representation (based on .litematic)

`.litematic` keeps a block-state palette separate from a packed index array. We go one step further and split each
`BlockState` into three channels:

- **shape**: full, stairs, slab, fence, wall, pane, door, trapdoor, air … (~30–40 classes)
- **orientation**: facing / half / axis / open, normalised so rotations are exact
- **material slot**: wall, trim, roof, floor, glass, accent … (~4–8 slots per build)

A **style palette** maps slots to real blocks (`wall → spruce_planks`). Geometry is learned; style is free.
Storage: palette + packed array or RLE (like `.litematic`), for library entries and generated builds alike.

## Phase A: data (can start now)

1. **Commit first:** `builder/train/`, `LibraryWatcher`, `ModelStatus`, `JenIdleGoal` are still uncommitted.
2. **`train/VoxelExporter`:** `BlockState` → (shape, orientation, slot) + style palette. One sample per build:
   size, palette, packed arrays, and conditioning (prompt, tier, tags).
3. **Augmentation in Java:** 4 rotations × mirror via Minecraft's own `BlockState.rotate/mirror` (as `PlanTransform`
   does), which gives 8 exact samples per build. Don't reimplement orientation rules in Python.
4. ~~Hook in `DistillGenerator.accept()`~~ (distiller removed 6 Dec 2026).
5. **`/aibuild train voxels`:** export library entries and `verified_builds.jsonl` the same way.
6. **Planner-spec pairs:** the teacher also writes `(utterance → spec)` examples. They are short, cheap and are the
   fine-tuning data for the small LLM.
7. **Prompt set:** vary *shape* (L-shaped house, tower with spiral stair, bridge, gazebo, multi-floor), not material.
8. **Cost pilot:** about 20 prompts first, to measure teacher tokens and money per accepted plan (`maxTokens` is 16,000).

Data today: 1 library design (`villager_house_4`), 7 verified builds, distiller not run. A voxel model needs
hundreds to low thousands of distinct builds. Teacher plans carry the teacher's own (boxy) style, so add
schematics made by people (CraftAssist/3D-Craft houses, GDMC material, own builds; check licences before publishing).

## Phase B: training-free baseline (WFC)

Extract per-direction adjacency rules (shape + orientation) from the library and fill a bounding box with Wave
Function Collapse. Runs on CPU in milliseconds with no training. Good at texture, weak at overall structure. It is
the bar the neural model has to beat.

## Phase C: voxel generator

- 3D VQ-VAE (e.g. 32³ → 8³ latent codes) + MaskGIT-style masked transformer (8–16 parallel decoding steps),
  conditioned on spec/tags (or a small sentence embedding).
- ~10–30M parameters (estimate). Train with PyTorch in `misc/train/voxel/`, with LM Studio's model unloaded.
  **Training stays outside the Minecraft JVM.**
- Export to ONNX, run with ONNX Runtime for Java inside the mod, behind a new plan op `generate`.
- Output still goes through `PlanValidator` and `BuildJob`.

## Phase D: small talk + planner model

- Extend talk output with a `spec` object and enforce it with a JSON schema (done; always on since 6 Dec 2026).
- Candidates in the 2–4B range: small Qwen 3.5 sizes, Gemma 4 small variants, IBM Granite small models.
- **Pick the model with the 80 labelled utterances** (action accuracy, valid-JSON rate). The study's 9B results are the bar to match.
- Redstone requests and complex edits go to the 9B, loaded just-in-time by LM Studio with an idle timeout (or to the teacher).

## Phase E: redstone

Keep the generator away from redstone. Place verified library modules and connect them with a `WiringRouter`
(A* for dust and repeaters, using the support rules `PlanValidator` already checks). Then test with `RedstoneTester`
(failures are reported; the repair loop was removed with the block-plan path). A starter pack of taught modules (T flip-flop, pulse extender, 2x2 piston door, clocks) is still
needed.

## How to evaluate

On the study's 30 tasks, compared with the frozen 9B results: valid-plan rate, latency per build, tokens,
human-rated fidelity, and redstone test pass rate. Report WFC, voxel model and LLM-JSON side by side.
Never estimate results.

## Deferred: survival tasks (much later)

Kept here so the idea isn't lost. Not to be started before creative building works.
- LLM states a goal (`obtain diamond ×3`). `RecipePlanner` resolves it from `RecipeManager` and loot tables,
  with no model. Java skills carry it out: chop, mine, craft, smelt, strip_mine, deposit.
- A digging/pillaring A* pathfinder (Baritone-style), which is the biggest single job.
- Decisions: fair vs. omniscient perception (`survivalRules`, which also turns off flying/phasing); an inventory via
  a NeoForge data attachment and a linked chest; no-dig zones on shared servers.
- Payoff: generated build → bill of materials → gathering → build from Jen's inventory.

## Order

Phase A (now, export only) → after data collection: B → C → D → E. Survival comes after all of that.
