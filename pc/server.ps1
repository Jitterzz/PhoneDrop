param(
    [int]$Port = 8765,
    [switch]$LocalOnly,   # only this PC can connect (for testing)
    [switch]$NoBrowser    # don't open the page on the PC
)
$ErrorActionPreference = 'Stop'
$here   = Split-Path -Parent $MyInvocation.MyCommand.Path
$shared = Join-Path $here 'Shared'

# Access key: kept in key.txt so a bookmarked link on your phone keeps working.
$keyFile = Join-Path $here 'key.txt'
if (Test-Path $keyFile) {
    $token = (Get-Content -Raw $keyFile).Trim()
} else {
    $chars = 'abcdefghjkmnpqrstuvwxyz23456789'.ToCharArray()
    $token = -join (1..10 | ForEach-Object { $chars | Get-Random })
    Set-Content -Path $keyFile -Value $token -Encoding ASCII
}

# The PC's address on the home network (the adapter that has a router).
$ip = Get-NetIPConfiguration |
      Where-Object { $_.IPv4DefaultGateway -and $_.NetAdapter.Status -eq 'Up' } |
      Select-Object -First 1 -ExpandProperty IPv4Address |
      Select-Object -First 1 -ExpandProperty IPAddress
if (-not $ip -or $LocalOnly) { $ip = 'localhost' }
$lanUrl = "http://${ip}:$Port"

Add-Type -TypeDefinition (Get-Content -Raw -Path (Join-Path $here 'server.cs'))

try {
    [DropServer]::Start($Port, [bool]$LocalOnly, $here, $shared, $token, $lanUrl)
} catch {
    Write-Host ""
    Write-Host "  Could not start on port $Port. Is Phone Drop already running in another window?" -ForegroundColor Red
    Write-Host "  ($($_.Exception.GetBaseException().Message))"
    exit 1
}

Write-Host ""
Write-Host "  Phone Drop is running" -ForegroundColor Green
Write-Host ""
Write-Host "  On your phone (same Wi-Fi), open:  $lanUrl/?k=$token" -ForegroundColor Cyan
Write-Host "  Or scan the QR code in the page that just opened on this PC."
Write-Host ""
Write-Host "  Files are saved in: $shared"
Write-Host "  Close this window (or press Ctrl+C) to stop."
Write-Host ""

if (-not $NoBrowser) { Start-Process "http://localhost:$Port/?k=$token" }

while ($true) { Start-Sleep -Seconds 1 }
