# AIBuilder: Jen, the AI builder bot

A NeoForge mod made from an MCreator workspace. Jen is an NPC that turns plain-language requests into
a short build spec using a local model served by LM Studio (the planner), builds it from a library design,
the redstone compiler or a voxel generator, places it block by block, and tests redstone builds in the world. It is also the system under test for a research study
(see "Research study" below).

## Stack
- Minecraft 26.1.2, NeoForge 26.1.2.95, Java 25, Gradle 9.6.1 (wrapper), ModDevGradle 2.0.141.
- MCreator workspace file: `aibuilder.mcreator`. Mod id `aibuilder`, package `net.mcreator.aibuilder`.
- 26.1 uses Mojang names that differ from older tutorials and from memory. Examples:
  - `Identifier` (not `ResourceLocation`)
  - `ValueInput` / `ValueOutput`, e.g. `readAdditionalSaveData(ValueInput)`
  - `hurtServer(ServerLevel, DamageSource, float)`
  - `PermissionSet`, `Commands.LEVEL_GAMEMASTERS`
  - `SavedDataType`, `EntitySpawnReason`
  
  Check API names against the jars in `%USERPROFILE%\.mcreator\gradle\caches\` instead of guessing.

## Build and run
MCreator keeps its own JDK and Gradle cache. `.claude/settings.local.json` points `JAVA_HOME` and
`GRADLE_USER_HOME` at them, so builds reuse MCreator's downloads.
- Compile: `./gradlew.bat compileJava`. The Stop hook also runs this whenever Java files changed.
- Test game: `./gradlew.bat runClient`. This opens Minecraft, so run it in the background.
- Mod file: `./gradlew.bat build` writes `build/libs/modid-1.0.jar`.
- Gradle locks the project while MCreator builds. If a build waits, MCreator is probably building too.

## MCreator rules (most important)
MCreator owns some files and rewrites them whenever an element's code is unlocked or regenerated.
- Never edit these, whether with Edit/Write or a shell command:
  - every file listed in `aibuilder.mcreator` (`AibuilderMod.java`, `entity/JenEntity.java`,
    `client/renderer/JenRenderer.java`, everything in `init/`, `neoforge.mods.toml`, `pack.mcmeta`,
    the spawn egg JSON files)
  - `elements/`, `build.gradle`, `settings.gradle`, `gradle.properties`
  
  A PreToolUse hook blocks edits to these files.
- Our code lives under `src/main/java/net/mcreator/aibuilder/builder/`. Client-only code goes in
  `builder/client/`.
- To change generated behaviour, work from outside the generated files:
  - Event subscribers in `AIBuilderEvents`:
    - goals are attached in `EntityJoinLevelEvent`, which also grounds Jen after loading
    - suffocation and drowning immunity come from `LivingIncomingDamageEvent`
  - A renderer registered at `EventPriority.LOWEST` replaces MCreator's: `builder/client/JenSlimRenderer`
    gives Jen the slim (Alex) model.
- Custom Gradle code: `build.gradle` applies `mcreator.gradle`, but MCreator rewrites `mcreator.gradle` before every
  Gradle task it runs, from the workspace's enabled external APIs (`GradleUtils.updateMCreatorBuildFile`). So the
  real source is the MCreator plugin `misc/mcreator-plugin/aibuilder-deps/` (API `aibuilder_onnxruntime`, enabled in
  `aibuilder.mcreator` → `mcreatorDependencies`). Change its `apis/*.yaml`, copy the plugin folder to
  `%USERPROFILE%\.mcreator\plugins\`, and write the same text into `mcreator.gradle` (block + two newlines) so CLI
  builds match. Never put custom code in `build.gradle`. If `mcreator.gradle` turns up empty, the plugin is missing
  from MCreator or the API is not ticked in Workspace settings → External APIs.
- The Jen skin is named in two places: `elements/Jen.mod.json` (MCreator) and `JenSlimRenderer.TEXTURE`.
  If it changes in one place, change the other too.
- If the user unlocks the Jen element's code, compare the generated files with what we expect before
  doing anything else.

## Code map (`builder/`)
Request → `talk/TalkManager`: one planner call (`llm/LlmClient`, JSON schema `{reply, action, prompt, spec}`)
→ `talk/BuildRouter`: library design | `redstone/LogicCompiler` | big build (`gen/Layout` + `gen/ComposedBuild`) |
`gen/GeneratedBuild` (voxel generator) | "can't build that yet" → `plan/PlanParser` → `plan/PlanValidator` → `plan/PlanTransform` (rotation) →
`BuildJob` (phase order, undo, neighbour-shape updates) → `goals/JenBuildGoal` (places blocks; flies if the
flying update is applied) → `RedstoneTester` (failures are reported; there is no repair loop).
No model writes blocks (decided 6 Dec 2026; the study version with the block-plan path is tag `study-v1`).
Edits are spec edits: `BuildRouter.edit` sends the current spec plus the change (`PlannerSpec.EDIT_PROMPT`),
then repaints (`Mode.OVERLAY`, style only, same seed) or regenerates (`Mode.REPLACE`, same seed). Part edits of a big build use
`Mode.DIFF` (only changed parts are regenerated; removed blocks become air, no area clear).
- `BuilderManager`: per-Jen session state and orchestration. State `PLANNING` covers a build's model calls (planner with build
  intent, layout, spec edit): undo/cancel then drop the request (generation token) instead of touching the last build.
- `AIBuilderCommands`: `/aibuild`.
- `AIBuilderConfig`: JSON config.
- `JenRegistry`: one Jen per world (SavedData).
- `talk/`: chat replies as `{reply, action, prompt, spec}` (`PlannerSpec` holds the spec schema and the edit prompt).
  `Clarify` asks up to 2 clickable questions for vague builds (rule from the player's words, Java templates, draft per player,
  `/aibuild answer`, 60 s timeout, config `clarify` ask|draft|off; never in a benchmark run). `Clarify.specFromText` reads a spec
  from the planner's prompt when an answer says build but has no spec.
  Sends a memory note + the last `talkKeepTurns` turns and a game-state note. `TalkMemory` folds old turns into the note
  (kind `compact`, at `compactAt` of the context from `llm/ContextWindow`; hard guard at 0.85) and stores it on Jen (data
  attachment, `/aibuild memory [clear]`). In a benchmark run (session has a `RunTrace`) a turn is isolated: no history, no note.
- Offline fallback: `llm/ModelStatus` checks `GET /models` every `modelCheckSeconds` and is updated by every
  real call; while OFFLINE (`fallbackActive()`, never during a benchmark) requests
  get quick answers and `goals/JenIdleGoal` runs (stay near owner, look at players, tidy items, torches).
- `library/`: schematic import (.litematic, .schem v1–3, legacy .schematic, .nbt), the teach-by-demonstration
  recorder. `train/VoxelExporter` writes voxel samples (`/aibuild train voxels`, format in AIBUILDER.md). `LibraryWatcher` imports designs dropped into `library/` (every 5 s, once the file
  stops changing) and writes a `.meta.json` (description, tags, `rotate` from the door side) when none exists.
  Schematic imports drop air and sit on y = 0 (`Entry.trimAir`).

- `gen/` (post-study): `VoxelGenerator` runs the trained voxel model (ONNX Runtime, files in `config/aibuilder/generator/`),
  `VoxelDecoder` maps slots to blocks with a style palette, `GeneratedBuild` makes plan JSON with a `generate` op (planner specs,
  offline builds, `/aibuild generate`). ONNX Runtime is added in `mcreator.gradle` (jarJar; source: the MCreator plugin above). After changing `mcreator.gradle`, delete
  `.gradle/configuration-cache/`: the configuration cache does not notice changes to that file.
- Big builds (post-study, `gen/Layout`, `gen/ComposedBuild`): `Layout.isBig` (a footprint side > 32, or castle/village/manor/... words) →
  a second call (kind `layout`, `Layout.PROMPT`) returns `{template, params, parts}` changes by part id, never coordinates. Java resolves
  the templates (castle, winged_house, village_row, courtyard, free), generates each part (seed = base + hash of id), draws walls and
  paths, and applies the seam rules. Plan op `compose`. Eval of the design choice: `misc/eval/layout_eval.py`.
- `redstone/` (post-study): the redstone compiler (`misc/docs/REDSTONE.md`). `LogicSpec` parses lever-to-lamp logic,
  `LogicCompiler` turns it into torch-NOR gates with truth-table tests, `WiringRouter` lays wire on one layer. Used for spec `logic`
  and `/aibuild redstone`. Circuits that need a wire crossing are refused for now.

Plan frame: +x east, +z south, the front faces south. Plan ops are `fill`, `hollow`, `walls`, `set`,
`blocks`, `layers`, `module`, `generate` and `compose`, plus `tests` for redstone.

## Runtime files (dev run, under `run/`)
- `run/config/aibuilder/aibuilder.json` holds the user's own settings: `baseUrl` `http://127.0.0.1:1234/v1`,
  `model` `qwen/qwen3.5-9b`. Never rewrite this file. Change single keys only after asking, and back it up
  first. A hook asks the user before edits.
- `talk_prompt.md` sits in the same folder. It is written from the Java default on first run, and after that
  the .md file wins. The spec part of the prompt always comes from `PlannerSpec`. `system_prompt.md` (the
  old block-plan prompt) is no longer read; the user wants it kept on disk for later survival tasks.
- `AIBuilderConfig.reload()` only adds missing keys to aibuilder.json (backup first); it never removes or
  rewrites the user's keys.
- `library/` holds designs and `training/` holds JSONL datasets.
- Logs: `run/logs/latest.log` (game) and `run/logs/aibuilder/*.md` (every model request and answer).
  Read these before guessing at a bug.
- An exported mod in a normal install uses `.minecraft/config/aibuilder/` with default values. The
  default `baseUrl` is `localhost`, which can fail on Windows (IPv6). Use `127.0.0.1`.

## LM Studio
- OpenAI-compatible server at `http://127.0.0.1:1234/v1`. Check it with `curl http://127.0.0.1:1234/v1/models`.
- One model on the GPU serves talk and planning (the planner is the talk call).
- It rejects `response_format: json_object`; every call uses JSON-schema output instead.

## Research study (course: Applied Research Methodology)
The proposal, deck and script are in `misc/research/`. The revised clean .docx/.pdf is the source of
truth. The study ran on the block-plan pipeline, frozen as the git tag `study-v1` (switches S1 repair loop,
S2 redstone tests, S3 library examples, S4 game-state context, S5 schema output; Table V columns).
Analyse or rerun study data from that tag, never from this branch.

This branch (post-study) keeps only S2 (`runRedstoneTests`) and S4 (`talkGameState`); talk output is
always schema-constrained.
- Bench v2 is in `builder/bench/`, documented in `benchmark/README.md`:
  - harness: `/aibuild bench setstart|check|run|status|stop` (ops only); experiments `v2-build`
    (full / no-test / no-context) and `v2-talk` (context-on / context-off). Switches are set in memory via
    `AIBuilderConfig.setOverride`, never written to aibuilder.json
  - CSV run logger: `benchmark/data/<experiment>.csv` (planner, route, plan, build and timing columns),
    computed plans in `benchmark/data/plans/`
  - latency, model and tokens for every call: `run/logs/aibuilder/calls.csv` and `## metrics` in each .md log
  - seed: config `seed` (-1 = not sent); the harness uses 1000 + repeat (model and generator)
- Still to add: fixed camera positions for screenshots, `benchmark/analyze.py`. The team writes
  `benchmark/tasks.json` and `benchmark/utterances.csv`; the `.example` files only show the format.
- `/run-benchmark` runs and summarises a condition. Never invent or estimate results. Fidelity and
  functional checks are human-rated.

## Housekeeping
- Keep the project root clean. Non-build files go in `misc/` (index: `misc/README.md`).
- `misc/updates/jen-flying-1.zip` is the flying update. It is applied if `AIBuilderConfig.java` contains
  `flyWhileBuilding`.
- The project is on Windows. Claude Code's shell is Git Bash, so use `./gradlew.bat` and forward slashes.
