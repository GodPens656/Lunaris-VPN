param([string]$InstallDir = (Join-Path $env:LOCALAPPDATA 'LunarisClient'))

$ErrorActionPreference = 'Stop'
$executable = Join-Path $InstallDir 'LunarisClient.exe'
if (-not (Test-Path -LiteralPath $executable)) {
    throw 'Install Lunaris client with the Windows setup in dist or pass its installation directory.'
}
& $executable
