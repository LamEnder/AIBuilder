# Fix: planner-call state and the missing-spec route (handoff, 7 Dec 2026)

The in-game test of 6 Dec 2026 found two bugs (`misc/eval/results/gen_vs_llm_2026-12-06.md`). Line numbers below are for
`bb010e0` on post-study/voxel; check them again before editing.

## 1. Jen stays IDLE during the planner call

**What happens:**
- `TalkManager.talk(player, message, buildIntent)` (talk/TalkManager.java:79) sends the planner call.
- The call is guarded only by `IN_FLIGHT` (a set of Jen ids, :52, added at :90, removed at :127).
- `Session.state` stays `IDLE` until the reply is routed and `BuilderManager.buildComputed` sets `THINKING`, about 2–4 s later.

**Consequences seen in the test:**
- **Bench v2 stops after one run.** `BenchmarkHarness.waitForBuild` (bench/BenchmarkHarness.java:~304,
  `boolean idle = s.state() == IDLE`) checks 1 s after `requestBuild`. It sees IDLE and records "the request never
  reached the model" (:318). The next run then finds Jen THINKING and `finish(...)` ends the benchmark ("Jen was busy
  (THINKING) at the start of a run").
- **Undo during the call removes the wrong build.** An undo in that window removes the previous build
  (`BuilderManager.undo`, BuilderManager.java:523), and then the new build is placed anyway.
- **Cancel can't stop the call.** `BuilderManager.cancel` (:509) bumps nothing the pending planner reply checks, so the reply still builds.

**Fix:**
- When a planner call with build intent starts, set a busy state: `THINKING`, or a new `PLANNING` state if you want to
  tell them apart in status/logs. Bump `s.generation` and keep the value with the request.
- In the reply handler (the `server.execute` block at TalkManager.java:~126), drop the reply if `s.generation` has
  changed (cancelled or superseded). Clear the state on every exit path:
  - reply with no build
  - "build" routed elsewhere
  - error / `callFailed`
  - timeout
  - Clarify intercept (asking a question should leave Jen IDLE)
- **Undo or cancel while PLANNING:** cancel the pending request (bump the generation, clear `IN_FLIGHT`, reply
  "Okay, never mind"). Do not undo the last build.
- `IN_FLIGHT` can stay as the guard for plain chat turns. The busy state is about builds.
- `BenchmarkHarness.waitForBuild` then works unchanged. The test-only patch in `../AIBuilder-test-v2` (wait for
  `trace.calls > 0` or 120 s) becomes unnecessary.

## 2. `action: build` + `prompt` without `spec` is not built

**What happens:**
- The schema keeps `spec` optional, so the 9B sometimes answers
  `{"reply":"...","action":"build","prompt":"a tall stone watchtower with a glass window and a light inside"}`.
  Seen once in a chat turn; the same words in a bench turn had a spec.
- `TalkManager.perform` (:373, `case "build"`) passes `r.spec() == null` to `BuildRouter.build` (talk/BuildRouter.java:55).
- `BuildRouter.build` then routes `no_spec` and says "I didn't quite get what to build..." (:68–70).

**Fix (in this order, in `BuildRouter.build` before the `spec == null` branch):**
1. If `text` (the planner's prompt) is not blank, build a minimal spec from it:
   - `kind` from known nouns (house, cabin, tower, temple, barn, well, bridge... the same word list as `Layout.isBig` /
     `GeneratedBuild.suitsText`)
   - footprint and floors from numbers in the text, otherwise defaults
   - style from material words (oak / spruce / birch / stone...)
   - redstone words go to the redstone route instead
   
   Then continue with that spec. Alternatives: `GeneratedBuild.fromText(text, seed)` (gen/GeneratedBuild.java:38,
   guarded by `suitsText` :31) as a shortcut for ordinary buildings, or one re-ask for a spec only (a short
   schema-constrained call with `PlannerSpec`). Re-asking costs another ~2.5 s, so prefer the local spec.
2. Only if `text` is blank or nothing can be derived: keep the current "didn't quite get it" reply.
3. Log the route, so `route` in bench v2 shows it:
   - `spec_from_prompt` (or `spec_reasked`)
   - `no_spec` only for the final fallback
   
   Add the new route name to `benchmark/README.md`.

## 3. Re-test

Use the AutoTest driver in `../AIBuilder-test-v2`:
- branch `test/autotest-v2`
- `builder/AutoTest.java`
- `run/autotest.txt`
- start it with `./gradlew.bat runClient`; it writes `run/autotest.done` at the end

Merge or cherry-pick the fix into that worktree first, and drop the harness patch in `BenchmarkHarness.waitForBuild`
(marked `TEST-ONLY patch`) to confirm the real fix alone is enough. Check:
- "a stone watchtower" and other chat build requests: always built; never `no_spec` while the prompt is non-empty.
- Undo during planning: `aibuild a birch house`, then `#wait 10`, then `aibuild undo`. Expect "never mind", no build,
  and the previous build still standing.
- Cancel during planning: same pattern with `aibuild cancel`. Expect no build afterwards.
- 3 back-to-back builds, 0.2 s apart: the first builds, the other two get the busy reply, and the next request works.
- `/aibuild bench run v2-build full 1` with all 22 tasks in `benchmark/tasks.json` runs to the end without the patch.

## Not part of this fix (later)

- **Castle refused:** "a medieval castle with four towers" came back `action: stay`, "not safe yet". The game-state
  note (mobs, rain) made the planner refuse a build request. Consider a prompt rule that an explicit build request
  is always a build, or leave hostiles out of the note for build intent.
- **Nonsense text builds a small shelter:** "asdkjh qwe zzz" and "flurb the gorbinator..." built shelters. The planner
  could answer `none` or `clarify` instead.
- **Size fidelity:**
  - "11 by 9 by 9 cabin" was generated as 11×18×9.
  - `/aibuild generate 32x32x32 stone tower` gave a 32×6×31 slab.
  - Height and size are not respected by the generator/decoder.
- **2x2 piston door:** route `unsupported`, as expected until the compiler handles pistons.
- **Slow placement on large builds:** 1,422 blocks in 6 min; a 516-block bridge in 10 min.
