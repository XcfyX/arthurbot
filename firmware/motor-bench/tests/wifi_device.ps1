param([Parameter(Mandatory=$true)][string]$Ip,[switch]$Motion,[ValidateRange(1,200)][int]$Pwm=120,[string]$SecretsFile)
$ErrorActionPreference='Stop'
New-Item -ItemType Directory -Force outputs/diy-policy | Out-Null
$page=Invoke-WebRequest "http://$ip/" -TimeoutSec 5 -NoProxy
if($page.StatusCode -ne 200 -or $page.Content -notmatch 'WebSocket'){throw 'HTTP page check failed'}
if(!$SecretsFile){$SecretsFile=Join-Path (Split-Path $PSScriptRoot -Parent) 'motor_bench/CommSecrets.h'}
$token=[regex]::Match((Get-Content $SecretsFile -Raw),'MIBOT_ADMIN_TOKEN\s+"([A-Za-z0-9_-]{32,64})"').Groups[1].Value
if(!$token){throw 'Missing local token'}
$ticket=(Invoke-WebRequest "http://$ip/session" -Headers @{Authorization="Bearer $token"} -TimeoutSec 5 -NoProxy).Content
$ws=[Net.WebSockets.ClientWebSocket]::new()
$ws.Options.SetRequestHeader('Origin',"http://$ip")
$ws.Options.Proxy=$null
$cts=[Threading.CancellationTokenSource]::new(5000)
[void]$ws.ConnectAsync([uri]"ws://$ip/ws",$cts.Token).GetAwaiter().GetResult()
$script:seq=0;$script:sid=0;$script:epoch=1;$script:last=$null
$records=[Collections.Generic.List[object]]::new()
function Exchange([string]$text) {
 $bytes=[Text.Encoding]::UTF8.GetBytes($text)
 $ct=[Threading.CancellationTokenSource]::new(5000)
 try{
  [void]$ws.SendAsync([ArraySegment[byte]]::new($bytes),[Net.WebSockets.WebSocketMessageType]::Text,$true,$ct.Token).GetAwaiter().GetResult()
  $buffer=[byte[]]::new(2048)
  $r=$ws.ReceiveAsync([ArraySegment[byte]]::new($buffer),$ct.Token).GetAwaiter().GetResult()
  $script:last=([Text.Encoding]::UTF8.GetString($buffer,0,$r.Count)|ConvertFrom-Json)
  $records.Add(@{request=$text;response=$script:last})
  $script:epoch=[Math]::Max(1,$script:last.epoch)
  if(!$script:last.ok){throw "Rejected $text : $($script:last.result)"}
 }finally{$ct.Dispose()}
}
function Command([string]$cmd){
 if($cmd -eq 'STOP'){$script:epoch++};$script:seq++
 try{Exchange "W1 $script:sid $script:epoch $script:seq $cmd"}catch{
  # Watchdog advances epoch. Only the read-only query may retry; never retry motion.
  if($cmd -notin @('STATUS','STOP') -or $script:last.result -ne 'STALE'){throw}
  $script:seq++;Exchange "W1 $script:sid $script:epoch $script:seq STATUS"
 }
}
try{
 Exchange "SESSION $ticket";$script:sid=$script:last.session
 Command 'HELLO';Command 'STATUS'
 if($script:last.fault){throw 'Output initialization fault'}
 if($Motion -and !$script:last.enabled){throw 'Motion explicitly inhibited'}
 if($script:last.enabled){Command 'ARM';if(!$script:last.armed){throw 'ARM failed'}}
 Command 'STOP';if($script:last.armed -or ($script:last.pwm|Where-Object {$_ -ne 0})){throw 'STOP failed'}
 if($Motion){
  Command 'ARM';Command 'STATUS';$before=@($script:last.counts)
  for($tick=0;$tick -lt 10;$tick++){
   $expiry=[uint32]($script:last.at+250);Command "WHEEL LF $Pwm 250 $expiry"
   if(!$script:last.armed){throw 'Held motion lost ARM'}
  }
  $expiry=[uint32]($script:last.at+250);Command "DRIVE 0 0 250 $expiry"
  Start-Sleep -Milliseconds 400;Command 'STATUS'
  if(!$script:last.armed -or ($script:last.pwm|Where-Object {$_ -ne 0})){throw 'Release must zero outputs and keep manual ARM'}
  if($script:last.counts[0]-$before[0] -le 0){throw 'No held-motion encoder response'}
  $expiry=[uint32]($script:last.at+250);Command "WHEEL LF $Pwm 150 $expiry"
  Command 'STOP'
  foreach($wheel in 'LF','LR','RF','RR'){
   foreach($duty in $Pwm,(-$Pwm)){
    Command 'ARM';Command 'STATUS';$expiry=[uint32]($script:last.at+200)
    Command "WHEEL $wheel $duty 150 $expiry"
    $before=@($script:last.counts)
    Start-Sleep -Milliseconds 300
    Command 'STATUS'
    $index=[Array]::IndexOf(@('LF','LR','RF','RR'),$wheel)
    if(($script:last.counts[$index]-$before[$index])*$duty -le 0){throw "No encoder response or wrong direction: $wheel"}
   if(($script:last.pwm|Where-Object {$_ -ne 0}) -or $script:last.armed -or !$script:last.watchdogExpired){throw 'Lease stop failed'}
    Command 'STOP';Start-Sleep -Milliseconds 350
   }
  }
  foreach($pair in @("$Pwm $Pwm","-$Pwm -$Pwm","-$Pwm $Pwm","$Pwm -$Pwm")){
   Command 'ARM';Command 'STATUS';$expiry=[uint32]($script:last.at+200)
   Command "DRIVE $pair 150 $expiry"
   $before=@($script:last.counts)
   Start-Sleep -Milliseconds 300;Command 'STATUS'
    $sides=$pair.Split(' ')
   for($index=0;$index -lt 4;$index++){
    $target=[int]$sides[[int]($index -ge 2)]
    if(($script:last.counts[$index]-$before[$index])*$target -le 0){throw "No combined encoder response or wrong direction: $index"}
   }
   if(($script:last.pwm|Where-Object {$_ -ne 0}) -or $script:last.armed -or !$script:last.watchdogExpired){throw 'Four-wheel lease stop failed'}
   Command 'STOP';Start-Sleep -Milliseconds 350
  }
 }
 Command 'STOP'
 "HTTP200 / enabled / ARM / STOP / motion=$Motion PASS"
 $script:last|ConvertTo-Json -Compress
}finally{
 if($ws.State -eq [Net.WebSockets.WebSocketState]::Open){try{Command 'STOP'}catch{};$ws.Abort()}
 foreach($record in $records){if($record.request -like 'SESSION *'){$record.request='SESSION <redacted>'}}
 $records|ConvertTo-Json -Depth 8|Set-Content -Encoding utf8 outputs/diy-policy/wifi-live.json
 $ws.Dispose();$cts.Dispose()
}
