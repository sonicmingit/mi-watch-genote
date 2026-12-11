@echo off
setlocal
python "%~dp0configure.py"
if errorlevel 1 pause
