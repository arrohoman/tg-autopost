# Signs the MSI with the owner's code-signing certificate (Sprint 14). The certificate never goes in the repository:
# pass its path and password from a safe place (for CI, repository secrets).
#   .\installer\sign.ps1 -Msi app-desktop\build\compose\binaries\main\msi\autopost-1.0.0.msi -Pfx C:\keys\codesign.pfx
param(
    [Parameter(Mandatory = $true)][string]$Msi,
    [Parameter(Mandatory = $true)][string]$Pfx,
    [string]$TimestampUrl = "http://timestamp.digicert.com"
)
$ErrorActionPreference = "Stop"
$password = Read-Host -AsSecureString "Certificate password"
$plain = [Runtime.InteropServices.Marshal]::PtrToStringBSTR([Runtime.InteropServices.Marshal]::SecureStringToBSTR($password))
try {
    & signtool sign /fd SHA256 /f $Pfx /p $plain /tr $TimestampUrl /td SHA256 /d "autopost" $Msi
    if ($LASTEXITCODE -ne 0) { throw "signtool failed" }
    & signtool verify /pa $Msi
    if ($LASTEXITCODE -ne 0) { throw "the signature does not verify" }
} finally {
    $plain = $null
}
