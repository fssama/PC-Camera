@echo off
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0Setup-SystemCamera.ps1" -Mode Remove
if errorlevel 1 pause
