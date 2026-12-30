#Requires -Version 7.4
<#
.SYNOPSIS
    One-command first-time setup for building Gallery on Windows.

.DESCRIPTION
    1. Checks required tools (Git, Python 3, Blood 0.0.25, JDK 17).
    2. Detects Android Studio or a standalone Android SDK / sdkmanager.
    3. Installs required Android SDK & NDK packages when sdkmanager is found.
    4. Clones the latest blood-native host checkout.
    5. Downloads ZXing Core 3.5.3 (.tools/zxing.jar).
#>
param(
    [switch]$SkipSdkInstall
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
Set-Location $root

$BloodVersion       = '0.0.25'
$BloodNativeRepo    = 'https://github.com/erkamyaman/blood-native.git'
$ZxingUrl           = 'https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar'
$ZxingPath          = Join-Path $root '.tools\zxing.jar'
$RequiredSdkPkgs    = @(
    'platform-tools',
    'platforms;android-36',
    'build-tools;36.0.0',
    'ndk;27.0.12077973'
)

$issues = [System.Collections.Generic.List[string]]::new()

function Write-Step([string]$msg) { Write-Host "`n==> $msg" -ForegroundColor Cyan }
function Write-Ok([string]$msg)   { Write-Host "  [OK]   $msg" -ForegroundColor Green }
function Write-Warn([string]$msg) { Write-Host "  [WARN] $msg" -ForegroundColor Yellow }
function Write-Miss([string]$msg) { Write-Host "  [MISS] $msg" -ForegroundColor Red; $issues.Add($msg) }

# Make repo-local Blood visible if present
$localBloodBin = Join-Path $root '.tools\bin'
if (Test-Path $localBloodBin) {
    $env:Path = "$localBloodBin;$env:Path"
}

# 1. Core CLI tools
Write-Step 'Checking core tools'

if (Get-Command git -ErrorAction SilentlyContinue) {
    Write-Ok ("Git: " + (git --version))
} else {
    Write-Miss 'Git is not installed. Install Git for Windows: https://git-scm.com/download/win'
}

if (Get-Command python -ErrorAction SilentlyContinue) {
    Write-Ok ("Python: " + (python --version))
} else {
    Write-Miss 'Python 3 is not installed or not on PATH. Install Python: https://www.python.org/downloads/windows/'
}

if (Get-Command blood -ErrorAction SilentlyContinue) {
    $bv = (blood --version) 2>&1
    if ("$bv" -match [regex]::Escape($BloodVersion)) {
        Write-Ok "Blood: $bv"
    } else {
        Write-Warn "Blood found ($bv), expected $BloodVersion."
    }
} else {
    Write-Miss "Blood $BloodVersion not found on PATH or in .tools\bin. Guide: https://github.com/anomalyco/blood/blob/v$BloodVersion/docs/windows-bootstrap.md#install-it"
}

# 2. Android Studio & SDK detection
Write-Step 'Scanning for Android Studio and Android SDK'

$studioPaths = @(
    "$env:ProgramFiles\Android\Android Studio",
    "${env:ProgramFiles(x86)}\Android\Android Studio",
    "$env:LOCALAPPDATA\Programs\Android Studio"
) | Where-Object { $_ -and (Test-Path $_) }

$studioDir = $studioPaths | Select-Object -First 1
if ($studioDir) {
    Write-Ok "Android Studio found at: $studioDir"
} else {
    Write-Warn 'Android Studio not detected in standard install locations.'
}

# JDK check (falls back to Android Studio bundled JBR if JAVA_HOME is unset)
if (-not $env:JAVA_HOME -and $studioDir) {
    $jbr = Join-Path $studioDir 'jbr'
    if (Test-Path (Join-Path $jbr 'bin\javac.exe')) {
        $env:JAVA_HOME = $jbr
        $env:Path = "$jbr\bin;$env:Path"
        Write-Ok "Using Android Studio bundled JDK (JBR) for this session: $jbr"
    }
}

if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) {
    $jv = (& (Join-Path $env:JAVA_HOME 'bin\javac.exe') -version) 2>&1
    Write-Ok "JDK (JAVA_HOME=$env:JAVA_HOME): $jv"
} elseif (Get-Command javac -ErrorAction SilentlyContinue) {
    $jv = (javac -version) 2>&1
    Write-Ok "JDK on PATH: $jv (recommend setting JAVA_HOME for build.ps1)"
} else {
    Write-Miss 'JDK 17 not found. Install Temurin JDK 17 (https://adoptium.net/temurin/releases/) or Android Studio and set JAVA_HOME.'
}

# Locate Android SDK
$sdkCandidates = @(
    $env:ANDROID_HOME,
    $env:ANDROID_SDK_ROOT,
    "$env:LOCALAPPDATA\Android\Sdk",
    'C:\Android\Sdk',
    'C:\Android\sdk'
) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique

$sdkDir = $sdkCandidates | Select-Object -First 1
if ($sdkDir) {
    $env:ANDROID_HOME = $sdkDir
    Write-Ok "Android SDK found at: $sdkDir"
} else {
    Write-Warn 'Android SDK directory not found.'
}

