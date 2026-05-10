# Android Build & Test — Step by Step

## Prerequisites

- **JDK 17** (Adoptium Temurin recommended): `brew install --cask temurin@17`
- **Android Studio Ladybug** or later (or just the SDK + cmdline-tools): <https://developer.android.com/studio>
- **Android SDK platform-android-35** + **build-tools 35.0.0**
- For the rootfs build: **Docker Desktop** (with arm64 emulation enabled in Settings → Features in development → "Use Rosetta for x86/amd64 emulation on Apple Silicon" → opposite checkbox for arm64) **or** a Linux arm64 VM/host with `debootstrap`.
- A real **arm64 Android phone** with USB debugging enabled, or an arm64 Android emulator (in Android Studio, AVD Manager → "system image: API 35, Android 15.0, arm64-v8a").

## One-time setup

```bash
# Path to your local SDK; usually $HOME/Library/Android/sdk on macOS
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
```

Create `mobile/local.properties`:
```properties
sdk.dir=/Users/YOU/Library/Android/sdk
```

## First-time PRoot binary

InstaScrape ships **one** native binary: PRoot. Drop it at `mobile/app/src/main/jniLibs/arm64-v8a/proot` before the first build.

Easiest source — Termux's prebuilt:
```bash
cd mobile/app/src/main/jniLibs/arm64-v8a/
curl -LO https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.4.0_aarch64.deb
ar x proot_5.4.0_aarch64.deb
tar -xf data.tar.xz --strip-components=4 ./data/data/com.termux/files/usr/bin/proot
chmod +x proot
rm -rf data data.tar.xz control.tar.xz debian-binary *.deb
file proot   # ELF 64-bit LSB executable, ARM aarch64
```

If the URL has changed, browse <https://packages.termux.dev/apt/termux-main/pool/main/p/proot/> for the latest .deb.

## Build the rootfs tarball

The first build can take 10-15 minutes (debootstrap downloads ~80 MB of base packages, then pip installs Playwright).

```bash
cd mobile/rootfs
./build_rootfs.sh
```

Output: `mobile/rootfs/out/rootfs-debian-bookworm-slim-aarch64-v1.tar.xz` (~150 MB).

**Host the tarball.** Create a GitHub release named `rootfs-v1` and upload the tarball. Copy the asset URL.

Update `RootfsBootstrap.kt`:
```kotlin
const val ROOTFS_URL = "https://github.com/<you>/<repo>/releases/download/rootfs-v1/rootfs-debian-bookworm-slim-aarch64-v1.tar.xz"
```

## Build the APK

```bash
cd mobile
./gradlew assembleDebug
```

If Gradle complains about missing assets, run the sync task explicitly:
```bash
./gradlew syncScraperPayload assembleDebug
```

APK ends up at `mobile/app/build/outputs/apk/debug/app-debug.apk`.

## Install + run

```bash
adb install -r mobile/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.instaloader.mobile.debug/com.instaloader.mobile.MainActivity
adb logcat -c                                            # clear old logs
adb logcat | grep -E 'InstaScrape|ScrapeService|PRoot'
```

## Verification walk-through

1. **First launch** — SetupScreen appears, downloads rootfs from GitHub Release URL, extracts. Watch logcat for "Bootstrap" lines. ~2 min on Wi-Fi.
2. **Login** — tap "Log in", complete IG login in the WebView. State capture detected when the URL changes from `/accounts/login/` to anything else under instagram.com.
3. **First scrape** — type a known small profile (e.g. `_woonyyyy`), set count to 5, pick `/sdcard/Documents/InstaScrape/`. Tap Start. **Note**: first scrape will additionally `playwright install chromium` inside the rootfs (~350 MB). UI should reflect this (TODO: explicit "Installing browser engine" stage).
4. **Progress** — log tail shows `[1/5] DXY...`, `  saved DXY..._01_<file>.jpg`, etc.
5. **Gallery** — thumbnails appear. Tap export.
6. **Compare** with desktop run on the same machine and same profile/count: counts and basenames must match exactly.

## Troubleshooting

| Symptom | Fix |
|---------|-----|
| `proot: error while loading shared libraries: libtalloc.so.2` | The Termux .deb's PRoot links dynamically. Either install libtalloc into the rootfs (`apt-get install libtalloc2`), or build a static PRoot from source (`./configure --enable-static && make`). |
| Playwright fails inside rootfs with `Host system is missing dependencies` | Add the missing apt packages to `INSTALL_SCRIPT` in `build_rootfs.sh`, rebuild rootfs, re-upload, re-fetch. |
| Login WebView shows but no cookies captured | Instagram sometimes requires 2FA or "trusted device" prompts. Complete those in the WebView before tapping ✓. |
| Long scrape gets killed mid-run | Battery optimizer is too aggressive. Send user to Settings → Apps → InstaScrape → Battery → "Unrestricted". |
| `adb install` fails: "INSTALL_FAILED_NO_MATCHING_ABIS" | Your test device is x86 emulator. Either use an arm64 emulator or a physical phone. |

## Future polish

- Add a `--json-progress` flag to `ig_playwright.py` so the Kotlin layer parses structured events (more reliable than regex).
- Add app shortcuts so users can "Continue last scrape" from the launcher.
- Add Tor / proxy support via SOCKS5 to avoid IG IP rate limits.
