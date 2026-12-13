# Wrapper: builds the jar if missing, then runs it.  Usage: .\scripts\tracker.ps1 import sample-data\sample.csv
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$jar = Join-Path $root "target\tracker.jar"
if (-not (Test-Path $jar)) {
    Write-Host "target\tracker.jar not found - building (mvnw package -DskipTests)..."
    Push-Location $root
    try { & .\mvnw.cmd -q -DskipTests package } finally { Pop-Location }
}
Push-Location $root   # relative paths (config/, data/) resolve against the repo root
try { & java -jar $jar @args; exit $LASTEXITCODE } finally { Pop-Location }
