# Local tools are fallbacks for a fresh PowerShell session. build.ps1 restores
# the process environment after each edition, including failed builds.
function Initialize-LunarisBuildEnvironment {
    param(
        [Parameter(Mandatory)][string]$Root,
        [switch]$WindowsTarget,
        [switch]$AndroidTarget,
        [switch]$BuildCores,
        [string]$InnoSetup
    )

    $tools = Join-Path $Root 'build/compose-tools'
    $directories = @()
    if (-not (Get-Command cargo.exe -CommandType Application -ErrorAction SilentlyContinue)) {
        $rust = Join-Path $tools 'rustup/toolchains/stable-x86_64-pc-windows-msvc/bin'
        if (Test-Path -LiteralPath (Join-Path $rust 'cargo.exe') -PathType Leaf) {
            $directories += $rust
        } elseif (Test-Path -LiteralPath (Join-Path $HOME '.cargo/bin/cargo.exe') -PathType Leaf) {
            $directories += Join-Path $HOME '.cargo/bin'
        }
    }
    if ($BuildCores -and -not (Get-Command go.exe -CommandType Application -ErrorAction SilentlyContinue)) {
        $go = Join-Path $Root 'build/qwdtt-tools/go/bin'
        if (Test-Path -LiteralPath (Join-Path $go 'go.exe') -PathType Leaf) { $directories += $go }
    }
    if ($WindowsTarget) {
        $wix = Join-Path $tools 'wix'
        if ((-not (Get-Command candle.exe -CommandType Application -ErrorAction SilentlyContinue) -or
             -not (Get-Command light.exe -CommandType Application -ErrorAction SilentlyContinue)) -and
            (Test-Path -LiteralPath (Join-Path $wix 'candle.exe') -PathType Leaf) -and
            (Test-Path -LiteralPath (Join-Path $wix 'light.exe') -PathType Leaf)) {
            $directories += $wix
        }
        if (-not $InnoSetup -and -not (Get-Command ISCC.exe -CommandType Application -ErrorAction SilentlyContinue)) {
            $inno = Get-ChildItem -LiteralPath $tools -Directory -Filter 'inno-*' -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match '^inno-\d+\.\d+(\.\d+){0,2}$' -and
                    (Test-Path -LiteralPath (Join-Path $_.FullName 'ISCC.exe') -PathType Leaf) } |
                Sort-Object { [version]$_.Name.Substring(5) } -Descending | Select-Object -First 1
            if ($inno) { $directories += $inno.FullName }
        }
    }
    if ($directories) { $env:Path = ($directories + $env:Path) -join [IO.Path]::PathSeparator }

    if ($AndroidTarget) {
        if (-not $env:ANDROID_HOME) {
            $env:ANDROID_HOME = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT }
                else { Join-Path $env:LOCALAPPDATA 'Android/Sdk' }
        }
        if (-not $env:NDK_HOME) {
            $env:NDK_HOME = if ($env:ANDROID_NDK_HOME) { $env:ANDROID_NDK_HOME }
                else { Join-Path $env:ANDROID_HOME 'ndk/28.2.13676358' }
        }
        if (-not (Test-Path -LiteralPath $env:NDK_HOME -PathType Container)) {
            throw "Android NDK not found at $env:NDK_HOME. Set NDK_HOME to the Android NDK 28.2 directory."
        }
    }
}
