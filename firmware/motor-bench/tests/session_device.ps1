param([Parameter(Mandatory)][string]$Ip,[string]$Port='COM8',[string]$SecretsFile)
$ErrorActionPreference='Stop'
if(!$SecretsFile){$SecretsFile=Join-Path (Split-Path $PSScriptRoot -Parent) 'motor_bench/CommSecrets.h'}
$token=[regex]::Match((Get-Content $SecretsFile -Raw),'MIBOT_ADMIN_TOKEN\s+"([A-Za-z0-9_-]{32,64})"').Groups[1].Value
if(!$token){throw 'Missing local token'}
function Read-Status {Invoke-RestMethod "http://$Ip/api/status" -NoProxy -TimeoutSec 5}
function Assert-Zero($s){if($s.enabled -or $s.armed -or ($s.pwm|Where-Object {$_ -ne 0})){throw 'Requires diagnostic zero-output image'}}
function Ws-Exchange($text){$bytes=[Text.Encoding]::UTF8.GetBytes($text);[void]$socket.SendAsync([ArraySegment[byte]]::new($bytes),[Net.WebSockets.WebSocketMessageType]::Text,$true,[Threading.CancellationToken]::None).GetAwaiter().GetResult();$data=[IO.MemoryStream]::new();$cancel=[Threading.CancellationTokenSource]::new(5000)
 try{do{$buffer=[byte[]]::new(4096);$r=$socket.ReceiveAsync([ArraySegment[byte]]::new($buffer),$cancel.Token).GetAwaiter().GetResult();if($r.MessageType -ne [Net.WebSockets.WebSocketMessageType]::Text){throw 'Expected text ACK'};$data.Write($buffer,0,$r.Count);if($data.Length -gt 4096){throw 'Oversize ACK'}}while(!$r.EndOfMessage);return [Text.Encoding]::UTF8.GetString($data.ToArray())|ConvertFrom-Json}finally{$data.Dispose();$cancel.Dispose()}}
function New-Socket {$ticket=Invoke-RestMethod "http://$Ip/session" -Headers @{Authorization="Bearer $token"} -NoProxy -TimeoutSec 5;$script:socket=[Net.WebSockets.ClientWebSocket]::new();$socket.Options.Proxy=$null;[void]$socket.ConnectAsync([Uri]"ws://$Ip/ws",[Threading.CancellationToken]::None).GetAwaiter().GetResult();Ws-Exchange "SESSION $ticket"}
$serial=[IO.Ports.SerialPort]::new($Port,115200);$serial.DtrEnable=$false;$serial.RtsEnable=$false;$serial.ReadTimeout=3000;$serial.NewLine="`n";$socket=$null
try {
 $s=Read-Status;Assert-Zero $s
 $welcome=New-Socket;$sid=$welcome.session;$s=Ws-Exchange "W1 $sid 1 1 HELLO";Assert-Zero $s;if(!$s.ack.ok -or $s.owner -ne 'WIFI'){throw 'WiFi HELLO failed'}
 $serial.Open();$serial.DiscardInBuffer();$usb=Get-Random -Minimum 100000 -Maximum 2000000000;$serial.WriteLine("M1 $usb 1 1 HELLO");$ack=$serial.ReadLine().Trim();if($ack -notmatch "^M1 $usb 1 1 OK HELLO "){throw 'USB HELLO failed'}
 $s=Ws-Exchange "W1 $sid 1 2 STATUS";Assert-Zero $s;if($s.owner -ne 'USB' -or !$s.bleReady -or $s.network -ne 'PC'){throw 'USB coexistence snapshot failed'}
 $serial.WriteLine("M1 $usb 1 2 HEARTBEAT");[void]$serial.ReadLine();$serial.Close();Start-Sleep -Milliseconds 1800
 $s=Read-Status;Assert-Zero $s;if($s.owner -ne 'NONE'){throw 'USB timeout did not release'}
 $s=Ws-Exchange "W1 $sid 1 3 HELLO";Assert-Zero $s;if($s.ack.ok -or $s.ack.result -ne 'RETIRED_SESSION'){throw 'Old WiFi session revived'}
 $socket.Dispose();$socket=$null;Start-Sleep -Milliseconds 300
 $welcome=New-Socket;$sid=$welcome.session;$s=Ws-Exchange "W1 $sid 1 1 HELLO";Assert-Zero $s;if(!$s.ack.ok -or $s.owner -ne 'WIFI'){throw 'Fresh WiFi acquisition failed'}
 $s=Ws-Exchange "W1 $sid 1 2 RELEASE";Assert-Zero $s;if($s.owner -ne 'NONE'){throw 'Explicit release failed'}
 'Real non-motion USB priority / WiFi query / BLE service readiness / timeout / retired-session / fresh reacquisition PASS'
}finally{if($socket){$socket.Dispose()};if($serial.IsOpen){$serial.Close()};$serial.Dispose()}
