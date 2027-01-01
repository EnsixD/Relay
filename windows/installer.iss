#define MyAppName "Relay"
#define MyAppVersion "1.2.4"
#define MyAppPublisher "Relay"
#define MyAppExeName "Relay.exe"

[Setup]
AppId={{8F5C2D1A-4E9B-4C71-9E3A-2A7F5D1C8B40}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={localappdata}\Programs\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
OutputDir=..\..\dist
OutputBaseFilename=Relay-Setup-{#MyAppVersion}
SetupIconFile=native\relay.ico
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
UninstallDisplayIcon={app}\{#MyAppExeName}
CloseApplications=yes
RestartApplications=no
AppMutex=Local\RelayDesktopSingleInstance

[Languages]
Name: "russian"; MessagesFile: "compiler:Languages\Russian.isl"
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked

[Files]
Source: "..\routing\*.txt"; DestDir: "{app}\licenses"; Flags: ignoreversion
Source: "..\NOTICE.md"; DestDir: "{app}\licenses"; Flags: ignoreversion
Source: "..\icons\Vadivam-LICENSE.txt"; DestDir: "{app}\licenses"; Flags: ignoreversion
Source: "..\typography\raw\inter_tight_license.txt"; DestDir: "{app}\licenses"; Flags: ignoreversion
Source: "publish\*"; DestDir: "{app}"; Excludes: "*.pdb,*.log,*.flag,*.tmp,*.key,*.p12,*.pem,*.dat,*.ipset"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "..\docs\Go-LICENSE"; DestDir: "{app}\licenses"; Flags: ignoreversion
Source: "..\docs\Go-dependencies.txt"; DestDir: "{app}\licenses"; Flags: ignoreversion
Source: "..\LICENSE"; DestDir: "{app}\licenses"; Flags: ignoreversion

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallDelete]
Type: filesandordirs; Name: "{app}\winws"
Type: dirifempty; Name: "{app}"

[Code]
procedure StopRelayOwnedProcessesAndDriver();
var
  AppDir, WinwsDir, ImgPath, PsCmd: String;
  ResultCode: Integer;
begin
  AppDir := RemoveBackslashUnlessRoot(ExpandConstant('{app}'));
  WinwsDir := AppDir + '\winws';

  // Stop only processes launched from this Relay installation directory.
  PsCmd :=
    '-NoProfile -WindowStyle Hidden -Command "' +
    '$root = ''' + AppDir + '\''; ' +
    'Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -and $_.ExecutablePath.StartsWith($root, [System.StringComparison]::OrdinalIgnoreCase) } | ' +
    'ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"';
  Exec(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'), PsCmd, '', SW_HIDE, ewWaitUntilTerminated, ResultCode);

  // Unload WinDivert ONLY if the kernel driver currently points to this Relay's winws folder.
  if RegQueryStringValue(HKLM, 'SYSTEM\CurrentControlSet\Services\WinDivert', 'ImagePath', ImgPath) and
     (Pos(LowerCase(WinwsDir + '\'), LowerCase(ImgPath)) > 0) then
  begin
    ShellExec('runas', ExpandConstant('{cmd}'),
      '/c sc stop WinDivert >nul 2>&1 & sc delete WinDivert >nul 2>&1 & ping -n 2 127.0.0.1 >nul',
      '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
    Sleep(400);
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopRelayOwnedProcessesAndDriver();
  Result := '';
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  Startup: String;
begin
  if CurUninstallStep = usUninstall then
  begin
    StopRelayOwnedProcessesAndDriver();
    if RegQueryStringValue(HKCU, 'Software\Microsoft\Windows\CurrentVersion\Run', 'Relay', Startup) and
       (CompareText(Startup, '"' + ExpandConstant('{app}\Relay.exe') + '" --tray') = 0) then
      RegDeleteValue(HKCU, 'Software\Microsoft\Windows\CurrentVersion\Run', 'Relay');
  end;
end;
