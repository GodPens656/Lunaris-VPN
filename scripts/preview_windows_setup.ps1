# Render the real controls without embedding or running an MSI.
$ErrorActionPreference = 'Stop'
Push-Location (Split-Path -Parent $PSScriptRoot)
try {
$folder=(New-Item -ItemType Directory -Force build/lunaris-wizard/preview).FullName
$src=(Resolve-Path app/compose/installer).Path
$fw=Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
& "$fw/csc.exe" /nologo /target:exe /main:LunarisSetup.Preview /platform:x64 /codepage:65001 `
    "/lib:$fw\WPF" `
    /r:PresentationCore.dll,PresentationFramework.dll,WindowsBase.dll,System.Xaml.dll `
    "/out:$folder\preview.exe" `
    "/resource:$src\Setup.xaml,Setup.xaml" `
    "/resource:$PWD\app\compose\ui\src\commonMain\composeResources\drawable\lunaris_brand.png,icon.png" `
    "$src\Installer.cs" "$src\FolderPicker.cs" "$src\Setup.cs" `
    scripts\WindowsSetupPreview.cs
if ($LASTEXITCODE) { throw 'Preview compilation failed' }
& "$folder\preview.exe" $folder
if ($LASTEXITCODE) { throw 'Preview checks failed' }
Write-Output $folder
} finally {
    Pop-Location
}
