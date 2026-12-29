param(
    [ValidateSet('windows', 'apk', 'all')][string]$Target = 'all',
    [string]$BuildDir,
    [string]$Gradle,
    [string]$InnoSetup,
    [switch]$UsePreparedCores,
    [switch]$VerifyAtlasOnly,
    [string]$OutputDir,
    [switch]$Lite,
    [switch]$Standard
)

$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
. (Join-Path $PSScriptRoot 'gradle_release_log.ps1')
$python = Join-Path $root '.venv/Scripts/python.exe'
if (-not (Test-Path -LiteralPath $python)) { $python = 'python' }
$windows = $Target -in @('all', 'windows')
$android = $Target -in @('all', 'apk')
$version = ((Select-String -Path (Join-Path $root 'app/compose/gradle.properties') -Pattern '^lunaris.version=(.+)$').Matches[0]).Groups[1].Value
if (-not $BuildDir) { $BuildDir = Join-Path ([IO.Path]::GetTempPath()) "lunaris-compose-$version" }

if ($Lite -and $Standard) { throw 'Choose only -Lite or -Standard, or omit both to build both editions.' }

# Both installers update the same app. Defaults and update channel are edition-specific.
$edition = if ($Lite) { 'lite' } else { 'standard' }
$suffix = if ($Lite) { '-lite' } else { '' }
$releaseStem = "LunarisClient-$version$suffix"
$apkName = "$releaseStem-arm64.apk"
$exeName = "$releaseStem-windows-x64.exe"

function Check-Step([string]$name) {
    if ($LASTEXITCODE -ne 0) { throw "$name failed ($LASTEXITCODE)" }
}

