; FoxDrop installer for Windows 10 / 11 (64-bit). Built by scripts/build-desktop.sh with NSIS.
; Defines: VERSION (e.g. 1.0), SRC (the PyInstaller folder), OUT (the installer to write), ICON
Unicode true
SetCompressor /SOLID lzma
!include MUI2.nsh
!include x64.nsh
!include WinVer.nsh
!include LogicLib.nsh

Name "FoxDrop"
OutFile "${OUT}"
InstallDir "$PROGRAMFILES64\FoxDrop"
RequestExecutionLevel admin            ; Program Files and the firewall rules
ManifestDPIAware true
BrandingText "FoxDrop ${VERSION}"
VIProductVersion "${VERSION}.0.0"
VIAddVersionKey ProductName "FoxDrop"
VIAddVersionKey FileDescription "FoxDrop installer"
VIAddVersionKey FileVersion "${VERSION}"
VIAddVersionKey ProductVersion "${VERSION}"
VIAddVersionKey LegalCopyright "FoxDrop"

!define UNINST "Software\Microsoft\Windows\CurrentVersion\Uninstall\FoxDrop"
!define MUI_ICON "${ICON}"
!define MUI_UNICON "${ICON}"
!define MUI_ABORTWARNING
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_INSTFILES
!define MUI_FINISHPAGE_RUN
!define MUI_FINISHPAGE_RUN_TEXT "Open FoxDrop"
!define MUI_FINISHPAGE_RUN_FUNCTION Launch
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

; Explorer starts it, so FoxDrop runs as the normal user and not with the installer's administrator rights.
Function Launch
  Exec '"$WINDIR\explorer.exe" "$INSTDIR\FoxDrop.exe"'
FunctionEnd

!macro StopFoxDrop
  nsExec::Exec 'taskkill /F /IM FoxDrop.exe'
  Pop $0
  nsExec::Exec 'taskkill /F /IM foxdrop-cli.exe'
  Pop $0
  Sleep 700
!macroend

!macro RemoveFirewallRules
  nsExec::Exec 'netsh advfirewall firewall delete rule name="FoxDrop"'
  Pop $0
!macroend

Function .onInit
  ${IfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "FoxDrop needs 64-bit Windows 10 or 11." /SD IDOK
    Abort
  ${EndIf}
  ${IfNot} ${AtLeastWin10}
    MessageBox MB_ICONSTOP "FoxDrop needs Windows 10 or 11." /SD IDOK
    Abort
  ${EndIf}
  SetRegView 64
  ReadRegStr $0 HKLM "${UNINST}" "InstallLocation"
  ${If} $0 != ""
    StrCpy $INSTDIR $0
  ${EndIf}
FunctionEnd

Section "FoxDrop (required)" SecMain
  SectionIn RO
  SetRegView 64
  SetShellVarContext all
  !insertmacro StopFoxDrop
  ; an update must not leave old library files behind: only our own subfolder is cleared
  RMDir /r "$INSTDIR\_internal"
  SetOutPath "$INSTDIR"
  File /r "${SRC}/*"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortcut "$SMPROGRAMS\FoxDrop.lnk" "$INSTDIR\FoxDrop.exe"

  ; Receiving (47813) and pairing (47814, only open while a pairing code is shown), from the local network only.
  ; All profiles: Windows marks most home Wi-Fi networks as "public".
  !insertmacro RemoveFirewallRules
  nsExec::Exec 'netsh advfirewall firewall add rule name="FoxDrop" dir=in action=allow program="$INSTDIR\foxdrop-cli.exe" protocol=TCP localport=47813,47814 remoteip=localsubnet profile=any'
  Pop $0
  ${If} $0 != 0
    DetailPrint "The Windows Firewall rule could not be added; allow foxdrop-cli.exe by hand if receiving fails."
  ${EndIf}
  nsExec::Exec 'netsh advfirewall firewall add rule name="FoxDrop" dir=in action=allow program="$INSTDIR\foxdrop-cli.exe" protocol=UDP localport=47813 remoteip=localsubnet profile=any'
  Pop $0

  WriteRegStr HKLM "${UNINST}" "DisplayName" "FoxDrop"
  WriteRegStr HKLM "${UNINST}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKLM "${UNINST}" "DisplayIcon" "$INSTDIR\FoxDrop.exe"
  WriteRegStr HKLM "${UNINST}" "Publisher" "FoxDrop"
  WriteRegStr HKLM "${UNINST}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKLM "${UNINST}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKLM "${UNINST}" "QuietUninstallString" '"$INSTDIR\Uninstall.exe" /S'
  WriteRegDWORD HKLM "${UNINST}" "NoModify" 1
  WriteRegDWORD HKLM "${UNINST}" "NoRepair" 1
  SectionGetSize ${SecMain} $0
  WriteRegDWORD HKLM "${UNINST}" "EstimatedSize" $0
SectionEnd

Section "Send to menu entry (right-click a file)" SecSendTo
  SetShellVarContext current
  CreateShortcut "$SENDTO\FoxDrop.lnk" "$INSTDIR\FoxDrop.exe" "--send"
SectionEnd

Section /o "Desktop shortcut" SecDesktop
  SetShellVarContext all
  CreateShortcut "$DESKTOP\FoxDrop.lnk" "$INSTDIR\FoxDrop.exe"
SectionEnd

Section "Uninstall"
  SetRegView 64
  !insertmacro StopFoxDrop
  !insertmacro RemoveFirewallRules
  SetShellVarContext all
  Delete "$SMPROGRAMS\FoxDrop.lnk"
  Delete "$DESKTOP\FoxDrop.lnk"
  SetShellVarContext current
  Delete "$SENDTO\FoxDrop.lnk"
  DeleteRegValue HKCU "Software\Microsoft\Windows\CurrentVersion\Run" "FoxDrop"
  DeleteRegKey HKLM "${UNINST}"
  RMDir /r "$INSTDIR\_internal"
  Delete "$INSTDIR\FoxDrop.exe"
  Delete "$INSTDIR\foxdrop-cli.exe"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
  ; Received files and the paired devices (%LOCALAPPDATA%\FoxDrop) stay.
SectionEnd
