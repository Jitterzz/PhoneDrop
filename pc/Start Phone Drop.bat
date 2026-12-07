@echo off
title Phone Drop
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0server.ps1"
pause