# Locate sdkmanager.bat
$sdkManager = $null
if ($sdkDir) {
    $direct = Join-Path $sdkDir 'cmdline-tools\latest\bin\sdkmanager.bat'
    if (Test-Path $direct) {
        $sdkManager = $direct
    } else {
        $cmdlineDir = Join-Path $sdkDir 'cmdline-tools'
        if (Test-Path $cmdlineDir) {
            $sdkManager = Get-ChildItem -Path $cmdlineDir -Directory -ErrorAction SilentlyContinue |
                Sort-Object Name -Descending |
                ForEach-Object { Join-Path $_.FullName 'bin\sdkmanager.bat' } |
                Where-Object { Test-Path $_ } |
                Select-Object -First 1
        }
    }
}
if (-not $sdkManager) {
    $cmd = Get-Command sdkmanager.bat -ErrorAction SilentlyContinue
    if (-not $cmd) { $cmd = Get-Command sdkmanager -ErrorAction SilentlyContinue }
    if ($cmd) {
        $sdkManager = $cmd.Source
        if (-not $sdkDir) {
            # Infer SDK root from <sdk>/cmdline-tools/<ver>/bin/sdkmanager.bat
            $maybeSdk = Split-Path (Split-Path (Split-Path (Split-Path $sdkManager -Parent) -Parent) -Parent) -Parent
            if ($maybeSdk -and (Test-Path $maybeSdk)) {
                $sdkDir = $maybeSdk
                $env:ANDROID_HOME = $sdkDir
            }
        }
    }
}

if ($sdkManager) {
    Write-Ok "sdkmanager found at: $sdkManager"
    if (-not $SkipSdkInstall -and $sdkDir) {
        Write-Step 'Installing required Android SDK & NDK packages'
        Write-Host "  Target SDK root: $sdkDir"
        Write-Host "  Packages: $($RequiredSdkPkgs -join ', ')"
        try {
            & $sdkManager "--sdk_root=$sdkDir" --licenses | Out-Host
            & $sdkManager "--sdk_root=$sdkDir" @RequiredSdkPkgs | Out-Host
            Write-Ok 'Android SDK & NDK packages are up to date.'
        } catch {
            Write-Miss "sdkmanager failed: $_"
        }
    } elseif ($SkipSdkInstall) {
        Write-Warn 'Skipping SDK package installation (-SkipSdkInstall specified).'
    }
} elseif ($studioDir) {
    Write-Miss @'
Android Studio is installed, but Command-line Tools (sdkmanager) were not found.
Open Android Studio -> Settings -> Languages & Frameworks -> Android SDK -> SDK Tools,
check "Android SDK Command-line Tools (latest)", click Apply, then re-run .\setup.ps1.
'@
} else {
    Write-Miss @'
Neither Android Studio nor a standalone Android SDK/sdkmanager was found.
Recommended: Install Android Studio from https://developer.android.com/studio,
open it once to finish the SDK wizard, install "Android SDK Command-line Tools (latest)",
and re-run .\setup.ps1.
(Alternatively, install standalone Command-line Tools and set ANDROID_HOME.)
'@
}

# 3. Clone blood-native
Write-Step 'Setting up blood-native host checkout'
$bnDir = Join-Path $root 'blood-native'
if (-not (Test-Path (Join-Path $bnDir '.git'))) {
    if (Get-Command git -ErrorAction SilentlyContinue) {
        git clone $BloodNativeRepo $bnDir
        Write-Ok 'Cloned blood-native.'
    } else {
        Write-Miss 'Cannot clone blood-native without Git.'
    }
} else {
    Write-Ok 'blood-native checkout already present.'
}

# 4. Download ZXing Core 3.5.3
Write-Step 'Setting up ZXing Core 3.5.3'
New-Item -ItemType Directory -Force (Join-Path $root '.tools') | Out-Null

if (Test-Path $ZxingPath) {
    Write-Ok '.tools\zxing.jar already present.'
} else {
    Invoke-WebRequest -Uri $ZxingUrl -OutFile $ZxingPath
    Write-Ok '.tools\zxing.jar downloaded.'
}

# Summary
Write-Step 'Setup summary'
if ($issues.Count -eq 0) {
    Write-Ok 'All checks passed!'
    Write-Host ''
    Write-Host 'Next steps:' -ForegroundColor White
    if ($env:ANDROID_HOME) {
        Write-Host "  `$env:ANDROID_HOME = '$env:ANDROID_HOME'"
    }
    if ($env:JAVA_HOME) {
        Write-Host "  `$env:JAVA_HOME = '$env:JAVA_HOME'"
    }
    Write-Host '  pwsh -NoProfile -File .\build.ps1 -App gallery'
    Write-Host '  adb install -r .\build\gallery\Gallery.apk'
} else {
    Write-Host "  $($issues.Count) item(s) need attention before building:" -ForegroundColor Yellow
    foreach ($item in $issues) {
        Write-Host "    - $item" -ForegroundColor Yellow
    }
    exit 1
}
