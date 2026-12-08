@echo off
rem ============================================================
rem  BlindNav - Compilar e instalar en el movil conectado por USB
rem  Uso: doble clic, o desde una terminal:  instalar_en_movil.bat
rem  Las rutas grabadas se conservan (se instala encima).
rem ============================================================
setlocal
cd /d "%~dp0"

set "ADB=%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"
if not exist "%ADB%" (
    echo No encuentro adb en "%ADB%". Instala Android SDK Platform-Tools.
    goto :fin
)

echo.
echo [1/3] Compilando la app...
call "%~dp0gradlew.bat" assembleDebug --console=plain -q
if errorlevel 1 (
    echo ERROR: la compilacion ha fallado.
    goto :fin
)

echo.
echo [2/3] Buscando el movil...
"%ADB%" start-server >nul 2>&1
"%ADB%" devices | findstr /c:"unauthorized" >nul
if not errorlevel 1 (
    echo El movil esta conectado pero no ha dado permiso.
    echo  - Desbloquea el movil y pulsa "Permitir" en el aviso "Permitir depuracion USB".
    echo  - Si no sale el aviso: desconecta y vuelve a conectar el cable.
    echo  Luego vuelve a ejecutar este archivo.
    goto :fin
)
"%ADB%" get-state 1>nul 2>nul
if errorlevel 1 (
    echo No hay ningun movil conectado.
    echo  - Conectalo por USB.
    echo  - Activa Opciones de desarrollador ^> Depuracion USB.
    echo  - Acepta el aviso "Permitir depuracion USB" en el movil.
    goto :fin
)

echo.
echo [3/3] Instalando...
"%ADB%" install -r "app\build\outputs\apk\debug\app-debug.apk"
if errorlevel 1 (
    echo ERROR: no se pudo instalar.
    goto :fin
)
"%ADB%" shell am start -n com.blindnav.app/.ui.home.HomeActivity >nul 2>&1
echo.
echo Listo: BlindNav instalada y abierta en el movil.

:fin
echo.
pause
endlocal
