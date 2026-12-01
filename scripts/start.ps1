$ErrorActionPreference = "Stop"
Push-Location (Join-Path $PSScriptRoot "..")
try { docker compose up --build @args; exit $LASTEXITCODE } finally { Pop-Location }
