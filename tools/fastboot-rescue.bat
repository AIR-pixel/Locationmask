@echo off
chcp 65001 >nul
setlocal
cd /d "%~dp0"

echo ============================================
echo  Android A/B 分区 Fastboot 槽位恢复脚本
echo ============================================
echo.

set FASTBOOT=fastboot
where %FASTBOOT% >nul 2>&1
if errorlevel 1 (
    if exist "C:\Program Files\platform-tools\fastboot.exe" (
        set FASTBOOT="C:\Program Files\platform-tools\fastboot.exe"
    ) else (
        echo [X] 找不到 fastboot，请确认 Android platform-tools 已加入 PATH
        pause
        exit /b 1
    )
)

echo [1/4] 检测 fastboot 设备...
%FASTBOOT% devices
for /f "tokens=1" %%i in ('%FASTBOOT% devices') do set SERIAL=%%i
if "%SERIAL%"=="" (
    echo.
    echo [X] 未检测到 fastboot 设备。请确认手机处于 FASTBOOT 模式并检查数据线。
    pause
    exit /b 1
)
echo     已连接设备: %SERIAL%
echo.

echo [2/4] 当前 A/B 槽位状态:
%FASTBOOT% getvar current-slot 2>&1 | findstr /i "current-slot"
%FASTBOOT% getvar slot-unbootable:a 2>&1 | findstr /i "slot-unbootable:a"
%FASTBOOT% getvar slot-retry-count:a 2>&1 | findstr /i "slot-retry-count:a"
%FASTBOOT% getvar slot-successful:a 2>&1 | findstr /i "slot-successful:a"
echo.

set TARGET_SLOT=a
if not "%~1"=="" set TARGET_SLOT=%~1

echo [3/4] 重置 %TARGET_SLOT% 槽为可引导...
%FASTBOOT% --set-active=%TARGET_SLOT%
if errorlevel 1 (
    echo [X] --set-active=%TARGET_SLOT% 执行失败
    pause
    exit /b 1
)
%FASTBOOT% getvar slot-retry-count:%TARGET_SLOT% 2>&1 | findstr /i "slot-retry-count"
%FASTBOOT% getvar slot-unbootable:%TARGET_SLOT% 2>&1 | findstr /i "slot-unbootable"
echo.

echo [4/4] 重启设备...
%FASTBOOT% reboot
echo.
echo 完成。首次启动可能需要 1-2 分钟。
pause
