---
name: run-benchmark
description: Run one condition of the Jen benchmark (bench v2: v2-build or v2-talk) against LM Studio, check the run records, and summarise them. Use when the user asks to run, pilot or analyse the benchmark.
argument-hint: <v2-build|v2-talk> <condition> [model] [repeats]
disable-model-invocation: true
---

# Run a benchmark condition

Arguments: `$ARGUMENTS`. The format is `<experiment> <condition> [model] [repeats]`. If any are
missing, ask once. The default repeats is 3, or 2 if the team reduced them; see "Reducing repeats".

**Bench v2** (6 Dec 2026) measures the planner pipeline: one planner call (reply + spec), then a library
design, the redstone compiler or the voxel generator. No model writes blocks. The study's experiments
(exp1–exp3b, switches S1/S3/S5, Table V) belong to the old pipeline and live on the git tag `study-v1`;
to rerun or analyse those, check out that tag and use its copy of this skill. `benchmark/README.md` is the
reference for the v2 columns; if this file and the README disagree, the README wins. Tell the user.

## Hard rules
- **Never invent, estimate or fill in results.** Report a missing number as missing. Specification
  fidelity and the redstone functional check are rated by people. Leave them empty until the team fills
  them in.
- **Don't change Jen's behaviour** once data collection has started. Only measurement code may change.
  If a fix to behaviour seems necessary, stop and ask. Changing it would invalidate earlier runs.
- **Leave the user's settings alone.** Run conditions through the harness's own config. If the harness
  has to change `run/config/aibuilder/aibuilder.json`, back it up first, restore it afterwards and say so.

## 1. Check the harness exists
- `benchmark/tasks.json` (build prompts with `task_id`, `tier`, `prompt`) and `benchmark/utterances.csv`
  (labelled utterances). `/aibuild bench check` lists what it found.
- The voxel generator is installed in `run/config/aibuilder/generator/`. Without it ordinary buildings
  end with route `no_generator`, which is not a useful measurement.

If anything is missing, **stop**. List what is missing and offer to build it. Do not run a partial
benchmark and present it as data. A clearly labelled pilot is fine if the user asks for one.

## 2. Check the model server
- `curl -s http://127.0.0.1:1234/v1/models` must list the requested model.
- The planner is `qwen/qwen3.5-9b` unless the user says otherwise. If several models are compared, run
  every condition for one model before switching (swapping is slow).
- If LM Studio isn't reachable, stop and say so. Don't count runs that fail because the server is down
  (see step 4).

## 3. Map the condition to settings
| Experiment | Condition | S2 `runRedstoneTests` | S4 `talkGameState` |
|------------|-----------|---|---|
| v2-build (all tasks) | `full` | true | true |
| v2-build | `no-test` | false | true |
| v2-build | `no-context` | true | false |
| v2-talk (all utterances) | `context-on` / `context-off` | n/a | true / false |

The harness sets these in memory. Confirm the active settings in the first run's log before letting the
rest go.

## 4. Run
- Start the harness as `benchmark/README.md` describes. Runs are long, so run them in the background and
  check progress from the CSV.
- Give each run a `run_id` and record `experiment, task_id, tier, model, condition, repeat, seed`.
- Data quality rules (proposal 3.2.3):
  - A timeout or empty answer is a **failure of the run**. Record it with its own error type and never
    delete it.
  - An infrastructure failure (server crash, lost connection) is **flagged and repeated once**. Flagged
    runs are excluded from the analysis but listed in the report.
  - Keep latency outliers.

## 5. Check integrity
- Every `run_id` has exactly one CSV row and a complete log in `run/logs/aibuilder/`.
- The expected count is tasks × repeats for this model and condition. Report any gaps.
- Runs with route `redstone` have `self_tests_passed` filled (unless the condition is `no-test`). `functional_pass` stays empty until the team's manual
  check.
- Screenshots exist from the fixed camera positions, named so raters can't tell the condition or model
  (blind rating).

## 6. Summarise
For each experiment, model and condition, compute these metrics. The unit of analysis is the **task**
(or utterance): average each over its repeats first, then across items.

| Metric | From | Experiment |
|--------|------|------------|
| Planner validity | `planner_valid` | both |
| Action accuracy, macro-F1 | `action_pred` vs `action_true` | both (build runs: should be `build`) |
| Spec rate | `spec_present` | v2-build |
| Route distribution | `route` | v2-build |
| Plan validity (computed plans) | `plan_valid` | v2-build |
| Build completion | `build_completed` | v2-build |
| Specification fidelity | `fidelity_score` (human-rated; may be empty) | v2-build |
| Functional correctness; self-test agreement | `functional_pass`, `self_tests_passed` | v2-build, redstone |
| Wait after the prompt, median and IQR | `time_to_build_s`; also `planner_latency_s`, `generate_s` | v2-build |
| Latency, median and IQR | `planner_latency_s` | v2-talk |

Also count `error_types` and `failure`. The planner latency must not dominate the wait after a prompt:
report its share of `time_to_build_s`.

Run significance tests only when **every condition of that experiment** is complete. Two paired
conditions: Wilcoxon signed-rank over tasks (McNemar for binary outcomes per item). Report 95% bootstrap
confidence intervals and α = 0.05. Keep the analysis in `benchmark/analyze.py` so it can be rerun. Create
the file if it doesn't exist.

## 7. Report
Write `benchmark/results/<experiment>/<YYYY-MM-DD>-<model>-<condition>.md`. Include:
- the settings used
- run counts, failures and flagged runs
- the metrics table, with "not yet rated" where human ratings are missing
- the top error types
- anything unusual in the logs

Tell the user where the file is, the 2–3 numbers that matter, and which conditions remain.

## Reducing repeats
If time runs out, cut repeats from 3 to 2 **for every condition equally**, never drop a condition. Before reducing, check which conditions already have 3 repeats and tell the user what
the change means.
