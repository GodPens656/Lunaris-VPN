param(
    [ValidateSet('windows', 'apk', 'all')][string]$Target = 'all',
    [string]$BuildDir = (Join-Path ([System.IO.Path]::GetTempPath()) 'lunaris-compose-release'),
    [string]$Gradle,
    [string]$InnoSetup,
    [switch]$UsePreparedCores,
    [string]$OutputDir
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
$python = Join-Path $root '.venv/Scripts/python.exe'
if (-not (Test-Path -LiteralPath $python)) { $python = 'python' }
$windows = $Target -in @('all', 'windows')
$android = $Target -in @('all', 'apk')
$version = ((Select-String -Path (Join-Path $root 'app/compose/gradle.properties') -Pattern '^lunaris.version=(.+)$').Matches[0]).Groups[1].Value

function Check-Step([string]$name) {
    if ($LASTEXITCODE -ne 0) { throw "$name failed ($LASTEXITCODE)" }
}

Push-Location $root
try {
    if ($android) {
        if (-not $env:ANDROID_HOME) { $env:ANDROID_HOME = Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
        if (-not $env:NDK_HOME) { $env:NDK_HOME = Join-Path $env:ANDROID_HOME 'ndk/28.2.13676358' }
        if (-not (Test-Path -LiteralPath $env:NDK_HOME)) { throw 'Set NDK_HOME to the Android NDK 28.2 directory.' }
    }
    if (-not $UsePreparedCores) {
        if ($windows) {
            foreach ($core in 'sing-box', 'xray', 'mihomo', 'flclash', 'zapret2') {
                & $python scripts/fetch_core.py windows --core $core
                Check-Step "Windows $core"
            }
            & $python scripts/build_qwdtt.py windows
            Check-Step 'Windows qWDTT'
        }
        if ($android) {
            foreach ($core in 'sing-box', 'xray') {
                & $python scripts/fetch_core.py android --core $core
                Check-Step "Android $core"
            }
            & $python scripts/build_flclash_android.py --ndk $env:NDK_HOME
            Check-Step 'Android FlClash'
            & $python scripts/build_qwdtt.py android --ndk $env:NDK_HOME
            Check-Step 'Android qWDTT'
        }
    }

    & $python scripts/stage_compose.py $BuildDir $Target
    Check-Step 'Staging'
    $project = Join-Path $BuildDir 'app/compose'
    if (-not $Gradle) { $Gradle = Join-Path $project 'gradlew.bat' }
    $manifest = Join-Path $BuildDir 'app/backend/Cargo.toml'
    $cargoTarget = Join-Path $BuildDir 'rust'
    $tasks = @()
    if ($windows) {
        $resources = Join-Path $project 'ui/build/installer-resources/common'
        & cargo build --locked --manifest-path $manifest --target-dir $cargoTarget --release --bin lunaris-service
        Check-Step 'Windows service'
        $service = Join-Path $cargoTarget 'release/lunaris-service.exe'
        Copy-Item -LiteralPath $service -Destination (Join-Path $resources 'assets')
        $previousHash = $env:LUNARIS_SERVICE_SHA256
        try {
            $env:LUNARIS_SERVICE_SHA256 = (Get-FileHash -LiteralPath $service -Algorithm SHA256).Hash
            & cargo rustc --locked --manifest-path $manifest --target-dir $cargoTarget --features compose --release --lib --crate-type cdylib
            Check-Step 'Windows Rust backend'
        } finally {
            $env:LUNARIS_SERVICE_SHA256 = $previousHash
        }
        Copy-Item -LiteralPath (Join-Path $cargoTarget 'release/lunaris_backend.dll') -Destination $resources
        $tasks += ':ui:packageMsi'
    }
    if ($android) {
        $llvm = Join-Path $env:NDK_HOME 'toolchains/llvm/prebuilt/windows-x86_64/bin'
        $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = Join-Path $llvm 'clang.exe'
        $env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = '-C link-arg=--target=aarch64-linux-android26 -C link-arg=-Wl,-z,max-page-size=16384'
        $env:CC_aarch64_linux_android = Join-Path $llvm 'clang.exe'
        $env:CFLAGS_aarch64_linux_android = '--target=aarch64-linux-android26'
        $env:AR_aarch64_linux_android = Join-Path $llvm 'llvm-ar.exe'
        & cargo rustc --locked --manifest-path $manifest --target-dir $cargoTarget --features compose --release --lib --crate-type cdylib --target aarch64-linux-android
        Check-Step 'Android Rust backend'
        $jni = New-Item -ItemType Directory -Force (Join-Path $project 'androidApp/build/rust-jni/arm64-v8a')
        Copy-Item -LiteralPath (Join-Path $cargoTarget 'aarch64-linux-android/release/liblunaris_backend.so') -Destination $jni.FullName
        $tasks += ':androidApp:assembleRelease'
    }

    & $Gradle -p $project @tasks --console=plain
    Check-Step 'Gradle release'
    if (-not $OutputDir) { $OutputDir = Join-Path $root 'dist' }
    $dist = New-Item -ItemType Directory -Force $OutputDir
    $outputs = @()
    if ($windows) {
        $msi = Get-ChildItem -LiteralPath (Join-Path $project 'ui/build/compose/binaries/main/msi') -Filter "*$version.msi" |
            Select-Object -First 1
        if (-not $msi) { throw 'Gradle did not produce the MSI installer.' }
        & (Join-Path $PSScriptRoot 'package_windows_installer.ps1') -Project $project -Version $version `
            -Payload $msi.FullName -Output $dist.FullName -InnoSetup $InnoSetup
        $file = Join-Path $dist.FullName "LunarisClient-$version-windows-x64.exe"
        $outputs += $file
    }
    if ($android) {
        $apk = Join-Path $project 'androidApp/build/outputs/apk/release/androidApp-release.apk'
        & $python scripts/verify_android_package.py $apk --compose
        Check-Step 'APK cores'
        $file = Join-Path $dist.FullName "LunarisClient-$version-arm64.apk"
        Copy-Item -LiteralPath $apk -Destination $file
        $outputs += $file
    }
    Get-ChildItem -LiteralPath $dist.FullName -File | Where-Object {
        $_.Name -in @("LunarisClient-$version-windows-x64.exe", "LunarisClient-$version-arm64.apk")
    } | Get-FileHash -Algorithm SHA256 | ForEach-Object {
        "$($_.Hash.ToLowerInvariant())  $([IO.Path]::GetFileName($_.Path))"
    } | Set-Content -Encoding ascii (Join-Path $dist.FullName "SHA256SUMS-$version.txt")
    $outputs
} finally {
    Pop-Location
}
