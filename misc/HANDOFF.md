# AIBuilder handoff (9 Nov 2026)

Summary of a long Claude chat (Oct–Nov 2026) that built most of this project, so later sessions don't need it.

## How work is split from now on
- **Code:** Claude Code, run in the project folder. It reads `CLAUDE.md` (project rules), the hooks in
  `.claude/` (block edits to MCreator files, compile after Java changes) and the `/run-benchmark` skill.
- **Course documents** (proposal, deck, script): chats in the Claude project "MinecraftBuilder Bot".
- `claude/aibuilder-architecture.md` in that project is the user manual as of 14 Oct. It predates
  LM Studio as the default, flying, the slim model and the research setup. This note supersedes it
  where they differ.

## Done in Claude Code on 9 Nov (see `git log`)
1. Git for the project, with a `.gitignore` for MCreator and Gradle, and a first commit (`f058f8a`).
2. `misc/updates/jen-flying-1.zip` applied and compiled (`4f1e866`). Its `AIBUILDER.md` replaced
   `misc/docs/AIBUILDER.md`.
3. Week 1 measurement code from proposal section 3.3.8 (`553ed88`), in `builder/bench/`, documented in
   `benchmark/README.md`:
   - the benchmark harness, `/aibuild bench setstart|check|run|status|stop`
   - a CSV run logger with the Table V fields, `benchmark/data/<experiment>.csv`
   - latency, model and tokens for every call, `run/logs/aibuilder/calls.csv`
   - a fixed seed, config `seed` (the harness uses 1000 + repeat)
   - logging of the remaining errors when repair runs out
   - the S4 (`talkGameState`) and S5 (`talkSchemaOutput`) switches

   It compiles and its parsing logic passed offline checks, but it has not been run in game or against
   LM Studio yet. Still missing: fixed camera positions for screenshots, `benchmark/analyze.py`, and the
   team's `benchmark/tasks.json` and `benchmark/utterances.csv`. `benchmark/` sits in the project root
   because the `/run-benchmark` skill expects it there.

## Open items, most important first
1. **Schedule.** The proposal's timeline runs 19 Oct–6 Dec, and data collection was meant to end in
   Week 4 (9–15 Nov). The measurement code was only built on 9 Nov.
   - Decide whether to cut repeats from 3 to 2 for every condition (the proposal allows this) or move
     the timeline.
   - Consider telling the instructor.
   - Before data collection: write the 30 tasks and 80 labelled utterances, then run a short pilot
     (e.g. `/aibuild bench run exp1 full 1`) to check that LM Studio accepts the seed and the JSON
     schema and that the CSV rows look right.
2. **The exported mod can't reach LM Studio.** Undiagnosed.
   - Likely cause: in a normal install the config is created with defaults: `baseUrl`
     `http://localhost:1234/v1` and an empty `model`. On Windows, Java may try `localhost` over IPv6
     while LM Studio listens on IPv4 only.
   - Workaround: set `baseUrl` to `http://127.0.0.1:1234/v1` and `model` to `qwen/qwen3.5-9b` in that
     install's `config/aibuilder/aibuilder.json`, then run `/aibuild reload`.
   - Proper fix (not done): change the default in `AIBuilderConfig.java` to `127.0.0.1`.
   - To confirm the cause, get Jen's error from chat or the end of `logs/latest.log` from that install.
     The user declined folder access to `.minecraft` and Prism Launcher, so ask them to paste the log.
3. **Test in game** (nothing below has been run in game, only compiled):
   - Flying while building. Settings: `flyWhileBuilding`, `flySpeed`, `phaseWhenStuck`.
   - The slim (Alex) model, `builder/client/JenSlimRenderer`. A held block may sit about 0.5 px off her hand.
   - The benchmark harness and the S4/S5 switches (see "Done" above).
4. **Tidy before sharing the mod.** All of these are changed in MCreator's workspace settings, not in code:
   - the mod file is named `modid-1.0.jar`
   - the author shows as "MCreator" and the website as mcreator.net
   - an unused texture, `alex-slim-arms-planetminecraft-com-19743184.png`, is packed into the mod file
5. **Course documents.**
   - The Gantt row in the revised proposal mentions only the S4 flag, not S5. This is in the tracked
     .docx, the clean .docx and the PDF.
   - The 26-slide deck and its script run about 25 minutes. The user asked for about 15 earlier. If the
     slot is 15 minutes, trim both together; the easiest cuts are the literature review (slides 11–14)
     and merging slides 18–19.
   - `..._10min.pptx` is an older 15-slide version.

## Decisions already made (don't revisit without asking)
- **Model:** one LM Studio model on the GPU serves both talk and building: `qwen/qwen3.5-9b` at
  `127.0.0.1:1234`. Not CPU, and no separate talk model.
- **Talk:** the reply is `{reply, action}`, and the action is one of none, follow, stay, come, stop, undo,
  build or edit. The earlier custom JSON request format was reverted.
- **One Jen per world:** `singleJen`, kept by `JenRegistry`. Extra spawn eggs bring the existing Jen
  to you instead.
- **No edits to MCreator-generated files.** Behaviour changes go through `AIBuilderEvents`, or through a
  renderer registered at `EventPriority.LOWEST`, as `JenSlimRenderer` does.
- **Research design:**
  - two 7–9B models served from one GPU, with no fine-tuning
  - switches S1 (repair), S2 (redstone tests), S3 (library examples), S4 (context) and S5 (schema)
  - 30 team-written tasks and 80 labelled utterances
  - after data collection starts, only measurement code may change
- **Remote tools can't write into `.claude/`,** so setup files are delivered in `misc/claude-setup/`
  and the user moves them into place.

## Things not to do
- Don't overwrite the user's `run/config/aibuilder/aibuilder.json`. That happened once. Change single
  keys only, after asking.
- Don't ask again for access to the Downloads folder, or to the `.minecraft` and Prism Launcher folders.
  The user declined.
- Don't add files to the project root. Non-build files go in `misc/`, listed in `misc/README.md`.

## Where things are
- Code: `src/main/java/net/mcreator/aibuilder/builder/`. The code map is in `CLAUDE.md`.
- Dev settings and logs: `run/config/aibuilder/` and `run/logs/` (`aibuilder/*.md` has every model
  request and answer).
- Course files: `misc/research/` (proposal tracked and clean .docx and .pdf, the 26-slide deck, the
  10-minute deck, the script).
- Manual: `misc/docs/AIBUILDER.md` (includes the flying options).
- Benchmark: `benchmark/` (tasks, utterances, start position, run records; see its README).
- Docs artifact "Jen AI Builder: How It Works" (builder basics, no redstone):
  https://claude.ai/code/artifact/838cf5b9-40e8-4a1a-a0c6-19e6f3e11282
