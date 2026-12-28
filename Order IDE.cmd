@echo off
setlocal
powershell.exe -NoLogo -NoProfile -File "%~dp0infra\open-idea.ps1"
if errorlevel 1 pause
