; HomeCam 记录仪电脑端 安装包脚本（Inno Setup 6）
; 编译：ISCC.exe pc\installer\HomeCam.iss
#define MyAppName "HomeCam 记录仪电脑端"
#define MyAppVersion "1.1.2"
#define MyAppPublisher "HomeCam"
#define MyAppURL "https://gitee.com/lianjingshuai/HomeCam"
#define MyAppExeName "HomeCamPC.exe"
#define MyFirewallRule "HomeCam 记录仪电脑端"

[Setup]
AppId={{B4E1A5F7-6C2D-4C0E-9F7A-2D8E6B3A1C90}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} {#MyAppVersion}
AppPublisher={#MyAppPublisher}
AppPublisherURL={#MyAppURL}
AppSupportURL={#MyAppURL}
AppUpdatesURL={#MyAppURL}
DefaultDirName={autopf}\HomeCam
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
PrivilegesRequired=admin
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir=..\..\dist
OutputBaseFilename=HomeCam-PC-Setup-{#MyAppVersion}
SetupIconFile=..\assets\homecam.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
AppMutex=Local\HomeCamPCClient
CloseApplications=yes
RestartApplications=no
VersionInfoVersion=1.1.2.0
VersionInfoDescription=HomeCam 记录仪电脑端 安装包
VersionInfoProductName=HomeCam
VersionInfoProductVersion={#MyAppVersion}

[Languages]
Name: "chinesesimplified"; MessagesFile: "ChineseSimplified.isl"

[Tasks]
Name: "autostart"; Description: "开机自动启动（登录 Windows 后自动在后台运行）"; Flags: checkedonce
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："; Flags: unchecked

[Files]
Source: "..\dist\HomeCamPC\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{group}\卸载 {#MyAppName}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "HomeCam"; ValueData: """{app}\{#MyAppExeName}"" --minimized"; Flags: uninsdeletevalue; Tasks: autostart

[Run]
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""{#MyFirewallRule}"""; Flags: runhidden waituntilterminated; StatusMsg: "正在配置 Windows 防火墙…"
Filename: "netsh.exe"; Parameters: "advfirewall firewall add rule name=""{#MyFirewallRule}"" dir=in action=allow protocol=TCP localport=8090 profile=any"; Flags: runhidden waituntilterminated; StatusMsg: "正在放行端口 8090…"
Filename: "{app}\{#MyAppExeName}"; Description: "立即运行 {#MyAppName}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "netsh.exe"; Parameters: "advfirewall firewall delete rule name=""{#MyFirewallRule}"""; Flags: runhidden waituntilterminated; RunOnceId: "RemoveFirewallRule"

[Code]
var
  CachePage: TInputDirWizardPage;
  CacheDir: String;

function JsonEscape(S: String): String;
var
  I: Integer;
begin
  Result := '';
  for I := 1 to Length(S) do
  begin
    if S[I] = '\' then Result := Result + '\\'
    else if S[I] = '"' then Result := Result + '\"'
    else Result := Result + S[I];
  end;
end;

function JsonUnescape(S: String): String;
var
  I: Integer;
begin
  Result := '';
  I := 1;
  while I <= Length(S) do
  begin
    if (S[I] = '\') and (I < Length(S)) then
    begin
      Result := Result + S[I + 1];
      I := I + 2;
    end
    else
    begin
      Result := Result + S[I];
      I := I + 1;
    end;
  end;
end;

function ExtractJsonString(const S, Key: String): String;
var
  P, Q: Integer;
  Rest: String;
begin
  Result := '';
  P := Pos('"' + Key + '"', S);
  if P = 0 then Exit;
  Rest := Copy(S, P + Length(Key) + 2, Length(S));
  P := Pos('"', Rest);
  if P = 0 then Exit;
  Rest := Copy(Rest, P + 1, Length(Rest));
  Q := Pos('"', Rest);
  if Q = 0 then Exit;
  Result := JsonUnescape(Copy(Rest, 1, Q - 1));
end;

function ConfigPath(): String;
begin
  Result := ExpandConstant('{userappdata}\HomeCam\config.json');
end;

function ReadExistingSaveDir(): String;
var
  S: AnsiString;
begin
  Result := '';
  if LoadStringFromFile(ConfigPath(), S) then
    Result := ExtractJsonString(String(S), 'save_dir');
end;

function DefaultCacheDir(): String;
begin
  if DirExists('D:\HomeCam\videos') then
    Result := 'D:\HomeCam\videos'
  else
    Result := ExpandConstant('{userprofile}\HomeCam\videos');
end;

procedure InitializeWizard;
var
  Existing: String;
begin
  CachePage := CreateInputDirPage(wpSelectDir, '选择录像缓存路径',
    '手机上传的录像保存在哪里？',
    '请选择录像缓存文件夹。安装后可在电脑端客户端的「设置」里随时修改路径，并自动迁移已有录像。',
    False, '');
  CachePage.Add('');
  Existing := ReadExistingSaveDir();
  if Existing <> '' then
    CachePage.Values[0] := Existing
  else
    CachePage.Values[0] := DefaultCacheDir();
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  Dir: String;
  TestFile: String;
begin
  Result := True;
  if CurPageID = CachePage.ID then
  begin
    Dir := CachePage.Values[0];
    if Dir = '' then
    begin
      MsgBox('请选择录像缓存路径。', mbError, MB_OK);
      Result := False;
      Exit;
    end;
    if not ForceDirectories(Dir) then
    begin
      MsgBox('无法创建该文件夹：' + Dir + #13#10 + '请换一个路径。', mbError, MB_OK);
      Result := False;
      Exit;
    end;
    TestFile := Dir + '\.homecam_write_test';
    if not SaveStringToFile(TestFile, 'ok', False) then
    begin
      MsgBox('该文件夹不可写：' + Dir + #13#10 + '请换一个路径。', mbError, MB_OK);
      Result := False;
      Exit;
    end;
    DeleteFile(TestFile);
    CacheDir := Dir;
  end;
end;

procedure CurStepChanged(CurStep: TSetupStep);
var
  S: AnsiString;
  AutoStr: String;
begin
  if CurStep = ssPostInstall then
  begin
    ForceDirectories(ExpandConstant('{userappdata}\HomeCam'));
    // 升级安装时保留已有配置（端口/缓存路径/自启动设置）；仅首次安装写入默认配置
    if not FileExists(ConfigPath()) then
    begin
      if (CachePage <> nil) and (CachePage.Values[0] <> '') then
        CacheDir := CachePage.Values[0]
      else
        CacheDir := DefaultCacheDir();
      ForceDirectories(CacheDir);
      if WizardIsTaskSelected('autostart') then AutoStr := 'true' else AutoStr := 'false';
      S := AnsiString('{' + #13#10 +
           '  "port": 8090,' + #13#10 +
           '  "save_dir": "' + JsonEscape(CacheDir) + '",' + #13#10 +
           '  "autostart": ' + AutoStr + #13#10 +
           '}' + #13#10);
      SaveStringToFile(ConfigPath(), S, False);
    end;
  end;
end;
