# installer

The Windows installer (Sprint 14). Not a Gradle module: the MSI is built by `./gradlew :app-desktop:packageMsi` on
Windows, from the settings in `app-desktop/build.gradle.kts`.

- **Upgrade code** is fixed in `app-desktop/build.gradle.kts` and must never change, or upgrades install side by side.
- **Licence** (`app-desktop/src/main/resources/docs/EULA.txt`) is shown by the installer before it installs; the privacy
  notice and third-party notices ship beside it and are shown on the Setup page. All three are drafts for the owner.
- **Signing**: `sign.ps1` signs the MSI with the owner's code-signing certificate (kept outside the repository).
- **Updates**: the app checks weekly in release builds, but only once both are set:
  1. The owner's public update key in `app-desktop/src/main/resources/update-key.txt` (empty now, so updates are off).
     Make the key pair once, on the owner's PC, and keep the private key there:
     `openssl genpkey -algorithm ed25519 -out update.pem` then
     `openssl pkey -in update.pem -pubout -outform DER | base64` into `update-key.txt` (one line).
  2. The update address (Settings key `update.url`, an https address of `manifest.txt`).
  `make-update.ps1` writes and signs the manifest for a new signed MSI. The app downloads it, checks the signature, the
  version and the SHA-256, and installs it at the next start after a backup.
- **Still to come**: the Python helper with its pinned packages and the Noto fonts are not bundled yet (they need
  downloads the owner approves). Until then posts with an image template are held, and the Setup page says so.
