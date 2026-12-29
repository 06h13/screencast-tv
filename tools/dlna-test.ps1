# ScreenCast - batterie de tests du récepteur DLNA (à lancer sur un PC du même réseau que la TV)
# Usage : clic droit > "Exécuter avec PowerShell"   (ou : powershell -ExecutionPolicy Bypass -File dlna-test.ps1 [IP_TV])
# Résultat : dlna-test-report.txt à côté de ce script.
# Attention : le test de lecture affiche une vidéo d'exemple sur la TV pendant ~15 secondes.

param([string]$TV = '192.168.1.23', [int]$PORT = 49595)
$ErrorActionPreference = 'Continue'
$base = "http://${TV}:$PORT"
$report = Join-Path $PSScriptRoot 'dlna-test-report.txt'
$out = New-Object System.Collections.Generic.List[string]
function Log([string]$s) { $out.Add($s); Write-Host $s }
function Section([string]$s) { Log ''; Log "===== $s =====" }

$AVT = 'urn:schemas-upnp-org:service:AVTransport:1'
$RCS = 'urn:schemas-upnp-org:service:RenderingControl:1'
$CMS = 'urn:schemas-upnp-org:service:ConnectionManager:1'
$CTRL = @{ $AVT = '/upnp/control/avtransport'; $RCS = '/upnp/control/renderingcontrol'; $CMS = '/upnp/control/connectionmanager' }

function Short([string]$t, [int]$max = 320) {
  $s = ($t -replace '<\?xml[^>]*\?>', '' -replace '</?s:(Envelope|Body)[^>]*>', '' -replace '\s+', ' ').Trim()
  if ($s.Length -gt $max) { $s = $s.Substring(0, $max) + '...' }
  return $s
}

function Http([string]$name, [string]$method, [string]$path, [hashtable]$headers = @{}, [string]$body = $null, [int]$timeout = 10000) {
  $sw = [Diagnostics.Stopwatch]::StartNew()
  try {
    $req = [System.Net.HttpWebRequest]::Create("$base$path")
    $req.Method = $method; $req.Timeout = $timeout; $req.ReadWriteTimeout = $timeout; $req.KeepAlive = $false
    foreach ($k in $headers.Keys) {
      if ($k -eq 'Content-Type') { $req.ContentType = $headers[$k] } else { $req.Headers.Add($k, $headers[$k]) }
    }
    if ($body -ne $null -and $body -ne '') {
      $bytes = [Text.Encoding]::UTF8.GetBytes($body); $req.ContentLength = $bytes.Length
      $s = $req.GetRequestStream(); $s.Write($bytes, 0, $bytes.Length); $s.Close()
    } elseif ($method -eq 'POST') { $req.ContentLength = 0 }
    try { $resp = $req.GetResponse() } catch [System.Net.WebException] { $resp = $_.Exception.Response; if ($resp -eq $null) { throw } }
    $code = [int]$resp.StatusCode
    $sr = New-Object IO.StreamReader($resp.GetResponseStream()); $txt = $sr.ReadToEnd(); $sr.Close()
    $sid = $resp.Headers['SID']; $to = $resp.Headers['TIMEOUT']; $len = $resp.ContentLength; $resp.Close()
    $extra = if ($sid) { "SID=$sid TIMEOUT=$to " } else { '' }
    Log ("[{0}] {1} {2}ms len={3} {4}{5}" -f $name, $code, $sw.ElapsedMilliseconds, $len, $extra, (Short $txt))
    return @{ code = $code; text = $txt; sid = $sid }
  } catch {
    Log ("[{0}] EXCEPTION {1}ms {2}" -f $name, $sw.ElapsedMilliseconds, $_.Exception.Message)
    return @{ code = -1; text = ''; sid = $null }
  }
}

