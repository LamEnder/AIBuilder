# Stop hook. When Claude finishes a turn and any Java source changed since the last clean compile,
# runs `gradlew.bat compileJava`. If compiling fails, Claude is sent back to fix the errors, up to 3 times
# in a row; after that the turn ends and the errors are left for you.
# Uses MCreator's JDK and Gradle cache (set in .claude/settings.local.json; defaults below as a fallback).

$ErrorActionPreference = 'Continue'
try { [void]([Console]::In.ReadToEnd()) } catch { }

$root = $env:CLAUDE_PROJECT_DIR
if (-not $root) { $root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path }
if (-not $env:JAVA_HOME) { $env:JAVA_HOME = 'D:\Program Files\Pylo\MCreator\jdk' }
if (-not $env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME = Join-Path $env:USERPROFILE '.mcreator\gradle' }

$stateDir = Join-Path $root '.claude\hooks\.state'
New-Item -ItemType Directory -Force -Path $stateDir | Out-Null
$stampFile = Join-Path $stateDir 'last-clean-compile.txt'
$failFile = Join-Path $stateDir 'failures-in-a-row.txt'

# Anything to compile? Newest .java (or a deleted file, detected by a changed file count) since the last clean compile.
$javaFiles = @(Get-ChildItem -Path (Join-Path $root 'src\main\java') -Recurse -Filter *.java -File -ErrorAction SilentlyContinue)
if ($javaFiles.Count -eq 0) { exit 0 }
$newest = ($javaFiles | Measure-Object -Property LastWriteTimeUtc -Maximum).Maximum
$signature = "$($newest.ToString('o'))|$($javaFiles.Count)"
if ((Test-Path $stampFile) -and ((Get-Content -Raw $stampFile).Trim() -eq $signature)) { exit 0 }

Push-Location $root
# Full path: some hosts (e.g. the Claude desktop app) start hooks with NoDefaultCurrentDirectoryInExePath set,
# so cmd.exe does not look for gradlew.bat in the current folder.
$gradlew = Join-Path $root 'gradlew.bat'
$output = & $gradlew -p $root compileJava --console=plain -q 2>&1
$exitCode = $LASTEXITCODE
Pop-Location

if ($exitCode -eq 0) {
    Set-Content -Path $stampFile -Value $signature
    Remove-Item $failFile -ErrorAction SilentlyContinue
    exit 0
}

$failures = 1
if (Test-Path $failFile) { $failures = 1 + [int](Get-Content -Raw $failFile).Trim() }
Set-Content -Path $failFile -Value $failures
if ($failures -gt 3) {
    Remove-Item $failFile -ErrorAction SilentlyContinue
    [Console]::Error.WriteLine('compileJava still fails after 3 attempts; stopping so you can look at it.')
    exit 1   # non-blocking: the turn ends and you see the notice
}

# Keep the useful part of Gradle's output: compiler errors first, then the tail.
$lines = @($output | ForEach-Object { "$_" } | Where-Object { $_.Trim() -ne '' })
$first = -1
for ($i = 0; $i -lt $lines.Count; $i++) { if ($lines[$i] -match '\.java:\d+: error:') { $first = $i; break } }
if ($first -ge 0) { $errors = @($lines[$first..($lines.Count - 1)]) } else { $errors = $lines }
$text = (($errors | Select-Object -First 60) -join "`n")
if ($text.Length -gt 6000) { $text = $text.Substring(0, 6000) + "`n...(truncated)" }

$result = @{
    decision = 'block'
    reason = "The Java code does not compile (gradlew.bat compileJava, attempt $failures of 3). Fix these errors before finishing:`n$text"
}
[Console]::Out.Write(($result | ConvertTo-Json -Compress))
exit 0
