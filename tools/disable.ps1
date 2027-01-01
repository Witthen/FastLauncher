# Debloat manual opt-in, solo candidatos validados y con una copia activa de esta TV.
param(
    [Parameter(Mandatory = $true, Position = 0)][string]$List,
    [string]$TvHost = $env:TV_HOST
)
$ErrorActionPreference = 'Stop'
$OutputEncoding = New-Object System.Text.UTF8Encoding $false
if (-not $TvHost) { throw 'Pasa -TvHost <IP>.' }
$env:TV_HOST = $TvHost.Trim()
$List = (Resolve-Path -LiteralPath $List).Path
$py = Join-Path $PSScriptRoot 'venv\Scripts\python.exe'
if (-not (Test-Path -LiteralPath $py)) { throw 'Falta tools\venv.' }
& $py -I (Join-Path $PSScriptRoot 'safe_install.py') --debloat-only --list $List
if ($LASTEXITCODE -ne 0) { throw 'Debloat no confirmado; restaura con deshacer.ps1.' }
