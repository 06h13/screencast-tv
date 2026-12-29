# ScreenCast - test de lecture DLNA seul (deux vidéos de sources différentes)
param([string]$TV = '192.168.1.23', [int]$PORT = 49595, [switch]$Pause)
$AVT = 'urn:schemas-upnp-org:service:AVTransport:1'
$report = Join-Path $PSScriptRoot 'dlna-playback-report.txt'
$out = New-Object System.Collections.Generic.List[string]
function Log([string]$s) { $out.Add($s); Write-Host $s }
function Soap([string]$action, [string]$args2 = '') {
  $body = "<?xml version=`"1.0`"?><s:Envelope xmlns:s=`"http://schemas.xmlsoap.org/soap/envelope/`" s:encodingStyle=`"http://schemas.xmlsoap.org/soap/encoding/`"><s:Body><u:$action xmlns:u=`"$AVT`"><InstanceID>0</InstanceID>$args2</u:$action></s:Body></s:Envelope>"
  try {
    $r = Invoke-WebRequest -UseBasicParsing -Uri "http://${TV}:$PORT/upnp/control/avtransport" -Method Post -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ContentType 'text/xml; charset="utf-8"' -Headers @{ SOAPACTION = "`"$AVT#$action`"" } -TimeoutSec 10
    return $r.Content
  } catch { return "ERREUR: $($_.Exception.Message)" }
}
function Tag([string]$xml, [string]$tag) { if ($xml -match "<$tag>(.*?)</$tag>") { return $Matches[1] } else { return '' } }
if ($Pause) {
  $v = 'https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_5MB.mp4'
  [void](Soap 'SetAVTransportURI' "<CurrentURI>$v</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")
  [void](Soap 'Play' '<Speed>1</Speed>')
  Start-Sleep -Seconds 4
  [void](Soap 'Pause')
  $lines = @()
  foreach ($i in 1..30) { Start-Sleep -Seconds 1; $ti = Soap 'GetTransportInfo'; $pi = Soap 'GetPositionInfo'; $lines += ('t+{0}s apres Pause : {1}  pos {2}/{3}' -f $i, (Tag $ti 'CurrentTransportState'), (Tag $pi 'RelTime'), (Tag $pi 'TrackDuration')) }
  $lines | Set-Content -Path (Join-Path $PSScriptRoot 'pause-report.txt') -Encoding UTF8
  [void](Soap 'Stop')
  exit
}
$videos = @(
  'https://storage.googleapis.com/gtv-videos-bucket/sample/BigBuckBunny.mp4',
  'https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_5MB.mp4'
)
foreach ($v in $videos) {
  Log "=== $v"
  try { $h = Invoke-WebRequest -UseBasicParsing -Uri $v -Method Head -TimeoutSec 10; Log ("    depuis le PC : HTTP {0}, {1} octets" -f [int]$h.StatusCode, $h.Headers['Content-Length']) } catch { Log "    depuis le PC : $($_.Exception.Message)" }
  [void](Soap 'SetAVTransportURI' "<CurrentURI>$v</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")
  [void](Soap 'Play' '<Speed>1</Speed>')
  foreach ($i in 1..6) {
    Start-Sleep -Seconds 1
    $ti = Soap 'GetTransportInfo'; $pi = Soap 'GetPositionInfo'
    Log ("    t+{0}s : {1} / {2}  position {3} / {4}" -f $i, (Tag $ti 'CurrentTransportState'), (Tag $ti 'CurrentTransportStatus'), (Tag $pi 'RelTime'), (Tag $pi 'TrackDuration'))
  }
  [void](Soap 'Stop')
  Start-Sleep -Seconds 1
}
$out | Set-Content -Path $report -Encoding UTF8
Log "Rapport : $report"
