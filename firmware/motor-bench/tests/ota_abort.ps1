param([Parameter(Mandatory)][string]$Ip,[string]$SecretsFile,[string]$Image)
$ErrorActionPreference='Stop'
$bench=Split-Path $PSScriptRoot -Parent
if(!$SecretsFile){$SecretsFile=Join-Path $bench 'motor_bench/CommSecrets.h'}
if(!$Image){$Image=Join-Path $bench 'build-comm/motor_bench.ino.bin'}
$token=[regex]::Match((Get-Content $SecretsFile -Raw),'MIBOT_ADMIN_TOKEN\s+"([A-Za-z0-9_-]{32,64})"').Groups[1].Value
if(!$token){throw 'Missing local token'}
$before=Invoke-RestMethod "http://$Ip/api/status" -NoProxy -TimeoutSec 5
if($before.enabled -or $before.armed -or ($before.pwm|Where-Object {$_ -ne 0})){throw 'Requires diagnostic zero-output image'}
$bytes=[IO.File]::ReadAllBytes($Image);if($bytes.Length -le 4096){throw 'Requires complete application image'};$hash=(Get-FileHash $Image -Algorithm SHA256).Hash.ToLower()
$tcp=[Net.Sockets.TcpClient]::new();$tcp.Connect($Ip,8080)
try{$stream=$tcp.GetStream();$header="POST /ota HTTP/1.1`r`nHost: $Ip`r`nAuthorization: Bearer $token`r`nX-SHA256: $hash`r`nContent-Type: application/octet-stream`r`nContent-Length: $($bytes.Length)`r`nConnection: close`r`n`r`n";$h=[Text.Encoding]::ASCII.GetBytes($header);$stream.Write($h,0,$h.Length);$stream.Write($bytes,0,4096)}finally{$tcp.Dispose()}
$limit=[DateTime]::UtcNow.AddSeconds(15)
do{Start-Sleep -Milliseconds 500;$s=Invoke-RestMethod "http://$Ip/api/status" -NoProxy -TimeoutSec 5}while($s.ota -ne 'FAILED' -and [DateTime]::UtcNow -lt $limit)
if($s.ota -ne 'FAILED' -or $s.boot -ne $before.boot -or $s.owner -ne 'NONE' -or $s.armed -or ($s.pwm|Where-Object {$_ -ne 0})){throw 'Interrupted OTA did not fail safely'}
'Actual interrupted OTA transfer rejected / active boot retained / owner NONE / outputs zero PASS'
