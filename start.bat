@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"
title Touch4K Server

set "PYTHON_EXE="
if exist ".venv\Scripts\python.exe" (
    set "PYTHON_EXE=.venv\Scripts\python.exe"
    goto :found_python
)
if exist "venv\Scripts\python.exe" (
    set "PYTHON_EXE=venv\Scripts\python.exe"
    goto :found_python
)
where python >nul 2>&1
if %errorlevel% equ 0 (
    set "PYTHON_EXE=python"
    goto :found_python
)
where py >nul 2>&1
if %errorlevel% equ 0 (
    set "PYTHON_EXE=py -3"
    goto :found_python
)

echo [ERROR] Python 3 not found. Please install Python 3.10+ and check "Add Python to PATH".
pause
exit /b 1

:found_python
%PYTHON_EXE% -c "import websockets" >nul 2>&1
if %errorlevel% neq 0 (
    echo [Setup] Installing websockets...
    %PYTHON_EXE% -m pip install -r requirements.txt
    if %errorlevel% neq 0 (
        echo [ERROR] Failed to install websockets. Run: pip install -r requirements.txt
        pause
        exit /b 1
    )
)

%PYTHON_EXE% server.py %*
if %errorlevel% neq 0 (
    echo.
    echo [EXIT] Server exited with code %errorlevel%.
    pause
)
endlocal