function Env([string]$svc, [string]$action, [hashtable]$args2, [string]$prefix = 'u') {
  $a = ($args2.GetEnumerator() | ForEach-Object { "<$($_.Key)>$($_.Value)</$($_.Key)>" }) -join ''
  return "<?xml version=`"1.0`"?><s:Envelope xmlns:s=`"http://schemas.xmlsoap.org/soap/envelope/`" s:encodingStyle=`"http://schemas.xmlsoap.org/soap/encoding/`"><s:Body><${prefix}:$action xmlns:${prefix}=`"$svc`">$a</${prefix}:$action></s:Body></s:Envelope>"
}
function Soap([string]$svc, [string]$action, [hashtable]$a = @{}, [string]$name = $null) {
  $all = @{ InstanceID = 0 }; foreach ($k in $a.Keys) { $all[$k] = $a[$k] }
  if (-not $name) { $name = "$($svc.Split(':')[3]).$action" }
  return Http $name 'POST' $CTRL[$svc] @{ 'Content-Type' = 'text/xml; charset="utf-8"'; 'SOAPACTION' = "`"$svc#$action`"" } (Env $svc $action $all)
}
function X([string]$s) { return $s.Replace('&', '&amp;').Replace('<', '&lt;').Replace('>', '&gt;') }
function Tag([string]$xml, [string]$tag) { if ($xml -match "<$tag>(.*?)</$tag>") { return $Matches[1] } else { return '' } }

function Raw([string]$name, [string]$data, [int]$readTimeout = 6000) {
  $sw = [Diagnostics.Stopwatch]::StartNew()
  try {
    $c = New-Object Net.Sockets.TcpClient; $c.ReceiveTimeout = $readTimeout; $c.SendTimeout = 5000; $c.Connect($TV, $PORT)
    $st = $c.GetStream(); $b = [Text.Encoding]::UTF8.GetBytes($data); $st.Write($b, 0, $b.Length); $st.Flush()
    $buf = New-Object byte[] 8192; $sb = New-Object Text.StringBuilder
    try { while (($n = $st.Read($buf, 0, $buf.Length)) -gt 0) { [void]$sb.Append([Text.Encoding]::UTF8.GetString($buf, 0, $n)) } } catch {}
    $c.Close(); $r = $sb.ToString()
    $first = if ($r) { ($r -split "`r?`n")[0] } else { '(aucune réponse)' }
    $bodyPart = if ($r -match "`r`n`r`n") { $r.Substring($r.IndexOf("`r`n`r`n") + 4) } else { '' }
    Log ("[RAW {0}] {1}ms {2} | {3}" -f $name, $sw.ElapsedMilliseconds, $first, (Short $bodyPart 220))
    return $r
  } catch { Log ("[RAW {0}] EXCEPTION {1}ms {2}" -f $name, $sw.ElapsedMilliseconds, $_.Exception.Message); return '' }
}

Log "ScreenCast DLNA test - $(Get-Date -Format s) - TV $base"

