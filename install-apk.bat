@echo off
chcp 65001 >nul
setlocal enabledelayedexpansion
REM ============================================================
REM  把最新构建的 APK 装到**所有**已连接并授权的设备
REM  ─────────────────────────────────────────────────────────
REM  用法：双击，或 install-apk.bat [APK路径]
REM    · 不给参数 → 取 android\app\build\outputs\apk\debug\ 里最新的 APK
REM    · 手机第一次插上要在「允许 USB 调试」弹窗点允许
REM    · 一加 / 红米还要在开发者选项里打开「USB 安装」，
REM      否则会报 INSTALL_FAILED_USER_RESTRICTED
REM ============================================================

cd /d "%~dp0"

REM ── adb：优先 ANDROID_HOME，其次 PATH ──
set "ADB="
if defined ANDROID_HOME if exist "%ANDROID_HOME%\platform-tools\adb.exe" set "ADB=%ANDROID_HOME%\platform-tools\adb.exe"
if not defined ADB if exist "D:\AndroidDev\sdk\platform-tools\adb.exe" set "ADB=D:\AndroidDev\sdk\platform-tools\adb.exe"
if not defined ADB for %%I in (adb.exe) do if not "%%~$PATH:I"=="" set "ADB=%%~$PATH:I"
if not defined ADB (
  echo [X] 找不到 adb：设 ANDROID_HOME，或把 platform-tools 加进 PATH。
  pause
  exit /b 1
)

REM ── APK：参数优先，否则取最新 ──
set "APK=%~1"
if not defined APK (
  for /f "delims=" %%F in ('dir /b /o-d "android\app\build\outputs\apk\debug\*.APK" 2^>nul') do (
    if not defined APK set "APK=%CD%\android\app\build\outputs\apk\debug\%%F"
  )
)
if not defined APK (
  echo [X] 没找到 APK，先跑 android\build.bat 编译。
  pause
  exit /b 1
)
if not exist "%APK%" (
  echo [X] APK 不存在: %APK%
  pause
  exit /b 1
)
echo APK: %APK%
echo.

REM ── 逐台安装 ──
set "N=0"
set "FAIL=0"
for /f "skip=1 tokens=1,2" %%D in ('"%ADB%" devices') do (
  if "%%E"=="device" (
    set /a N+=1
    echo [%%D] 安装中...
    "%ADB%" -s %%D install -r "%APK%" 2>&1 | findstr /v "Performing Streamed Install" | findstr /v "^$"
    if errorlevel 1 set /a FAIL+=1
  ) else if "%%E"=="unauthorized" (
    echo [%%D] 未授权 —— 看手机屏幕，点「允许 USB 调试」
  )
)

echo.
if %N%==0 (
  echo [!] 没有处于 device 状态的设备。
  echo     手机插上后：开发者选项 → USB 调试；一加/红米再开「USB 安装」。
  echo     无线调试（Android 11+）：adb pair IP:端口 再 adb connect IP:端口
)
if %FAIL% gtr 0 echo [!] %FAIL% 台安装失败，看上面的报错。
echo.
pause
