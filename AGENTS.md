# AGENTS.md: rules for AI coding agents (Antigravity, Gemini, Codex...)

This project was built with Claude Code. Its full project rules are in `CLAUDE.md`: read it first, all of it.
The current state of work and the open tasks are in `misc/docs/HANDOFF_2026-12-08.md`: read it second.

Claude Code enforced some rules with hooks in `.claude/hooks/`. Those hooks do NOT run for you, so follow these by hand:

1. **Never edit MCreator-owned files**: every file listed in `aibuilder.mcreator` (`AibuilderMod.java`,
   `entity/JenEntity.java`, `client/renderer/JenRenderer.java`, everything in `init/`, `neoforge.mods.toml`,
   `pack.mcmeta`, spawn egg JSON), `elements/`, `build.gradle`, `settings.gradle`, `gradle.properties`.
   Our code lives in `src/main/java/net/mcreator/aibuilder/builder/` (client-only code in `builder/client/`).
2. **Compile after every Java change**: `./gradlew.bat compileJava` (the old Stop hook did this). Use MCreator's JDK and
   Gradle cache: `JAVA_HOME=D:\Program Files\Pylo\MCreator\jdk`, `GRADLE_USER_HOME=C:\Users\lamco\.mcreator\gradle`.
3. **Never rewrite `run/config/aibuilder/aibuilder.json`** (the user's settings). Change single keys only after asking the
   user, and back the file up first.
4. **Never spend money without the user's typed go-ahead in chat** (Vast.ai GPU rentals). State the cap in dollars first.
5. Minecraft 26.1 uses Mojang names that differ from older tutorials (`Identifier`, `ValueInput`/`ValueOutput`...).
   Check API names against the jars in `%USERPROFILE%\.mcreator\gradle\caches\`; never guess.
6. Commit in small logical commits on the current branch (`post-study/voxel`). Do not push unless asked.
7. Keep the project root clean: non-build files go in `misc/` (index `misc/README.md`).
8. Never publish the voxel training data or model weights (private use only).
9. Windows project: use `./gradlew.bat` and forward slashes in Git Bash; `cmd /c gradlew.bat ...` in PowerShell.
