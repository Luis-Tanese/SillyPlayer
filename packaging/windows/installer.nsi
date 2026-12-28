Unicode True
!include "MUI2.nsh"
!include "x64.nsh"
!include "LogicLib.nsh"
Name "SillyPlayer"
OutFile "${OUTPUT}"
InstallDir "$LOCALAPPDATA\Programs\SillyPlayer"
InstallDirRegKey HKCU "Software\SillyPlayer" "InstallDir"
RequestExecutionLevel user
!ifdef FAST_PACKAGE
SetCompressor /SOLID zlib
!else
SetCompressor /SOLID lzma
!ifndef NSIS_DICT
!define NSIS_DICT 4
!endif
SetCompressorDictSize ${NSIS_DICT}
!endif
VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "SillyPlayer"
VIAddVersionKey "FileDescription" "SillyPlayer installer"
VIAddVersionKey "FileVersion" "${VERSION}"
!define MUI_ICON "${PROJECT}\assets\sillyplayer.ico"
!define MUI_UNICON "${PROJECT}\assets\sillyplayer.ico"
!define MUI_ABORTWARNING
!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

Var HadDesktopShortcut
Var HadPortableData

!macro STOP_RUNNING_SILLYPLAYER UN
Function ${UN}StopRunningSillyPlayer
 System::Call 'kernel32::OpenMutexW(i 0x00100000, i 0, w "Local\SillyPlayer.ProgramRunning") p.r0'
 ${If} $0 == 0
  Return
 ${EndIf}
 System::Call 'kernel32::CloseHandle(p r0)'
 ; ask v1.5.0+ instances to shut down cleanly and flush sqlite before falling back to taskkill
 System::Call 'user32::RegisterWindowMessageW(w "SillyPlayer.InstallerQuit") i.r1'
 ${If} $1 != 0
  System::Call 'user32::PostMessageW(p 0xFFFF, i r1, p 0, p 0)'
 ${EndIf}
 StrCpy $2 0
 ${DoWhile} $2 < 20
  Sleep 125
  System::Call 'kernel32::OpenMutexW(i 0x00100000, i 0, w "Local\SillyPlayer.ProgramRunning") p.r0'
  ${If} $0 == 0
   Return
  ${EndIf}
  System::Call 'kernel32::CloseHandle(p r0)'
  IntOp $2 $2 + 1
 ${Loop}
 ; older releases without InstallerQuit ignore WM_CLOSE by hiding to tray, so force-stop them cleanly
 nsExec::ExecToStack '"$SYSDIR\taskkill.exe" /F /T /IM SillyPlayer.exe'
 Pop $3
 Pop $4
 StrCpy $2 0
 ${DoWhile} $2 < 20
  Sleep 150
  System::Call 'kernel32::OpenMutexW(i 0x00100000, i 0, w "Local\SillyPlayer.ProgramRunning") p.r0'
  ${If} $0 == 0
   Return
  ${EndIf}
  System::Call 'kernel32::CloseHandle(p r0)'
  IntOp $2 $2 + 1
 ${Loop}
 MessageBox MB_OK|MB_ICONEXCLAMATION "Could not close SillyPlayer automatically. Exit it from the tray menu and retry."
 Abort
FunctionEnd
!macroend

!insertmacro STOP_RUNNING_SILLYPLAYER ""
!insertmacro STOP_RUNNING_SILLYPLAYER "un."

Function .onInit
 ${IfNot} ${RunningX64}
  MessageBox MB_OK|MB_ICONSTOP "SillyPlayer requires 64-bit Windows 10 or newer."
  Abort
 ${EndIf}
 SetRegView 64
 SetShellVarContext current
 Call StopRunningSillyPlayer
FunctionEnd
Function un.onInit
 SetRegView 64
 SetShellVarContext current
 Call un.StopRunningSillyPlayer
