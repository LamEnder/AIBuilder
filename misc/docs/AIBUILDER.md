# AIBuilder: Jen, the AI builder bot

Describe a structure or a redstone circuit. A language model (the **planner**) answers with a short spec of what to build (kind, size, floors, roof, materials, features, logic), never with blocks. Jen then builds it from a saved library design, the redstone compiler or the voxel generator, and walks over and places it block by block. For redstone builds she then **tests the circuit in the real world**: she flips the levers, waits the right number of ticks and reads the lamps.

> On this branch (post-study, 6 Dec 2026) the old path where the model wrote the JSON block plan, with its repair loop, is gone. The study version is the git tag `study-v1`.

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
| `flyWhileBuilding` | Jen flies while building, hovering in a free spot above, beside or below each block, so overhangs, ceilings and tall walls are easy (default true) |
| `flySpeed` | flying speed in blocks per tick (default 0.35, about creative-mode speed) |
| `phaseWhenStuck` | if her own build boxes her in, she passes through blocks until free (default true) |
| `blocksPerAction` / `ticksPerAction` | build speed (default 1 block every 2 ticks = 10 blocks/s) |
| `runRedstoneTests` | run the truth-table tests after building a redstone circuit |
| `chatTrigger` | chat word that addresses Jen (default `jen`) |
| `clarify` | vague build requests: `ask` (default) asks up to 2 clickable questions first, `draft` builds with defaults and then offers quick changes, `off` never asks |
| `opOnly` | restrict `/aibuild` to operators |
| `offlineFallback` | check the model server in the background and fall back while it is unreachable (default true; never during a benchmark) |
| `modelCheckSeconds` | seconds between those checks (default 30) |
| `idleLightDarkSpots` | while offline: put torches near you where mobs could spawn (default true) |
| `idleTidyItems` | while offline: carry dropped items near you into the nearest chest or barrel (default true) |
| `talkReasoningEffort` | `reasoning_effort` sent with every call; `default` = don't send it. Default `none`: with Qwen3.5-9B a reply then takes a median 0.8 s instead of 37 s (misc/eval/results). |
| `talkKeepTurns` | recent turns (your message + Jen's answer) sent word for word (default 10). Older turns are folded into Jen's memory note. Replaces `talkHistory`. |
| `contextTokens` | context length to plan with if the server doesn't report it (default 8192; LM Studio reports the loaded length itself) |
| `compactAt` | fold old turns into the memory note when a call's prompt used more than this share of the context (default 0.6) |
| `generatorSteps` | MaskGIT decoding steps (0 = the value in `generator.json`) |
| `generatorGuidance` | classifier-free guidance strength, how strongly the prompt steers the build (default 2.0; 0 = off) |
| `generatorTemperature` | sampling temperature (default 1.0; lower = safer, more repetitive builds) |

**When the model is offline** (LM Studio closed, no model loaded), Jen notices within `modelCheckSeconds`, or straight away when a request fails. She says so, and says again when it is back. Meanwhile:
- build, edit and talk requests are answered at once instead of after a timeout; ordinary buildings still come from the voxel generator (if installed, from your words alone), otherwise she lists the library designs she can still build
- simple commands keep working (`jen follow`, `stay`, `come`, `stop`, `undo`, `status`, `/aibuild library build <name>`)
- while she has nothing to build she stays within about 5 blocks of you, looks at nearby players, carries dropped items into a nearby chest or barrel, and puts torches on dark spots near you (at most one every 10 s). In "stay" mode she only looks around.
`/aibuild status` shows whether the model is online.

**Vague requests** (`talk/Clarify`): for "a house", "build something" or "build a redstone thing" Jen asks first instead of guessing. Java decides from your own words (not from what the planner made of them): no kind of build named -> "What should I build?"; only a generic house, home, castle, tower or base with no detail (size, material, floors, roof, features) -> size, then material; "redstone" without saying what it does -> what it should do. At most 2 questions; each comes with clickable answers and [surprise me]. Click one, or just type an answer in chat (no "jen" needed). "surprise me", "just build it" or no answer for 60 s builds with her own choices; "cancel" drops it. Answers she can't read from her lists ("japanese style") go back to the planner together with your request. Never during a benchmark run. Chosen with `misc/eval/clarify_eval.py`: with qwen3.5-9b this rule asked about 24 of 30 vague requests and none of 81 clear ones (the rule was written after a first look at these same requests).

**Long conversations** (`talk/TalkMemory`): Jen keeps a short memory note per Jen (who you are, what was built where, open requests, preferences) plus the last `talkKeepTurns` turns. When a prompt passes `compactAt` of the context, or more turns pile up, one short summary call (no schema, at most 200 tokens) folds the oldest turns into the note; the last 4 turns are never summarized. Before every call a size guard (characters / 3.5) compacts first if the prompt is over 85% of the context, then drops the oldest turns, so a call never overflows. The note is saved on Jen and survives restarts: `/aibuild memory` shows it, `/aibuild memory clear` resets it (and the recent turns). Compactions are logged in `logs/aibuilder/calls.csv` as kind `compact` (the summary call, then an `applied` row with tokens before/after).

Jen's personality and reply rules are in `config/aibuilder/talk_prompt.md`; the spec part of the prompt is added from the code (`talk/PlannerSpec`). Edit the .md file, then run `/aibuild reload` (no recompiling needed). Every request and answer is logged under `logs/aibuilder/`. `system_prompt.md` from older versions (the block-plan prompt) is no longer read; it is left on disk for later survival tasks.

**How a build request is routed** (`talk/BuildRouter`):
1. a saved design named in the request (spec `library`, or the design's name in your words) → built exactly from the library
2. `kind` redstone with `logic` → the redstone compiler (or a saved module from `modules`)
3. any other kind except farm and statue → the voxel generator, with the spec's size, features and materials
4. otherwise Jen says she can't build that yet and lists the closest library designs. If the generator isn't installed she says so.

**Edits** (`/aibuild edit ...`, "jen, change ...") send the current spec and your change to the planner, which returns the whole new spec. If only the materials changed, Jen repaints the build in place (same seed, so the same shape; only changed blocks are placed). Anything else is regenerated with the same seed and replaces the old build. Library designs can't be edited; undo and ask for something else.

## 2. Use it

- Spawn Jen with the spawn egg and right-click her to make her yours. Or just run `/aibuild ...`: she claims or summons herself next to you.
- `/aibuild a cozy spruce cabin with a porch`, or in chat: `jen, build a lamp that is on when lever a is on and b is off`
- `/aibuild edit add a second floor` (or `jen, change the roof to dark oak`) changes the last build: a spec edit, see above
- Big builds (post-study branch): `jen, build a castle with four towers`, `a mansion with two wings`, `a small village of four houses`. Anything wider than 32 blocks, or a castle, fortress, village, manor, mansion, courtyard, L/U-shaped building, is built from parts (section 4). You can change one part afterwards: `jen, make the north east tower taller`, `remove the west wing`.
- Vague requests ("jen, build a house") get up to 2 questions with clickable answers; click one or type it (`/aibuild answer <text>` is what the buttons run). See section 4.
- `/aibuild undo`, `cancel`, `retest`, `status`, `follow`, `stay`, `reload`
- `/aibuild generate [WxHxD] [seed=N] <description>` (post-study branch) builds straight from the voxel generator, with no model call, so it also works while LM Studio is offline. Example: `/aibuild generate 11x9x9 small spruce cabin`. Default size 9x8x9, at most 32 per axis.
- `/aibuild redstone <name> = <logic>; ...` (post-study branch) compiles lever-to-lamp logic into torch gates and wire with no model call, builds it and runs a truth-table test. Up to 4 inputs and 4 outputs; `and`, `or`, `not`, `xor`, parentheses. Example: `/aibuild redstone light = a and not b`. Levers stand on the south side, west to east in order of first use; lamps on the north side, in output order. Circuits that would need two wires to cross are refused for now (see `misc/docs/REDSTONE.md`).
- Right-click Jen to toggle follow / stay.

The structure is placed 3 blocks in front of you, facing you, with its floor at your feet level.

## 3. Blueprint library and training (redstone)

**Adding a design:** drop a `.litematic` (or `.schem`, `.schematic`, structure `.nbt`) into `config/aibuilder/library/`. Within a few seconds Jen imports it, with no reload needed. A new design gets a `<name>.meta.json` written automatically, containing a description (size, main materials, beds, furnaces…), search tags, and a `rotate` value that turns its door side toward you. Edit that file to improve the description or tags; it is never overwritten. Operators get a chat message for every import, including any blocks that had to be replaced. The design's name is the file name in lower case with spaces turned into `_`; build it with `/aibuild library build <name>`. When the model is offline, Jen offers matching designs for build requests.


Redstone is where models struggle most, so Jen has a **library of designs that are known to work**. The planner is told the names of the saved designs and can pick one (spec `library`, or a redstone module in `modules`).

**Adding designs**
- **Import schematics:** drop `.litematic` (Litematica), `.schem` (WorldEdit/Sponge v1–3), `.schematic` (legacy MCEdit, pre-1.13) or vanilla structure `.nbt` files into `config/aibuilder/library/`, then run `/aibuild reload`. Jen also reads your Litematica `schematics/` folder and `config/worldedit/schematics/` without changing them. Block names from older versions are upgraded automatically. Chest and dispenser contents aren't imported.
- **Teach by demonstration:** build a working contraption with every lever off, stand on its front side, and run
  `/aibuild library learn <name> <from> <to> [description]`.
  Jen copies the region, then flips every lever and presses every button and records what changes (pistons, lamps, doors, dispensers, moved blocks). Those recordings become the design's **tests**, which makes it **verified**.
- **Verify an imported schematic:** `/aibuild library build <name>`, wait for Jen to finish, then `/aibuild library record`.

**Using designs**
- `/aibuild library list [filter]`, `info <name>`, `describe <name> <text>`. Good descriptions and keywords are how designs get matched to prompts.
- `/aibuild library build <name> [none|right|left|180]` builds a design exactly, with no model involved, then runs its tests.
- Plans can still place a design with `{"op":"module","name":"...","origin":[x,y,z],"rotate":"clockwise_90"}` (used by computed plans), and that module's tests are added to the plan automatically.

**Verified builds**
- `config/aibuilder/training/verified_builds.jsonl` holds the builds whose tests all passed (written by the study version; `/aibuild train voxels` still reads it). The chat-format plan datasets (`library export`, distillation) were removed with the block-plan path.

**Voxel training data** (for the voxel generator in `ROADMAP.md`)
- `/aibuild train voxels` (ops) rewrites `training/voxels/library.jsonl` (library designs), `training/voxels/verified.jsonl` (from `verified_builds.jsonl`) and `training/voxels/sources.jsonl` (schematics in `training/voxel_sources/`). Builds with real circuitry (wire, repeaters, comparators, redstone torches, pistons, observers) are skipped. Buttons, plates, levers and lamps in houses are kept.
- `training/voxel_sources/` is for extra schematics used only for training. Unlike `library/`, Jen never builds them directly. The folder is gitignored because the original builders' rights are often unclear. The folder holds (5 Dec 2026):
  - `hf/`: 240 buildings from the MIT-tagged Hugging Face dataset `Hack337/Minecraft-Schematics`, fetched by `misc/train/voxel/fetch_hf.py --include-reserved` (skips anything over 32 on a side, builds with circuitry and non-buildings by name). 147 are marked "all rights reserved" by their builders: the user decided on 5 Dec 2026 that they may be used because the model is never published.
  - `craftassist/`: 1,914 player-built houses from the CraftAssist / 3D-Craft house dataset (Meta AI, 2019; data licence not stated), converted to legacy `.schematic` by `misc/train/voxel/fetch_craftassist.py`. Prompts are only "build a small/medium/large house".
  - Each folder's `index.jsonl` gives every file a prompt, which the export uses as the sample's prompt.
  - **Private use only:** never publish these files, `training/voxels/sources.jsonl` or a generator trained on them (all gitignored).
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

**Voxel generator** (post-study branch, roadmap Phase C; code in `builder/gen/`)
- Train it outside the game with `misc/train/voxel/` (see its README), then install it: `python export_onnx.py --run runs/voxel-v1 --install ../../../run/config/aibuilder/generator` copies `maskgit_step.onnx`, `vq_decoder.onnx` and `generator.json` into `config/aibuilder/generator/`. Run `/aibuild reload`.
- It runs on the CPU with ONNX Runtime for Java (bundled in the mod jar, about 56 MB, by `mcreator.gradle`). Generating one build took 2.7–2.8 s (measured on this PC with the full-size model, 12 decoding steps, 4 CPU threads) and runs off the server thread.
- Plan op: `{"op":"generate","prompt":"cozy spruce cabin","size":[x,y,z],"origin":[0,0,0],"style":{"wall":"spruce_planks","roof":"dark_oak_planks","floor":"oak_planks","frame":"spruce_log","glass":"glass","accent":"cobblestone","bed":"blue"},"tags":[...],"seed":1}`. `talk/BuildRouter` and `/aibuild generate` make plans with this op; the model never writes it. The same seed and text give the same build, so style edits keep the building.
- Decoding (`VoxelDecoder`): every generated slot gets a role from its geometry, with the same rules as the export (glass = mostly panes, roof, floor, frame, then wall, then accent). The role's block comes from `style` (defaults: oak planks, spruce planks, oak log, glass, cobblestone). Each shape uses that material's variant (`oak_planks` + stairs → `oak_stairs`, else a default such as `oak_stairs`). Fixed shapes get a standard block (torch or wall torch, lantern, chest or barrel, crafting table or furnace, flower pot, ladder, chain). Redstone, plants, liquids and unknown blocks are left out. Blocks that would pop off (torches, ladders, carpets, doors) are removed, and the build is turned so the door side faces south.
- If the files are missing or fail to load, Jen answers build requests for ordinary buildings with "my generator isn't installed yet" (library designs and redstone still work).

## 4. How it works (code in `src/main/java/net/mcreator/aibuilder/builder/`)

```
request ─► TalkManager: one planner call (talk model, JSON schema: reply + action + spec)
        ─► BuildRouter ─► library design | LogicCompiler (redstone) | ComposedBuild (big: layout call + parts)
                          | GeneratedBuild (voxel generator) | "can't build that yet"
        ─► PlanParser ─► PlanValidator ─► PlanTransform (rotate to face player) ─► BuildJob (ordered placements, undo snapshot)
        ─► JenBuildGoal (Jen walks + places) ─► RedstoneTester (levers/ticks/state checks; failures are reported, not repaired)
```

- **Plan format** (computed plans only): ops `fill`, `hollow`, `walls`, `set`, `blocks`, `layers` (a character grid), `module` (a library design), `generate` (the voxel generator), plus `tests`. Coordinates use a fixed frame (+x east, +z south, front = south). The mod rotates everything to face the player.
- **Big builds** (`gen/Layout`, `gen/ComposedBuild`): Java decides a build is big when a footprint side is over 32 or the request names a castle, fortress, village, manor, mansion, courtyard, L/U shape or wings (but "a castle gate" or "a well in the village" stays one part: a well, gate, wall, garden or bridge the player names, and statues and redstone). Then a second model call (kind `layout`) picks a template and its parameters and may add, remove or change parts by id; it never writes coordinates. Templates: `castle` (keep, 0-4 corner towers `tower_nw/ne/sw/se`, walls `wall_north/east/south/west`, `gate`), `winged_house` (`main`, `wing_east`, `wing_west`; L or U), `village_row` (`path`, `house_1..6`), `courtyard` (`wall`, `gate`, `main`, `well`, optional `side_east/west`), and `free` (parts chained by attach/near anchors). Java resolves all offsets (at most 12 parts, within maxSize), generates each part with the voxel generator (shared palette, seed = base seed + a hash of the part id, two at a time) and draws walls and paths itself. Seams: the first-listed part wins an overlap, but wall blocks beat roof blocks; roof blocks inside another part are removed; walls and paths never go inside a building; attached parts get a 1x2 doorway (3x3 at a gate) with floor; the gate gets a 3-wide arch. Part edits regenerate only the changed parts (same seeds) and remove blocks that are gone (mode DIFF); style-only edits repaint the whole build.
- **Validator** catches the usual reasons redstone breaks: dust, repeaters or comparators without a solid block under them; torches, levers and buttons attached to nothing; tests pointing at the wrong block. It also rejects unknown blocks and invalid states.
- **Placement order** works like a careful human builder: clear the area, place full blocks bottom-up, then partial blocks, then wiring and power sources, then pistons, observers and dispensers, and fluids last. Doors, beds and tall plants get both halves automatically.
- **Redstone facts used by the compiler were checked against the 26.1.2 source**, for example: a repeater's `facing` is its input side, an observer's `facing` is the side it watches, and a wall torch's `facing` points away from its wall.

## 5. MCreator notes

- The **Jen** element is still a normal MCreator living entity: Creature type, no natural spawning, no attack. You can change her model, texture or health in MCreator as usual.
- All builder logic lives in the `builder` package and is attached at runtime (`AIBuilderEvents`). MCreator does not generate or overwrite those files, so you can regenerate code safely.
- Don't add attack AI back to Jen in MCreator; it would compete with the build goal.

## 6. Ideas for next steps

- A starter pack of taught designs: T flip-flop, pulse extender, 2x2 piston door, item sorter, clocks.
- Import chest and dispenser contents (needed for item sorters).
- A ghost preview with a confirm button before building.
- Survival mode: Jen takes blocks from a linked chest.
- Use the terrain around the site (slopes, water) to adapt foundations.
