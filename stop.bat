@echo off
setlocal
cd /d "%~dp0"
echo Stopping TurboTorrent service...

powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "$pidFile = Join-Path $PWD 'data\turbotorrent.pid'; " ^
  "if (Test-Path $pidFile) { " ^
  "  try { " ^
  "    $info = Get-Content $pidFile -Raw | ConvertFrom-Json; " ^
  "    $port = if ($info.port) { $info.port } else { 8765 }; " ^
  "    try { Invoke-RestMethod -Method Post -Uri ('http://127.0.0.1:' + $port + '/api/system/shutdown') -TimeoutSec 2 | Out-Null; Write-Host 'Sent graceful shutdown request...' } catch {}; " ^
  "    if ($info.pid) { " ^
  "      for ($i = 0; $i -lt 20; $i++) { " ^
  "        if (-not (Get-Process -Id $info.pid -ErrorAction SilentlyContinue)) { break }; " ^
  "        Start-Sleep -Milliseconds 200 " ^
  "      }; " ^
  "      if (Get-Process -Id $info.pid -ErrorAction SilentlyContinue) { " ^
  "        Stop-Process -Id $info.pid -Force -ErrorAction SilentlyContinue; " ^
  "        Write-Host ('Force stopped PID ' + $info.pid) " ^
  "      } " ^
  "    } " ^
  "  } catch {}; " ^
  "  Remove-Item $pidFile -Force -ErrorAction SilentlyContinue " ^
  "}; " ^
  "$procs = Get-CimInstance Win32_Process | Where-Object { " ^
  "  $_.Name -match '^python' -and $_.CommandLine -match 'turbotorrent' -and $_.CommandLine -notmatch 'pytest' " ^
  "}; " ^
  "foreach ($p in $procs) { " ^
  "  Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue; " ^
  "  Write-Host ('Stopped leftover turbotorrent process PID ' + $p.ProcessId) " ^
  "}; " ^
  "Write-Host 'TurboTorrent completely stopped.'"

endlocal
