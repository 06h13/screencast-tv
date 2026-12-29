$out = Join-Path $PSScriptRoot 'diag-check-report.txt'
try {
  $r = Invoke-WebRequest -UseBasicParsing -Uri 'http://192.168.1.23:49595/diagnostic?k=test' -TimeoutSec 5
  "HTTP $($r.StatusCode) $($r.Content)" | Set-Content $out -Encoding UTF8
} catch {
  $body = ''
  if ($_.Exception.Response) { $body = (New-Object IO.StreamReader($_.Exception.Response.GetResponseStream())).ReadToEnd() }
  "Reponse : $($_.Exception.Message) $body" | Set-Content $out -Encoding UTF8
}
