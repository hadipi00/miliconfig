; ============================================================================
; MiliConfig — Windows installer (NSIS 3)
; Adapted from the proven jasaz.nsis installer style.
;
; BUILD (from the repository ROOT, this script uses repo-root-relative paths):
;   makensis windows/installer/miliconfig.nsi
;
; Expects the publish output built by scripts/build_windows.sh at:
;   release-out/publish/*        (self-contained win-x64 publish of MiliConfig.App)
; Produces:
;   release-out/MiliConfig-<VER>-installer.exe
; ============================================================================

!include "MUI2.nsh"
!include "FileFunc.nsh"

!define APPVER "1.0.9"
!define APPNAME "MiliConfig"
!define APPFULL "MiliConfig Pro"

Name "${APPNAME} ${APPVER}"
OutFile "release-out/MiliConfig-${APPVER}-installer.exe"
InstallDir "$PROGRAMFILES64\${APPNAME}"
InstallDirRegKey HKCU "Software\${APPNAME}" "InstallDir"
RequestExecutionLevel admin
SetCompressor /SOLID lzma

VIProductVersion "${APPVER}.0"
VIAddVersionKey /LANG=1033 ProductName "${APPFULL}"
VIAddVersionKey /LANG=1033 ProductVersion "${APPVER}"
VIAddVersionKey /LANG=1033 FileVersion "${APPVER}.0"
VIAddVersionKey /LANG=1033 FileDescription "${APPNAME} installer"
VIAddVersionKey /LANG=1033 CompanyName "${APPNAME}"
VIAddVersionKey /LANG=1033 LegalCopyright "${APPNAME}"

!ifndef MUI_ICON
!define MUI_ICON "windows/MiliConfig.App/Assets/app.ico"
!endif
!ifndef MUI_UNICON
!define MUI_UNICON "windows/MiliConfig.App/Assets/app.ico"
!endif
!define MUI_ABORTWARNING

; components page lets the user decline the optional desktop shortcut
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

; ---------------------------------------------------------------------------
; Sections — silent installs (/S, used by the in-app update flow) run all
; non-UNINSTALL sections automatically.
; ---------------------------------------------------------------------------

Section "${APPNAME} (required)"
  SectionIn RO
  SetOutPath "$INSTDIR"

  ; self-contained publish output (MiliConfig.exe + runtime files + WebView2 loader)
  File /r "release-out/publish/*.*"

  WriteUninstaller "$INSTDIR\Uninstall.exe"

  ; Start menu shortcuts
  CreateDirectory "$SMPROGRAMS\${APPNAME}"
  CreateShortcut "$SMPROGRAMS\${APPNAME}\${APPNAME}.lnk" "$INSTDIR\MiliConfig.exe"
  CreateShortcut "$SMPROGRAMS\${APPNAME}\Uninstall ${APPNAME}.lnk" "$INSTDIR\Uninstall.exe"

  ; per-machine registry (version keys under HKCU so the portable and
  ; installed editions share update-visible state; uninstalls cleanly)
  WriteRegStr HKCU "Software\${APPNAME}" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "Software\${APPNAME}" "Version" "${APPVER}"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}" "DisplayName" "${APPFULL}"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}" "UninstallString" "$INSTDIR\Uninstall.exe"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}" "DisplayVersion" "${APPVER}"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}" "Publisher" "${APPNAME}"
  WriteRegStr HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}" "DisplayIcon" "$INSTDIR\MiliConfig.exe"
  WriteRegDWORD HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}" "NoModify" 1
  WriteRegDWORD HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}" "NoRepair" 1
SectionEnd

Section "Desktop shortcut"
  CreateShortcut "$DESKTOP\${APPNAME}.lnk" "$INSTDIR\MiliConfig.exe"
SectionEnd

; ---------------------------------------------------------------------------
; Uninstall — removes program files, shortcuts and registry keys. User data in
; $APPDATA\${APPNAME} is PRESERVED (settings + anonymous ids survive reinstall).
; Running `Uninstall.exe /alluser` additionally wipes the per-user data dir.
; ---------------------------------------------------------------------------

Section "Uninstall"
  ; only delete files we shipped: publish output + our uninstaller
  RMDir /r "$INSTDIR"

  Delete "$SMPROGRAMS\${APPNAME}\${APPNAME}.lnk"
  Delete "$SMPROGRAMS\${APPNAME}\Uninstall ${APPNAME}.lnk"
  RMDir "$SMPROGRAMS\${APPNAME}"
  Delete "$DESKTOP\${APPNAME}.lnk"

  DeleteRegKey HKLM "Software\Microsoft\Windows\CurrentVersion\Uninstall\${APPNAME}"
  DeleteRegKey HKCU "Software\${APPNAME}"

  ; /alluser: also remove per-user data (%APPDATA%\MiliConfig)
  ${GetParameters} $R0
  ClearErrors
  ${GetOptions} $R0 "/alluser" $R1
  ${IfNot} ${Errors}
    RMDir /r "$APPDATA\${APPNAME}"
  ${EndIf}
SectionEnd
