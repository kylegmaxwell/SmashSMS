param(
    [string]$Serial = ""
)

$ErrorActionPreference = "Stop"

function Resolve-AdbPath {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) {
        return $cmd.Source
    }

    $candidates = @()

    $localProps = Join-Path $PSScriptRoot "..\local.properties"
    if (Test-Path $localProps) {
        $sdkLine = Get-Content $localProps | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
        if ($sdkLine) {
            $rawDir = ($sdkLine -split '=', 2)[1].Trim()
            $sdkDir = $rawDir -replace '\\:', ':' -replace '\\\\', '\'
            $candidates += Join-Path $sdkDir "platform-tools\adb.exe"
        }
    }

    if ($env:ANDROID_HOME) {
        $candidates += Join-Path $env:ANDROID_HOME "platform-tools\adb.exe"
    }
    if ($env:ANDROID_SDK_ROOT) {
        $candidates += Join-Path $env:ANDROID_SDK_ROOT "platform-tools\adb.exe"
    }
    if ($env:LOCALAPPDATA) {
        $candidates += Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
    }

    foreach ($path in $candidates) {
        if ($path -and (Test-Path $path)) {
            return $path
        }
    }

    throw "Could not find adb.exe. Install Android SDK Platform-Tools or add adb to your PATH."
}

function Resolve-TargetSerial([string]$AdbPath, [string]$RequestedSerial) {
    if ($RequestedSerial) {
        return $RequestedSerial
    }

    $lines = & $AdbPath devices
    $connected = @()
    foreach ($line in $lines) {
        if ($line -match '^(\S+)\s+device\s*$') {
            $connected += $Matches[1]
        }
    }

    if ($connected.Count -eq 0) {
        throw "No authorized Android device found. Plug in your phone via USB with USB debugging enabled."
    }

    $physical = @($connected | Where-Object { $_ -notlike "emulator-*" })
    $pool = if ($physical.Count -gt 0) { $physical } else { $connected }

    if ($pool.Count -gt 1) {
        throw ("Multiple devices connected ({0}). Re-run with -Serial <device_serial>." -f ($pool -join ", "))
    }

    return $pool[0]
}

$adb = Resolve-AdbPath
$targetSerial = Resolve-TargetSerial -AdbPath $adb -RequestedSerial $Serial

$pmOutput = & $adb -s $targetSerial shell pm path moe.shizuku.privileged.api 2>$null
$apkLine = $pmOutput | Where-Object { $_ -match '^package:(.+)$' } | Select-Object -First 1
if (-not $apkLine) {
    throw "Shizuku (moe.shizuku.privileged.api) is not installed on the target device."
}

$apkPath = ($apkLine -replace '^package:', '').Trim()
$apkDir = $apkPath.Substring(0, $apkPath.LastIndexOf('/'))

$libCandidates = & $adb -s $targetSerial shell find "$apkDir/lib" -name libshizuku.so 2>$null
$starter = $libCandidates | Where-Object { $_ -match 'libshizuku\.so$' } | Select-Object -First 1

if ($starter) {
    $starter = $starter.Trim()
    Write-Host "Starting Shizuku via $starter ..."
    & $adb -s $targetSerial shell $starter
    exit $LASTEXITCODE
}

$legacyScript = "/sdcard/Android/data/moe.shizuku.privileged.api/start.sh"
& $adb -s $targetSerial shell test -f $legacyScript
if ($LASTEXITCODE -eq 0) {
    Write-Host "Starting Shizuku via $legacyScript ..."
    & $adb -s $targetSerial shell sh $legacyScript
    exit $LASTEXITCODE
}

throw "Could not locate Shizuku starter binary (libshizuku.so) or start.sh on the device."
