# Claude Code setup for AIBuilder

`CLAUDE.md` is already in the project root. The hooks, settings and skill are in `dot-claude/`, because
remote tools can't write into a `.claude` folder (a safety rule).

## Install (one step)
Move `misc/claude-setup/dot-claude` to the project root and rename it to `.claude`:

    AIBuilder/
      CLAUDE.md
      .claude/
        settings.json          hooks (shared)
        settings.local.json    your JAVA_HOME / GRADLE_USER_HOME (personal; keep out of Git)
        hooks/protect-generated.ps1
        hooks/compile-check.ps1
        skills/run-benchmark/SKILL.md

Or, in PowerShell from the project folder:

    Move-Item misc\claude-setup\dot-claude .claude

## Check it works (first Claude Code session in the project)
1. Run `/hooks`. Both hooks (PreToolUse and Stop) should be listed.
2. Ask: "add a comment to JenEntity.java". It should be blocked with an MCreator message.
3. Ask for a small change in a `builder/` file. When Claude finishes, the Stop hook compiles. The first
   run takes longer while the Gradle daemon starts.
4. Type `/run-benchmark` to see the skill. It will report that the benchmark harness doesn't exist yet,
   which is expected.

If a path is wrong (MCreator's JDK moved), edit `.claude/settings.local.json`.
