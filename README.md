[![Download v1.0.1 debug APK](https://img.shields.io/badge/Download-v1.0.1%20Debug%20APK-00C853?style=for-the-badge&logo=android&logoColor=white)](https://github.com/z8xaua/Z8X-Studio/releases/download/v1.0.1/Z8X-debug.apk)
![Latest Release](https://img.shields.io/github/v/release/z8xaua/Z8X-Studio?style=for-the-badge&color=00b4d8)
![Downloads](https://img.shields.io/github/downloads/z8xaua/Z8X-Studio/total?style=for-the-badge&color=ff9f1c)

<p align="center"><img src="docs/z8x.png" width="144" alt="Z8X"></p>
<h1 align="center">Z8X Studio</h1>
<p align="center">A native animation studio for R15 and R6 on Android.</p>
<p align="center">
  <img alt="Android 8.0 or newer" src="https://img.shields.io/badge/Android-8.0%2B-42dcf5?style=flat-square">
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-native-203047?style=flat-square">
  <img alt="R15 and R6" src="https://img.shields.io/badge/rigs-R15%20%2B%20R6-ffa34b?style=flat-square">
</p>

Animate a matte-grey R15 or R6 mannequin on your phone. Edit poses by touch or watch the viewport and timeline update as an MCP client changes a clip. All 14 starter animations, local editing, autosave and export work offline.

![Grey mannequins in the Z8X viewport, including a selected joint and onion skins](docs/rigs.png)

## Install and update

Download [**Z8X-debug.apk**](https://github.com/z8xaua/Z8X-Studio/releases/download/v1.0.1/Z8X-debug.apk) from [Z8X Studio v1.0.1](https://github.com/z8xaua/Z8X-Studio/releases/tag/v1.0.1) and open it on Android. This is the debug build (versionCode 2). If you have v1.0.0, install this update manually to enable future in-app updates.

Z8X checks for updates at startup. To check manually, choose **Menu → Settings → Check for Updates**. Review the notes, tap **Download** and follow Android’s installation prompt. If prompted, enable **Allow from this source** for Z8X, then return to finish. Z8X checks the package, version, signing certificate and published checksum when available.

## Create and edit

1. Choose **Menu → New animation**, pick **R15** or **R6**, then start blank or pick a preset. Both rigs have Walk, Run, Idle, Aim idle, Fire shot, Reload magazine and Equip weapon. Tap the title to change the name, priority or FPS.
2. Tap **R15 ⇄** or **R6 ⇄** in the viewport to switch between separate autosaved drafts. The first switch opens the other rig’s walk preset. Each animation retains its own rig. R15 clips such as **Walk R15** and **BulletImpact_R15** keep their original 15 tracks and pivots. R6 clips use Torso, Head, Left Arm, Right Arm, Left Leg and Right Leg.
3. Drag to orbit, pinch to zoom and tap a part to open **Joints**. Drag the X, Y or Z slider, or tap its value to enter degrees. Tap the active panel tab to collapse it and enlarge the viewport.
4. Scrub or pinch the timeline to zoom around a key. Use **Keys** to add, edit or delete keyframes and set easing. **Markers** edits events at the cursor. Tap an amber flag or the marker count to jump to an event.
5. Toggle **Onion skin** for the previous pose in cyan and the next in amber. Use **Pose → Copy Pose** and **Paste Pose** between frames or clips of the same rig. **Mirror Pose** swaps limbs and reflects the pose while retaining the destination’s timing, easing and markers.
6. Tap **Play** to preview and **Loop** to repeat. Use **Menu → Save to library** to keep named copies. Back up a clip with **Export → Editable JSON** and restore it with **Menu → Open JSON**.

## Avatar and prop previews

**Menu → Load Roblox Avatar** looks up a username, applies body colors and shows previews for classic shirts and pants. The appearance follows you between rigs. Up to four appearances are cached on the device. Choose **Refresh saved appearance online** to fetch changes or **Grey dummy** to reset. When loading fails, Z8X uses a saved appearance when available and falls back to grey.

No Open Cloud key is required. Online lookups send the username and classic clothing asset IDs to the Cloudflare Worker at `raspy-salad-1789.aymanamed04.workers.dev`. Z8X loads available classic clothing automatically. If delivery fails, you can keep the saved appearance, choose **Colors only** or import a **585 × 559 PNG** template (up to 2 MiB per garment). Roblox thumbnails are previews only.

**Menu → Settings → Avatar settings** lets you override asset delivery with your own authorized Open Cloud key. The key goes only to Roblox, stays in memory until the editor activity closes or is recreated, and never goes to the Worker. Choose **Use proxy** to clear it. Username lookups always use the Worker. Use **Refresh saved appearance online** to retry clothing after changing settings. Layered clothing, accessories and custom body meshes are outside this preview.

**Menu → Attach Prop** opens an OBJ or self-contained, uncompressed GLB 2.0 mesh up to 8 MiB and 80,000 triangles. Switch between RightHand and LeftHand on R15 or the ends of Right Arm and Left Arm on R6. Adjust the offset in studs, rotation in degrees and size, then tap **Attach**. Use **Change** or **Detach** to replace or remove it. The most recent mesh and its size stay on the device. Clips carry the grip metadata. Static geometry and basic colors are supported, without texture maps or external material files.

## Export to Rustudio or Roblox Studio

Choose **Export → Luau script** or **ZIP with Luau script**. Extract the ZIP if needed, paste the script into the Command Bar in Edit mode and run it. The script creates a named `KeyframeSequence` in `ServerStorage`. Use it with the matching rig. Each pose uses the connected body part’s name and parent, with the corresponding Motor6D documented in the script. Export preserves key times, easing styles and directions, marker names and values, priority and looping. The avatar skin and prop mesh stay local.

## MCP server

Open **Menu → MCP server → Enable local server**. Allow notifications to keep the **Stop** action accessible. Point a same-device MCP client at `http://127.0.0.1:8765/mcp` using streamable HTTP. Use **Stop** in the notification or **Stop server** in Z8X when finished.

The server starts off. In local mode, other apps on the device can read and change named library clips without a password. Use **Save to library** to share a copy of your private draft. **Connect to local server** also lets Z8X load or send a clip over HTTP.

For remote editing on Android arm64-v8a, stop the local server and choose **Start Cloudflare Quick Tunnel**. Wait for the address, then use **Copy URL** (includes `/mcp`) and **Copy Token**. Configure your client with `Authorization: Bearer <token>`. The copied token excludes the Bearer prefix. Cloudflare terminates HTTPS. Keep the token private because it grants full library access. All requests in this mode require authentication, including loopback and health checks. Use local mode for the built-in local client.

**Regenerate Token** revokes the old token for new requests without changing the URL. **Stop server** ends the session. Starting again creates a fresh token and URL. There is no app-imposed one-hour cutoff. Network interruptions, Cloudflare availability and Android process management can still end a session.

Successful MCP creates, imports, preset generation and edits open the changed clip immediately, including its rig, timeline and markers. The **AI Activity Bar** reports the latest change. Hide it with **×** or show it again from **Menu → AI Activity Bar**. Live updates continue while it is hidden.

**Undo** restores the previous editor draft. Use **Menu → Recover draft before MCP edits** to get back to the draft from before a series of changes. To replace the shared library version with a restored draft, use **Save to library** and confirm replacement.

Discover the 19 tools with `tools/list`. They cover presets, sequences, keyframes, markers and export. The server accepts JSON POST requests up to 1 MiB. `export_luau` returns script text and `export_zip` returns a Base64 archive.

## Bundled cloudflared

The APK extracts the unmodified Android arm64 cloudflared 2026.12.2 executable as `libcloudflared.so`. Its Apache 2.0 license is in `app/src/main/assets/cloudflared-LICENSE.txt`. To refresh it, verify the Termux stable InRelease signature and aarch64 Packages index, check the package hash, then copy the extracted usr/bin/cloudflared to app/src/main/jniLibs/arm64-v8a/libcloudflared.so. Recheck the APK entry after building.

- [Termux package](https://packages.termux.dev/apt/termux-main/pool/main/c/cloudflared/cloudflared_2026.12.2_aarch64.deb) SHA-256 `80698b072b98ca2ac1d1ea32afea60274466df8f8e588ea428fe176d531849e1`
- Executable SHA-256 `90dc6bae1474973223eb46de9e57196e1ccb8c4213f3aef898acf272fb3cf969`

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

Without signing secrets, branch builds use a separate debug package. Debug builds look for `Z8X-debug.apk`, and production builds look for `Z8X.apk`. For in-place updates, keep the same signing key for every release. Create it **once**, back it up securely and keep it outside Git. Enter the corresponding passwords when prompted. The tag commands below assume you have already committed and pushed version 1.0.2.

```bash
keytool -genkeypair -keystore "$HOME/z8x.jks" -storetype JKS -alias z8x \
  -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=Z8X"
base64 < "$HOME/z8x.jks" | tr -d '\n' | gh secret set Z8X_KEYSTORE_BASE64
gh secret set Z8X_KEY_ALIAS --body z8x
gh secret set Z8X_STORE_PASSWORD
gh secret set Z8X_KEY_PASSWORD
git tag v1.0.2
git push origin v1.0.2
```

The tag workflow verifies the signature and publishes **Z8X.apk** to GitHub Releases. Download it with `gh release download --pattern Z8X.apk --dir ./release`. For each later release, increase both `versionCode` and `versionName` in [app/build.gradle](app/build.gradle), commit and push, then tag that commit with the matching version, such as `v1.0.2`.
