@echo off
rem Forwards the link step to android_linker.py. See that file for why this exists.
python "%~dp0android_linker.py" %*
exit /b %ERRORLEVEL%
