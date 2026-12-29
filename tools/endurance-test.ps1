# ScreenCast - test d'endurance : lecture longue (~25 min) avec relevé toutes les 10 s
param([string]$TV = '192.168.1.23', [int]$PORT = 49595, [int]$Minutes = 25)
$AVT = 'urn:schemas-upnp-org:service:AVTransport:1'
$report = Join-Path $PSScriptRoot 'endurance-report.txt'
function Log([string]$s) { $line = ('{0:HH:mm:ss} {1}' -f (Get-Date), $s); Add-Content -Path $report -Value $line -Encoding UTF8; Write-Host $line }
function Soap([string]$action, [string]$args2 = '') {
  $body = "<?xml version=`"1.0`"?><s:Envelope xmlns:s=`"http://schemas.xmlsoap.org/soap/envelope/`" s:encodingStyle=`"http://schemas.xmlsoap.org/soap/encoding/`"><s:Body><u:$action xmlns:u=`"$AVT`"><InstanceID>0</InstanceID>$args2</u:$action></s:Body></s:Envelope>"
  try {
    $r = Invoke-WebRequest -UseBasicParsing -Uri "http://${TV}:$PORT/upnp/control/avtransport" -Method Post -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ContentType 'text/xml; charset="utf-8"' -Headers @{ SOAPACTION = "`"$AVT#$action`"" } -TimeoutSec 10
    return $r.Content
  } catch { return "ERREUR: $($_.Exception.Message)" }
}
function Tag([string]$xml, [string]$tag) { if ($xml -match "<$tag>(.*?)</$tag>") { return $Matches[1] } else { return '' } }
function Secs([string]$t) { if ($t -match '^(\d+):(\d+):(\d+)') { return [int]$Matches[1]*3600 + [int]$Matches[2]*60 + [int]$Matches[3] } else { return -1 } }

# Vidéos longues publiques (MP4 et HLS), essayées dans l'ordre
$videos = @(
  'https://archive.org/download/BigBuckBunny_124/Content/big_buck_bunny_720p_surround.mp4',
  'https://bitdash-a.akamaihd.net/content/sintel/hls/playlist.m3u8',
  'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8',
  'https://bitdash-a.akamaihd.net/content/MI201109210084_1/m3u8s/f08e80da-bf1d-4e3d-8899-f0f6155f6efa.m3u8'
)
Set-Content -Path $report -Value "ScreenCast - test d'endurance ($Minutes min) - TV $TV" -Encoding UTF8
$deadline = (Get-Date).AddMinutes($Minutes)
$totalPlayed = 0; $stalls = 0; $errors = 0
foreach ($v in $videos) {
  if ((Get-Date) -gt $deadline) { break }
  Log "=== Lecture : $v"
  [void](Soap 'SetAVTransportURI' "<CurrentURI>$v</CurrentURI><CurrentURIMetaData></CurrentURIMetaData>")
  [void](Soap 'Play' '<Speed>1</Speed>')
  $lastPos = -1; $sameCount = 0; $started = $false; $startWait = 0
  while ((Get-Date) -lt $deadline) {
    Start-Sleep -Seconds 10
    $ti = Soap 'GetTransportInfo'; $pi = Soap 'GetPositionInfo'
    $state = Tag $ti 'CurrentTransportState'; $status = Tag $ti 'CurrentTransportStatus'
    $rel = Tag $pi 'RelTime'; $dur = Tag $pi 'TrackDuration'; $pos = Secs $rel
    $note = ''
    if ($state -eq 'PLAYING') {
      $started = $true
      if ($pos -eq $lastPos) { $sameCount++; if ($sameCount -ge 3) { $note = '  <-- BLOQUE (position figee 30 s)'; $stalls++ } } else { $sameCount = 0 }
      if ($lastPos -ge 0 -and $pos -gt $lastPos) { $totalPlayed += ($pos - $lastPos) }
    }
    if ($ti -like 'ERREUR*') { $note = '  <-- TV NE REPOND PAS'; $errors++ }
    Log ("{0,-16} {1,-15} {2} / {3}{4}" -f $state, $status, $rel, $dur, $note)
    $lastPos = $pos
    if ($state -eq 'STOPPED') {
      if ($status -eq 'ERROR_OCCURRED') { Log '    -> erreur de lecture, vidéo suivante'; $errors++ }
      elseif ($started) { Log '    -> fin de la vidéo' }
      else { Log '    -> ne démarre pas, vidéo suivante' }
      break
    }
    if (-not $started) { $startWait++; if ($startWait -ge 6) { Log '    -> pas démarrée après 60 s, vidéo suivante'; break } }
  }
}
[void](Soap 'Stop')
Log ("=== Bilan : {0} min {1} s de lecture effective, {2} blocage(s), {3} erreur(s)" -f [math]::Floor($totalPlayed/60), ($totalPlayed%60), $stalls, $errors)
