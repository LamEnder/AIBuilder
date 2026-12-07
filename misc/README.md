# misc: files that are not part of the mod build

Moved out of the project root on 21 Oct 2026. Nothing here is needed by MCreator or Gradle to build the mod;
you can open, move or delete any of it safely.

## HANDOFF.md
State of the project on 9 Nov 2026: work in progress, open items, decisions made, things not to do. Read this first in a new session.

## docs/
| File | What it is |
|------|------------|
| AIBUILDER.md | The mod's manual: model setup (`aibuilder.json` options), commands, blueprint library and training data, how the code works, MCreator notes, next-step ideas. |
| ROADMAP.md | Post-study roadmap (20 Nov 2026): voxel generator, distillation export, small talk/planner model, redstone router; survival deferred. Phase A (data export) may start during the study. |
| REDSTONE.md | Phase E design note (5 Dec 2026): redstone is compiled, not generated. Logic spec, torch-NOR gates, placement, wiring router, tests, status of the prototype. |

## eval/  (roadmap Phase D: picking the small talk + planner model; branch `post-study/voxel`)
| File | What it is |
|------|------------|
| planner_utterances.jsonl | 60 labelled utterances: chat (`none`), follow/stay/come/stop/undo, build with expected spec fields (kind, floors, roof, footprint, style, features), redstone builds (`modules`), edits. Not taken from the study's utterances. |
| talk_system.md, talk_schema.json | Jen's exact talk system prompt and reply schema with the `spec` object on. Generated from the mod (`PlannerSpec.writeEvalFiles`); regenerate after changing `talk_prompt.md` or `PlannerSpec`. |
| planner_eval.py | Sends each utterance to LM Studio and scores valid-JSON rate, action accuracy, spec field accuracy and latency. Standard-library Python. `--schema` sends the schema, `--reasoning none` turns off hidden thinking. |
| layout_eval.py, layout_utterances.jsonl | Task C design comparison (6 Dec 2026): how big multi-part builds get their layout (0 = no layout, A = optional in the spec, B = required in the spec, C = footprint over 32 triggers a second call, D = Java decides from size and words, then a second call; F = the same with free anchors only, no templates). 12 big-build utterances with expected template and part changes, plus the 60 above. `--big-only` runs just the 12 big builds. Results in `results/layout_*`. |
| layout_compare.py | Task C item 6: template + anchors (D) against free anchors only (F). Every layout goes through the mod's own resolver (`Layout.writeResolveEval`, run from a small Java main with the mod on the classpath) and is scored on the resolved parts with the `expect` list of layout_utterances.jsonl. Results in `results/layout_compare.csv`. |
| clarify_eval.py, clarify_utterances.jsonl | Task D design comparison: how Jen notices a vague build request (J = Java word match, G = planner lists the given fields, M = model decides with action clarify) and which rule asks (strict per kind, lenient). 10 vague utterances plus the clear build items. Results in `results/clarify_*`. |
| results/ | One JSONL per run plus `summary.csv` (written by the script; never edited by hand). |

## train/voxel/  (roadmap Phase C: the voxel generator, PyTorch, conda env `aibuilder`)
See `train/voxel/README.md`. `fetch_hf.py` (download buildings from Hugging Face), `fetch_craftassist.py` (convert the CraftAssist house dataset), `data.py` (loader for `training/voxels/*.jsonl`), `model.py` (3D VQ-VAE + MaskGIT transformer), `train.py` (`--smoke`, `--estimate`, training), `export_onnx.py` (ONNX export and check; `--install` copies the model to `run/config/aibuilder/generator/` for the mod's `builder/gen/`), `config.json`. `cache/` and `runs/` are local only.

## mcreator-plugin/aibuilder-deps/  (MCreator plugin, 7 Dec 2026)
Defines the external API `aibuilder_onnxruntime` (the ONNX Runtime Gradle block). MCreator rewrites `mcreator.gradle` from the enabled APIs before every Gradle task, so custom Gradle code must live here. Install by copying the folder to `%USERPROFILE%\.mcreator\plugins\`; the API is enabled in `aibuilder.mcreator` (`mcreatorDependencies`).

## updates/  (code update packages, unzip over the project root to apply)
| File | What it is | Status |
|------|------------|--------|
| aibuilder-library-update.zip | 14 Oct: blueprint library, schematic import (.litematic/.schem/.schematic/.nbt), teach-by-demonstration recorder, training-data export, talking via LM Studio. | Already applied (the project's code matches it). Keep as a backup or delete. |
| jen-flying.zip | 21 Oct, first version of "Jen flies while building". Includes a `JenEntity.java` that would overwrite MCreator's regenerated file. | Outdated, do NOT apply. Delete. |
| jen-flying-1.zip | 21 Oct, corrected version of the flying update (`JenBuildGoal`, `AIBuilderConfig`, `AIBuilderEvents`, `AIBUILDER.md`). Touches no MCreator-generated file. | Applied 9 Nov 2026 (its AIBUILDER.md went to `docs/`). Keep as a backup or delete. |

## research/  (Applied Research Methodology course documents)
| File | What it is |
|------|------------|
| Research_Proposal_Cognitive_NPCs_Minecraft_revised_tracked.docx | Revised research proposal with every change shown as tracked changes, so you can review/accept them in Word. |
| Research_Proposal_Cognitive_NPCs_Minecraft_revised_clean.docx | Same revised proposal with all changes accepted (the version to submit). |
| Research_Proposal_Cognitive_NPCs_Minecraft_revised.pdf | PDF of the clean revised proposal for printing (23 pages, US Letter). |
| Research_Proposal_Cognitive_NPCs_Minecraft_revised.pptx | Final 26-slide presentation of the revised proposal, with speaker notes (about 25 min). |
| Research_Proposal_Cognitive_NPCs_Minecraft_10min.pptx | Shorter 10-minute version of the presentation. |
| Presentation_Script_Cognitive_NPCs_Minecraft_revised.docx | Speaking script matching the 26-slide deck: time per slide, on-screen title, what to say. |

## claude-setup/  (Claude Code configuration for this project)
| File | What it is |
|------|------------|
| SETUP.md | How to install: move `dot-claude` to the project root and rename it `.claude`, then the checks to run. |
| dot-claude/settings.json | Two hooks: block edits to MCreator-generated files (and ask before touching your aibuilder.json); compile the Java code whenever Claude finishes a turn that changed it. |
| dot-claude/settings.local.json | Points builds at MCreator's JDK and Gradle cache (personal paths). |
| dot-claude/hooks/*.ps1 | The two hook scripts (PowerShell). |
| dot-claude/skills/run-benchmark/SKILL.md | `/run-benchmark`: runs and summarises one condition of the research benchmark, using the proposal's Tables IV-VI. |

`CLAUDE.md` in the project root is Claude Code's project notes (MCreator rules, build commands, file locations, research switches). Keep it in the root; Claude Code reads it from there.

## Not moved (needed in the root)
`.eclipse/ .gradle/ .mcreator/ build/ elements/ gradle/ run/ src/`, `aibuilder.mcreator`, `build.gradle`, `gradle.properties`,
`gradlew`, `gradlew.bat`, `mcreator.gradle`, `settings.gradle`: the MCreator workspace and Gradle build. `run/` holds the
test world and `run/config/aibuilder/` (your model settings, prompts, blueprint library, training data).
