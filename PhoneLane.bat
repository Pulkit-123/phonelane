@echo off
setlocal
cd /d "%~dp0"

set "PY_CMD="
py -3 -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 10) else 1)" >nul 2>nul
if not errorlevel 1 (
    set "PY_CMD=py -3"
    goto :run
)

python -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 10) else 1)" >nul 2>nul
if not errorlevel 1 (
    set "PY_CMD=python"
    goto :run
)

python3 -c "import sys; raise SystemExit(0 if sys.version_info >= (3, 10) else 1)" >nul 2>nul
if not errorlevel 1 (
    set "PY_CMD=python3"
    goto :run
)

echo.
echo PhoneLane needs Python 3.10 or newer, and it could not be found.
echo (Do not use the Microsoft Store stub; install Python from python.org instead.)
echo.
echo Opening https://www.python.org/downloads/ in your browser...
echo During setup, tick "Add python.exe to PATH", then double-click PhoneLane.bat again.
echo.
start "" "https://www.python.org/downloads/"
echo Press any key to close...
pause >nul
exit /b 1

:run
%PY_CMD% "%~dp0mac\phonelane.py"
if errorlevel 1 (
    echo.
    echo PhoneLane exited with an error. Press any key to close...
    pause >nul
    exit /b 1
)
endlocal
