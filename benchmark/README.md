# Benchmark harness (bench v2)

Runs one condition of one experiment inside the game, unattended, and writes one CSV row per run.

**Bench v2 measures the planner pipeline** (post-study, 6 Dec 2026): one planner call (the 9B talk model,
schema-constrained, reply + spec), then a saved library design, the redstone compiler or the voxel
generator. No model writes blocks any more, so there is no repair loop and no library-examples switch.
The study's experiments (exp1–exp3b with switches S1, S3, S5 and the Table V columns) need the old
pipeline: they are kept on the git tag `study-v1`, together with the data in `data/exp*.csv`.

## Files in this folder
| File | Who writes it | What it is |
|------|---------------|------------|
| `tasks.json` | the team | The build prompts (tiers `simple`, `compound`, `redstone`). Format: `tasks.example.json`. |
| `utterances.csv` | the team | Labelled utterances. `label` must be one of `none, follow, stay, come, stop, undo, build, edit`. The `exp3b` column is ignored by v2. Format: `utterances.example.csv`. |
| `data/start.json` | `/aibuild bench setstart` | The fixed start position and facing for every build run. |
| `data/<experiment>.csv` | the harness | Run records, one row per run. |
| `data/plans/<run_id>.json` | the harness | The computed plan of each build run, so it can be rebuilt without the model. |

The example files are only there to show the format. They are not the benchmark.

The mod finds this folder as `<game dir>/benchmark`, or the `benchmark` folder next to the game dir (in the
dev setup that is this folder, next to `run/`), or else `config/aibuilder/benchmark`.

## Running a condition
1. Start LM Studio with the model loaded (`curl http://127.0.0.1:1234/v1/models`).
2. Make sure the voxel generator is installed (`run/config/aibuilder/generator/`); without it ordinary
   buildings end with route `no_generator`.
3. `./gradlew.bat runClient`, open the superflat test world, make sure Jen is next to you and works for you.
4. Stand on the start spot, face the build direction, `/aibuild bench setstart` (once; it is saved).
5. `/aibuild bench check` shows what the harness found: tasks per tier, utterances per label, start, model.
6. `/aibuild bench run <experiment> <condition> [repeats] [model]`, for example
   `/aibuild bench run v2-build full 3`.
7. `/aibuild bench status` shows progress. `/aibuild bench stop` stops after the current run.

Starting the same experiment, condition and model again **resumes**: runs already in the CSV (not flagged)
are skipped. All commands need operator rights.

| Experiment | Items | Conditions |
|------------|-------|------------|
| `v2-build` | all tasks | `full` (S2 on, S4 on), `no-test` (S2 off), `no-context` (S4 off) |
| `v2-talk` | all utterances | `context-on`, `context-off` (S4) |

S2 = `runRedstoneTests` (in-world truth-table tests of compiled circuits), S4 = `talkGameState`
(game-state note in the planner/talk prompt).

## What the harness does per run
- Sets the condition's switches, and the seed, **in memory only**. `aibuilder.json` is never written; all
  other settings come from it. The `model` argument overrides `model` for this benchmark only.
- Seed = 1000 + repeat, so repeat *r* has the same seed under every condition (paired comparison). The
  seed goes to the model and to the voxel generator.
- Order: all task × repeat pairs, shuffled with a fixed seed (recorded as `order_index`).
- Build runs: teleports the player to the start, calls Jen over, sends the prompt like `/aibuild <prompt>`
  (one isolated planner turn: no chat history, no events, never a clarifying question), waits until Jen is idle again (limit 30 min,
  then `run_timeout`), writes the row, saves the plan, and undoes only what this run built.
- Utterance runs: sends the utterance straight to the talk manager with an empty chat history. Jen does
  not speak or act. The live game state is used when S4 is on.
- Infrastructure failures (server down, connection refused, HTTP 5xx, no model loaded) are written with
  `flagged = 1` and the run is repeated once. A model timeout (`timeout`) or an empty answer
  (`empty_answer`) is a failure of the run and is kept.

## Run record columns (`data/<experiment>.csv`)
`run_id, experiment, task_id, tier, model, condition, repeat, seed`, then:

- Planner call: `planner_valid` (the answer is a JSON object with a string `reply` and an `action` that
  is exactly one of the actions), `action_pred`, `action_true` (`build` for build runs, the label for
  utterances), `action_lenient` (what Jen's forgiving parser would do; utterances), `spec_present`,
  `spec_json`.
- `route`: where the request went: `library`, `redstone`, `redstone_refused`, `generator`,
  `no_generator`, `unsupported`, `no_spec` (action build, but no spec and nothing to read one from), `no_build` (the planner
  answered with another action),
  and for big builds `composed`, `compose_refused` (the layout did not resolve) or `layout_failed` (the layout call
  failed). Edits: `edit_style`, `edit_shape`, `edit_parts` (part edit of a composed build), `edit_nothing`,
  `edit_refused`, `edit_failed`. A route starting with `spec_from_prompt/` (e.g. `spec_from_prompt/generator`): the planner
  answered build without a spec, so Java read one from its prompt (`spec_present` stays 0).
- Computed plan and build: `plan_valid` (the computed plan passed validation; empty if no plan was made),
  `problems`, `error_types` (`category:count;...`: `format_invalid`, `unknown_block`, `invalid_state`,
  `missing_support`, `size_limit`, `op_error`, `test_spec_error`, `test_failed`, `other`; for utterances
  also `wrong_action`), `build_completed`, `blocks_placed`, `self_tests_passed` (`_count`, `_total`; only
  when tests ran).
- `functional_pass` and `fidelity_score` are **left empty**. The team fills them in by hand.
- Time: `planner_latency_s` (the planner call), `generate_s` (generator or compiler), `time_to_build_s`
  (run start → first block placed: the wait after the prompt), `latency_s` (sum of all model calls),
  `wall_s` (whole run including building and testing). `tokens_in` / `tokens_out`, `calls`.
- `model` is the model the server reported; `model_requested` what was asked for.
- `failure`: `timeout`, `empty_answer`, `context_overflow`, `infrastructure`, `model_error`,
  `run_timeout` or `harness`.
- `plan_file`, `log_files` (the run's model logs in `run/logs/aibuilder/`), `started_at`.

## Logging of every model call (also outside the benchmark)
- `run/logs/aibuilder/calls.csv`: one row per call with kind (talk, spec_edit, layout, compact), run tag,
  requested and reported model, status, latency in ms, prompt and completion tokens, finish reason, seed,
  log file.
- Each `run/logs/aibuilder/*.md` log ends with a `## metrics` section with the same values.

## Not done yet
- Fixed camera positions and screenshots for blind rating.
- `analyze.py` (the `/run-benchmark` skill creates it when results are summarised).
- Each build starts at the same spot and the previous build is undone, but the world is not a fresh copy.
