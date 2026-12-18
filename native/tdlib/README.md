# native/tdlib

Pinned TDLib and its Windows x64 build. Not a Gradle module.

- `tdlib.properties`: the pinned version and commit, and the GitHub release that holds the build.
- `build-windows.ps1`: builds `tdjson.dll` (TDLib's JSON interface) with OpenSSL, zlib and the C runtime linked
  statically. Needs Visual Studio 2022 C++ tools, CMake and vcpkg.
- `smoke_test.py`: loads the DLL and checks it reports the pinned version.

The `TDLib` GitHub workflow (`.github/workflows/tdlib.yml`) runs the build on GitHub's Windows runner when
`tdlib.properties` changes, and publishes `tdjson-<version>-<commit>-windows-x64.zip` with a `SHA256SUMS` file
as a release of this repository. Copy the SHA-256 into `tdlib.properties`; the app build then downloads the
zip, checks the hash and bundles the DLL.

To move to a new TDLib: change `version`, `commit`, `releaseTag` and `asset` together, clear `sha256`, push,
and fill `sha256` in once the workflow has published the release.

TDLib is distributed under the Boost Software License 1.0 (`LICENSE_1_0.txt`, shipped in the zip).
