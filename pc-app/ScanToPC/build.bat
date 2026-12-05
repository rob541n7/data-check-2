@echo off
rem Build Scan to PC memakai compiler .NET Framework 4.8 bawaan Windows (tanpa instal apa pun).
setlocal
cd /d "%~dp0"
set CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe
set FW=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319
if not exist dist mkdir dist
"%CSC%" /nologo /target:winexe /optimize+ /out:dist\ScanToPC.exe ^
  /win32icon:src\app.ico /win32manifest:src\app.manifest ^
  /r:"%FW%\System.Web.Extensions.dll" /r:System.Windows.Forms.dll /r:System.Drawing.dll ^
  src\ScanToPC.cs
if errorlevel 1 (echo BUILD GAGAL & exit /b 1)
echo BUILD OK: dist\ScanToPC.exe
