@echo off
rem Membuka port Scan to PC di Windows Firewall (jaringan Private & Domain).
rem Jalankan sekali dengan klik kanan -> "Run as administrator" bila HP tidak bisa menemukan PC.
net session >nul 2>&1
if errorlevel 1 (
  echo Klik kanan file ini lalu pilih "Run as administrator".
  pause
  exit /b 1
)
netsh advfirewall firewall delete rule name="Scan to PC (TCP 53318)" >nul 2>&1
netsh advfirewall firewall delete rule name="Scan to PC (UDP 53319)" >nul 2>&1
netsh advfirewall firewall add rule name="Scan to PC (TCP 53318)" dir=in action=allow protocol=TCP localport=53318 profile=private,domain
netsh advfirewall firewall add rule name="Scan to PC (UDP 53319)" dir=in action=allow protocol=UDP localport=53319 profile=private,domain
echo.
echo Selesai. Pastikan jaringan Wi-Fi PC diset sebagai "Private network".
pause
