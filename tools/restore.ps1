# Compatibilidad: se ignora la lista/Stock, se restaura la copia real de la TV.
param(
    [Parameter(Position = 0)][string]$List = '',
    [string]$Stock = '',
    [string]$TvHost = $env:TV_HOST
)
$ErrorActionPreference = 'Stop'
if (-not $TvHost) { throw 'Pasa -TvHost <IP>.' }
& (Join-Path (Split-Path -Parent $PSScriptRoot) 'deshacer.ps1') -TvHost $TvHost
