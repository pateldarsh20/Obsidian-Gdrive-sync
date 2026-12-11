# Drive Sync (Android)

One-way mirror of a Google Drive folder to a folder on your device. Kotlin · Compose · WorkManager · Room · Storage Access Framework.

## 1. One-time Google Cloud setup (required – without it sign-in fails with code 10)
1. https://console.cloud.google.com → create a project → **APIs & Services → Library → enable "Google Drive API"**.
2. **OAuth consent screen**: External; add your Google account as a *Test user*; add scope `.../auth/drive.readonly`.
3. **Credentials → Create credentials → OAuth client ID → Android**
   - Package name: `com.obsidian.drivesync`
   - SHA-1: run `./gradlew signingReport` (debug) – use the same for your release keystore too.
4. No client ID goes in the code; Google matches package name + SHA-1.

> While the consent screen is in *Testing*, Google expires grants after **7 days**. For permanent personal use, set the
> publishing status to *In production* (unverified-app warning, fine for you; limited to 100 users).

## 2. Build & run
Open the folder in Android Studio (Ladybug+), let it sync (it generates the Gradle wrapper), run on a device (API 26+).
Versions in `build.gradle.kts` files were chosen from memory – bump if Studio suggests newer.

## 3. Behaviour
- Select Drive folder (My Drive or Shared with me) and a device folder, tap **Sync now**, or enable auto-sync (≥15 min, WorkManager).
- Downloads go to a temp file, MD5 is verified, then copied to your folder – a dropped connection never leaves a half-written file.
- Google Docs/Sheets/Slides/Drawings are exported as .docx/.xlsx/.pptx/.png. Forms, shortcuts, etc. are skipped.
- Local files deleted by you are re-downloaded; files deleted/renamed on Drive are removed/renamed locally (toggle available).
  A safety guard skips deletions if the Drive listing comes back empty while files are tracked.
- Changing either folder resets the tracking index (nothing local is deleted by that).

## Known limits / next steps
- Drive → device only (device edits are not uploaded; that would need the full `drive` scope).
- Shared Drives (team drives) aren't in the picker yet; folders inside them work if shared with you.
- Renames/moves on Drive re-download the file rather than renaming in place.
- No launcher icon yet (system default). No unit tests yet – the engine is the place to start.
