# Instalacion segura de FastLauncher en Android TV / Google TV (Windows).
# Ejemplo: .\instalar.ps1 -TvHost 192.168.1.50 -Apk .\FastLauncher.apk
# -SoloInstalar permite probar la APK sin cambiar HOME. Debloat solo por peticion expresa.
param(
    [Parameter(Mandatory = $true)][string]$TvHost,
    [ValidatePattern('^[a-zA-Z0-9_-]*$')][string]$Perfil = '',
    [string]$Apk = '',
    [switch]$Debloat,
    [switch]$SinDebloat,
    [switch]$SoloInstalar
)
$ErrorActionPreference = 'Stop'
$OutputEncoding = New-Object System.Text.UTF8Encoding $false
[Console]::OutputEncoding = $OutputEncoding
$repo = $PSScriptRoot
$env:TV_HOST = $TvHost.Trim()
if ($Debloat -and ($SinDebloat -or $SoloInstalar)) { throw '-Debloat es incompatible con -SinDebloat o -SoloInstalar.' }
if ($Perfil.StartsWith('_')) { throw 'Usa un perfil de modelo, no _base ni _plantilla.' }
if ($Perfil -and -not (Test-Path -LiteralPath (Join-Path $repo "perfiles\$Perfil\perfil.txt"))) {
    throw "Perfil desconocido: $Perfil"
}
if ($Apk) { $Apk = (Resolve-Path -LiteralPath $Apk).Path }
Push-Location $repo
try {
    $venvPy = Join-Path $repo 'tools\venv\Scripts\python.exe'
    if (-not (Test-Path -LiteralPath $venvPy)) {
        if (Get-Command py -ErrorAction SilentlyContinue) { & py -3 -m venv (Join-Path $repo 'tools\venv') }
        elseif (Get-Command python -ErrorAction SilentlyContinue) { & python -m venv (Join-Path $repo 'tools\venv') }
        else { throw 'Falta Python 3.' }
        if ($LASTEXITCODE -ne 0) { throw 'No se pudo crear el entorno virtual Python.' }
    }
    & $venvPy -m pip install -q -r (Join-Path $repo 'tools\requirements.txt')
    if ($LASTEXITCODE -ne 0) { throw 'No se pudieron instalar las dependencias Python.' }
    $tvpy = Join-Path $repo 'tools\tv.py'
    Write-Host "Conecta solo tu TV Android / Google TV y acepta el aviso de depuracion si aparece."
    & $venvPy -I $tvpy --check
    if ($LASTEXITCODE -ne 0) { throw 'TV incompatible o conexion no disponible.' }
    if (-not $Perfil) {
        $probe = & $venvPy -I $tvpy --probe | Out-String
        if ($LASTEXITCODE -ne 0) { throw 'No se pudo identificar la TV.' }
        if ($probe -match 'shandao|EMIR_Toshiba|(?i)vestel|(?i)manufacturer = Toshiba') {
            $Perfil = 'toshiba-emir-shandao'
            Write-Host "Hardware Toshiba/Vestel detectado. Perfil: $Perfil."
        }
    }

    if (-not $Apk) {
        # Source-build fallback, only when no prebuilt APK is supplied.
        $launcher = Join-Path $repo 'launcher'
        Write-Host 'No has pasado -Apk; compilando desde el codigo. Java 17+ y Android SDK 34 requeridos.'
        $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
        if (-not (Test-Path -LiteralPath (Join-Path $sdk 'platforms\android-34'))) {
            throw 'Falta Android SDK 34. Alternativamente, descarga el APK de Releases y pasa -Apk <archivo>.'
        }
        $env:ANDROID_HOME = $sdk
        $mainCfg = Join-Path $launcher 'app\src\main\res\values\config.xml'
        $original = $null
        if ($Perfil) {
            $perfilCfg = Join-Path $repo "perfiles\$Perfil\res\values\config.xml"
            if (-not (Test-Path -LiteralPath $perfilCfg)) { throw 'No existe la configuracion del perfil.' }
            $original = [System.IO.File]::ReadAllBytes($mainCfg)
        }
        Push-Location $launcher
        try {
            if ($null -ne $original) { Copy-Item -LiteralPath $perfilCfg -Destination $mainCfg -Force }
            & .\gradlew.bat assembleDebug --console=plain
            if ($LASTEXITCODE -ne 0) { throw 'Fallo la compilacion Gradle.' }
            $Apk = Join-Path $launcher 'app\build\outputs\apk\debug\app-debug.apk'
            if (-not (Test-Path -LiteralPath $Apk)) { throw 'No se genero el APK.' }
        } finally {
            if ($null -ne $original) { [System.IO.File]::WriteAllBytes($mainCfg, $original) }
            Pop-Location
        }
    } elseif ($Perfil) {
        Write-Host 'APK precompilado: no se aplican ajustes del perfil que requieran recompilacion.'
    }

    $argsInstall = @('-I', (Join-Path $repo 'tools\safe_install.py'), '--install', $Apk)
    if ($SoloInstalar) { $argsInstall += '--preview' }
    if ($Debloat) {
        $argsInstall += @('--list', (Join-Path $repo 'perfiles\_base\debloat.txt'))
        if ($Perfil) {
            $extra = Join-Path $repo "perfiles\$Perfil\debloat.txt"
            if (Test-Path -LiteralPath $extra) { $argsInstall += @('--list', $extra) }
        }
        Write-Host 'Debloat solicitado: solo candidatos no esenciales validados; estados guardados.'
    }
    & $venvPy @argsInstall
    if ($LASTEXITCODE -ne 0) { throw 'La operacion no se ha completado. Revisa el error; si hay copia v2, usa deshacer.ps1.' }
    Write-Host 'No se han alterado verificadores, permisos sensibles, accesibilidad ni escalas de animacion.'
    Write-Host "Para restaurar HOME y cambios v2: .\deshacer.ps1 -TvHost $TvHost"
} finally {
    Pop-Location
}
