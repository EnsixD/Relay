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
