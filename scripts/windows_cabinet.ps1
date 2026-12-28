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

# Store the files in MSI sequence order. Inno compresses the whole MSI once,
# so matching ranges across the bundled engines can share a dictionary.
function Set-StoredCabinet($installer, $database, [string]$source, [string]$work) {
    $stream = Read-MsiValue $database 'SELECT `Cabinet` FROM `Media` WHERE `DiskId` = 1'
    if ($stream -cne '#Data.cab') { throw 'Expected one embedded jpackage Data.cab.' }
    $files = [ordered]@{}
    $view = $database.OpenView('SELECT `File`, `FileSize` FROM `File` ORDER BY `Sequence`')
    try {
        $view.Execute()
        while ($null -ne ($row = $view.Fetch())) {
            $id = $row.StringData(1)
            if ($id -cnotmatch '^[A-Za-z_][A-Za-z0-9_.]{0,71}$') { throw "Invalid cabinet file ID: $id" }
            $files.Add($id, $row.IntegerData(2))
        }
    } finally {
        $view.Close()
        [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($view)
    }
    $cab = Join-Path $work 'input.cab'
    Export-Cabinet $source 'Data.cab' $cab
    $dir = [IO.Directory]::CreateDirectory((Join-Path $work 'src')).FullName
    # expand uses the archive name for a single member unless given an explicit destination.
    if ($files.Count -eq 1) {
        & "$env:SystemRoot\System32\expand.exe" $cab (Join-Path $dir (@($files.Keys)[0])) | Out-Null
    } else {
        & "$env:SystemRoot\System32\expand.exe" $cab '-F:*' $dir | Out-Null
    }
    if ($LASTEXITCODE -or [IO.Directory]::GetFiles($dir).Length -ne $files.Count) { throw 'Cannot expand jpackage cabinet.' }
    $directives = @('.OPTION EXPLICIT', '.Set CabinetNameTemplate=stored.cab', '.Set DiskDirectoryTemplate=.',
        '.Set Cabinet=on', '.Set Compress=off', '.Set MaxDiskSize=0', '.Set MaxCabinetSize=0',
        '.Set FolderSizeThreshold=0', '.Set FolderFileCountThreshold=0')
    $members = foreach ($id in $files.Keys) {
        if ((Get-Item -LiteralPath (Join-Path $dir $id)).Length -ne $files[$id]) { throw "Wrong file size: $id" }
        "src\$id $id"
    }
    Push-Location $work
    try {
        $directives + $members | Set-Content -Encoding ascii -LiteralPath 'stored.ddf'
        & "$env:SystemRoot\System32\makecab.exe" /V0 /F stored.ddf | Out-Null
        if ($LASTEXITCODE) { throw 'Cannot build stored MSI cabinet.' }
    } finally { Pop-Location }
    $record = $installer.CreateRecord(1)
    $view = $database.OpenView('UPDATE `_Streams` SET `Data` = ? WHERE `Name` = ''Data.cab''')
    try {
        $record.SetStream(1, (Join-Path $work 'stored.cab'))
        $view.Execute($record)
    } finally {
        $view.Close()
        [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($view)
        [void][Runtime.InteropServices.Marshal]::FinalReleaseComObject($record)
    }
}