# ---------------------------------------------------------------- SSDP
Section 'SSDP (découverte)'
function MSearch([string]$st, [string]$dest = '239.255.255.250', [int]$wait = 3500) {
  $udp = New-Object Net.Sockets.UdpClient(0); $udp.Client.ReceiveTimeout = 500
  $msg = "M-SEARCH * HTTP/1.1`r`nHOST: 239.255.255.250:1900`r`nMAN: `"ssdp:discover`"`r`nMX: 2`r`nST: $st`r`n`r`n"
  $bytes = [Text.Encoding]::ASCII.GetBytes($msg)
  [void]$udp.Send($bytes, $bytes.Length, $dest, 1900)
  $deadline = (Get-Date).AddMilliseconds($wait); $got = @()
  while ((Get-Date) -lt $deadline) {
    try {
      $ep = New-Object Net.IPEndPoint([Net.IPAddress]::Any, 0)
      $data = $udp.Receive([ref]$ep)
      if ($ep.Address.ToString() -eq $TV) {
        $t = [Text.Encoding]::ASCII.GetString($data)
        $loc = if ($t -match '(?im)^LOCATION:\s*(.+)$') { $Matches[1].Trim() } else { '' }
        $stv = if ($t -match '(?im)^ST:\s*(.+)$') { $Matches[1].Trim() } else { '' }
        $got += "$stv -> $loc"
      }
    } catch {}
  }
  $udp.Close()
  Log ("[M-SEARCH {0} via {1}] {2} réponse(s) de la TV" -f $st, $dest, $got.Count)
  $got | Select-Object -Unique | ForEach-Object { Log "    $_" }
}
MSearch 'urn:schemas-upnp-org:device:MediaRenderer:1'
MSearch 'ssdp:all'
MSearch 'urn:schemas-upnp-org:service:RenderingControl:1'
MSearch 'urn:schemas-upnp-org:device:MediaRenderer:1' $TV

# ---------------------------------------------------------------- Descriptions
Section 'Descriptions HTTP'
$dev = Http 'GET /device.xml' 'GET' '/device.xml'
Log ("    friendlyName={0} UDN={1} URLBase={2}" -f (Tag $dev.text 'friendlyName'), (Tag $dev.text 'UDN'), (Tag $dev.text 'URLBase'))
foreach ($p in '/avtransport.xml', '/renderingcontrol.xml', '/connectionmanager.xml', '/icon.png', '/nope', '/upnp/control/avtransport') { [void](Http "GET $p" 'GET' $p) }
[void](Http 'HEAD /device.xml' 'HEAD' '/device.xml')

# ---------------------------------------------------------------- Actions
Section 'Actions AVTransport / ConnectionManager'
foreach ($a in 'GetTransportInfo', 'GetPositionInfo', 'GetMediaInfo', 'GetCurrentTransportActions', 'GetDeviceCapabilities', 'GetTransportSettings') { [void](Soap $AVT $a) }
foreach ($a in 'GetProtocolInfo', 'GetCurrentConnectionIDs') { [void](Soap $CMS $a) }
[void](Soap $CMS 'GetCurrentConnectionInfo' @{ ConnectionID = 0 })

Section 'Volume (RenderingControl)'
[void](Soap $RCS 'GetVolume' @{ Channel = 'Master' })
[void](Soap $RCS 'SetVolume' @{ Channel = 'Master'; DesiredVolume = 150 } 'SetVolume 150')
[void](Soap $RCS 'GetVolume' @{ Channel = 'Master' } 'GetVolume (attendu 100)')
[void](Soap $RCS 'SetVolume' @{ Channel = 'Master'; DesiredVolume = 'abc' } 'SetVolume abc (attendu erreur 402)')
[void](Soap $RCS 'SetVolume' @{ Channel = 'Master'; DesiredVolume = -5 } 'SetVolume -5')
[void](Soap $RCS 'GetVolume' @{ Channel = 'Master' } 'GetVolume (attendu 0)')
[void](Soap $RCS 'SetMute' @{ Channel = 'Master'; DesiredMute = 'true' } 'SetMute true')
[void](Soap $RCS 'GetMute' @{ Channel = 'Master' } 'GetMute (attendu 1)')
[void](Soap $RCS 'SetMute' @{ Channel = 'Master'; DesiredMute = 0 } 'SetMute 0')
[void](Soap $RCS 'SetVolume' @{ Channel = 'Master'; DesiredVolume = 100 } 'SetVolume 100')
[void](Soap $RCS 'ListPresets')

Section 'Requêtes invalides'
[void](Soap $AVT 'FooBar' @{} 'Action inconnue (attendu 500/401)')
[void](Http 'Sans SOAPACTION, préfixe m:' 'POST' $CTRL[$AVT] @{ 'Content-Type' = 'text/xml' } (Env $AVT 'GetTransportInfo' @{ InstanceID = 0 } 'm'))
[void](Http 'POST vide' 'POST' $CTRL[$AVT] @{} '')
[void](Http 'Corps non XML' 'POST' $CTRL[$AVT] @{ 'SOAPACTION' = '"x#Play"' } '<<<pas du xml>>>')
[void](Http 'Corps 300 Ko' 'POST' $CTRL[$AVT] @{ 'SOAPACTION' = "`"$AVT#GetTransportInfo`"" } ('x' * 300000))
[void](Soap $AVT 'Play' @{} 'Play sans URI')
[void](Soap $AVT 'Seek' @{ Unit = 'REL_TIME'; Target = 'n importe quoi' } 'Seek invalide')
[void](Soap $AVT 'Seek' @{ Unit = 'TRACK_NR'; Target = '2' } 'Seek TRACK_NR')
[void](Soap $AVT 'SetAVTransportURI' @{ CurrentURI = (X 'http://example.invalid/v.mp4?a=1&b=2'); CurrentURIMetaData = '' } 'SetURI avec &')
$mi = Soap $AVT 'GetMediaInfo' @{} 'GetMediaInfo (attendu a=1&amp;b=2)'
[void](Soap $AVT 'SetAVTransportURI' @{ CurrentURI = 'http://example.invalid/x.mp4?q=1&#38;r=2'; CurrentURIMetaData = '' } 'SetURI entité numérique')
[void](Soap $AVT 'GetMediaInfo' @{} 'GetMediaInfo (attendu q=1&amp;r=2)')
[void](Soap $AVT 'Stop' @{} 'Stop')

Section 'HTTP brut (malformé, chunked)'
$chunkBody = Env $AVT 'GetTransportInfo' @{ InstanceID = 0 }
$h = [int]($chunkBody.Length / 2); $c1 = $chunkBody.Substring(0, $h); $c2 = $chunkBody.Substring($h)
[void](Raw 'POST chunked' ("POST /upnp/control/avtransport HTTP/1.1`r`nHost: ${TV}:$PORT`r`nSOAPACTION: `"$AVT#GetTransportInfo`"`r`nTransfer-Encoding: chunked`r`n`r`n" + ('{0:x}' -f [Text.Encoding]::UTF8.GetByteCount($c1)) + "`r`n$c1`r`n" + ('{0:x}' -f [Text.Encoding]::UTF8.GetByteCount($c2)) + "`r`n$c2`r`n0`r`n`r`n"))
$setBody = Env $AVT 'SetAVTransportURI' @{ InstanceID = 0; CurrentURI = 'http://example.invalid/chunked.mp4'; CurrentURIMetaData = '' }
[void](Raw 'SetURI chunked' ("POST /upnp/control/avtransport HTTP/1.1`r`nHost: ${TV}:$PORT`r`nSOAPACTION: `"$AVT#SetAVTransportURI`"`r`nTransfer-Encoding: chunked`r`n`r`n" + ('{0:x}' -f [Text.Encoding]::UTF8.GetByteCount($setBody)) + "`r`n$setBody`r`n0`r`n`r`n"))
[void](Soap $AVT 'GetMediaInfo' @{} 'GetMediaInfo (attendu chunked.mp4)')
[void](Raw 'Ligne de requête absurde' "HELLO`r`n`r`n")
[void](Raw 'Méthode en minuscules' "get /device.xml HTTP/1.1`r`nHost: x`r`n`r`n")
[void](Raw 'HTTP/1.0' "GET /device.xml HTTP/1.0`r`n`r`n")
[void](Raw 'En-tête de 20 Ko' ("GET /device.xml HTTP/1.1`r`nX-Long: " + ('a' * 20000) + "`r`n`r`n"))
[void](Raw '5000 en-têtes' ("GET /device.xml HTTP/1.1`r`n" + ((1..5000 | ForEach-Object { "X-$_`: v" }) -join "`r`n") + "`r`n`r`n"))
[void](Raw 'Content-Length menteur (attente)' ("POST /upnp/control/avtransport HTTP/1.1`r`nSOAPACTION: `"$AVT#GetTransportInfo`"`r`nContent-Length: 5000`r`n`r`n<short/>") 12000)
[void](Raw 'Content-Length négatif' ("POST /upnp/control/avtransport HTTP/1.1`r`nSOAPACTION: `"$AVT#GetTransportInfo`"`r`nContent-Length: -1`r`n`r`n"))
[void](Raw 'Connexion fermée sans rien envoyer' '')

# ---------------------------------------------------------------- GENA
Section 'Événements (GENA)'
$myIp = $null
try { $u = New-Object Net.Sockets.UdpClient; $u.Connect($TV, 1900); $myIp = $u.Client.LocalEndPoint.Address.ToString(); $u.Close() } catch {}
$listener = $null; $lport = 50600
try { $listener = New-Object Net.Sockets.TcpListener([Net.IPAddress]::Any, $lport); $listener.Start(); Log "    écoute des notifications sur ${myIp}:$lport" } catch { Log "    impossible d'écouter sur le port $lport : $($_.Exception.Message)" }
function WaitNotify([string]$label, [int]$ms = 4000) {
  if (-not $listener) { return }
  $deadline = (Get-Date).AddMilliseconds($ms); $n = 0
  while ((Get-Date) -lt $deadline) {
    if ($listener.Pending()) {
      $cl = $listener.AcceptTcpClient(); $cl.ReceiveTimeout = 2000; $st = $cl.GetStream()
      $buf = New-Object byte[] 65536; $sb = New-Object Text.StringBuilder
      Start-Sleep -Milliseconds 150
      try { while ($st.DataAvailable -and ($k = $st.Read($buf, 0, $buf.Length)) -gt 0) { [void]$sb.Append([Text.Encoding]::UTF8.GetString($buf, 0, $k)) } } catch {}
      $resp = [Text.Encoding]::ASCII.GetBytes("HTTP/1.1 200 OK`r`nContent-Length: 0`r`nConnection: close`r`n`r`n"); $st.Write($resp, 0, $resp.Length); $cl.Close()
      $t = $sb.ToString(); $n++
      $seq = if ($t -match '(?im)^SEQ:\s*(\d+)') { $Matches[1] } else { '?' }
      $lc = [System.Net.WebUtility]::HtmlDecode((Tag $t 'LastChange'))
      Log ("    [{0}] NOTIFY reçu SEQ={1} : {2}" -f $label, $seq, (Short $(if ($lc) { $lc } else { $t }) 260))
    } else { Start-Sleep -Milliseconds 100 }
  }
  if ($n -eq 0) { Log "    [$label] aucune notification reçue (pare-feu Windows ?)" }
}
[void](Http 'SUBSCRIBE sans CALLBACK (attendu 412)' 'SUBSCRIBE' '/upnp/event/avtransport' @{ NT = 'upnp:event'; TIMEOUT = 'Second-300' })
$sub = Http 'SUBSCRIBE AVTransport' 'SUBSCRIBE' '/upnp/event/avtransport' @{ CALLBACK = "<http://${myIp}:$lport/avt>"; NT = 'upnp:event'; TIMEOUT = 'Second-300' }
WaitNotify 'initial AVT'
$subR = Http 'SUBSCRIBE RenderingControl' 'SUBSCRIBE' '/upnp/event/renderingcontrol' @{ CALLBACK = "<http://${myIp}:$lport/rcs>"; NT = 'upnp:event'; TIMEOUT = 'Second-300' }
WaitNotify 'initial RCS'
[void](Soap $RCS 'SetVolume' @{ Channel = 'Master'; DesiredVolume = 70 } 'SetVolume 70 (doit notifier)')
WaitNotify 'après SetVolume'
[void](Soap $RCS 'SetVolume' @{ Channel = 'Master'; DesiredVolume = 100 } 'SetVolume 100')
WaitNotify 'après SetVolume 100' 2000
[void](Http 'SUBSCRIBE renouvellement' 'SUBSCRIBE' '/upnp/event/avtransport' @{ SID = "$($sub.sid)"; TIMEOUT = 'Second-600' })
[void](Http 'SUBSCRIBE SID inconnu (attendu 412)' 'SUBSCRIBE' '/upnp/event/avtransport' @{ SID = 'uuid:inconnu'; TIMEOUT = 'Second-600' })
[void](Http 'SUBSCRIBE service inconnu (attendu 404)' 'SUBSCRIBE' '/upnp/event/zzz' @{ CALLBACK = "<http://${myIp}:$lport/x>"; NT = 'upnp:event' })

# ---------------------------------------------------------------- Lecture réelle
Section 'Lecture réelle (vidéo de test affichée sur la TV)'
$video = 'https://test-videos.co.uk/vids/bigbuckbunny/mp4/h264/720/Big_Buck_Bunny_720_10s_5MB.mp4'
[void](Soap $AVT 'SetAVTransportURI' @{ CurrentURI = $video; CurrentURIMetaData = '' } 'SetAVTransportURI vidéo')
WaitNotify 'après SetURI' 1500
[void](Soap $AVT 'Play' @{ Speed = 1 } 'Play')
WaitNotify 'après Play' 6000
[void](Soap $AVT 'GetTransportInfo' @{} 'TransportInfo (attendu PLAYING)')
$pi1 = Soap $AVT 'GetPositionInfo' @{} 'Position 1'
Start-Sleep -Seconds 2
$pi2 = Soap $AVT 'GetPositionInfo' @{} 'Position 2 (doit avancer)'
Log ("    RelTime {0} -> {1}, durée {2}" -f (Tag $pi1.text 'RelTime'), (Tag $pi2.text 'RelTime'), (Tag $pi2.text 'TrackDuration'))
[void](Soap $AVT 'Pause' @{} 'Pause')
WaitNotify 'après Pause' 2000
[void](Soap $AVT 'GetTransportInfo' @{} 'TransportInfo (attendu PAUSED_PLAYBACK)')
[void](Soap $AVT 'Seek' @{ Unit = 'REL_TIME'; Target = '00:01:00.500' } 'Seek 00:01:00.500')
Start-Sleep -Seconds 2
[void](Soap $AVT 'GetPositionInfo' @{} 'Position (attendu ~00:01:00)')
[void](Soap $AVT 'Play' @{ Speed = 1 } 'Play (reprise)')
Start-Sleep -Seconds 3
[void](Soap $AVT 'GetTransportInfo' @{} 'TransportInfo (attendu PLAYING)')
[void](Soap $AVT 'Stop' @{} 'Stop')
WaitNotify 'après Stop' 2000
[void](Soap $AVT 'GetTransportInfo' @{} 'TransportInfo (attendu STOPPED)')

Section 'Vidéo introuvable (gestion d erreur)'
[void](Soap $AVT 'SetAVTransportURI' @{ CurrentURI = "http://${TV}:$PORT/introuvable.mp4"; CurrentURIMetaData = '' } 'SetURI 404')
[void](Soap $AVT 'Play' @{} 'Play 404')
Start-Sleep -Seconds 4
[void](Soap $AVT 'GetTransportInfo' @{} 'TransportInfo (attendu STOPPED + ERROR_OCCURRED)')

Section 'Charge'
Add-Type -AssemblyName System.Net.Http
$hc = New-Object System.Net.Http.HttpClient; $hc.Timeout = [TimeSpan]::FromSeconds(15)
$sw = [Diagnostics.Stopwatch]::StartNew()
$tasks = 1..60 | ForEach-Object {
  $m = New-Object System.Net.Http.HttpRequestMessage([System.Net.Http.HttpMethod]::Post, "$base$($CTRL[$AVT])")
  [void]$m.Headers.TryAddWithoutValidation('SOAPACTION', "`"$AVT#GetPositionInfo`"")
  $m.Content = New-Object System.Net.Http.StringContent((Env $AVT 'GetPositionInfo' @{ InstanceID = 0 }), [Text.Encoding]::UTF8, 'text/xml')
  $hc.SendAsync($m)
}
try { [Threading.Tasks.Task]::WaitAll([Threading.Tasks.Task[]]$tasks) } catch {}
$codes = $tasks | ForEach-Object { if ($_.IsFaulted) { 'erreur' } else { [int]$_.Result.StatusCode } }
Log ("[60 requêtes simultanées] {0}ms codes: {1}" -f $sw.ElapsedMilliseconds, (($codes | Group-Object | ForEach-Object { "$($_.Name) x$($_.Count)" }) -join ', '))

if ($listener) { $listener.Stop() }
[void](Http 'UNSUBSCRIBE AVT' 'UNSUBSCRIBE' '/upnp/event/avtransport' @{ SID = "$($sub.sid)" })
[void](Http 'UNSUBSCRIBE RCS' 'UNSUBSCRIBE' '/upnp/event/renderingcontrol' @{ SID = "$($subR.sid)" })
[void](Http 'UNSUBSCRIBE déjà fait (attendu 412)' 'UNSUBSCRIBE' '/upnp/event/avtransport' @{ SID = "$($sub.sid)" })
[void](Http 'device.xml encore OK après tout ça' 'GET' '/device.xml')

$out | Set-Content -Path $report -Encoding UTF8
Log ''
Log "Rapport écrit dans $report"
Read-Host 'Terminé. Appuyez sur Entrée pour fermer'
