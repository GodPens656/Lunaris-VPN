param(
    [ValidateSet('windows', 'apk', 'all')][string]$Target = 'all',
    [string]$BuildDir = (Join-Path ([System.IO.Path]::GetTempPath()) 'lunaris-compose-release'),
    [string]$Gradle,
    [string]$InnoSetup,
    [switch]$UsePreparedCores,
    [switch]$VerifyAtlasOnly,
    [string]$OutputDir
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
. (Join-Path $PSScriptRoot 'gradle_release_log.ps1')
$python = Join-Path $root '.venv/Scripts/python.exe'
if (-not (Test-Path -LiteralPath $python)) { $python = 'python' }
$windows = $Target -in @('all', 'windows')
$android = $Target -in @('all', 'apk')
$version = ((Select-String -Path (Join-Path $root 'app/compose/gradle.properties') -Pattern '^lunaris.version=(.+)$').Matches[0]).Groups[1].Value

function Check-Step([string]$name) {
    if ($LASTEXITCODE -ne 0) { throw "$name failed ($LASTEXITCODE)" }
}

function Confirm-WindowsAtlas([string]$UiJarFile, [string]$MsiFile, [string]$ExeFile, [switch]$AuditExisting, [string]$Receipt) {
    if ($AuditExisting) {
        # The current staged JAR may already have been recompiled. Inspect the actual MSI member instead.
        & (Join-Path $PSScriptRoot 'verify_windows_atlas_msi.ps1') -Msi $MsiFile
    } else {
        & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') bundle $UiJarFile
        Check-Step 'Windows UI JAR atlas'
        & (Join-Path $PSScriptRoot 'verify_windows_atlas_msi.ps1') -Msi $MsiFile -UiJar $UiJarFile
    }
    $checkArgs = @('wrapped', $MsiFile, $ExeFile)
    if ($Receipt) { $checkArgs += @('--receipt', $Receipt) }
    & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') @checkArgs
    Check-Step 'Final EXE / validated MSI identity'
}

Push-Location $root
try {
    & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') source
    Check-Step 'Bundled atlas source'
    $BuildDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($BuildDir)
    $project = Join-Path $BuildDir 'app/compose'
    if (-not $OutputDir) { $OutputDir = Join-Path $root 'dist' }
    $OutputDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDir)
    $uiJar = Join-Path $project 'ui/build/libs/ui-desktop.jar'
    $runId = [guid]::NewGuid().ToString('N')
    $msiDir = Join-Path $project ("ui/build/compose/isolated-msi/" + $runId)
    $oldMsi = Join-Path $project 'ui/build/compose/binaries/main/msi/lunaris-payload.msi'
    if ($VerifyAtlasOnly) {
        # Audits already-built files. No compiler, installers, Gradle, or network.
        if ($android) {
            & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') bundle (Join-Path $OutputDir "LunarisClient-$version-arm64.apk")
            Check-Step 'Actual Android installer atlas'
        }
        if ($windows) {
            $exe = Join-Path $OutputDir "LunarisClient-$version-windows-x64.exe"
            $receipt = "$exe.atlas.json"
            if (Test-Path -LiteralPath $receipt -PathType Leaf) {
                # Read only this EXE. An audit must not keep the active jpackage output locked.
                $scratch = Join-Path ([IO.Path]::GetTempPath()) ('lunaris-atlas-audit-' + $runId)
                $null = [IO.Directory]::CreateDirectory($scratch)
                $auditMsi = Join-Path $scratch 'audited-payload.msi'
                try {
                    & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') extract-receipt $exe $receipt $auditMsi
                    Check-Step 'Extract verified MSI from Windows EXE'
                    & (Join-Path $PSScriptRoot 'verify_windows_atlas_msi.ps1') -Msi $auditMsi
                } finally {
                    try {
                        if ([IO.File]::Exists($auditMsi)) { [IO.File]::Delete($auditMsi) }
                        if ([IO.Directory]::Exists($scratch)) { [IO.Directory]::Delete($scratch, $false) }
                    } catch { Write-Warning "Temporary audit copy is still in use: $scratch" }
                }
            } elseif (Test-Path -LiteralPath $oldMsi -PathType Leaf) {
                Confirm-WindowsAtlas $uiJar $oldMsi $exe -AuditExisting
            } else {
                throw "No matching atlas receipt or legacy MSI for $exe. Rebuild once or restore the matching .atlas.json."
            }
        }
        return
    }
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
    & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') prepare $project $Target
    Check-Step 'Release atlas resource caches'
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

    # A previous Compose/AGP cache can contain removed JPG/PNG even with a clean source
    # tree. Do not restore an old cache entry after our surgical resource invalidation.
    $gradleArgs = @('-p', $project) + $tasks + @('--no-build-cache', '--console=plain')
    if ($windows) { $gradleArgs += "-Plunaris.msiRunId=$runId" }
    $gradleLog = Join-Path $BuildDir ('.lunaris-release-logs/gradle-' + $runId + '.log')
    Invoke-LunarisReleaseGradle -Executable $Gradle -Arguments $gradleArgs -Log $gradleLog
    $pending = @()
    if ($android) {
        $apk = Join-Path $project 'androidApp/build/outputs/apk/release/androidApp-release.apk'
        & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') bundle $apk
        Check-Step 'Actual Android installer atlas'
        & $python scripts/verify_android_package.py $apk --compose
        Check-Step 'APK cores'
        $pending += [pscustomobject]@{ Source = $apk; Name = "LunarisClient-$version-arm64.apk" }
    }
    if ($windows) {
        $msi = Join-Path $msiDir "LunarisClient-$version.msi"
        if (-not (Test-Path -LiteralPath $msi -PathType Leaf)) { throw "Missing exact release MSI: $msi" }
        # The wrapper cannot overwrite a previously verified dist EXE before inspection.
        $candidateDir = Join-Path $project ('ui/build/atlas-installer-candidates/' + $runId)
        $null = New-Item -ItemType Directory -Force $candidateDir
        & (Join-Path $PSScriptRoot 'package_windows_installer.ps1') -Project $project -Version $version `
            -Payload $msi -Output $candidateDir -InnoSetup $InnoSetup
        $exeName = "LunarisClient-$version-windows-x64.exe"
        $candidateExe = Join-Path $candidateDir $exeName
        $wrappedMsi = Join-Path $candidateDir 'lunaris-payload.msi'
        $wrapReceipt = Join-Path $candidateDir ($exeName + '.atlas.json')
        Confirm-WindowsAtlas $uiJar $wrappedMsi $candidateExe -Receipt $wrapReceipt
        $pending += [pscustomobject]@{ Source = $candidateExe; Name = $exeName }
    }
    # Publish only this run's verified targets, and only after ALL requested checks.
    $dist = New-Item -ItemType Directory -Force $OutputDir
    $outputs = @()
    foreach ($candidate in $pending) {
        $file = Join-Path $dist.FullName $candidate.Name
        if ($windows -and $candidate.Name -eq $exeName) {
            Move-Item -LiteralPath $candidate.Source -Destination $file -Force
            # A small local inspection receipt is sufficient to audit this exact EXE
            # later; unlike the legacy path it never holds an MSI open across builds.
            Move-Item -LiteralPath $wrapReceipt -Destination "$file.atlas.json" -Force
        } else {
            Copy-Item -LiteralPath $candidate.Source -Destination $file -Force
        }
        $outputs += $file
    }
    if ($windows) {
        # Only intermediate files created by THIS run; never touch an earlier locked
        # folder, the application, the owner's cache, or any previous dist files.
        foreach ($tempFile in @($msi, $wrappedMsi)) {
            try { if ([IO.File]::Exists($tempFile)) { [IO.File]::Delete($tempFile) } }
            catch { Write-Warning "Verified release is intact; temporary MSI still in use: $tempFile" }
        }
        foreach ($tempDir in @($msiDir, $candidateDir)) {
            try { if ([IO.Directory]::Exists($tempDir)) { [IO.Directory]::Delete($tempDir, $false) } }
            catch { Write-Verbose "Retained nonempty run directory: $tempDir" }
        }
    }
    $outputs | ForEach-Object { Get-FileHash -LiteralPath $_ -Algorithm SHA256 } | ForEach-Object {
        "$($_.Hash.ToLowerInvariant())  $([IO.Path]::GetFileName($_.Path))"
    } | Set-Content -Encoding ascii (Join-Path $dist.FullName "SHA256SUMS-$version.txt")
    $outputs
} finally {
    Pop-Location
}