# Stage the whole batch and verify every file before replacing dist. Keep exact
# copies of previous artifacts (including their receipts/checksums/signatures).
function Publish-LunarisFiles([string]$Destination, [object[]]$Candidates) {
    $directory = New-Item -ItemType Directory -Force $Destination
    $stamp = (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [Guid]::NewGuid().ToString('N').Substring(0,8)
    $backupDir = Join-Path $directory.FullName ('previous-releases/' + $stamp)
    $prepared = @()
    $committed = @()
    foreach ($candidate in $Candidates) {
        if ([IO.Path]::GetFileName($candidate.Name) -cne $candidate.Name -or -not (Test-Path -LiteralPath $candidate.Source -PathType Leaf)) {
            throw "Missing or invalid prepared release artifact: $($candidate.Name)"
        }
        $dest = Join-Path $directory.FullName $candidate.Name
        $temp = Join-Path $directory.FullName ('.pending-' + $stamp + '-' + $candidate.Name)
        $expected = (Get-FileHash -LiteralPath $candidate.Source -Algorithm SHA256).Hash
        Copy-Item -LiteralPath $candidate.Source -Destination $temp
        if ((Get-FileHash -LiteralPath $temp -Algorithm SHA256).Hash -cne $expected) {
            throw "Candidate copy failed integrity check: $($candidate.Name)"
        }
        $existed = Test-Path -LiteralPath $dest -PathType Leaf
        $backup = $null
        if ($existed) {
            $null = New-Item -ItemType Directory -Force $backupDir
            $backup = Join-Path $backupDir $candidate.Name
            Copy-Item -LiteralPath $dest -Destination $backup
            if ((Get-FileHash -LiteralPath $backup -Algorithm SHA256).Hash -cne (Get-FileHash -LiteralPath $dest -Algorithm SHA256).Hash) {
                throw "Could not preserve previous release artifact: $($candidate.Name)"
            }
        }
        $prepared += [PSCustomObject]@{ Destination = $dest; Temporary = $temp; Backup = $backup; Expected = $expected }
    }
    try {
        foreach ($file in $prepared) {
            if ($file.Backup) {
                # PowerShell can coerce null to an empty path for File.Replace.
                # Retain this exact temporary rollback file until the batch succeeds.
                [IO.File]::Replace($file.Temporary, $file.Destination, ($file.Temporary + '.pre-replace'))
            } else {
                [IO.File]::Move($file.Temporary, $file.Destination)
            }
            $committed += $file
            if ((Get-FileHash -LiteralPath $file.Destination -Algorithm SHA256).Hash -cne $file.Expected) {
                throw "Published file changed unexpectedly: $($file.Destination)"
            }
        }
    } catch {
        # Restore only files replaced by this invocation. Keep new outputs safely
        # in their pending names, rather than deleting published or user files.
        foreach ($file in $committed) {
            if ($file.Backup) {
                $restore = $file.Temporary + '.restore'
                Copy-Item -LiteralPath $file.Backup -Destination $restore
                [IO.File]::Replace($restore, $file.Destination, $file.Temporary)
            } else {
                [IO.File]::Move($file.Destination, $file.Temporary)
            }
        }
        throw
    }
    foreach ($file in $committed) {
        $temporaryOld = $file.Temporary + '.pre-replace'
        if ([IO.File]::Exists($temporaryOld)) {
            try { [IO.File]::Delete($temporaryOld) }
            catch { Write-Warning "Retained duplicate temporary backup: $temporaryOld" }
        }
    }
    if (Test-Path -LiteralPath $backupDir) { Write-Host "Previous releases preserved: $backupDir" }
}

# No edition switch means build both variants, or audit both. The two Gradle
# invocations run sequentially, share prepared cores, and never race staging.
if (-not $Lite -and -not $Standard) {
    if (-not $OutputDir) { $OutputDir = Join-Path $root 'dist' }
    $OutputDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputDir)
    $BuildDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($BuildDir)
    $self = Join-Path $PSScriptRoot 'build.ps1'
    $common = @{ Target = $Target; BuildDir = $BuildDir; UsePreparedCores = $UsePreparedCores }
    if ($Gradle) { $common.Gradle = $Gradle }
    if ($InnoSetup) { $common.InnoSetup = $InnoSetup }
    if ($VerifyAtlasOnly) {
        & $self @common -Standard -OutputDir $OutputDir -VerifyAtlasOnly
        & $self @common -Lite -OutputDir $OutputDir -VerifyAtlasOnly
        return
    }
    $batch = Join-Path $BuildDir ('dual-edition-candidates/' + [Guid]::NewGuid().ToString('N'))
    $null = New-Item -ItemType Directory -Force $batch
    & $self @common -Standard -OutputDir $batch | Out-Null
    # The first completed edition has already prepared the requested cores.
    $common.UsePreparedCores = $true
    & $self @common -Lite -OutputDir $batch | Out-Null
    $verified = @()
    foreach ($suffix in @('', '-lite')) {
        $stem = "LunarisClient-$version$suffix"
        $names = @("SHA256SUMS-$version$suffix.txt")
        if ($android) { $names += "$stem-arm64.apk" }
        if ($windows) {
            $name = "$stem-windows-x64.exe"
            $names += @($name, "$name.sig", "$name.atlas.json")
            & $python (Join-Path $PSScriptRoot 'sign_windows_update.py') --exe (Join-Path $batch $name) --verify
            Check-Step "Detached signature of $name"
        }
        foreach ($name in $names) { $verified += [pscustomobject]@{ Source = (Join-Path $batch $name); Name = $name } }
    }
    Publish-LunarisFiles $OutputDir $verified
    foreach ($candidate in $verified) {
        if ($candidate.Name.EndsWith('.exe')) {
            & $python (Join-Path $PSScriptRoot 'sign_windows_update.py') --exe (Join-Path $OutputDir $candidate.Name) --verify
            Check-Step "Final detached signature of $($candidate.Name)"
        }
    }
    $verified | Where-Object { $_.Name -match '\.(exe|sig|apk)$' } | ForEach-Object { Join-Path $OutputDir $_.Name }
    # This directory and these exact files were created solely for this batch.
    foreach ($candidate in $verified) {
        try { [IO.File]::Delete($candidate.Source) }
        catch { Write-Warning "Retained generated candidate: $($candidate.Source)" }
    }
    try { [IO.Directory]::Delete($batch, $false) }
    catch { Write-Verbose "Retained nonempty batch directory: $batch" }
    return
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

$originalEnvironment = @{}
foreach ($name in @(
    'Path', 'ANDROID_HOME', 'NDK_HOME',
    'CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER', 'CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS',
    'CC_aarch64_linux_android', 'CFLAGS_aarch64_linux_android', 'AR_aarch64_linux_android'
)) {
    $value = [Environment]::GetEnvironmentVariable($name)
    # Preserve missing variables instead of leaving empty strings in PowerShell 7.5+.
    if ($null -eq $value) { $value = [NullString]::Value }
    $originalEnvironment[$name] = $value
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
            & $python (Join-Path $PSScriptRoot 'verify_release_atlas.py') bundle (Join-Path $OutputDir $apkName)
            Check-Step 'Actual Android installer atlas'
        }
        if ($windows) {
            $exe = Join-Path $OutputDir $exeName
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
            & $python (Join-Path $PSScriptRoot 'sign_windows_update.py') --exe $exe --verify
            Check-Step 'Existing detached Windows update signature'
        }
        return
    }
    . (Join-Path $PSScriptRoot 'build_environment.ps1')
    Initialize-LunarisBuildEnvironment -Root $root -WindowsTarget:$windows -AndroidTarget:$android `
        -BuildCores:(-not $UsePreparedCores) -InnoSetup $InnoSetup
    if ($windows) {
        # Initialize/check the dedicated signer before compiling the pinned public
        # key. A missing key for an existing pin is an error, never a new identity.
        & $python (Join-Path $PSScriptRoot 'sign_windows_update.py') --init
        Check-Step 'Windows release signing key'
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
    $gradleArgs = @('-p', $project) + $tasks + @('--no-build-cache', '--console=plain', "-Plunaris.edition=$edition")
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
        & $python (Join-Path $PSScriptRoot 'verify_ui_edition.py') $apk $edition
        Check-Step 'Android UI edition'
        $pending += [pscustomobject]@{ Source = $apk; Name = $apkName }
    }
    if ($windows) {
        & $python (Join-Path $PSScriptRoot 'verify_ui_edition.py') $uiJar $edition
        Check-Step 'Windows UI edition'
        $msi = Join-Path $msiDir "LunarisClient-$version.msi"
        if (-not (Test-Path -LiteralPath $msi -PathType Leaf)) { throw "Missing exact release MSI: $msi" }
        # The wrapper cannot overwrite a previously verified dist EXE before inspection.
        $candidateDir = Join-Path $project ('ui/build/atlas-installer-candidates/' + $runId)
        $null = New-Item -ItemType Directory -Force $candidateDir
        & (Join-Path $PSScriptRoot 'package_windows_installer.ps1') -Project $project -Version $version `
            -Payload $msi -Output $candidateDir -InnoSetup $InnoSetup -Lite:$Lite
        $candidateExe = Join-Path $candidateDir $exeName
        $wrappedMsi = Join-Path $candidateDir 'lunaris-payload.msi'
        $wrapReceipt = Join-Path $candidateDir ($exeName + '.atlas.json')
        Confirm-WindowsAtlas $uiJar $wrappedMsi $candidateExe -Receipt $wrapReceipt
        # The detached signature is tied to the exact final asset basename and
        # bytes, AFTER all wrapper and atlas validation.
        & $python (Join-Path $PSScriptRoot 'sign_windows_update.py') --exe $candidateExe
        Check-Step 'Sign Windows updater asset'
        & $python (Join-Path $PSScriptRoot 'sign_windows_update.py') --exe $candidateExe --verify
        Check-Step 'Verify Windows updater asset signature'
        $pending += [pscustomobject]@{ Source = $candidateExe; Name = $exeName }
        $pending += [pscustomobject]@{ Source = "$candidateExe.sig"; Name = "$exeName.sig" }
    }
    # Prepare the checksum manifest and complete release set before publishing.
    $manifestName = "SHA256SUMS-$version$suffix.txt"
    $manifestDir = Join-Path $BuildDir ('.lunaris-release-logs/' + $runId)
    $null = New-Item -ItemType Directory -Force $manifestDir
    $checksums = Join-Path $manifestDir $manifestName
    $pending | ForEach-Object {
        "$((Get-FileHash -LiteralPath $_.Source -Algorithm SHA256).Hash.ToLowerInvariant())  $($_.Name)"
    } | Set-Content -Encoding ascii -LiteralPath $checksums
    $releaseFiles = @($pending) + @([pscustomobject]@{ Source = $checksums; Name = $manifestName })
    if ($windows) { $releaseFiles += [pscustomobject]@{ Source = $wrapReceipt; Name = "$exeName.atlas.json" } }
    Publish-LunarisFiles $OutputDir $releaseFiles
    $outputs = $pending | ForEach-Object { Join-Path $OutputDir $_.Name }
    if ($windows) {
        & $python (Join-Path $PSScriptRoot 'sign_windows_update.py') --exe (Join-Path $OutputDir $exeName) --verify
        Check-Step 'Final detached signature'
    }
    if ($windows) {
        # Only intermediate files created by THIS run; never touch an earlier locked
        # folder, the application, the owner's cache, or any previous dist files.
        foreach ($tempFile in @($msi, $wrappedMsi, $candidateExe, "$candidateExe.sig", $wrapReceipt)) {
            try { if ([IO.File]::Exists($tempFile)) { [IO.File]::Delete($tempFile) } }
            catch { Write-Warning "Verified release is intact; temporary MSI still in use: $tempFile" }
        }
        foreach ($tempDir in @($msiDir, $candidateDir)) {
            try { if ([IO.Directory]::Exists($tempDir)) { [IO.Directory]::Delete($tempDir, $false) } }
            catch { Write-Verbose "Retained nonempty run directory: $tempDir" }
        }
    }
    $outputs
} finally {
    Pop-Location
    foreach ($name in $originalEnvironment.Keys) {
        [Environment]::SetEnvironmentVariable($name, $originalEnvironment[$name])
    }
}
