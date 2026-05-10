# InstaScrape — Android App (Pattern B)

Self-contained Android app that wraps the desktop Instagram scraper from this repo. One install, no Termux, no terminal. The user types a handle, picks a count, picks an output folder, and taps Download.

The desktop scraper code (`ig_playwright.py`, `scrape_posts.py` at repo root) ships verbatim inside a Linux rootfs that the app downloads on first launch or extracts from the bundled APK asset in distribution builds. Process model:

```
Compose UI → ScrapeService (foreground) → PRoot subprocess → python3 ig_playwright.py …
```

See `../INSTRUCTIONS.md` for the desktop scraper docs and `okay-then-let-s-do-steady-comet.md` (in the plans dir) for the architecture rationale.

---

## Project layout

```
mobile/
├── app/                         # Android Studio project
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── kotlin/com/instaloader/mobile/
│       │   ├── InstaScrapeApp.kt        Application + notification channels
│       │   ├── MainActivity.kt          NavHost wiring
│       │   ├── ui/                       Compose screens (Home/Setup/Login/Progress/Gallery)
│       │   ├── runtime/                  RootfsBootstrap, ProotLauncher, ScraperRunner, StateJsonBridge, Paths
│       │   ├── service/                  ScrapeService (foreground)
│       │   └── data/                     JobStore, MediaIndexer
│       ├── jniLibs/arm64-v8a/proot      ← drop the static PRoot binary here
│       ├── assets/scraper/              ← auto-synced from ../{ig_playwright,scrape_posts}.py
│       ├── assets/proot/                ← PRoot loader helpers copied to files/runtime-libs
│       └── res/                          themes, strings, icons
├── rootfs/
│   ├── build_rootfs.sh                  produces rootfs-debian-slim-aarch64.tar.xz
│   └── payload/                          (deprecated — payload now lives in app/assets)
└── docs/ANDROID_BUILD.md                step-by-step build instructions
```

---

## Build, in 3 phases

### 1. Get a PRoot binary for android-arm64

The simplest path: extract from a recent Termux .deb.

```bash
cd mobile/app/src/main/jniLibs/arm64-v8a/
curl -LO https://packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.4.0_aarch64.deb
ar x proot_5.4.0_aarch64.deb
tar -xf data.tar.xz ./data/data/com.termux/files/usr/bin/proot
mv ./data/data/com.termux/files/usr/bin/proot ./proot
rm -rf ./data data.tar.xz control.tar.xz debian-binary proot_5.4.0_aarch64.deb
chmod +x proot
file proot   # should report ELF aarch64
```

Or build PRoot from source: <https://github.com/proot-me/proot>.

### 2. Build the rootfs tarball

```bash
cd mobile/rootfs
./build_rootfs.sh    # ~10 minutes; needs Linux (or Docker on macOS/Windows)
```

For development, host the resulting `out/rootfs-debian-bookworm-slim-aarch64-v2.tar.xz` locally or upload it to an HTTPS release URL and update `RootfsBootstrap.kt`:

```kotlin
const val ROOTFS_URL = "https://github.com/.../releases/download/rootfs-v2/rootfs-...tar.xz"
```

Distribution builds should bundle the rootfs and use the pinned SHA-256 check:

```bash
./gradlew -PbundleRootfs=true assembleRelease -x lintVitalRelease
```

For a distributable APK, create `mobile/keystore.properties` locally. Keep this
file and the `.jks` outside git:

```properties
storeFile=release-key.jks
storePassword=...
keyAlias=instascrape
keyPassword=...
```

Without `keystore.properties`, Gradle still builds `app-release-unsigned.apk`
for inspection, but it is not a user-installable distribution artifact.

### 2.5. Install the Android SDK + arm64 emulator (one-time)

```bash
mobile/scripts/setup-android-sdk.sh           # idempotent — installs JDK 17, SDK, AVD
mobile/scripts/setup-android-sdk.sh boot      # launches the emulator
```

After it completes, the script prints the env block to add to your `~/.zshrc`. It creates an AVD named `InstaScrape_arm64` based on Android 15 (API 35, arm64-v8a, google_apis).

### 3. Build the APK

```bash
cd mobile
./gradlew assembleDebug
# APK at: app/build/outputs/apk/debug/app-debug.apk
adb install app/build/outputs/apk/debug/app-debug.apk
```

The pre-build `syncScraperPayload` Gradle task copies the latest project-root `ig_playwright.py` and `scrape_posts.py` into `app/src/main/assets/scraper/`. Edit either file, rebuild — the app gets the new code automatically.

---

## On-device flow

1. Launch app — if rootfs missing, **SetupScreen** downloads it (~150 MB).
2. Tap "Log in" — opens **LoginScreen** with a system WebView pointed at instagram.com. Log in normally; on successful redirect to feed, cookies are captured into an AES-GCM encrypted Android Keystore-backed session file. The WebView cookie store is cleared after capture.
3. **HomeScreen** — type handle, slide count, tap "Choose folder…" → SAF picker. Tap **Start**.
4. **ProgressScreen** — live tail of the scraper's stderr, [N/M] post counter.
5. **GalleryScreen** — thumbnails of downloaded media. Tap export icon to copy them to your SAF-chosen folder.

The v2 rootfs includes Debian Chromium and the app sets `PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH=/usr/bin/chromium`, so the first scrape does not depend on Playwright's browser CDN from inside Android. `ScraperRunner` still runs `playwright install chromium` as a fallback if no system/browser-cache Chromium is present.

---

## Limitations / gotchas

- **arm64 only.** No x86 / 32-bit arm support. ~99% of devices since 2017 are arm64.
- **Not for Google Play.** Will be rejected for IG TOS. F-Droid + sideload only.
- **PRoot is GPL-2.0.** This `mobile/` directory inherits GPL-2.0; the desktop scraper at repo root keeps its existing license.
- **Target SDK is intentionally 28.** Android blocks executing binaries from app-private writable storage for apps targeting API 29+. PRoot needs to execute Python and ELF helpers from the extracted rootfs under `filesDir`, so this sideloadable build must stay on targetSdk 28 unless the runtime moves every executable into an install-time native library location.
- **Battery optimization.** Long scrapes need the user to grant "no battery optimization" — link from Settings.
- **Session expiry.** The encrypted session eventually expires (weeks). The app re-prompts login when the scraper reports login-required/empty inaccessible results.
- **Cookie handling.** The app never ships `state.json`. A plaintext Playwright state file is materialized only inside a per-run app cache directory, mounted as `/tmp/state.json`, then deleted on success, stop, failure, logout, and app startup. Do not distribute debug builds for real accounts.

---

## Testing without an Android device

You can validate Phase 2 (rootfs build) on your dev machine:

```bash
cd mobile/rootfs
./build_rootfs.sh
# Smoke test the produced tarball
mkdir -p /tmp/rfs-test && tar -xJf out/rootfs-*.tar.xz -C /tmp/rfs-test
docker run --rm --platform=linux/arm64 -v /tmp/rfs-test:/r debian:bookworm-slim /bin/sh -c \
    "/r/usr/bin/python3 /r/opt/scraper/ig_playwright.py --help"
```

Phases 1 + 3-7 require a physical Android device (or emulator with arm64 system image) attached via adb.

---

## License

`mobile/` is licensed under **GPL-2.0-or-later** because the bundled PRoot binary is GPL.
The desktop scraper at the repo root (`ig_playwright.py` etc.) keeps its original license.
