@echo off
chcp 65001 >nul
setlocal
pushd "%~dp0"
if exist ".venv\Scripts\pythonw.exe" (
    start "" ".venv\Scripts\pythonw.exe" "app.py"
    popd
    exit /b 0
)
where py >nul 2>nul
if errorlevel 1 (
    echo 请优先使用发行包内的「抖音视频提取.exe」。
    echo 源码版需要先安装带 Tkinter 的 Python 3.11 或更新版本。
    pause
    popd
    exit /b 1
)
py -3 app.py
if errorlevel 1 pause
popd
