# Verify the panorama payload without starting msiexec, installing the app, or modifying the MSI.
# -UiJar: compare a checked build JAR to its MSI File + MsiFileHash records.
# No -UiJar: read the embedded cabinet, expand just that one project JAR and verify its actual bytes.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Msi,
    [string]$UiJar
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$root = (Get-Item -LiteralPath (Join-Path $PSScriptRoot '..')).FullName
$files = Join-Path $root 'app/compose/ui/src/commonMain/composeResources/files'
$codes = @('al','de','dk','ee','fi','gb','lt','nl','pl','ru','se','us')

function Close-Com($o) {
    if ($null -ne $o) { [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($o) }
}
function Read-Rows($db, [string]$sql, [scriptblock]$action) {
    $v = $db.OpenView($sql)
    try {
        [void]$v.Execute()
        while ($null -ne ($r = $v.Fetch())) {
            try { & $action $r } finally { Close-Com $r }
        }
    } finally { [void]$v.Close(); Close-Com $v }
}
function LongName([string]$name) { ($name.Split(':')[0]).Split('|')[-1] }
function Is-ExtraAtlasFile([string]$path) {
    $path = $path.Replace('\','/')
    $name = $path.Split('/')[-1]
    ($path -match '(^|/)(\.?ui-preview|previews?|panorama-packs|atlas-packs|landmarks|realistic)(/|$)') -or
      ($name -match '^(?:atlas-packs-v[0-9]+\.json|[a-z]{2}\.(?:png|jpe?g|webp|gif|bmp|avif))$') -or
      ($name -match '(?:preview|panorama|landmark).*\.(?:png|jpe?g|webp|gif|bmp|avif|zip)$') -or
      ($name -match '(?:atlas|panorama|landmark).*\.(?:zip|tar|gz|7z)$')
}

function Assert-ZipEntryMatches($entry, [string]$source) {
    $f = Get-Item -LiteralPath $source
    if ($entry.Length -ne $f.Length) { throw "Atlas content length differs from source: $($entry.FullName)" }
    $h = [Security.Cryptography.SHA256]::Create()
    $s = $entry.Open()
    try {
        $actual = [BitConverter]::ToString($h.ComputeHash($s))
        $reference = [IO.File]::OpenRead($f.FullName)
        try { $wanted = [BitConverter]::ToString($h.ComputeHash($reference)) } finally { $reference.Dispose() }
    } finally { $s.Dispose(); $h.Dispose() }
    if ($actual -cne $wanted) {
        throw "Atlas content differs from source: $($entry.FullName)"
    }
}

function Assert-UiJar([string]$jar) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $prefix = 'composeResources/dev.sever.client.resources/files/'
    $manifestName = 'atlas-packs-v1.json'
    $expected = @{}
    foreach ($code in $codes) { $expected[$prefix + 'realistic/' + $code + '.webp'] = Join-Path $files ('realistic/' + $code + '.webp') }
    $expected[$prefix + $manifestName] = Join-Path $files $manifestName
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $z = [IO.Compression.ZipFile]::OpenRead($jar)
    try {
        foreach ($e in $z.Entries) {
            $n = $e.FullName
            if ($n.EndsWith('/')) { continue }
            if ($expected.ContainsKey($n)) {
                if ($n -cnotin $expected.Keys -or -not $seen.Add($n)) { throw "Unexpected case or duplicate entry in UI JAR: $n" }
                Assert-ZipEntryMatches $e $expected[$n]
            } elseif ($n -cmatch '^composeResources/dev[.]sever[.]client[.]resources/files/flag_backdrops/[a-z]{2}[.]png$') {
                # These are the app's small flag textures, not downloadable country panoramas.
                $reference = Join-Path $files ('flag_backdrops/' + $n.Split('/')[-1])
                Assert-ZipEntryMatches $e $reference
            } elseif (Is-ExtraAtlasFile $n) { throw "Unexpected panorama source, preview or pack inside UI JAR: $n" }
        }
        if ($seen.Count -ne $expected.Count) { throw 'UI JAR is missing built-in panorama(s) or the pinned manifest.' }
    } finally { $z.Dispose() }
}

# MSI Directory.DefaultDir may be encoded as short|long:source. Only the installed target matters here.
function InstallerPath($directories, [string]$id, [string]$name) {
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    while ($id) {
        if (-not $seen.Add($id) -or -not $directories.ContainsKey($id)) { throw 'MSI contains an invalid directory chain.' }
        $dir = $directories[$id]
        if ($dir.Name -and $dir.Name -ne '.') { $name = $dir.Name + '/' + $name }
        $id = $dir.Parent
    }
    $name
}

# Windows Installer automation's ReadStream returns text/VARIANTs on some PowerShell hosts.
# Use the platform's binary MSI API; no installer entry point besides read-only database queries.
function Export-Cabinet([string]$msiPath, [string]$stream, [string]$destination) {
    if (-not ('Lunaris.Atlas.ReadOnlyCab' -as [type])) {
        Add-Type -TypeDefinition @"
using System;
using System.IO;
using System.Runtime.InteropServices;
namespace Lunaris.Atlas {
 public static class ReadOnlyCab {
  [DllImport("msi.dll", CharSet=CharSet.Unicode)] static extern uint MsiOpenDatabase(string name, IntPtr readOnly, out uint db);
  [DllImport("msi.dll", CharSet=CharSet.Unicode)] static extern uint MsiDatabaseOpenView(uint db,string query,out uint view);
  [DllImport("msi.dll")] static extern uint MsiCreateRecord(uint fields);
  [DllImport("msi.dll", CharSet=CharSet.Unicode)] static extern uint MsiRecordSetString(uint r,uint i,string text);
  [DllImport("msi.dll")] static extern uint MsiViewExecute(uint view,uint param);
  [DllImport("msi.dll")] static extern uint MsiViewFetch(uint view,out uint record);
  [DllImport("msi.dll")] static extern uint MsiRecordDataSize(uint record,uint field);
  [DllImport("msi.dll")] static extern uint MsiRecordReadStream(uint record,uint field,[Out] byte[] buffer,ref uint bytes);
  [DllImport("msi.dll")] static extern uint MsiCloseHandle(uint handle);
  static void Check(uint status) { if(status!=0) throw new IOException("MSI read failed: "+status); }
  public static void Copy(string msi, string name, string output) {
   uint db=0, view=0, param=0, rec=0;
   try {
    Check(MsiOpenDatabase(msi,IntPtr.Zero,out db));
    // The cabinet name is data, never interpolated into a query or a filesystem path.
    Check(MsiDatabaseOpenView(db,"SELECT \u0060Data\u0060 FROM \u0060_Streams\u0060 WHERE \u0060Name\u0060 = ?",out view));
    param=MsiCreateRecord(1); if(param==0) throw new IOException("Cannot allocate MSI record.");
    Check(MsiRecordSetString(param,1,name)); Check(MsiViewExecute(view,param)); Check(MsiViewFetch(view,out rec));
    long expected=MsiRecordDataSize(rec,1), left=expected;
    if(expected<1 || expected>new FileInfo(msi).Length) throw new IOException("Invalid embedded cabinet length.");
    byte[] buf=new byte[65536];
    using(var file=new FileStream(output,FileMode.CreateNew,FileAccess.Write,FileShare.None)) {
     while(left>0) {
      uint n=(uint)Math.Min(buf.Length,left); Check(MsiRecordReadStream(rec,1,buf,ref n));
      if(n==0||n>left) throw new IOException("Truncated embedded cabinet.");
      file.Write(buf,0,(int)n); left-=n;
     }
    }
   } finally { if(rec!=0) MsiCloseHandle(rec); if(param!=0) MsiCloseHandle(param); if(view!=0) MsiCloseHandle(view); if(db!=0) MsiCloseHandle(db); }
  }
 }
}
"@
    }
    [Lunaris.Atlas.ReadOnlyCab]::Copy($msiPath,$stream,$destination)
}

$msiFile = Get-Item -LiteralPath $Msi
if ($msiFile -isnot [IO.FileInfo] -or $msiFile.Extension -ine '.msi') { throw 'Expected a local MSI file.' }
$wi=$null; $db=$null; $temp=$null; $cabFile=$null; $tempJar=$null
try {
    $wi = New-Object -ComObject WindowsInstaller.Installer
    $db = $wi.OpenDatabase($msiFile.FullName, 0)
    $dirs=@{}; $components=@{}
    Read-Rows $db 'SELECT `Directory`, `Directory_Parent`, `DefaultDir` FROM `Directory`' {
        param($r) $dirs[$r.StringData(1)]=@{Parent=$r.StringData(2);Name=(LongName $r.StringData(3))}
    }
    Read-Rows $db 'SELECT `Component`, `Directory_` FROM `Component`' {
        param($r) $components[$r.StringData(1)]=$r.StringData(2)
    }
    $jars=[Collections.Generic.List[object]]::new()
    Read-Rows $db 'SELECT `File`, `FileName`, `FileSize`, `Component_`, `Sequence` FROM `File`' {
        param($r)
        $name=LongName $r.StringData(2)
        $component=$r.StringData(4)
        if (-not $components.ContainsKey($component)) { throw 'MSI contains an invalid component.' }
        $target=InstallerPath $dirs $components[$component] $name
        if (Is-ExtraAtlasFile $target) { throw "Unexpected standalone panorama file in MSI: $target" }
        if ($name -match '^ui-desktop(?:-[0-9a-f]{1,64})?\.jar$') {
            $jars.Add(@{Id=$r.StringData(1);Size=$r.IntegerData(3);Sequence=$r.IntegerData(5)})
        } elseif ($name -match '^ui-desktop.*\.jar$' -and $name -notmatch '^ui-desktop-[0-9]+\.[0-9]+\.[0-9]+(?:-[a-z0-9.]+)*\.jar$') {
            throw "Unexpected extra project UI JAR in MSI: $name"
        }
    }
    if ($jars.Count -ne 1) { throw "Expected one project ui-desktop JAR in MSI; found $($jars.Count)." }
    $item=$jars[0]
    if ($item.Id -notmatch '^[A-Za-z_][A-Za-z0-9_.]{0,71}$' -or $item.Size -lt 1) { throw 'Invalid project JAR metadata in MSI.' }
    $hashes=[Collections.Generic.List[object]]::new()
    Read-Rows $db 'SELECT `File_`, `HashPart1`, `HashPart2`, `HashPart3`, `HashPart4` FROM `MsiFileHash`' {
        param($r) if ($r.StringData(1) -ceq $item.Id) { $hashes.Add([int[]]@($r.IntegerData(2),$r.IntegerData(3),$r.IntegerData(4),$r.IntegerData(5))) }
    }
    if ($hashes.Count -ne 1) { throw 'MSI is missing the exact FileHash for the project UI JAR.' }

    if ($UiJar) {
        $trusted=Get-Item -LiteralPath $UiJar
        if ($trusted -isnot [IO.FileInfo] -or $trusted.Extension -ine '.jar') { throw 'Expected a local project UI JAR.' }
        $jarPath=$trusted.FullName
    } else {
        $media=[Collections.Generic.List[object]]::new()
        Read-Rows $db 'SELECT `LastSequence`, `Cabinet` FROM `Media`' {
            param($r) $media.Add([pscustomobject]@{End=$r.IntegerData(1);Name=$r.StringData(2)})
        }
        $disk=$media | Where-Object End -GE $item.Sequence | Sort-Object End | Select-Object -First 1
        if ($null -eq $disk -or -not $disk.Name.StartsWith('#') -or $disk.Name.Length -lt 2) { throw 'The project UI JAR is not in an embedded MSI cabinet.' }
        $temp=[IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('lunaris-atlas-msi-'+[Guid]::NewGuid().ToString('N')))).FullName
        $cabFile=Join-Path $temp 'payload.cab'
        $tempJar=Join-Path $temp $item.Id
        Export-Cabinet $msiFile.FullName $disk.Name.Substring(1) $cabFile
        $expand=Join-Path ([Environment]::GetFolderPath([Environment+SpecialFolder]::System)) 'expand.exe'
        # Exact MSI file ID only, no wildcards and no installation / execution of any packaged code.
        & $expand $cabFile ('-F:'+$item.Id) $temp | Out-Null
        if ($LASTEXITCODE -ne 0 -or -not [IO.File]::Exists($tempJar)) { throw 'Cannot expand the one embedded UI JAR.' }
        $jarPath=$tempJar
    }
    if ((Get-Item -LiteralPath $jarPath).Length -ne $item.Size) { throw 'Project UI JAR size does not match the MSI payload.' }
    Assert-UiJar $jarPath
    $hash=$wi.FileHash($jarPath,0)
    try {
        for ($i=1;$i -le 4;$i++) {
            if ($hash.IntegerData($i) -ne $hashes[0][$i-1]) { throw 'Project UI JAR hash does not match the MSI payload.' }
        }
    } finally { Close-Com $hash }
    Write-Output "$($msiFile.Name): verified project UI JAR, 12 built-in WebPs and manifest, no separate preview/panorama files."
} finally {
    Close-Com $db; Close-Com $wi
    # Delete only the two exact temporary files created above. No recursive cleanup or app-cache access.
    if ($tempJar -and [IO.File]::Exists($tempJar)) { [IO.File]::Delete($tempJar) }
    if ($cabFile -and [IO.File]::Exists($cabFile)) { [IO.File]::Delete($cabFile) }
    if ($temp -and [IO.Directory]::Exists($temp)) { [IO.Directory]::Delete($temp,$false) }
}
