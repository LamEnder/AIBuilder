---
name: run-benchmark
description: Run one condition of the Jen research benchmark (Exp. 1, 2, 3a or 3b) against LM Studio, check the run records, and summarise them into the proposal's metrics. Use when the user asks to run, pilot or analyse the benchmark.
argument-hint: <exp1|exp2|exp3a|exp3b> <condition> [model] [repeats]
disable-model-invocation: true
---

# Run a benchmark condition

Arguments: `$ARGUMENTS`. The format is `<experiment> <condition> [model] [repeats]`. If any are
missing, ask once. The default repeats is 3, or 2 if the team reduced them; see "Reducing repeats".

The study design comes from the revised proposal, `misc/research/Research_Proposal_Cognitive_NPCs_Minecraft_revised.pdf`:
Table IV (experiments), Table V (run record) and Table VI (metrics). If this file and the proposal
disagree, the proposal wins. Tell the user about the mismatch.

## Hard rules
- **Never invent, estimate or fill in results.** Report a missing number as missing. Specification
  fidelity and the redstone functional check are rated by people. Leave them empty until the team fills
  them in.
- **Don't change Jen's behaviour** once data collection has started. Only measurement code may change.
  If a fix to behaviour seems necessary, stop and ask. Changing it would invalidate earlier runs.
- **Leave the user's settings alone.** Run conditions through the harness's own config. If the harness
  has to change `run/config/aibuilder/aibuilder.json`, back it up first, restore it afterwards and say so.

## 1. Check the harness exists
The proposal schedules these as Week 1–2 additions. Look for each:
- `benchmark/tasks.json`: the 30 build prompts (10 simple, 10 compound, 10 redstone), each with
  `task_id`, `tier`, `prompt`, the reference-specification features, and for redstone the functional spec.
- `benchmark/utterances.csv`: the 80 labeled utterances for Exp. 3a/3b, with the label among Jen's 8
  actions (none, follow, stay, come, stop, undo, build, edit).
- A harness entry point that runs tasks unattended, documented in `benchmark/README.md`.
- A CSV run logger that writes the Table V fields.
- Logging of latency, model name and tokens for every call. A fixed `seed` sent with each request.
- Config flags for S4 (game-state context on/off) and S5 (JSON-schema output on/off).

If anything is missing, **stop**. List what is missing and offer to build it. Do not run a partial
benchmark and present it as data. A clearly labelled pilot is fine if the user asks for one.

## 2. Check the model server
- `curl -s http://127.0.0.1:1234/v1/models` must list the requested model.
- The study uses two 7–9B models on one GPU. Swapping between them is slow, so run every condition for
  one model before switching to the other.
- If LM Studio isn't reachable, stop and say so. Don't count runs that fail because the server is down
  (see step 4).

## 3. Map the condition to settings
| Experiment | Condition | S1 `maxRepairAttempts` | S2 `runRedstoneTests` | S3 `libraryExamples` | S4 context | S5 schema |
|------------|-----------|---|---|---|---|---|
| exp1 (20 structure prompts: simple + compound) | `full` | 2 | n/a | 2 | n/a | n/a |
| exp1 | `no-repair` | 0 | n/a | 2 | n/a | n/a |
| exp2 (10 redstone prompts) | `full` | 2 | true | 2 | n/a | n/a |
| exp2 | `no-test` | 2 | false | 2 | n/a | n/a |
| exp2 | `no-library` | 2 | true | 0 | n/a | n/a |
| exp2 | `bare` | 0 | false | 0 | n/a | n/a |
| exp3a (80 utterances) | `context-on` / `context-off` | n/a | n/a | n/a | on / off | off |
| exp3b (40 utterances, one model) | `schema` / `prompt-only` | n/a | n/a | n/a | on | on / off |

Use the flag names the harness actually defines for S4 and S5. Confirm the active settings in the log of
the first run before letting the rest go.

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
- Redstone runs have `self_tests_passed` filled. `functional_pass` stays empty until the team's manual
  check.
- Screenshots exist from the fixed camera positions, named so raters can't tell the condition or model
  (blind rating).

## 6. Summarise
For each experiment, model and condition, compute the Table VI metrics. The unit of analysis is the
**task**: average each task over its repeats first, then across tasks.

| Metric | From | Experiments |
|--------|------|-------------|
| First-pass validity | `first_pass_valid` | 1, 2 |
| Final validity | `final_valid` | 1, 2 |
| Repair rounds; repair success given an invalid first plan | `repair_rounds`, `first_pass_valid`, `final_valid` | 1, 2 |
| Build completion | `build_completed` | 1, 2 |
| Specification fidelity | `fidelity_score` (human-rated; may be empty) | 1, 2 |
| Functional correctness | `functional_pass` (human-checked; may be empty) | 2 |
| Self-test agreement; false-pass rate | `self_tests_passed` vs `functional_pass` | 2 |
| Action accuracy, macro-F1 | `action_pred` vs `action_true` | 3a, 3b |
| Format validity; fallback rate (replies replaced by `none`) | `format_valid` | 3a, 3b |
| Latency, median and IQR | `latency_s` | all |

Also count `error_types` (for example unknown block, invalid state, missing support, palette error,
truncated JSON, wrong action). These feed the error taxonomy.

Run significance tests only when **every condition of that experiment** is complete for both models.
Use the proposal's tests:
- two conditions: Wilcoxon signed-rank over tasks
- Exp. 2: Friedman, then pairwise Wilcoxon with Holm correction
- Exp. 3b: McNemar on the majority outcome per utterance

Report 95% bootstrap confidence intervals and α = 0.05. Keep the analysis in `benchmark/analyze.py`
so it can be rerun. Create the file if it doesn't exist.

## 7. Report
Write `benchmark/results/<experiment>/<YYYY-MM-DD>-<model>-<condition>.md`. Include:
- the settings used
- run counts, failures and flagged runs
- the metrics table, with "not yet rated" where human ratings are missing
- the top error types
- anything unusual in the logs

Tell the user where the file is, the 2–3 numbers that matter, and which conditions remain.

## Reducing repeats
If time runs out, the proposal says to cut repeats from 3 to 2 **for every condition equally**, never to
drop a condition. Before reducing, check which conditions already have 3 repeats and tell the user what
the change means.
