# Benchmark harness

Measurement code from section 3.3.8 of the revised proposal. It runs one condition of one experiment
(Table IV) inside the game, unattended, and writes one CSV row per run with the Table V fields.

## Files in this folder
| File | Who writes it | What it is |
|------|---------------|------------|
| `tasks.json` | the team | The 30 build prompts (10 `simple`, 10 `compound`, 10 `redstone`). Format: `tasks.example.json`. |
| `utterances.csv` | the team | The 80 labelled utterances. `label` must be one of `none, follow, stay, come, stop, undo, build, edit`. Put `1` in `exp3b` for the 40 used in Exp. 3b. Format: `utterances.example.csv`. |
| `data/start.json` | `/aibuild bench setstart` | The fixed start position and facing for every build run. |
| `data/<experiment>.csv` | the harness | Run records, one row per run. |
| `data/plans/<run_id>.json` | the harness | The final valid plan of each build run, so it can be rebuilt without the model. |

The example files are only there to show the format. They are not the benchmark.

The mod finds this folder as `<game dir>/benchmark`, or the `benchmark` folder next to the game dir (in the
dev setup that is this folder, next to `run/`), or else `config/aibuilder/benchmark`.

## Running a condition
1. Start LM Studio with the model loaded (`curl http://127.0.0.1:1234/v1/models`).
2. `./gradlew.bat runClient`, open the superflat test world, make sure Jen is next to you and works for you.
3. Stand on the start spot, face the build direction, `/aibuild bench setstart` (once; it is saved).
4. `/aibuild bench check` shows what the harness found: tasks per tier, utterances per label, start, model.
5. `/aibuild bench run <experiment> <condition> [repeats] [model]`, for example
   `/aibuild bench run exp1 full 3` or `/aibuild bench run exp2 bare 3 qwen2.5-7b-instruct`.
6. `/aibuild bench status` shows progress. `/aibuild bench stop` stops after the current run.

Starting the same experiment, condition and model again **resumes**: runs already in the CSV (not flagged)
are skipped. All commands need operator rights.

| Experiment | Items | Conditions |
|------------|-------|------------|
| `exp1` | tasks with tier `simple` and `compound` | `full` (S1=2), `no-repair` (S1=0) |
| `exp2` | tasks with tier `redstone` | `full`, `no-test` (S2 off), `no-library` (S3=0), `bare` (S1=0, S2 off, S3=0) |
| `exp3a` | all utterances | `context-on`, `context-off` (S4) |
| `exp3b` | utterances with `exp3b` = 1 | `schema`, `prompt-only` (S5; S4 on) |

## What the harness does per run
- Sets the condition's switches, and the seed, **in memory only**. `aibuilder.json` is never written; all
  other settings come from it. The `model` argument overrides `model` for this benchmark only.
- Seed = 1000 + repeat, so repeat *r* has the same seed under every condition (paired comparison).
- Order: all task × repeat pairs, shuffled with a fixed seed (recorded as `order_index`).
- Build runs: teleports the player to the start, calls Jen over, sends the prompt like `/aibuild <prompt>`,
  waits until Jen is idle again (limit 30 min, then `run_timeout`), writes the row, saves the final plan,
  and undoes only what this run built.
- Utterance runs: sends the utterance straight to the talk manager with an empty chat history. Jen does
  not speak or act. The live game state is used when S4 is on.
- Infrastructure failures (server down, connection refused, HTTP 5xx, no model loaded) are written with
  `flagged = 1` and the run is repeated once. A model timeout (`timeout`) or an empty answer
  (`empty_answer`) is a failure of the run and is kept (proposal 3.2.3).

## Run record columns (`data/<experiment>.csv`)
Table V fields: `run_id, experiment, task_id, tier, model, condition, repeat, seed, first_pass_valid,
final_valid, repair_rounds, error_types, build_completed, blocks_placed, self_tests_passed, functional_pass,
fidelity_score, action_pred, action_true, format_valid, latency_s, tokens_in, tokens_out`.

- `functional_pass` and `fidelity_score` are **left empty**. The team fills them in by hand.
- `model` is the model the server reported; `model_requested` what was asked for.
- `repair_rounds` counts repairs after failed validation; `test_repair_rounds` repairs after failed
  redstone tests.
- `first_pass_valid` / `final_valid`: the first and the last plan passed validation (empty if no plan
  came back at all).
- `error_types`: `category:count;...` over all plans of the run. Categories: `truncated_json`,
  `malformed_json`, `unknown_block`, `invalid_state`, `palette_error`, `missing_support`, `size_limit`,
  `op_error`, `test_spec_error`, `test_failed`, `other`; for utterances `format_invalid`, `wrong_action`.
- `latency_s`: sum of the model-call times of the run (request sent → full answer), so Jen's building
  time is not included. `wall_s` is the whole run including building and testing.
- `tokens_in` / `tokens_out`: summed over the run's calls; empty if the server didn't report usage.
- `self_tests_passed`: the last test report of a redstone run had every test passing (`_count`, `_total`).
- `format_valid` (utterances): the answer contains a JSON object with a string `reply` and an `action`
  that is exactly one of the eight actions. `action_pred` is that action, or `none` when the format is
  invalid. `action_lenient` is what Jen's own (more forgiving) parser would have done.
- `remaining_errors`: the problems left when repair ran out (also in `run/logs/latest.log`).
- `failure`: `timeout`, `empty_answer`, `context_overflow` (the request no longer fit the loaded context
  length; not flagged, since a rerun with the same setting fails the same way), `infrastructure`,
  `model_error`, `run_timeout` or `harness`.
- `log_files`: the run's model logs in `run/logs/aibuilder/` (their names end with the `run_id`).

## Logging of every model call (also outside the benchmark)
- `run/logs/aibuilder/calls.csv`: one row per call with kind (build/talk), run tag, requested and reported
  model, status, latency in ms, prompt and completion tokens, finish reason, seed, log file.
- Each `run/logs/aibuilder/*.md` log ends with a `## metrics` section with the same values.

## Not done yet (Week 1–2 list)
- Fixed camera positions and screenshots for blind rating.
- `analyze.py` (the `/run-benchmark` skill creates it when results are summarised).
- Each build starts at the same spot and the previous build is undone, but the world is not a fresh copy.
  If the team wants a fresh superflat copy per run, that has to be done outside the mod.
