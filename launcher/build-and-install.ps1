# Windows: delega en el instalador seguro. StockLauncher se conserva solo por compatibilidad.
param(
    [string]$TvHost = $env:TV_HOST,
    [string]$StockLauncher = '',
    [string]$Perfil = $env:FASTLAUNCHER_PERFIL,
    [string]$Apk = '',
    [switch]$SoloInstalar,
    [switch]$Debloat
)
$ErrorActionPreference = 'Stop'
if (-not $TvHost) { throw 'Pasa -TvHost <IP>.' }
$root = Split-Path -Parent $PSScriptRoot
$installArgs = @{ TvHost = $TvHost }
if ($Perfil) { $installArgs['Perfil'] = $Perfil }
if ($Apk) { $installArgs['Apk'] = $Apk }
if ($SoloInstalar) { $installArgs['SoloInstalar'] = $true }
if ($Debloat) { $installArgs['Debloat'] = $true }
& (Join-Path $root 'instalar.ps1') @installArgs
