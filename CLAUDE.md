# AIBuilder: Jen, the AI builder bot

A NeoForge mod made from an MCreator workspace. Jen is an NPC that turns plain-language requests into
JSON build plans using a local model served by LM Studio, checks them, places them block by block,
and tests redstone builds in the world. It is also the system under test for a research study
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
- Custom Gradle code goes in `mcreator.gradle`, which `build.gradle` applies. Never put it in `build.gradle`.
- The Jen skin is named in two places: `elements/Jen.mod.json` (MCreator) and `JenSlimRenderer.TEXTURE`.
  If it changes in one place, change the other too.
- If the user unlocks the Jen element's code, compare the generated files with what we expect before
  doing anything else.

## Code map (`builder/`)
Request → `SystemPrompt` + library examples → `llm/LlmClient` (OpenAI-compatible) → `plan/PlanParser`
→ `plan/PlanValidator` (support checks) → repair loop (`maxRepairAttempts`) → `plan/PlanTransform`
(rotation) → `BuildJob` (phase order, undo, neighbour-shape updates) → `goals/JenBuildGoal` (places
blocks; flies if the flying update is applied) → `RedstoneTester` → repair on failure.
- `BuilderManager`: per-Jen session state and orchestration.
- `AIBuilderCommands`: `/aibuild`.
- `AIBuilderConfig`: JSON config.
- `JenRegistry`: one Jen per world (SavedData).
- `talk/`: chat replies as `{reply, action}`. Sends the last 12 messages and a game-state note.
- Offline fallback: `llm/ModelStatus` checks `GET /models` every `modelCheckSeconds` and is updated by every
  real call; while OFFLINE (`fallbackActive()`, never during a benchmark or `DistillGenerator` run) requests
  get quick answers and `goals/JenIdleGoal` runs (stay near owner, look at players, tidy items, torches).
- `library/`: schematic import (.litematic, .schem v1–3, legacy .schematic, .nbt), the teach-by-demonstration
  recorder and training JSONL. `train/VoxelExporter` writes voxel samples (`/aibuild train voxels`, format in AIBUILDER.md). `LibraryWatcher` imports designs dropped into `library/` (every 5 s, once the file
  stops changing) and writes a `.meta.json` (description, tags, `rotate` from the door side) when none exists.
  Schematic imports drop air and sit on y = 0 (`Entry.trimAir`).

- `gen/` (post-study): `VoxelGenerator` runs the trained voxel model (ONNX Runtime, files in `config/aibuilder/generator/`),
  `VoxelDecoder` maps slots to blocks with a style palette, `GeneratedBuild` makes plan JSON with a `generate` op (talk specs,
  `/aibuild generate`). ONNX Runtime is added in `mcreator.gradle` (jarJar). After changing `mcreator.gradle`, delete
  `.gradle/configuration-cache/`: the configuration cache does not notice changes to that file.
- `redstone/` (post-study): the redstone compiler (`misc/docs/REDSTONE.md`). `LogicSpec` parses lever-to-lamp logic,
  `LogicCompiler` turns it into torch-NOR gates with truth-table tests, `WiringRouter` lays wire on one layer. No model;
  `/aibuild redstone`. Circuits that need a wire crossing are refused for now.

Plan frame: +x east, +z south, the front faces south. Plan ops are `fill`, `hollow`, `walls`, `set`,
`blocks`, `layers`, `module` and `generate`, plus `tests` for redstone.

## Runtime files (dev run, under `run/`)
- `run/config/aibuilder/aibuilder.json` holds the user's own settings: `baseUrl` `http://127.0.0.1:1234/v1`,
  `model` `qwen/qwen3.5-9b`. Never rewrite this file. Change single keys only after asking, and back it up
  first. A hook asks the user before edits.
- `system_prompt.md` and `talk_prompt.md` sit in the same folder. They are written from the Java defaults
  on first run, and after that the .md file wins. Changing `SystemPrompt.java` alone does not change an
  existing install.
- `library/` holds designs and `training/` holds JSONL datasets.
- Logs: `run/logs/latest.log` (game) and `run/logs/aibuilder/*.md` (every model request and answer).
  Read these before guessing at a bug.
- An exported mod in a normal install uses `.minecraft/config/aibuilder/` with default values. The
  default `baseUrl` is `localhost`, which can fail on Windows (IPv6). Use `127.0.0.1`.

## LM Studio
- OpenAI-compatible server at `http://127.0.0.1:1234/v1`. Check it with `curl http://127.0.0.1:1234/v1/models`.
- One model on the GPU serves both talk and building.
- It rejects `response_format: json_object`, so `jsonMode` stays false. It supports JSON-schema output
  (needed for S5).

## Research study (course: Applied Research Methodology)
The proposal, deck and script are in `misc/research/`. The revised clean .docx/.pdf is the source of
truth. Experimental switches:

| Switch | What it does | Config |
|--------|--------------|--------|
| S1 | repair loop | `maxRepairAttempts`: 2 = on, 0 = off |
| S2 | in-world redstone tests | `runRedstoneTests` |
| S3 | library examples | `libraryExamples`: 2 = on, 0 = off |
| S4 | game-state context in talk | `talkGameState` (default true) |
| S5 | JSON-schema-constrained talk output | `talkSchemaOutput` (default false) |

- Measurement code (Week 1) is in `builder/bench/`, documented in `benchmark/README.md`:
  - harness: `/aibuild bench setstart|check|run|status|stop` (ops only); switches are set in memory via
    `AIBuilderConfig.setOverride`, never written to aibuilder.json
  - CSV run logger: `benchmark/data/<experiment>.csv` (Table V fields), final plans in `benchmark/data/plans/`
  - latency, model and tokens for every call: `run/logs/aibuilder/calls.csv` and `## metrics` in each .md log
  - seed: config `seed` (-1 = not sent); the harness uses 1000 + repeat
  - remaining errors when repair runs out: `latest.log` and the `remaining_errors` column
- Still to add: fixed camera positions for screenshots, `benchmark/analyze.py`. The team writes
  `benchmark/tasks.json` and `benchmark/utterances.csv`; the `.example` files only show the format.
- Once data collection starts, the version is frozen: only measurement code may change, never Jen's
  behaviour.
- `/run-benchmark` runs and summarises a condition. Never invent or estimate results. Fidelity and
  functional checks are human-rated.

## Housekeeping
- Keep the project root clean. Non-build files go in `misc/` (index: `misc/README.md`).
- `misc/updates/jen-flying-1.zip` is the flying update. It is applied if `AIBuilderConfig.java` contains
  `flyWhileBuilding`.
- The project is on Windows. Claude Code's shell is Git Bash, so use `./gradlew.bat` and forward slashes.
