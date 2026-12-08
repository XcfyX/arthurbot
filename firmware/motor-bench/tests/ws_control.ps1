param([Parameter(Mandatory)][string]$Ip,[string]$SecretsFile)
$ErrorActionPreference='Stop'
if(!$SecretsFile){$SecretsFile=Join-Path (Split-Path $PSScriptRoot -Parent) 'motor_bench/CommSecrets.h'}
$token=[regex]::Match((Get-Content $SecretsFile -Raw),'MIBOT_ADMIN_TOKEN\s+"([A-Za-z0-9_-]{32,64})"').Groups[1].Value
if(!$token){throw 'Missing local token'}
$tcp=[Net.Sockets.TcpClient]::new();$tcp.NoDelay=$true;$tcp.Connect($Ip,80);$stream=$tcp.GetStream();$stream.ReadTimeout=5000
function Byte-Read {$v=$stream.ReadByte();if($v -lt 0){throw 'Server closed websocket'};return $v}
function Ws-Send([byte]$op,[string]$text){$data=[Text.Encoding]::UTF8.GetBytes($text);if($data.Length -gt 125){throw 'Test payload too long'};$mask=[byte[]]::new(4);[Security.Cryptography.RandomNumberGenerator]::Fill($mask);$wire=[byte[]]::new(6+$data.Length);$wire[0]=0x80 -bor $op;$wire[1]=0x80 -bor $data.Length;[Array]::Copy($mask,0,$wire,2,4);for($i=0;$i -lt $data.Length;$i++){$wire[6+$i]=$data[$i] -bxor $mask[$i%4]};$stream.Write($wire,0,$wire.Length)}
function Ws-Read {$op=(Byte-Read) -band 15;$size=(Byte-Read) -band 127;if($size -eq 126){$size=(Byte-Read)*256+(Byte-Read)};if($size -gt 4096){throw 'Oversize reply'};$data=[byte[]]::new($size);for($i=0;$i -lt $size;$i++){$data[$i]=Byte-Read};return @{op=$op;text=[Text.Encoding]::UTF8.GetString($data)}}
function Expect-Subscribed {for($i=0;$i -lt 20;$i++){$frame=Ws-Read;if($frame.op -eq 1){$s=$frame.text|ConvertFrom-Json;if($s.result -eq 'SUBSCRIBED'){return}}};throw 'No subscription reply'}
try {
  $nonce=[byte[]]::new(16);[Security.Cryptography.RandomNumberGenerator]::Fill($nonce);$key=[Convert]::ToBase64String($nonce)
  $request="GET /telemetry HTTP/1.1`r`nHost: $Ip`r`nUpgrade: websocket`r`nConnection: Upgrade`r`nSec-WebSocket-Version: 13`r`nSec-WebSocket-Key: $key`r`n`r`n"
  $bytes=[Text.Encoding]::ASCII.GetBytes($request);$stream.Write($bytes,0,$bytes.Length);$header='';while(!$header.EndsWith("`r`n`r`n")){$header+=[char](Byte-Read);if($header.Length -gt 8192){throw 'Oversize upgrade'}};if($header -notmatch '^HTTP/1.1 101'){throw 'Upgrade rejected'}
  Ws-Send 1 "AUTH $token";Expect-Subscribed
  Ws-Send 10 '';Ws-Send 1 'SUB 100';Expect-Subscribed
  Ws-Send 9 'test-ping';$pong=$false;for($i=0;$i -lt 20;$i++){$frame=Ws-Read;if($frame.op -eq 10 -and $frame.text -eq 'test-ping'){$pong=$true;break}};if(!$pong){throw 'No matching PONG'}
  Write-Output 'Real websocket PONG accepted / PING echoed / subscribed transport survives PASS'
}finally{$stream.Dispose();$tcp.Dispose()}
