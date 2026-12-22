#define MyAppName "Relay"
#define MyAppVersion "1.1.0"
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

[Languages]
Name: "russian"; MessagesFile: "compiler:Languages\Russian.isl"
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"; Flags: unchecked

[Files]
Source: "publish\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "{cm:LaunchProgram,{#StringChange(MyAppName, '&', '&&')}}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "taskkill.exe"; Parameters: "/IM Relay.exe /F"; Flags: runhidden; RunOnceId: "KillRelay"
Filename: "taskkill.exe"; Parameters: "/IM relay-net.exe /F"; Flags: runhidden; RunOnceId: "KillRelayNet"
Filename: "taskkill.exe"; Parameters: "/IM winws2.exe /F"; Flags: runhidden; RunOnceId: "KillWinws"
Filename: "reg.exe"; Parameters: "delete ""HKCU\Software\Microsoft\Windows\CurrentVersion\Run"" /v Relay /f"; Flags: runhidden; RunOnceId: "RemoveAutoStart"
Filename: "reg.exe"; Parameters: "add ""HKCU\Software\Microsoft\Windows\CurrentVersion\Internet Settings"" /v ProxyEnable /t REG_DWORD /d 0 /f"; Flags: runhidden; RunOnceId: "ClearProxy"
Filename: "reg.exe"; Parameters: "delete ""HKCU\Environment"" /v HTTP_PROXY /f"; Flags: runhidden; RunOnceId: "ClearHttpProxy"
Filename: "reg.exe"; Parameters: "delete ""HKCU\Environment"" /v HTTPS_PROXY /f"; Flags: runhidden; RunOnceId: "ClearHttpsProxy"
Filename: "reg.exe"; Parameters: "delete ""HKCU\Environment"" /v WSS_PROXY /f"; Flags: runhidden; RunOnceId: "ClearWssProxy"
Filename: "reg.exe"; Parameters: "delete ""HKCU\Environment"" /v NO_PROXY /f"; Flags: runhidden; RunOnceId: "ClearNoProxy"

[UninstallDelete]
Type: filesandordirs; Name: "{app}\winws"
Type: dirifempty; Name: "{app}"

[Code]
function IsWinDivertLoaded: Boolean;
var
  ResultCode: Integer;
begin
  Result := False;
  if Exec('cmd.exe', '/c sc query WinDivert | find /i "RUNNING" >nul', '', SW_HIDE, ewWaitUntilTerminated, ResultCode) then
    Result := (ResultCode = 0);
  if not Result then
    if Exec('cmd.exe', '/c sc query WinDivert14 | find /i "RUNNING" >nul', '', SW_HIDE, ewWaitUntilTerminated, ResultCode) then
      Result := (ResultCode = 0);
  if not Result then
    if Exec('cmd.exe', '/c tasklist /FI "IMAGENAME eq winws2.exe" | find /i "winws2.exe" >nul', '', SW_HIDE, ewWaitUntilTerminated, ResultCode) then
      Result := (ResultCode = 0);
end;

procedure StopRelayAndUnloadWinDivert;
var
  ResultCode: Integer;
  ErrorCode: Integer;
begin
  // First stop Relay and relay-net; Relay's elevated --winws-host automatically kills winws2 and unloads WinDivert.
  Exec('taskkill.exe', '/IM Relay.exe /F', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Exec('taskkill.exe', '/IM relay-net.exe /F', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Sleep(900);

  // If WinDivert kernel driver or winws2.exe is still active (e.g. from an older build), unload it elevated.
  if IsWinDivertLoaded then
  begin
    ShellExec('runas', 'cmd.exe',
      '/c taskkill /IM winws2.exe /F & sc stop WinDivert & sc delete WinDivert & sc stop WinDivert14 & sc delete WinDivert14',
      '', SW_HIDE, ewWaitUntilTerminated, ErrorCode);
    Sleep(500);
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopRelayAndUnloadWinDivert;
  Result := '';
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
  begin
    StopRelayAndUnloadWinDivert;
  end;
end;
