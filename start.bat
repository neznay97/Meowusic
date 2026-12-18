@echo off
cd /d "%~dp0"
echo Meowsic: http://localhost:8765
"%LOCALAPPDATA%\Programs\Python\Python312\python.exe" app.py
pause
