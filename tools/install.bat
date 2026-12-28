@echo off
rem Oeffi Monitor auf das Tablet installieren (Windows, ohne Root).
rem Diese Datei zusammen mit oeffi-monitor.apk in den Ordner "platform-tools" legen
rem (dort liegt adb.exe) und doppelklicken. Tablet per USB verbinden, USB-Debugging an.
setlocal
cd /d "%~dp0"
set "ADB=adb"
if exist "%~dp0adb.exe" set "ADB=%~dp0adb.exe"
if exist "%~dp0platform-tools\adb.exe" set "ADB=%~dp0platform-tools\adb.exe"

if not exist "%~dp0oeffi-monitor.apk" (
  echo FEHLER: oeffi-monitor.apk liegt nicht im selben Ordner wie diese Datei.
  pause
  exit /b 1
)

echo Verbundene Geraete:
"%ADB%" devices
echo (Falls dort "unauthorized" steht: am Tablet "USB-Debugging zulassen" bestaetigen.)
echo.

echo Installiere App ...
"%ADB%" install -r "%~dp0oeffi-monitor.apk"
if not errorlevel 1 goto installed
echo.
echo Installation fehlgeschlagen. Meist ist eine anders signierte Version installiert
echo (z. B. selbst gebaut). Die muss einmal entfernt werden, die Haltestellen gehen
echo dabei verloren. Ist Kiosk-Modus aktiv: vorher in der App "Device Owner aufheben".
set /p UNINST=Alte Version deinstallieren und neu installieren? [j/N] 
if /i not "%UNINST%"=="j" (
  pause
  exit /b 1
)
"%ADB%" uninstall at.oeffimonitor
"%ADB%" install "%~dp0oeffi-monitor.apk"
if errorlevel 1 (
  echo Installation erneut fehlgeschlagen.
  pause
  exit /b 1
)
:installed

echo Bildschirm bleibt am Ladegeraet dauerhaft an ...
"%ADB%" shell settings put global stay_on_while_plugged_in 7
rem Auch ohne Strom (z. B. Zeitschaltuhr aus) nicht nach kurzer Zeit abschalten
"%ADB%" shell settings put system screen_off_timeout 2147483647

echo.
echo Haltestellen: RBL-Nummern eingeben, mit Komma getrennt (z. B. 1234,5678).
echo Leer lassen, wenn sie schon eingestellt sind oder spaeter am Tablet
echo (lange auf die Uhrzeit druecken).
echo Schon eingestellte Haltestellen lassen sich nur am Tablet aendern.
set "RBLS="
set /p RBLS=RBL-Nummern: 
if defined RBLS (
  setlocal EnableDelayedExpansion
  set "RBLS=!RBLS: =!"
  set "RBLS=!RBLS:;=,!"
  if "!RBLS!"=="" (
    endlocal & set "RBLS="
  ) else (
    set "RBLS_CHECK=!RBLS!"
    for %%D in (0 1 2 3 4 5 6 7 8 9 ,) do set "RBLS_CHECK=!RBLS_CHECK:%%D=!"
    set "RBLS_DIG=!RBLS:,=!"
    if defined RBLS_CHECK (
      echo FEHLER: RBL-Nummern duerfen nur Ziffern und Kommas enthalten.
      pause
      exit /b 1
    )
    if not defined RBLS_DIG (
      echo FEHLER: RBL-Nummern duerfen nur Ziffern und Kommas enthalten.
      pause
      exit /b 1
    )
    for /f "delims=" %%A in ("!RBLS!") do endlocal & set "RBLS=%%A"
  )
)

echo Starte App ...
if defined RBLS (
  "%ADB%" shell am start -n at.oeffimonitor/.MainActivity --es rbls "%RBLS%"
) else (
  "%ADB%" shell am start -n at.oeffimonitor/.MainActivity
)

echo.
echo Kiosk-Modus: Die App wird Device Owner. Vorher muessen ALLE Konten
echo (Google, Hersteller-Konto) am Tablet entfernt sein. Nur einmal noetig.
echo Damit installiert sie auch ihre Updates selbst, ohne Rueckfrage.
set /p KIOSK=Kiosk-Modus jetzt einrichten? [j/N] 
if /i not "%KIOSK%"=="j" goto nokiosk
"%ADB%" shell dpm set-device-owner at.oeffimonitor/.AdminReceiver
if errorlevel 1 (
  echo.
  echo FEHLER: Kiosk-Modus wurde NICHT eingerichtet.
  echo Meist sind noch Konten am Tablet angemeldet: Einstellungen - Konten -
  echo alle entfernen, dann install.bat erneut starten.
  pause
  exit /b 1
)
"%ADB%" shell am start -n at.oeffimonitor/.MainActivity
echo Kiosk-Modus ist eingerichtet.
goto done

:nokiosk
rem Ohne Device Owner braucht das Selbst-Update die Erlaubnis, Apps zu installieren:
rem bis Android 7 global ("Unbekannte Quellen"), ab Android 8 je App.
"%ADB%" shell settings put secure install_non_market_apps 1 >nul 2>&1
"%ADB%" shell appops set at.oeffimonitor REQUEST_INSTALL_PACKAGES allow >nul 2>&1
echo Ohne Kiosk-Modus: Updates muessen am Tablet einmal bestaetigt werden.

:done
echo.
echo Fertig.
pause
