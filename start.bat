@echo off
setlocal enabledelayedexpansion
chcp 65001 >nul
cd /d "%~dp0"
title 4K 音游低延迟虚拟键盘服务端

:: 1. 自动选择 Python（优先本地虚拟环境，其次系统 python / py）
set "PYTHON_EXE="
if exist ".venv\Scripts\python.exe" (
    set "PYTHON_EXE=.venv\Scripts\python.exe"
) else if exist "venv\Scripts\python.exe" (
    set "PYTHON_EXE=venv\Scripts\python.exe"
) else (
    where python >nul 2>&1
    if !errorlevel! equ 0 (
        set "PYTHON_EXE=python"
    ) else (
        where py >nul 2>&1
        if !errorlevel! equ 0 (
            set "PYTHON_EXE=py -3"
        )
    )
)

if "%PYTHON_EXE%"=="" (
    echo [错误] 未检测到 Python 3，请先安装 Python 3.10+ 并勾选 Add to PATH。
    pause
    exit /b 1
)

:: 2. 检查依赖 websockets，若未安装则自动安装
%PYTHON_EXE% -c "import websockets" >nul 2>&1
if errorlevel 1 (
    echo [初始化] 正在安装依赖 websockets...
    %PYTHON_EXE% -m pip install -r requirements.txt
    if errorlevel 1 (
        echo [错误] 依赖安装失败，请检查网络或手动执行: pip install -r requirements.txt
        pause
        exit /b 1
    )
)

:: 3. 启动服务端（内置后台 ADB 自动映射线程，插上手机即自动配置 USB 通道）
%PYTHON_EXE% server.py %*
if errorlevel 1 (
    echo.
    echo [提示] 服务端异常退出，错误码: %errorlevel%
    pause
)
endlocal
