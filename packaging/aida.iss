; ============================================================================
; AIDA 安装包（Inno Setup 6）
;
; 设计要点：
;   1. 装到 %LOCALAPPDATA%\Programs\AIDA（PrivilegesRequired=lowest）——
;      不弹 UAC，自动更新可以在用户态整目录替换
;   2. 卸载先杀进程（AIDA.exe / aida-agent.exe），否则文件被占用删不掉
;   3. 卸载时询问是否保留数据（%LOCALAPPDATA%\AIDA）：默认保留，重装可继续用
;   4. 构建参数由 packaging/build.py 传入：StageDir / AppVersion / IconFile
; ============================================================================
#ifndef StageDir
  #define StageDir "..\packaging\dist\AIDA-1.0.0"
#endif
#ifndef AppVersion
  #define AppVersion "1.0.0"
#endif
#ifndef IconFile
  #define IconFile "..\packaging\build\aida.ico"
#endif

[Setup]
AppId={{8F3B0B5E-6D1C-4E52-9C0B-A1D2C3E4F5A6}
AppName=AIDA
AppVersion={#AppVersion}
AppPublisher=AIDA
AppPublisherURL=https://example.com/aida
DefaultDirName={localappdata}\Programs\AIDA
DefaultGroupName=AIDA
DisableProgramGroupPage=yes
DisableDirPage=auto
PrivilegesRequired=lowest
; 6.2 只认 x64；6.3+ 的 x64compatible 会在这里报错
ArchitecturesAllowed=x64
OutputBaseFilename=AIDA-Setup-{#AppVersion}
SetupIconFile={#IconFile}
UninstallDisplayIcon={app}\AIDA.exe
UninstallDisplayName=AIDA
WizardStyle=modern
Compression=lzma2/max
SolidCompression=yes
LZMAUseSeparateProcess=yes
CloseApplications=no
RestartApplications=no
AllowNoIcons=yes

[Languages]
; 简体中文语言包不是 Inno 自带文件；没有就退回英文 UI（任务描述仍是中文）
#if FileExists(AddBackslash(CompilerPath) + "Languages\ChineseSimplified.isl")
Name: "chinesesimplified"; MessagesFile: "compiler:Languages\ChineseSimplified.isl"
#else
Name: "english"; MessagesFile: "compiler:Default.isl"
#endif

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加任务："; Flags: unchecked

[Files]
Source: "{#StageDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\AIDA"; Filename: "{app}\AIDA.exe"
Name: "{autodesktop}\AIDA"; Filename: "{app}\AIDA.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\AIDA.exe"; Description: "启动 AIDA"; Flags: nowait postinstall skipifsilent

[Code]
function InitializeSetup(): Boolean;
var
  ResultCode: Integer;
begin
  { 升级安装时旧版本可能还在运行：先结束进程树，避免覆盖 exe 失败 }
  Exec('taskkill', '/F /T /IM AIDA.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Exec('taskkill', '/F /T /IM aida-agent.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
  Result := True;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
var
  ResultCode: Integer;
begin
  if CurUninstallStep = usUninstall then
  begin
    Exec('taskkill', '/F /T /IM AIDA.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
    Exec('taskkill', '/F /T /IM aida-agent.exe', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
    Sleep(500);
  end;
  if CurUninstallStep = usPostUninstall then
  begin
    if not UninstallSilent then
    begin
      if MsgBox('是否同时删除本机数据（会话、知识库、附件、授权文件）？' + #13#10 + #13#10 +
                '选择“否”将保留数据；重新安装后可继续使用。', mbConfirmation, MB_YESNO) = IDYES then
        DelTree(ExpandConstant('{localappdata}\AIDA'), True, True, True);
    end;
  end;
end;
