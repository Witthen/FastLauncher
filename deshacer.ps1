# Restaura exactamente HOME y los paquetes tocados por el instalador v2.
# No inventa estados ni componentes cuando no existe la copia de esta television.
param(
    [Parameter(Mandatory = $true)][string]$TvHost,
    [string]$Perfil = '' # Compatibilidad CLI: la copia ya identifica la TV.
)
$ErrorActionPreference = 'Stop'
$OutputEncoding = New-Object System.Text.UTF8Encoding $false
$env:TV_HOST = $TvHost.Trim()
$py = Join-Path $PSScriptRoot 'tools\venv\Scripts\python.exe'
if (-not (Test-Path -LiteralPath $py)) { throw 'Falta tools\venv. Conserva la carpeta original y backup/.' }
& $py -I (Join-Path $PSScriptRoot 'tools\safe_install.py') --restore
if ($LASTEXITCODE -ne 0) { throw 'Restauracion no confirmada. La copia sigue disponible en backup/.' }
