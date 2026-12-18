<#
Builds tdjson.dll (TDLib's JSON interface) for Windows x64 from the pinned commit.
OpenSSL, zlib and the C runtime are linked statically, so the DLL needs only Windows system DLLs.

Needs: Visual Studio 2022 with the C++ workload, CMake, Git, and vcpkg (VCPKG_INSTALLATION_ROOT or VCPKG_ROOT).
GitHub's windows-latest runner has all of them. Usage:
  ./build-windows.ps1 -OutDir out
#>
param(
    [Parameter(Mandatory = $true)][string]$OutDir,
    [string]$WorkDir = (Join-Path $PSScriptRoot "build")
)
$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$pin = ConvertFrom-StringData (Get-Content (Join-Path $PSScriptRoot "tdlib.properties") -Raw)
$commit = $pin.commit
$version = $pin.version
if ($commit -notmatch '^[0-9a-f]{40}$') { throw "tdlib.properties: commit must be a full 40-character SHA." }

$vcpkgRoot = if ($env:VCPKG_INSTALLATION_ROOT) { $env:VCPKG_INSTALLATION_ROOT } elseif ($env:VCPKG_ROOT) { $env:VCPKG_ROOT } else { throw "vcpkg not found: set VCPKG_ROOT." }
$vcpkg = Join-Path $vcpkgRoot "vcpkg.exe"

function Invoke-Checked([string]$what, [scriptblock]$block) {
    & $block
    if ($LASTEXITCODE -ne 0) { throw "$what failed with exit code $LASTEXITCODE" }
}

New-Item -ItemType Directory -Force $WorkDir, $OutDir | Out-Null
$src = Join-Path $WorkDir "td"
$build = Join-Path $WorkDir "td-build"

Invoke-Checked "vcpkg install" { & $vcpkg install gperf:x64-windows openssl:x64-windows-static zlib:x64-windows-static }
# gperf is a build tool; put the host build on PATH so TDLib's CMake finds it.
$env:PATH = (Join-Path $vcpkgRoot "installed/x64-windows/tools/gperf") + ";" + $env:PATH

if (-not (Test-Path (Join-Path $src ".git"))) {
    Invoke-Checked "git clone" { git clone --filter=blob:none https://github.com/tdlib/td.git $src }
}
Invoke-Checked "git checkout" { git -C $src -c advice.detachedHead=false checkout --force $commit }
$head = (git -C $src rev-parse HEAD).Trim()
if ($head -ne $commit) { throw "Checked out $head, expected $commit." }

$cmakeVersion = (Select-String -Path (Join-Path $src "CMakeLists.txt") -Pattern 'project\(TDLib VERSION ([0-9.]+)').Matches[0].Groups[1].Value
if ($cmakeVersion -ne $version) { throw "Commit $commit is TDLib $cmakeVersion, but tdlib.properties says $version." }

Invoke-Checked "cmake configure" {
    cmake -S $src -B $build -A x64 `
        "-DCMAKE_TOOLCHAIN_FILE=$vcpkgRoot/scripts/buildsystems/vcpkg.cmake" `
        -DVCPKG_TARGET_TRIPLET=x64-windows-static `
        -DCMAKE_POLICY_DEFAULT_CMP0091=NEW `
        "-DCMAKE_MSVC_RUNTIME_LIBRARY=MultiThreaded" `
        -DCMAKE_BUILD_TYPE=Release
}
Invoke-Checked "cmake build" { cmake --build $build --target tdjson --config Release --parallel }

$dll = Get-ChildItem -Path $build -Recurse -Filter tdjson.dll | Where-Object { $_.FullName -match '\\Release\\' } | Select-Object -First 1
if (-not $dll) { throw "tdjson.dll was not produced." }
Copy-Item $dll.FullName (Join-Path $OutDir "tdjson.dll") -Force
Copy-Item (Join-Path $src "LICENSE_1_0.txt") (Join-Path $OutDir "LICENSE_1_0.txt") -Force
@"
TDLib $version
Commit: $commit
Source: https://github.com/tdlib/td/tree/$commit
Built: $([DateTime]::UtcNow.ToString("u"))
Static: OpenSSL, zlib, MSVC runtime (/MT)
"@ | Set-Content -Encoding utf8 (Join-Path $OutDir "BUILD-INFO.txt")
Write-Output "Built $($dll.FullName)"
