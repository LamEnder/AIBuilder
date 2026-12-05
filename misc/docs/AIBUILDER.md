# AIBuilder: Jen, the AI builder bot

Describe a structure or a redstone contraption. A language model designs it as a JSON build plan, and Jen walks over and places it block by block. For redstone builds she then **tests the contraption in the real world**: she flips the levers, presses the buttons, waits the right number of ticks and reads the block states. If something fails, she sends the failure report back to the model, gets a fixed design and rebuilds it.

## 1. Set up a model

Any OpenAI-compatible server works. The easiest option is **Ollama** on the same PC:

```
ollama pull qwen2.5-coder:14b      # or a bigger model if your GPU allows
ollama serve                       # listens on http://localhost:11434
```

Run the game once. That creates `run/config/aibuilder/aibuilder.json` (in a normal install it's `.minecraft/config/aibuilder/`):

| key | meaning |
|---|---|
| `baseUrl` | `http://localhost:11434/v1` (Ollama), `http://localhost:1234/v1` (LM Studio), `https://openrouter.ai/api/v1`, `https://api.openai.com/v1` ... |
| `apiKey` | for cloud providers; leave empty for local servers |
| `model` | model name as your server knows it |
| `jsonMode` | sends `response_format: json_object`; set `false` if your server rejects it |
| `maxRepairAttempts` | how many fix rounds after validation errors or failed redstone tests (default 2) |
| `flyWhileBuilding` | Jen flies while building, hovering in a free spot above, beside or below each block, so overhangs, ceilings and tall walls are easy (default true) |
| `flySpeed` | flying speed in blocks per tick (default 0.35, about creative-mode speed) |
| `phaseWhenStuck` | if her own build boxes her in, she passes through blocks until free (default true) |
| `blocksPerAction` / `ticksPerAction` | build speed (default 1 block every 2 ticks = 10 blocks/s) |
| `runRedstoneTests` | run the model's tests after building |
| `chatTrigger` | chat word that addresses Jen (default `jen`) |
| `opOnly` | restrict `/aibuild` to operators |
| `offlineFallback` | check the model server in the background and fall back while it is unreachable (default true; never during a benchmark) |
| `modelCheckSeconds` | seconds between those checks (default 30) |
| `idleLightDarkSpots` | while offline: put torches near you where mobs could spawn (default true) |
| `idleTidyItems` | while offline: carry dropped items near you into the nearest chest or barrel (default true) |

**When the model is offline** (LM Studio closed, no model loaded), Jen notices within `modelCheckSeconds`, or straight away when a request fails. She says so, and says again when it is back. Meanwhile:
- build, edit and talk requests are answered at once instead of after a timeout; build requests list the library designs she can still build
- simple commands keep working (`jen follow`, `stay`, `come`, `stop`, `undo`, `status`, `/aibuild library build <name>`)
- while she has nothing to build she stays within about 5 blocks of you, looks at nearby players, carries dropped items into a nearby chest or barrel, and puts torches on dark spots near you (at most one every 10 s). In "stay" mode she only looks around.
`/aibuild status` shows whether the model is online.

The model's instructions are in `config/aibuilder/system_prompt.md`. Edit that file to tune behaviour, then run `/aibuild reload` (no recompiling needed). Every request and answer is logged under `logs/aibuilder/`.

**Model quality matters a lot for redstone.** Small local models (7–14B) handle houses fine but often fail at redstone, even with the test-and-repair loop. Larger models (30B+ local, or a strong cloud model) do much better.

## 2. Use it

- Spawn Jen with the spawn egg and right-click her to make her yours. Or just run `/aibuild ...`: she claims or summons herself next to you.
- `/aibuild a cozy spruce cabin with a porch`, or in chat: `jen, build a 2x2 piston door with a lever`
- `/aibuild edit add a second floor` (or `jen, change the roof to dark oak`) rebuilds the last structure in place
- `/aibuild undo`, `cancel`, `retest`, `status`, `follow`, `stay`, `reload`
- Right-click Jen to toggle follow / stay.

The structure is placed 3 blocks in front of you, facing you, with its floor at your feet level.

## 3. Blueprint library and training (redstone)

**Adding a design:** drop a `.litematic` (or `.schem`, `.schematic`, structure `.nbt`) into `config/aibuilder/library/`. Within a few seconds Jen imports it, with no reload needed. A new design gets a `<name>.meta.json` written automatically, containing a description (size, main materials, beds, furnaces…), search tags, and a `rotate` value that turns its door side toward you. Edit that file to improve the description or tags; it is never overwritten. Operators get a chat message for every import, including any blocks that had to be replaced. The design's name is the file name in lower case with spaces turned into `_`; build it with `/aibuild library build <name>`. When the model is offline, Jen offers matching designs for build requests.


Redstone is where models struggle most, so Jen has a **library of designs that are known to work**. The model is shown the relevant ones and can place them as modules instead of inventing every gate.

**Adding designs**
- **Import schematics:** drop `.litematic` (Litematica), `.schem` (WorldEdit/Sponge v1–3), `.schematic` (legacy MCEdit, pre-1.13) or vanilla structure `.nbt` files into `config/aibuilder/library/`, then run `/aibuild reload`. Jen also reads your Litematica `schematics/` folder and `config/worldedit/schematics/` without changing them. Block names from older versions are upgraded automatically. Chest and dispenser contents aren't imported.
- **Teach by demonstration:** build a working contraption with every lever off, stand on its front side, and run
  `/aibuild library learn <name> <from> <to> [description]`.
  Jen copies the region, then flips every lever and presses every button and records what changes (pistons, lamps, doors, dispensers, moved blocks). Those recordings become the design's **tests**, which makes it **verified**.
- **Verify an imported schematic:** `/aibuild library build <name>`, wait for Jen to finish, then `/aibuild library record`.

**Using designs**
- `/aibuild library list [filter]`, `info <name>`, `describe <name> <text>`. Good descriptions and keywords are how designs get matched to prompts.
- `/aibuild library build <name> [none|right|left|180]` builds a design exactly, with no model involved, then runs its tests.
- Every `/aibuild <prompt>` request includes the catalogue plus the full plans of the 2 most relevant small designs (`libraryExamples`, `libraryExampleMaxBlocks`). The model can place one with `{"op":"module","name":"...","origin":[x,y,z],"rotate":"clockwise_90"}`, and that module's tests are added to the plan automatically.

**Training data for fine-tuning**
- `config/aibuilder/training/verified_builds.jsonl` collects every model build that worked (all tests passed), automatically.
- `/aibuild library export` writes `training/library_dataset.jsonl`: one example per described design.
- Both use the standard chat JSONL format (`{"messages":[system, user, assistant]}`), which works with Unsloth, Axolotl, MLX-LM or the OpenAI fine-tuning API. Fine-tune a model on it, load the result in LM Studio, and Jen's designs should improve. The more designs you teach and verify, the better the data.

**Voxel training data** (for the voxel generator in `ROADMAP.md`; export only, Jen's building is unchanged)
- `/aibuild train voxels` (ops) rewrites `training/voxels/library.jsonl` (library designs), `training/voxels/verified.jsonl` (from `verified_builds.jsonl`) and `training/voxels/sources.jsonl` (schematics in `training/voxel_sources/`). Accepted distillation plans are added to `training/voxels/distill.jsonl` automatically. Builds with real circuitry (wire, repeaters, comparators, redstone torches, pistons, observers) are skipped. Buttons, plates, levers and lamps in houses are kept.
- `training/voxel_sources/` is for extra schematics used only for training. Unlike `library/`, they are never shown to the model, so adding them doesn't change Jen's behaviour. The folder is gitignored because the original builders' rights are often unclear. `hf/` holds a 23-build test set from the MIT-tagged Hugging Face dataset `Hack337/Minecraft-Schematics`.
- `/aibuild train voxels check` is the round-trip check. It unpacks every sample, parses the lossless block states back, recomputes shape, orientation and slot with the exporter's rules and compares them with the stored channels, then checks that all 8 augmentations of a build have the same block count per slot. The export also checks that every state string parses back to the identical state.
- Each build gives **8 samples**: mirror (none or `LEFT_RIGHT`, applied first) × rotation 0/90/180/270, made with Minecraft's own `BlockState.mirror/rotate`. All 8 share a `group`, so split train/test by group.
- One JSONL line per sample:
  ```
  {id, group, aug:{rot, mirror}, size:[sx,sy,sz],
   shape:{bits,data}, orient:{bits,data}, slot:{bits,data},
   states:{bits,data,palette:[block state strings]},
   palette:[{slot, block, kind, role, count}],
   cond:{prompt, tier, tags, source, features:{beds, doors, containers, workstations, lights}},
   warnings:[...]}
  ```
- **Packing** (as in `.litematic`): `bits = max(2, ceil(log2 n))`, values stored from the low bits of each long upward and may span two longs, index `(y*sz + z)*sx + x`. Value 0 is air in every channel.
- **shape**: a fixed list of 30 classes (in `vocab.json`, with the kind of each): air, stairs, slab, fence, fence_gate, wall, pane, door, trapdoor, carpet, sign, banner, bed, leaves, chain_rod, pillar, ladder, torch, lantern, container, workstation, decor, redstone_input, redstone, plant, liquid, snow_layer, scaffolding, full, other.
- **orient**: an index into `vocab.json` `orientations` (append-only; 0 = none), built from the properties facing, axis, half, type, part, hinge, face, rotation, hanging and vertical_direction. Connections, stair shape, waterlogged, open, powered and similar properties are left out; the game recomputes or resets them.
- **slot**: an index into the sample's `palette`, numbered by block count (largest first, ties alphabetical), so it's identical across the 8 augmentations.
  - `kind` is `material` for swappable materials, `bed` for beds (their own category, colour swappable), or `fixed` for exact blocks.
  - A material is the full block a part is made of: `spruce_stairs` → `spruce_planks`, `stone_brick_wall` → `stone_bricks`, `glass_pane` → `glass`, `red_carpet` → `red_wool`. Logs, leaves and full blocks are themselves.
  - `role` is a hint only: glass, roof (mostly stairs/slabs in the top third), floor (mostly the bottom layer), frame (mostly pillars), wall (largest remaining), accent, bed or fixed.
- **states**: the exact block states (lossless), for round-trip checks.
- The export isn't capped; merging into fewer slots is done when preparing training data.

## 4. How it works (code in `src/main/java/net/mcreator/aibuilder/builder/`)

```
prompt ─► LlmClient (OpenAI-compatible) ─► PlanParser ─► PlanValidator ──errors──► repair prompt ─┐
                                              ▲                                                  │
                                              └──────────────────────────────────────────────────┘
          ok ─► PlanTransform (rotate to face player) ─► BuildJob (ordered placements, undo snapshot)
             ─► JenBuildGoal (Jen walks + places) ─► RedstoneTester (levers/buttons/ticks/state checks)
                                                         └─ failures + observed states ─► repair prompt ─► rebuild
```

- **Plan format** (`SystemPrompt.java`): ops `fill`, `hollow`, `walls`, `set`, `blocks`, and `layers` (a character grid, exact for redstone), plus `tests`. Coordinates use a fixed frame (+x east, +z south, front = south), so the model can use real direction names. The mod rotates everything to face the player.
- **Validator** catches the usual reasons redstone breaks: dust, repeaters or comparators without a solid block under them; torches, levers and buttons attached to nothing; tests pointing at the wrong block. It also rejects unknown blocks and invalid states.
- **Placement order** works like a careful human builder: clear the area, place full blocks bottom-up, then partial blocks, then wiring and power sources, then pistons, observers and dispensers, and fluids last. Doors, beds and tall plants get both halves automatically.
- **Redstone facts in the prompt were checked against the 26.1.2 source**, for example: a repeater's `facing` is its input side, an observer's `facing` is the side it watches, and a wall torch's `facing` points away from its wall.

## 5. MCreator notes

- The **Jen** element is still a normal MCreator living entity: Creature type, no natural spawning, no attack. You can change her model, texture or health in MCreator as usual.
- All builder logic lives in the `builder` package and is attached at runtime (`AIBuilderEvents`). MCreator does not generate or overwrite those files, so you can regenerate code safely.
- Don't add attack AI back to Jen in MCreator; it would compete with the build goal.

## 6. Ideas for next steps

- A starter pack of taught designs: T flip-flop, pulse extender, 2x2 piston door, item sorter, clocks.
- Import chest and dispenser contents (needed for item sorters).
- A ghost preview with a confirm button before building.
- Survival mode: Jen takes blocks from a linked chest.
- Feed the model the terrain around the site (slopes, water) so it can adapt foundations.
