<p align="center"><img src="docs/z8x.png" width="144" alt="Z8X"></p>
<h1 align="center">Z8X</h1>
<p align="center">A native animation studio for R15 and R6 on Android.</p>
<p align="center">
  <img alt="Android 8.0 or newer" src="https://img.shields.io/badge/Android-8.0%2B-42dcf5?style=flat-square">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-native-203047?style=flat-square">
  <img alt="R15 and R6" src="https://img.shields.io/badge/rigs-R15%20%2B%20R6-ffa34b?style=flat-square">
</p>

Pose a rig, preview the motion and export a script from your phone. Editing, autosave and all 14 starter animations work offline.

- **3D viewport** with orbit, pinch zoom, joint picking, loop playback and timeline scrubbing
- **Precise editing** with joint limits, numeric angles, easing, markers, undo and redo
- **Starter motion** for both rigs with walk, run, idle, aim idle, fire shot, reload magazine and equip weapon
- **Portable projects** with editable JSON, Luau and ZIP exports and an optional on-device MCP server

![Z8X rig previews showing an R6 walk, an R15 run and an R15 firing pose](docs/rigs.png)

## Install and update

Download **Z8X.apk** from the latest **Releases** page and open it on Android. For a development build, open **Actions → Build Z8X APK → a successful run → Artifacts → Z8X** and extract the APK.

Configured release builds check for updates once a day when you open Z8X. Use **Menu → Check for updates** at any time. Review the notes, tap **Download** and follow Android’s installation prompt. If prompted, enable **Allow from this source** for Z8X, then return to finish. Z8X checks the package, version, signing certificate and published checksum when available.

## Create and export

1. Choose **Menu → New animation**, select R15 or R6 and pick Blank or a preset. Tap the clip title to edit its name, priority and FPS.
2. Drag to orbit, pinch to zoom and tap a joint. Scrub to a pose, then drag an axis or tap its degree value. Use **+ Key**, **Edit**, **Delete** and **Markers** to refine the timing. Amber ticks mark events.
3. **Play** previews the clip. **Loop** toggles repeat playback. Z8X autosaves one private draft. **Save to library** keeps a named copy. Use **Export → Editable JSON** for a backup and **Menu → Open JSON** to reload it.
4. For Rustudio, choose **Export → Luau script** or **ZIP with Luau script** and select a destination in Android’s file picker. Extract the ZIP if needed. Open the script, paste it into the Rustudio Command Bar in Edit mode and run it. Find the named `KeyframeSequence` in `ServerStorage` and use it with the matching rig.

## Local MCP server

Open **Menu → MCP server → Enable server**. Allow notifications to keep the **Stop** action accessible. Point a same-device MCP client at `http://127.0.0.1:8765/mcp` using streamable HTTP. Use **Stop** in the notification or **Stop server** in Z8X when finished.

The server starts off. While enabled, other apps on the device can read and change named library clips without a password. Your draft stays private. Use **Save to library** to share a copy and **Open from library** to load changes. **Connect to local server** also lets Z8X load or send a clip over HTTP.

Discover the 19 tools with `tools/list`. They cover presets, sequences, keyframes, markers and export. The server accepts JSON POST requests up to 1 MiB. `export_luau` returns script text and `export_zip` returns a Base64 archive.

## Build from source

Use JDK 17, Android SDK 35 and Build Tools 35.0.0. Run `./gradlew :app:testDebugUnitTest :app:assembleDebug`. The APK is in `app/build/outputs/apk/debug/`.

### Publish your own build

Set `GITHUB_OWNER` and `GITHUB_REPO` in [UpdateConfig.kt](app/src/main/java/dev/z8x/animator/UpdateConfig.kt) to your public account and repository name. Empty values disable release checks. From the directory containing this project, run the following commands with Git and the GitHub CLI.

```bash
cd z8x_animator_apk
gh auth login
git init -b main
git add .
git update-index --chmod=+x gradlew
git commit -m "Initial Z8X release"
gh repo create Z8X --public --source=. --remote=origin
git push -u origin main
```

Every push to `main` builds an artifact. Once the run appears, download it with the following commands.

```bash
run=$(gh run list --workflow build-apk.yml --branch main --limit 1 --json databaseId --jq '.[0].databaseId')
gh run watch "$run" --exit-status
gh run download "$run" --name Z8X --dir ./downloads
```

### Sign and release

Without signing secrets, branch builds use a separate debug package with updates disabled. For in-place updates, keep the same signing key for every release. Create it **once**, back it up securely and keep it outside Git. Enter the corresponding passwords when prompted.

```bash
keytool -genkeypair -keystore "$HOME/z8x.jks" -storetype JKS -alias z8x \
  -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Z8X"
base64 < "$HOME/z8x.jks" | tr -d '\n' | gh secret set Z8X_KEYSTORE_BASE64
gh secret set Z8X_KEY_ALIAS --body z8x
gh secret set Z8X_STORE_PASSWORD
gh secret set Z8X_KEY_PASSWORD
git tag v1.0.0
git push origin v1.0.0
```

The tag workflow verifies the signature and publishes **Z8X.apk** to GitHub Releases. Download it with `gh release download --pattern Z8X.apk --dir ./release`. For each later release, increase both `versionCode` and `versionName` in [app/build.gradle](app/build.gradle), commit and push, then tag that commit with the matching version, such as `v1.0.1`.
