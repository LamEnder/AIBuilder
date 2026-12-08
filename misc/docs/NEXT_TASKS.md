# Next tasks for Claude Code (6 Dec 2026, branch post-study/voxel)

Rules for all steps: work on post-study/voxel. voxel-v1 training is finished and the generator is installed in run/config/aibuilder/generator/, so the GPU is free; don't start another training run without asking. Compile after each Java step. Check 26.1 / NeoForge API names against the jars. Update AIBUILDER.md, CLAUDE.md and ROADMAP.md. Commit in logical commits; do not push. Stop at every CHECKPOINT and wait for Akurin's OK.

Do the tasks in order: A, B, C, D.

## A. Remove the "model writes block JSON" build path completely
Akurin's decision (6 Dec): it is slow, error-prone and fills the context window.
1. Every build request goes: utterance -> talk/planner call (9B, schema-constrained, returns reply + spec) -> one of
   - library design (BlueprintLibrary match, as now),
   - voxel generator (GeneratedBuild.fromSpec, or ComposedBuild from task C),
   - redstone: LogicCompiler / library modules + WiringRouter,
   - otherwise Jen says she can't build that yet and offers the closest library designs.
   `/aibuild <text>` goes through the same planner call (no separate plan-model call).
2. Edits ("jen, change the roof to dark oak", "/aibuild edit ...") become spec edits: send the planner the current spec + instruction, get a new spec back, regenerate with the same seed, or do a palette-only remap when only style changed. No plan JSON in any prompt.
3. Delete what becomes dead: the plan-model build/repair loop in BuilderManager, the block-writing instructions in system_prompt.md, libraryExamples, maxRepairAttempts, and GeneratedBuild.promptSection() (the "generate op for the plan model"). Keep PlanParser / PlanValidator / BuildJob / RedstoneTester, since generated plans and library builds still use them. Remove the useGenerator switch (the generator is now required). Keep DistillGenerator only if it still compiles without the plan path; otherwise mark it deprecated in the docs and remove it from the commands.
4. If the generator ONNX files are missing, build requests answer "my generator isn't installed yet" instead of falling back to the old path.

CHECKPOINT A: before deleting anything, list the classes, methods, config keys and commands you will remove or change, then stop.

## B. Context autocompact for talk (Jen serves players for long sessions)
1. Read the loaded context length from LM Studio (GET /api/v0/models -> loaded_context_length for the model; fall back to config `contextTokens`, default 8192). Track prompt_tokens from each response's usage.
2. Per Jen, keep: persona prompt + a rolling "memory" summary + the last N turns. When the last call's prompt_tokens pass `compactAt` (default 0.6 of context), summarize the oldest turns with one short 9B call (no schema, max ~200 tokens: who the players are, what was built where, open requests, preferences) into the memory note and drop those turns. Never summarize the last 4 turns.
3. Hard guard: before any call, estimate tokens (chars / 3.5). If over 0.85 of context, compact first; if still too big, drop the oldest turns. A call must never fail with context_overflow.
4. Store the memory note per Jen in her data attachment so it survives restarts. `/aibuild memory` shows it, `/aibuild memory clear` resets it.
5. Config keys: contextTokens, compactAt, talkKeepTurns (replaces talkHistory). Log each compaction (tokens before/after) to calls.csv as kind "compact".

## C. Big builds from parts (compose)
The generator stays 32^3 per part; no retraining. Split: templates own the geometry (~60%), the planner owns the choices (~40%). The planner never writes raw coordinates.
1. Spec: add an optional `parts` list to PlannerSpec (schema + PROMPT_SECTION):
   parts: [{id, kind, size class small|medium|large (each part <= 32^3), rotation 0/90/180/270, floors, roof, features,
            attach: {to: <part id>, side: north|south|east|west|up} or near: <part id>}]
   One shared `style` palette for the whole build. Limits: <= 12 parts, total bounds <= config maxSize (96). Without `parts`, behaviour is unchanged (single generated build).
2. Templates (Java) set the base layout and compute all offsets: castle (4 towers + 4 walls + keep + gate), L/U-shaped house (2-3 wings), village row (n houses along a path), walled courtyard. The planner picks the template and its parameters (tower count, wings, houses, footprint, floors), sets each part's kind/roof/features/size class, and may add parts (via attach/near anchors), remove parts ("no north tower") or modify them ("the gate is a drawbridge"). With no fitting template, the planner writes a free layout as a chain of attach/near anchors from the first part. Java resolves every anchor to an offset, snaps it to the grid and checks overlaps.
3. Compose step (gen/ComposedBuild.java): generate every part with GeneratedBuild using the shared palette and seed = baseSeed + index, rotate with PlanTransform, place it at its resolved offset into one BuildPlan, then PlanValidator -> BuildJob as usual. Generate parts in parallel off the server thread.
4. Seam rules where parts touch or overlap (deterministic, no model):
   - overlapping voxels: solid beats air; between two solids keep the part listed first, except wall/door/window shapes beat roof shapes;
   - for each attach pair: cut a 1x2 doorway (3x3 arch for gates) through the shared wall at the middle of the contact face, and make sure both sides have floor at that height;
   - remove roof blocks that end up inside another part's volume;
   - align part floors to the same y unless the template says otherwise (towers may be taller, never lower).
5. Edits can target one part by id ("make the north tower taller"): regenerate only that part with its old seed and re-run the seams. Style edits stay palette-only for the whole build.
6. Eval: add ~10 big-build utterances (castle, mansion with wings, small village, courtyard) to misc/eval/planner_utterances.jsonl with expected templates/part counts. Score parts validity in planner_eval.py, and compare "template + anchors" with "free anchors only" on the same utterances.

CHECKPOINT C: before writing Java, show the final parts schema, the template list with their part layouts, and the seam rules, then stop.

## D. Clarifying questions for vague build requests
1. Per kind, define required spec fields in Java (house: size, style; castle: size, towers; etc.). Everything else has defaults.
2. Talk schema gets action "clarify" with {question, field, options[2-4]}. Java, not the model, decides whether to ask: if a required field is missing after the planner call, ask about that one field. Max 2 questions per build. "just build it" / "surprise me" / no answer for 60 s -> fill defaults and build.
3. Keep a pending spec draft per player; answers (typed or clicked) merge into it. Options are clickable chat components (a ClickEvent that sends the answer), plus a [surprise me] option.
4. Config `clarify`: ask (default) | draft (build with defaults first, then offer 2-3 quick edits as clickable options) | off.
5. Eval: add ~10 vague utterances ("build me something nice", "a house") that must give clarify, and check that clear requests never do.
