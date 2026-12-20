# Publishes an update for the app's weekly check (Sprint 14). Run on the owner's PC, where the private update key is.
#   .\installer\make-update.ps1 -Msi <signed msi> -Version 1.0.1 -Url https://your.site/autopost-1.0.1.msi -Key C:\keys\update.pem
# Upload the .msi to -Url, and manifest.txt and manifest.txt.sig next to the address set in the app (Settings: update.url).
param(
    [Parameter(Mandatory = $true)][string]$Msi,
    [Parameter(Mandatory = $true)][string]$Version,
    [Parameter(Mandatory = $true)][string]$Url,
    [Parameter(Mandatory = $true)][string]$Key
)
$ErrorActionPreference = "Stop"
if (-not $Url.StartsWith("https://")) { throw "the installer address must be https" }
$sha = (Get-FileHash -Algorithm SHA256 $Msi).Hash.ToLower()
$manifest = "version=$Version`nurl=$Url`nsha256=$sha`n"
[IO.File]::WriteAllText("manifest.txt", $manifest)
& openssl pkeyutl -sign -inkey $Key -rawin -in manifest.txt -out manifest.sig.bin
if ($LASTEXITCODE -ne 0) { throw "openssl failed" }
[IO.File]::WriteAllText("manifest.txt.sig", [Convert]::ToBase64String([IO.File]::ReadAllBytes("manifest.sig.bin")))
Remove-Item manifest.sig.bin
Write-Host "manifest.txt and manifest.txt.sig written for $Version ($sha)"
