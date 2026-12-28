# Wrap an already prepared, per-user MSI. Keep the payload byte-for-byte auditable.
param(
    [Parameter(Mandatory)][string]$Project,
    [Parameter(Mandatory)][version]$Version,
    [Parameter(Mandatory)][string]$Output,
    [Parameter(Mandatory)][string]$InnoSetup,
    [Parameter(Mandatory)][guid]$ProductCode,
    [Parameter(Mandatory)][guid]$UpgradeCode,
    [switch]$Lite
)
$ErrorActionPreference = 'Stop'
$brand = Join-Path $Project 'ui/build/installer-resources/common'
$src = Join-Path $Project 'installer'
$payload = Join-Path $Output 'lunaris-payload.msi'
$inner = (New-Item -ItemType Directory (Join-Path $Output ('engine-' + [guid]::NewGuid().ToString('N')))).FullName
$editionDefines = @()
$suffix = ''
if ($Lite) { $editionDefines += '/DLiteEdition=1'; $suffix = '-lite' }
$name = "LunarisClient-$Version$suffix-windows-x64.exe"
$product = $ProductCode.ToString('B').ToUpperInvariant()
$upgrade = $UpgradeCode.ToString('B').ToUpperInvariant()
& $InnoSetup @editionDefines "/DReleaseVersion=$Version" "/DReleaseDir=$inner" "/DBrandDir=$brand" "/DPayloadFile=$payload" `
    "/DPayloadProductCode=$product" "/DPayloadUpgradeCode=$upgrade" (Join-Path $src 'lunaris.iss')
if ($LASTEXITCODE -ne 0) { throw "Inno Setup failed ($LASTEXITCODE)." }

$info = Join-Path $inner 'BuildInfo.cs'
@"
using System.Reflection;
[assembly: AssemblyTitle("Lunaris client$suffix Setup")]
[assembly: AssemblyCompany("Lunaris VPN")]
[assembly: AssemblyVersion("$Version")]
static class BuildInfo {
    internal const string Version = "$Version";
    internal const string Upgrade = "$upgrade";
    internal const string Edition = "$suffix";
}
"@ | Set-Content -LiteralPath $info -Encoding ascii
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
$engine = Join-Path $inner $name
$exe = Join-Path $Output $name
$icon = Join-Path $Project 'ui/src/commonMain/composeResources/drawable/lunaris_brand.png'
& "$framework/csc.exe" /nologo /target:winexe /platform:x64 /optimize+ /codepage:65001 `
    "/lib:$framework\WPF" /r:PresentationCore.dll,PresentationFramework.dll,WindowsBase.dll,System.Xaml.dll `
    "/win32icon:$brand\lunaris.ico" "/win32manifest:$src\Setup.manifest" "/out:$exe" `
    "/resource:$engine,setup.exe" "/resource:$src\Setup.xaml,Setup.xaml" "/resource:$icon,icon.png" `
    $info "$src\Installer.cs" "$src\FolderPicker.cs" "$src\Setup.cs"
if ($LASTEXITCODE -ne 0) { throw "Windows setup UI compilation failed ($LASTEXITCODE)." }
# Only the wrapper and its audit payload belong in the candidate directory.
[IO.File]::Delete($engine)
[IO.File]::Delete($info)
if (![IO.Directory]::GetFileSystemEntries($inner).Length) { [IO.Directory]::Delete($inner, $false) }
