#ifdef LiteEdition
  #define SetupClientName "Lunaris client Lite"
  #define ArtifactSuffix "-lite"
#else
  #define SetupClientName "Lunaris client"
  #define ArtifactSuffix ""
#endif

[Setup]
AppId=LunarisClient.Setup
AppName={#SetupClientName}
AppVersion={#ReleaseVersion}
AppPublisher=Lunaris VPN
DefaultDirName={localappdata}\LunarisClient
UsePreviousAppDir=no
DisableDirPage=no
DisableProgramGroupPage=yes
DisableWelcomePage=no
DirExistsWarning=no
AllowNoIcons=yes
Uninstallable=no
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
CloseApplications=no
AppMutex=Local\SeverVPN
WizardStyle=modern dynamic
SetupIconFile={#BrandDir}\lunaris.ico
WizardImageFile={#BrandDir}\setup-light.png
WizardImageFileDynamicDark={#BrandDir}\setup-dark.png
WizardSmallImageFile={#BrandDir}\setup-icon.png
WizardSmallImageFileDynamicDark={#BrandDir}\setup-icon.png
; One LZMA2 stream over the uncompressed cabinet. Keep the dictionary in sync with verify_release_atlas.py.
Compression=lzma2/max
LZMADictionarySize=65536
LZMANumBlockThreads=1
OutputDir={#ReleaseDir}
OutputBaseFilename=LunarisClient-{#ReleaseVersion}{#ArtifactSuffix}-windows-x64
VersionInfoVersion={#ReleaseVersion}
VersionInfoDescription={#SetupClientName} Setup

[Languages]
Name: "russian"; MessagesFile: "compiler:Languages\Russian.isl"

[Files]
Source: "{#PayloadFile}"; DestName: "lunaris-payload.msi"; Flags: dontcopy

[Run]
Filename: "{app}\LunarisClient.exe"; Description: "Открыть Lunaris client"; Flags: nowait postinstall skipifsilent unchecked; Check: CanLaunchApp
Filename: "{app}\LunarisClient.exe"; WorkingDir: "{app}"; Flags: nowait runasoriginaluser skipifnotsilent; Check: CanLaunchUpdatedApp

[Code]
const
  DataKey = 'Software\LunarisClient';
  UpgradeCode = '{#PayloadUpgradeCode}';
  ProductCode = '{#PayloadProductCode}';
  NoError = 0;
  InstalledLocally = 5;

var
  DataPage: TInputDirWizardPage;
  ProgressPage: TOutputMarqueeProgressWizardPage;
  PreviousData: String;
  RegisteredApp: String;
  RegisteredVersion: String;
  RestartPending: Boolean;
  HasInstalled: Boolean;
  MigratedState: Boolean;
  MigratedStyle: Boolean;
  AutoUpdate: Boolean;

function OpenProcess(Access: Cardinal; Inherit: Boolean; ProcessId: Cardinal): THandle;
  external 'OpenProcess@kernel32.dll stdcall';
function WaitForSingleObject(Process: THandle; Milliseconds: Cardinal): Cardinal;
  external 'WaitForSingleObject@kernel32.dll stdcall';
function CloseHandle(Handle: THandle): Boolean;
  external 'CloseHandle@kernel32.dll stdcall';

function WaitForPreviousClient: Boolean;
var
  Pid, Attempts: Integer;
  Handle: THandle;
begin
  Result := False;
  Pid := StrToIntDef(ExpandConstant('{param:LUNARISUPDATEPID|0}'), 0);
  if Pid <= 0 then Exit;
  Handle := OpenProcess($00100000, False, Pid);
  if Handle <> 0 then begin
    try
      if WaitForSingleObject(Handle, 60000) <> 0 then Exit;
    finally
      CloseHandle(Handle);
    end;
  end;
  for Attempts := 1 to 60 do begin
    if not CheckForMutexes('Local\SeverVPN') then begin
      Result := True;
      Exit;
    end;
    Sleep(250);
  end;
end;

function EnumRelatedProducts(Code: String; Reserved, Index: Cardinal; Product: String): Cardinal;
  external 'MsiEnumRelatedProductsW@msi.dll stdcall';
function ProductInfo(Product, PropertyName: String; Value: String; var Count: Cardinal): Cardinal;
  external 'MsiGetProductInfoW@msi.dll stdcall';
function ProductState(Product: String): Integer;
  external 'MsiQueryProductStateW@msi.dll stdcall';

function MsiProperty(Product, Name: String): String;
var
  Size: Cardinal;
begin
  Size := 32767;
  SetLength(Result, Size);
  if ProductInfo(Product, Name, Result, Size) = NoError then
    SetLength(Result, Size)
  else
    Result := '';
end;

function NormalizeFolder(Path: String): String;
begin
  Path := Trim(Path);
  if (Length(Path) >= 3) and (Copy(Path, 2, 2) = ':\') then
    Result := RemoveBackslashUnlessRoot(ExpandFileName(Path))
  else
    Result := '';
end;

function SameFolder(First, Second: String): Boolean;
begin
  Result := CompareText(First, Second) = 0;
end;

function IsInside(Child, Parent: String): Boolean;
begin
  Result := Pos(Lowercase(AddBackslash(Parent)), Lowercase(AddBackslash(Child))) = 1;
end;

function IsLocalFolder(Path: String): Boolean;
var
  I: Integer;
begin
  Result := (Length(Path) > 3) and (Copy(Path, 2, 2) = ':\');
  if not Result then Exit;
  for I := 4 to Length(Path) do
    if (Ord(Path[I]) < 32) or (Pos(Path[I], '"<>|?*:') > 0) then begin
      Result := False;
      Exit;
    end;
end;

procedure DetectInstallation;
var
  Index: Cardinal;
  Product, Location, Version: String;
  FoundVersion, CandidateVersion: Int64;
begin
  Index := 0;
  FoundVersion := 0;
  SetLength(Product, 39);
  while EnumRelatedProducts(UpgradeCode, 0, Index, Product) = NoError do begin
    Location := MsiProperty(Copy(Product, 1, 38), 'InstallLocation');
    Version := MsiProperty(Copy(Product, 1, 38), 'VersionString');
    if (Location <> '') and StrToVersion(Version, CandidateVersion) and
        (ComparePackedVersion(CandidateVersion, FoundVersion) >= 0) then begin
      RegisteredApp := NormalizeFolder(Location);
      RegisteredVersion := Version;
      FoundVersion := CandidateVersion;
    end;
    Index := Index + 1;
  end;
end;

function InitializeSetup: Boolean;
var
  CurrentVersion, SetupVersion: Int64;
begin
  DetectInstallation;
  AutoUpdate := ExpandConstant('{param:LUNARISAUTOUPDATE|}') = '1';
  Result := True;
  if AutoUpdate then begin
    if (RegisteredApp = '') or not FileExists(AddBackslash(RegisteredApp) + 'LunarisClient.exe') or
       not StrToVersion(RegisteredVersion, CurrentVersion) or
       not StrToVersion('{#ReleaseVersion}', SetupVersion) or
       (ComparePackedVersion(CurrentVersion, SetupVersion) >= 0) then begin
      MsgBox('Не найдено установленное приложение, которому требуется это обновление. Используйте обычный установщик.', mbError, MB_OK);
      Result := False;
      Exit;
    end;
    if not WaitForPreviousClient then begin
      MsgBox('Lunaris не завершил работу. Обновление не установлено. Закройте приложение и повторите попытку.', mbError, MB_OK);
      Result := False;
      Exit;
    end;
  end else if CheckForMutexes('Local\SeverVPN') then begin
    Log('Lunaris.Running');
    SuppressibleMsgBox('Выйдите из Lunaris client через меню в области уведомлений и запустите установку снова.', mbError, MB_OK, IDOK);
    Result := False;
    Exit;
  end;
  if StrToVersion(RegisteredVersion, CurrentVersion) and
      StrToVersion('{#ReleaseVersion}', SetupVersion) and (ComparePackedVersion(CurrentVersion, SetupVersion) > 0) then begin
    Log('Lunaris.Newer');
    SuppressibleMsgBox('Уже установлена более новая версия Lunaris client ' + RegisteredVersion + '.', mbError, MB_OK, IDOK);
    Result := False;
  end;
end;

function DefaultDataFolder: String;
begin
  if not RegQueryStringValue(HKCU, DataKey, 'DataDirectory', Result) or not IsLocalFolder(Result) then
    Result := ExpandConstant('{localappdata}\SeverVPN');
  Result := NormalizeFolder(Result);
end;

function InstalledIn(Path: String): Boolean;
begin
  Result := SameFolder(Path, RegisteredApp) or
    (FileExists(AddBackslash(Path) + 'LunarisClient.exe') and
     FileExists(AddBackslash(Path) + 'app\LunarisClient.cfg'));
end;

function DirectoryHasFiles(Path: String): Boolean;
var
  Entry: TFindRec;
begin
  Result := False;
  if not DirExists(Path) then Exit;
  if FindFirst(AddBackslash(Path) + '*', Entry) then begin
    try
      repeat
        if (Entry.Name <> '.') and (Entry.Name <> '..') then begin
          Result := True;
          Break;
        end;
      until not FindNext(Entry);
    finally
      FindClose(Entry);
    end;
  end;
end;

function HasUserData(Path: String): Boolean;
begin
  Result := FileExists(AddBackslash(Path) + 'state.enc') or
    FileExists(AddBackslash(Path) + 'compose-appearance.json');
end;

procedure InitializeWizard;
var
  OverrideData: String;
begin
  PreviousData := DefaultDataFolder;
  if RegisteredApp <> '' then begin
    if AutoUpdate or (ExpandConstant('{param:DIR|}') = '') then
      WizardForm.DirEdit.Text := RegisteredApp;
    WizardForm.WelcomeLabel1.Caption := 'Обновление {#SetupClientName}';
    WizardForm.WelcomeLabel2.Caption := 'Мастер обновит программу до версии {#ReleaseVersion}. Вы можете проверить, где хранятся ваши подписки и настройки.';
  end else begin
    WizardForm.WelcomeLabel1.Caption := 'Установка {#SetupClientName}';
    WizardForm.WelcomeLabel2.Caption := 'Выберите папки для программы и ваших данных. Мастер проверит, установлена ли уже программа в выбранной папке.';
  end;
  DataPage := CreateInputDirPage(wpSelectDir, 'Папка данных',
    'Где хранить подписки и настройки?',
    'При выборе новой папки мастер скопирует туда текущие настройки и подписки.', False, '');
  DataPage.Add('');
  OverrideData := ExpandConstant('{param:DATADIR|}');
  if (OverrideData <> '') and not AutoUpdate then
    DataPage.Values[0] := OverrideData
  else
    DataPage.Values[0] := PreviousData;
  ProgressPage := CreateOutputMarqueeProgressPage('Установка Lunaris client',
    'Подождите, пока Windows Installer завершит работу.');
end;

function CheckProgramFolder(Path: String): String;
begin
  Result := '';
  if not IsLocalFolder(Path) then
    Result := 'Выберите отдельную папку программы на локальном диске.'
  else if (RegisteredApp <> '') and not SameFolder(Path, RegisteredApp) then
    Result := 'Lunaris уже установлен в другой папке. Для обновления выберите:' + #13#10 + RegisteredApp
  else if DirectoryHasFiles(Path) and not InstalledIn(Path) then
    Result := 'В выбранной папке есть другие файлы. Выберите пустую папку или папку Lunaris client.';
end;

function CheckDataFolder(ProgramPath, DataPath: String): String;
begin
  Result := '';
  if not IsLocalFolder(DataPath) then
    Result := 'Выберите отдельную папку данных на локальном диске.'
  else if IsInside(DataPath, ProgramPath) or IsInside(ProgramPath, DataPath) then
    Result := 'Папки программы и данных должны находиться отдельно друг от друга.'
  else if not SameFolder(DataPath, PreviousData) and HasUserData(PreviousData) and HasUserData(DataPath) then
    Result := 'Обе папки содержат данные Lunaris. Выберите текущую папку или новую папку без данных Lunaris.';
end;

function NextButtonClick(Page: Integer): Boolean;
var
  Problem: String;
begin
  Problem := '';
  if Page = wpSelectDir then
    Problem := CheckProgramFolder(NormalizeFolder(WizardDirValue))
  else if Page = DataPage.ID then
    Problem := CheckDataFolder(NormalizeFolder(WizardDirValue), NormalizeFolder(DataPage.Values[0]));
  Result := Problem = '';
  if not Result then begin
    Log('Lunaris.Error=' + Problem);
    SuppressibleMsgBox(Problem, mbError, MB_OK, IDOK);
  end;
end;

function UpdateReadyMemo(Space, NewLine, UserMemo, DirMemo, TypeMemo, ComponentsMemo, GroupMemo, TasksMemo: String): String;
var
  ProgramPath: String;
begin
  ProgramPath := NormalizeFolder(WizardDirValue);
  HasInstalled := InstalledIn(ProgramPath);
  if HasInstalled then
    Result := 'Обновление Lunaris client до версии {#ReleaseVersion}'
  else
    Result := 'Установка Lunaris client {#ReleaseVersion}';
  Result := Result + NewLine + NewLine + 'Папка программы' + NewLine + Space + ProgramPath +
    NewLine + NewLine + 'Папка данных' + NewLine + Space + NormalizeFolder(DataPage.Values[0]);
end;

procedure CurPageChanged(Page: Integer);
begin
  if (Page = wpReady) and HasInstalled then
    WizardForm.NextButton.Caption := 'Обновить';
end;

function StageDataFile(DataPath, Name: String; var Copied: Boolean): Boolean;
var
  Source, Target: String;
begin
  Source := AddBackslash(PreviousData) + Name;
  Target := AddBackslash(DataPath) + Name;
  if FileExists(Source) then
    Copied := FileCopy(Source, Target, True);
  Result := not FileExists(Source) or Copied;
end;

procedure RollBackCopies(DataPath: String);
begin
  if MigratedState then
    DeleteFile(AddBackslash(DataPath) + 'state.enc');
  if MigratedStyle then
    DeleteFile(AddBackslash(DataPath) + 'compose-appearance.json');
end;

function InstallPayload: String;
var
  ProgramPath, DataPath, Arguments, Status, WriteTest, DesktopShortcut: String;
  ExitCode: Integer;
begin
  ProgramPath := NormalizeFolder(WizardDirValue);
  DataPath := NormalizeFolder(DataPage.Values[0]);
  if AutoUpdate then begin
    ProgramPath := RegisteredApp;
    DataPath := PreviousData;
  end;
  Result := CheckProgramFolder(ProgramPath);
  if Result <> '' then Exit;
  Result := CheckDataFolder(ProgramPath, DataPath);
  if Result <> '' then Exit;
  if CheckForMutexes('Local\SeverVPN') then begin
    Result := 'Выйдите из Lunaris client через меню в области уведомлений и запустите установку снова.';
    Exit;
  end;
  if not ForceDirectories(DataPath) then begin
    Result := 'Не удалось создать папку данных.';
    Exit;
  end;
  WriteTest := GenerateUniqueName(DataPath, '.tmp');
  if not SaveStringToFile(WriteTest, '', False) then begin
    Result := 'У выбранной папки данных нет доступа на запись.';
    Exit;
  end;
  DeleteFile(WriteTest);
  MigratedState := False;
  MigratedStyle := False;
  if not SameFolder(DataPath, PreviousData) then begin
    if not StageDataFile(DataPath, 'state.enc', MigratedState) or
        not StageDataFile(DataPath, 'compose-appearance.json', MigratedStyle) then begin
      RollBackCopies(DataPath);
      Result := 'Не удалось скопировать данные Lunaris в выбранную папку.';
      Exit;
    end;
  end;

  if InstalledIn(ProgramPath) then Status := 'Обновляем файлы программы…'
  else Status := 'Устанавливаем файлы программы…';
  Log('Lunaris.Stage=files');
  ProgressPage.SetText(Status, ProgramPath);
  ProgressPage.Show;
  try
    try
      ExtractTemporaryFile('lunaris-payload.msi');
      Arguments := '/i "' + ExpandConstant('{tmp}\lunaris-payload.msi') +
        '" /qn /norestart INSTALLDIR="' + ProgramPath + '"';
      { jpackage tests property presence, so a literal 0 would still create the shortcut. }
      DesktopShortcut := ExpandConstant('{param:DESKTOPSHORTCUT|}');
      if (DesktopShortcut = '0') or ((DesktopShortcut = '') and (RegisteredApp <> '') and
          not FileExists(ExpandConstant('{userdesktop}\LunarisClient.lnk'))) then
        Arguments := Arguments + ' JP_INSTALL_DESKTOP_SHORTCUT=""';
      if ProductState(ProductCode) = InstalledLocally then
        Arguments := Arguments + ' REINSTALL=ALL REINSTALLMODE=vamus'
      else if InstalledIn(ProgramPath) then
        Arguments := Arguments + ' REINSTALLMODE=amus';
      if not Exec(ExpandConstant('{sys}\msiexec.exe'), Arguments, '', SW_HIDE, ewWaitUntilTerminated, ExitCode) or
          ((ExitCode <> 0) and (ExitCode <> 3010)) then begin
        Result := 'Windows Installer завершился с кодом ' + IntToStr(ExitCode) + '.';
      end;
    except
      Result := 'Не удалось открыть пакет установки Lunaris client.';
    end;
    if Result <> '' then begin
      RollBackCopies(DataPath);
      Exit;
    end;
    Log('Lunaris.Stage=finish');
    RestartPending := ExitCode = 3010;
    if not RegWriteStringValue(HKCU, DataKey, 'DataDirectory', DataPath) then begin
      RollBackCopies(DataPath);
      Result := 'Программа установлена, но выбранный путь к данным сохранить не удалось.';
    end;
  finally
    ProgressPage.Hide;
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := InstallPayload;
  if Result <> '' then Log('Lunaris.Error=' + Result);
end;

function NeedRestart: Boolean;
begin
  Result := RestartPending;
end;

function CanLaunchApp: Boolean;
begin
  Result := not RestartPending;
end;

function CanLaunchUpdatedApp: Boolean;
begin
  Result := AutoUpdate and not RestartPending;
end;
