<#
.SYNOPSIS
    Run the coding-agent benchmark (offline fixture gate or live real-model run).

.DESCRIPTION
    gate  verifies every fixture and gold overlay offline (no model calls).
    live  runs selected tasks against the local backend with a real model,
          independently verifies the workspace, writes a fixed-format report,
          and compares the result with eval/coding-bench/baseline.json.

.PARAMETER Mode
    gate (default) or live.

.PARAMETER Smoke
    Restrict to the smoke subset (fast, lower model cost).

.PARAMETER Task
    Restrict to one or more task ids (repeatable / comma separated).

.PARAMETER UpdateBaseline
    For live full runs only: write eval/coding-bench/baseline.json when every task passes.

.PARAMETER KeepWorkspaces
    Keep task workspaces under build/coding-bench-work for troubleshooting.

.PARAMETER PythonCmd
    Python executable; defaults to python on PATH.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -Smoke

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File scripts\run-coding-bench.ps1 -Mode live -UpdateBaseline
#>
[CmdletBinding()]
param(
    [ValidateSet('gate', 'live')]
    [string]$Mode = 'gate',
    [switch]$Smoke,
    [string[]]$Task,
    [switch]$UpdateBaseline,
    [switch]$KeepWorkspaces,
    [string]$PythonCmd = 'python'
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$runner = Join-Path $repo 'eval\coding-bench\run_bench.py'
if (-not (Test-Path $runner)) {
    throw "Runner not found: $runner"
}

$pyArgs = @($runner, $Mode)
if ($Smoke) { $pyArgs += '--smoke' }
if ($Task) {
    foreach ($item in $Task) {
        $pyArgs += @('--task', $item)
    }
}
if ($Mode -eq 'live') {
    if ($UpdateBaseline) { $pyArgs += '--update-baseline' }
    if ($KeepWorkspaces) { $pyArgs += '--keep-workspaces' }
}

Push-Location $repo
try {
    & $PythonCmd @pyArgs
    $code = $LASTEXITCODE
    if ($code -ne 0) {
        throw "Coding benchmark failed (mode=$Mode, exit=$code)."
    }
} finally {
    Pop-Location
}
