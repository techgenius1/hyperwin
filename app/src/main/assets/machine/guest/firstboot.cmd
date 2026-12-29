@echo off
rem HyperWin guest setup, copied to C:\HyperWin by machine prep.
rem "firstboot.cmd specialize" runs during Windows setup; with no argument it runs at first logon.

rem Windows setup demotes hwvsinput to demand start (StartOverride). That is fine: it loads on demand.
if "%1"=="specialize" exit /b 0

rem A boot cut short must not divert into the recovery environment, which this VM cannot run.
bcdedit /set {bootmgr} timeout 0
bcdedit /set {current} bootlog no
bcdedit /set {current} recoveryenabled no
bcdedit /set {current} bootstatuspolicy ignoreallfailures

rem A VM has nothing to save by sleeping, and a blanked display looks like a dead desktop.
powercfg /h off
powercfg /setactive SCHEME_BALANCED
powercfg /change monitor-timeout-ac 0
powercfg /change monitor-timeout-dc 0
powercfg /change standby-timeout-ac 0
powercfg /change standby-timeout-dc 0
powercfg /change hibernate-timeout-ac 0
powercfg /change hibernate-timeout-dc 0

rem Storage tuning: disable HDD-era boot/prefetch thrashing, reduce NTFS metadata writes, and enable
rem power-protected write cache + deep queue on SCSI disks (avoids crosvm fsync stalls).
fsutil behavior set disablelastaccess 1 >nul 2>&1
fsutil behavior set disable8dot3 1 >nul 2>&1
fsutil behavior set memoryusage 2 >nul 2>&1
fsutil behavior set disabledeletenotify 0 >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Control\Session Manager\Memory Management\PrefetchParameters" /v EnablePrefetcher /t REG_DWORD /d 0 /f >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Control\Session Manager\Memory Management\PrefetchParameters" /v EnableSuperfetch /t REG_DWORD /d 0 /f >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Control\WMI\Autologger\ReadyBoot" /v Start /t REG_DWORD /d 0 /f >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Services\viostor\Parameters\Device" /v NumberOfRequests /t REG_DWORD /d 254 /f >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Services\viostor\Parameters\Device" /v QueueDepth /t REG_DWORD /d 254 /f >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Services\viostor\Parameters\Device" /v MaximumSGList /t REG_DWORD /d 255 /f >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Services\viostor\Parameters" /v IoTimeoutValue /t REG_DWORD /d 60 /f >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Services\Disk" /v TimeOutValue /t REG_DWORD /d 60 /f >nul 2>&1
reg add "HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\Explorer\Serialize" /v StartupDelayInMSec /t REG_DWORD /d 0 /f >nul 2>&1
schtasks /Change /TN "\Microsoft\Windows\Defrag\ScheduledDefrag" /Disable >nul 2>&1
sc config defragsvc start= disabled >nul 2>&1
sc stop defragsvc >nul 2>&1
powershell -NoProfile -ExecutionPolicy Bypass -Command "Get-ChildItem 'HKLM:\SYSTEM\CurrentControlSet\Enum\SCSI' -ErrorAction SilentlyContinue | Get-ChildItem | ForEach-Object { $dp = Join-Path $_.PSPath 'Device Parameters\Disk'; if (-not (Test-Path $dp)) { New-Item -Path $dp -Force | Out-Null }; Set-ItemProperty -Path $dp -Name 'UserWriteCacheSetting' -Type DWord -Value 1; Set-ItemProperty -Path $dp -Name 'CacheIsPowerProtected' -Type DWord -Value 1 }" >nul 2>&1
reg add "HKLM\SYSTEM\CurrentControlSet\Services\NlaSvc\Parameters\Internet" /v EnableActiveProbing /t REG_DWORD /d 1 /f >nul 2>&1
reg add "HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion\NetworkList\DefaultMediaCost" /v Default /t REG_DWORD /d 1 /f >nul 2>&1
reg add "HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion\NetworkList\DefaultMediaCost" /v Ethernet /t REG_DWORD /d 1 /f >nul 2>&1
reg add "HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion\NetworkList\DefaultMediaCost" /v WiFi /t REG_DWORD /d 1 /f >nul 2>&1

rem Trust the HyperWin package certificate so its driver packages install without a prompt.
certutil -addstore -f Root C:\HyperWin\hyperwin-ca.cer
certutil -addstore -f TrustedPublisher C:\HyperWin\hyperwin-pkg.cer

rem Guest agent: network (Wintun over vsock to the app), commands and file copies.
sc create HyperWinAgent binPath= "C:\HyperWin\hwagent.exe" start= auto DisplayName= "HyperWin guest agent"
sc failure HyperWinAgent reset= 60 actions= restart/2000/restart/2000/restart/2000
sc start HyperWinAgent

rem Debloat: apply the toggles the user chose in the app (debloat.cfg, written by machine prep).
if exist C:\HyperWin\debloat.cmd call C:\HyperWin\debloat.cmd

rem GPU: Vulkan over the shared window, rendered by the phone (gpu/README.md), and the rest of the
rem HyperWin drivers, sound among them.
call C:\HyperWin\gpu-install.cmd

rem The desktop on the phone's GPU: once, make the HyperWin screen the only display, so programs find the
rem HyperWin GPU as the default adapter. Done in this session because it changes the user's display settings.
if exist C:\HyperWin\gpu\hwmanager.exe C:\HyperWin\gpu\hwmanager.exe screen auto

rem The new drivers take over cleanly only after a restart. Windows shows this message while it counts down.
shutdown /r /t 30 /c "HyperWin has installed its drivers. Windows will restart by itself in 30 seconds."
