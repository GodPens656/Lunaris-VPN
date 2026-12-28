param(
    [Parameter(Mandatory)][string]$Project,
    [Parameter(Mandatory)][string]$Version,
    [Parameter(Mandatory)][string]$Payload,
    [Parameter(Mandatory)][string]$Output,
    [string]$InnoSetup,
    [switch]$Lite
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'windows_cabinet.ps1')
if (-not $InnoSetup) {
    $InnoSetup = (Get-Command ISCC.exe -ErrorAction SilentlyContinue).Source
    if (-not $InnoSetup) {
        $InnoSetup = @(
            "$env:LOCALAPPDATA/Programs/Inno Setup 6/ISCC.exe",
            "${env:ProgramFiles(x86)}/Inno Setup 6/ISCC.exe",
            "$env:ProgramFiles/Inno Setup 7/ISCC.exe"
        ) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    }
}
if (-not $InnoSetup) { throw 'Set -InnoSetup to ISCC.exe from Inno Setup 6.6 or later.' }
$InnoSetup = (Resolve-Path -LiteralPath $InnoSetup).Path

function Read-MsiValue($Database, [string]$Query) {
    $view = $Database.OpenView($Query)
    $row = $null
    try {
        [void]$view.Execute()
        $row = $view.Fetch()
        if ($null -eq $row) { throw "MSI is missing a required record: $Query" }
        return [string]$row.StringData(1)
    } finally {
        if ($null -ne $row) { [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($row) }
        [void]$view.Close()
        [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($view)
    }
}

function Write-MsiValue($Database, [string]$Query) {
    $view = $Database.OpenView($Query)
    try { [void]$view.Execute() }
    catch { throw "MSI operation failed: $Query. $($_.Exception.Message)" }
    finally {
        [void]$view.Close()
        [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($view)
    }
}

# jpackage uses a deterministic ProductCode and excludes equal versions from upgrades.
# Prepare a distinct package and let the normal MSI upgrade transaction handle old installations.
# Never put a long-lived/readable audit payload in the directory owned and
# cleaned by Gradle's packageMsi task. The caller supplies its private work dir.
$payloadDir = (Get-Item -LiteralPath $Payload).Directory.FullName
$outputDir = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Output)
if ([string]::Equals($payloadDir.TrimEnd('\'), $outputDir.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
    throw 'The wrapper output directory must be separate from the Gradle MSI output directory.'
}
$copy = Join-Path $outputDir 'lunaris-payload.msi'
Copy-Item -LiteralPath $Payload -Destination $copy -Force
$scratch = [IO.Directory]::CreateDirectory((Join-Path $outputDir ('cab-' + [guid]::NewGuid().ToString('N')))).FullName
$installer = New-Object -ComObject WindowsInstaller.Installer
$database = $installer.OpenDatabase($copy, 1)
try {
    $upgradeCode = Read-MsiValue $database 'SELECT `Value` FROM `Property` WHERE `Property` = ''UpgradeCode'''
    $msiVersion = Read-MsiValue $database 'SELECT `Value` FROM `Property` WHERE `Property` = ''ProductVersion'''
    if ($msiVersion -ne $Version) { throw "Unexpected MSI ProductVersion $msiVersion" }
    Set-StoredCabinet $installer $database (Get-Item -LiteralPath $Payload).FullName $scratch
    $productCode = [guid]::NewGuid().ToString('B').ToUpperInvariant()
    # Re-evaluate the desktop shortcut condition on same-package repairs as well as upgrades.
    $desktop = ' WHERE `Directory_` = ''DesktopFolder'' AND `Condition` = ''JP_INSTALL_DESKTOP_SHORTCUT'''
    $attributes = [int](Read-MsiValue $database ('SELECT `Attributes` FROM `Component`' + $desktop))
    Write-MsiValue $database ('UPDATE `Component` SET `Attributes` = ' + ($attributes -bor 64) + $desktop)
    Write-MsiValue $database ('UPDATE `Property` SET `Value` = ''{0}'' WHERE `Property` = ''ProductCode''' -f $productCode)
    $older = [int](Read-MsiValue $database 'SELECT `Attributes` FROM `Upgrade` WHERE `ActionProperty` = ''JP_UPGRADABLE_FOUND''')
    $newer = [int](Read-MsiValue $database 'SELECT `Attributes` FROM `Upgrade` WHERE `ActionProperty` = ''JP_DOWNGRADABLE_FOUND''')
    # Attributes belongs to the Upgrade table's primary key and must be replaced with its row.
    Write-MsiValue $database 'DELETE FROM `Upgrade` WHERE `ActionProperty` = ''JP_UPGRADABLE_FOUND'''
    Write-MsiValue $database 'DELETE FROM `Upgrade` WHERE `ActionProperty` = ''JP_DOWNGRADABLE_FOUND'''
    Write-MsiValue $database ('INSERT INTO `Upgrade` (`UpgradeCode`, `VersionMax`, `Attributes`, `ActionProperty`) VALUES (''{0}'',''{1}'',{2},''JP_UPGRADABLE_FOUND'')' -f $upgradeCode, $Version, ($older -bor 512))
    Write-MsiValue $database ('INSERT INTO `Upgrade` (`UpgradeCode`, `VersionMin`, `Attributes`, `ActionProperty`) VALUES (''{0}'',''{1}'',{2},''JP_DOWNGRADABLE_FOUND'')' -f $upgradeCode, $Version, (($newer -band (-bnot 256)) -bor 2))
    $initialize = [int](Read-MsiValue $database 'SELECT `Sequence` FROM `InstallExecuteSequence` WHERE `Action` = ''InstallInitialize''')
    $components = [int](Read-MsiValue $database 'SELECT `Sequence` FROM `InstallExecuteSequence` WHERE `Action` = ''ProcessComponents''')
    if ($components -le $initialize + 1) { throw 'Unexpected jpackage MSI execution sequence.' }
    Write-MsiValue $database ('UPDATE `InstallExecuteSequence` SET `Sequence` = {0} WHERE `Action` = ''RemoveExistingProducts''' -f ($initialize + 1))
    $info = $database.SummaryInformation(1)
    try {
        $info.Property(9) = [guid]::NewGuid().ToString('B').ToUpperInvariant()
        $info.Persist()
    } finally { [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($info) }
    $database.Commit()
} finally {
    [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($database)
    [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($installer)
    if ([IO.Path]::GetDirectoryName($scratch) -eq $outputDir.TrimEnd('\') -and
        [IO.Path]::GetFileName($scratch) -match '^cab-[0-9a-f]{32}$') {
        Remove-Item -LiteralPath $scratch -Recurse -Force
    }
}

& (Join-Path $PSScriptRoot 'compile_windows_setup.ps1') -Project $Project -Version $Version `
    -Output $outputDir -InnoSetup $InnoSetup -ProductCode $productCode -UpgradeCode $upgradeCode -Lite:$Lite