FunctionEnd
Section "SillyPlayer (required)"
 SectionIn RO
 StrCpy $HadDesktopShortcut "0"
 ${If} ${FileExists} "$DESKTOP\SillyPlayer.lnk"
  StrCpy $HadDesktopShortcut "1"
 ${EndIf}
 ; keep portable data outside $INSTDIR\app while uninstalling and wiping old binaries
 StrCpy $HadPortableData "0"
 ${If} ${FileExists} "$INSTDIR\app\data\*.*"
  ${If} ${FileExists} "$INSTDIR\.portable-data-keep\*.*"
   MessageBox MB_OK|MB_ICONSTOP "Found both $INSTDIR\app\data and $INSTDIR\.portable-data-keep. Move your data safely before upgrading."
   Abort
  ${EndIf}
  ClearErrors
  Rename "$INSTDIR\app\data" "$INSTDIR\.portable-data-keep"
  ${If} ${Errors}
   MessageBox MB_OK|MB_ICONSTOP "Could not preserve portable data in $INSTDIR\app\data. Close any apps using that folder and retry."
   Abort
  ${EndIf}
  StrCpy $HadPortableData "1"
 ${ElseIf} ${FileExists} "$INSTDIR\.portable-data-keep\*.*"
  StrCpy $HadPortableData "1"
 ${EndIf}
 ${If} ${FileExists} "$INSTDIR\Uninstall.exe"
  StrCpy $0 "unknown"
  ClearErrors
  ExecWait '"$INSTDIR\Uninstall.exe" /S _?=$INSTDIR' $0
  ${If} ${Errors}
  ${OrIf} $0 != 0
   ${If} $HadPortableData == "1"
    CreateDirectory "$INSTDIR\app"
    Rename "$INSTDIR\.portable-data-keep" "$INSTDIR\app\data"
   ${EndIf}
   MessageBox MB_OK|MB_ICONSTOP "Could not remove the previous SillyPlayer version (exit code $0). Close any running instance and retry."
   Abort
  ${EndIf}
 ${EndIf}
 ; wipe any leftover binaries/libs from older releases (e.g. deno.exe or old DLLs) before extracting; user data lives outside $INSTDIR\app
 RMDir /r "$INSTDIR\app"
 SetOutPath "$INSTDIR\app"
 File /r "${PAYLOAD}\*"
 ${If} $HadPortableData == "1"
  RMDir /r "$INSTDIR\app\data"
  ClearErrors
  Rename "$INSTDIR\.portable-data-keep" "$INSTDIR\app\data"
  ${If} ${Errors}
   MessageBox MB_OK|MB_ICONEXCLAMATION "Portable data could not be moved back automatically. It is safely preserved at $INSTDIR\.portable-data-keep."
  ${EndIf}
 ${EndIf}
 SetOutPath "$INSTDIR"
 WriteUninstaller "$INSTDIR\Uninstall.exe"
 WriteRegStr HKCU "Software\SillyPlayer" "InstallDir" "$INSTDIR"
 WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "DisplayName" "SillyPlayer"
 WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "DisplayVersion" "${VERSION}"
 WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "Publisher" "SillyPlayer"
 WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "InstallLocation" "$INSTDIR"
 WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "DisplayIcon" "$INSTDIR\app\SillyPlayer.exe"
 WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "UninstallString" '$\"$INSTDIR\Uninstall.exe$\"'
 WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "QuietUninstallString" '$\"$INSTDIR\Uninstall.exe$\" /S'
 WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "NoModify" 1
 WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "NoRepair" 1
 WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer" "EstimatedSize" ${SIZE_KIB}
 CreateShortcut "$SMPROGRAMS\SillyPlayer.lnk" "$INSTDIR\app\SillyPlayer.exe"
 ${If} $HadDesktopShortcut == "1"
  CreateShortcut "$DESKTOP\SillyPlayer.lnk" "$INSTDIR\app\SillyPlayer.exe"
 ${EndIf}
SectionEnd
Section /o "Desktop shortcut"
 CreateShortcut "$DESKTOP\SillyPlayer.lnk" "$INSTDIR\app\SillyPlayer.exe"
SectionEnd
Section "Uninstall"
 ; Generated paths include only files that belong to this payload, never library/user data.
 !include "${REMOVE_FILES}"
 Delete "$SMPROGRAMS\SillyPlayer.lnk"
 Delete "$DESKTOP\SillyPlayer.lnk"
 DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPlayer"
 DeleteRegKey HKCU "Software\SillyPlayer"
 Delete "$INSTDIR\Uninstall.exe"
 RMDir "$INSTDIR"
 SetErrorLevel 0
SectionEnd
