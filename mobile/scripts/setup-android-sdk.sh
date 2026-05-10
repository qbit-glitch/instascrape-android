#!/usr/bin/env bash
# One-shot Android SDK + arm64 emulator setup for macOS (Apple Silicon).
#
# Idempotent: safe to re-run. Every step checks "already done?" before acting.
#
# What it installs:
#   - JDK 17 (Temurin, via Homebrew)
#   - Android cmdline-tools (via Homebrew cask)
#   - SDK platform-tools, emulator, platform-android-35, build-tools 35.0.0
#   - System image: android-35 google_apis arm64-v8a
#   - AVD: InstaScrape_arm64 (Pixel 8 form factor)
#
# Subcommands:
#   ./setup-android-sdk.sh             # do the full setup
#   ./setup-android-sdk.sh boot        # boot the AVD
#   ./setup-android-sdk.sh status      # report what's installed
#   ./setup-android-sdk.sh env         # print the env vars to source
#
set -euo pipefail

ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
AVD_NAME="${AVD_NAME:-InstaScrape_arm64}"
API_LEVEL=35
SYSTEM_IMAGE="system-images;android-${API_LEVEL};google_apis;arm64-v8a"

log()  { printf "\033[1;36m[setup]\033[0m %s\n" "$*"; }
warn() { printf "\033[1;33m[setup]\033[0m %s\n" "$*"; }
err()  { printf "\033[1;31m[setup]\033[0m %s\n" "$*" >&2; exit 1; }

# ---------- env helpers ----------

JDK_LOCAL_DIR="${JDK_LOCAL_DIR:-$HOME/.local/share/InstaScrape/jdk-17}"

resolve_java17() {
    # 1. Local user-installed JDK (downloaded by this script, no sudo needed).
    if [[ -x "$JDK_LOCAL_DIR/Contents/Home/bin/java" ]]; then
        local v
        v=$("$JDK_LOCAL_DIR/Contents/Home/bin/java" -version 2>&1 | head -1)
        [[ "$v" == *'"17.'* ]] && { echo "$JDK_LOCAL_DIR/Contents/Home"; return 0; }
    fi
    # 2. System JDK 17 if a future user has installed one.
    local jh
    jh=$(/usr/libexec/java_home -v 17 2>/dev/null) || return 1
    [[ -x "$jh/bin/java" ]] || return 1
    local v
    v=$("$jh/bin/java" -version 2>&1 | head -1)
    [[ "$v" == *'"17.'* || "$v" == *'"17"'* ]] || return 1
    echo "$jh"
}

install_jdk17_local() {
    # Eclipse Adoptium API endpoint resolves to the latest GA JDK 17 for our arch.
    # No sudo needed — extracts into ~/.local/share/InstaScrape/jdk-17.
    local arch="aarch64"
    [[ "$(uname -m)" == "x86_64" ]] && arch="x64"
    local url="https://api.adoptium.net/v3/binary/latest/17/ga/mac/${arch}/jdk/hotspot/normal/eclipse"
    local tmp
    tmp=$(mktemp -d)
    log "Downloading Temurin JDK 17 ($arch) -> $tmp/jdk.tar.gz"
    curl --fail --silent --show-error --location -o "$tmp/jdk.tar.gz" "$url"
    log "Extracting to $JDK_LOCAL_DIR"
    mkdir -p "$JDK_LOCAL_DIR"
    tar -xzf "$tmp/jdk.tar.gz" -C "$JDK_LOCAL_DIR" --strip-components=1
    rm -rf "$tmp"
    [[ -x "$JDK_LOCAL_DIR/Contents/Home/bin/java" ]] || err "JDK extraction failed; binary missing"
}

print_env() {
    local jh
    jh=$(resolve_java17 2>/dev/null || echo '/usr/libexec/java_home -v 17')
    cat <<EOF
# Add to ~/.zshrc (or run for this shell):
export JAVA_HOME="$jh"
export ANDROID_HOME="$ANDROID_HOME"
export PATH="\$ANDROID_HOME/cmdline-tools/latest/bin:\$ANDROID_HOME/platform-tools:\$ANDROID_HOME/emulator:\$PATH"
EOF
}

# ---------- subcommands ----------

cmd_status() {
    local rj
    rj=$(resolve_java17 || echo 'NOT FOUND')
    echo "JAVA 17:        $rj"
    echo "ANDROID_HOME:   $ANDROID_HOME ($([ -d "$ANDROID_HOME" ] && echo 'present' || echo 'missing'))"
    # Check disk paths, fall back to PATH lookup for clarity.
    _show()  { local p="$1"; shift; for d in "$@"; do [[ -x "$d" ]] && { echo "$p$d"; return; }; done; echo "${p}not installed"; }
    echo "sdkmanager:     $(_show '' "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "/opt/homebrew/bin/sdkmanager" "$(command -v sdkmanager 2>/dev/null)")"
    echo "adb:            $(_show '' "$ANDROID_HOME/platform-tools/adb" "$(command -v adb 2>/dev/null)")"
    echo "emulator:       $(_show '' "$ANDROID_HOME/emulator/emulator" "$(command -v emulator 2>/dev/null)")"
    if [[ -x "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" ]] && [[ -n "$rj" && "$rj" != "NOT FOUND" ]]; then
        echo "AVDs:"
        env JAVA_HOME="$rj" PATH="$rj/bin:$PATH" SKIP_JDK_VERSION_CHECK=1 \
            "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" list avd 2>/dev/null \
            | awk '/Name:/{print "  " $0}'
    fi
}

cmd_boot() {
    local emu="$ANDROID_HOME/emulator/emulator"
    local adb="$ANDROID_HOME/platform-tools/adb"
    [[ -x "$emu" ]] || err "emulator not at $emu — run setup first"
    [[ -x "$adb" ]] || err "adb not at $adb — run setup first"
    if ! "$emu" -list-avds 2>/dev/null | grep -qx "$AVD_NAME"; then
        err "AVD '$AVD_NAME' not found; run setup first"
    fi
    log "Booting $AVD_NAME (log: /tmp/emu_$AVD_NAME.log)"
    nohup "$emu" -avd "$AVD_NAME" -no-snapshot -no-audio -gpu auto >/tmp/emu_$AVD_NAME.log 2>&1 &
    EPID=$!
    echo "  pid=$EPID"
    disown $EPID 2>/dev/null || true
    log "Waiting for boot..."
    "$adb" wait-for-device
    until "$adb" shell getprop sys.boot_completed 2>/dev/null | grep -qx 1; do
        sleep 2
    done
    log "Boot complete. abi=$("$adb" shell getprop ro.product.cpu.abi)"
}

cmd_setup() {
    command -v brew >/dev/null 2>&1 || err "Homebrew not installed (https://brew.sh)"

    # 1. JDK 17 — download directly from Eclipse Adoptium (no sudo, no brew cask).
    #    brew --cask temurin@17 requires a TTY for sudo, which background shells lack.
    if ! resolve_java17 >/dev/null 2>&1; then
        install_jdk17_local
    else
        log "JDK 17 present at $(resolve_java17)"
    fi
    export JAVA_HOME="$(resolve_java17)" || err "JDK 17 still missing after install"

    # 2. cmdline-tools — install directly into ANDROID_HOME (not via brew cask).
    #    We can't symlink: avdmanager resolves its physical path to infer SDK root, so a
    #    symlink would point it at brew's cellar dir which has no system-images. Instead
    #    we download Google's official commandlinetools zip into ANDROID_HOME directly.
    if [[ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
        || -L "$ANDROID_HOME/cmdline-tools/latest" ]]; then
        # If a stale symlink is there from an earlier run, remove it first.
        [[ -L "$ANDROID_HOME/cmdline-tools/latest" ]] && rm "$ANDROID_HOME/cmdline-tools/latest"
        local clt_zip_url="https://dl.google.com/android/repository/commandlinetools-mac-13114758_latest.zip"
        local tmp
        tmp=$(mktemp -d)
        log "Downloading Google commandlinetools to $tmp..."
        curl --fail --silent --show-error --location -o "$tmp/clt.zip" "$clt_zip_url"
        log "Extracting to $ANDROID_HOME/cmdline-tools/latest"
        mkdir -p "$ANDROID_HOME/cmdline-tools"
        (cd "$tmp" && unzip -q clt.zip)
        # The zip extracts to ./cmdline-tools/{bin,lib,...}. Move to the latest/ name.
        rm -rf "$ANDROID_HOME/cmdline-tools/latest"
        mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
        rm -rf "$tmp"
    else
        log "cmdline-tools already present in ANDROID_HOME"
    fi

    export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"

    # 3. Accept licenses
    log "Accepting SDK licenses..."
    yes 2>/dev/null | sdkmanager --licenses --sdk_root="$ANDROID_HOME" >/dev/null || true

    # 4. Install required SDK components
    log "Installing SDK components (platform-tools, emulator, API ${API_LEVEL}, arm64 system image)..."
    sdkmanager --sdk_root="$ANDROID_HOME" \
        "platform-tools" \
        "emulator" \
        "platforms;android-${API_LEVEL}" \
        "build-tools;${API_LEVEL}.0.0" \
        "$SYSTEM_IMAGE"

    # 5. Create AVD if missing.
    #    avdmanager re-runs /usr/libexec/java_home internally and ignores JAVA_HOME unless
    #    we point /usr/libexec/java_home itself at our JDK via PATH/JAVA_HOME aggressively.
    #    The reliable workaround: pre-prepend our jdk's bin to PATH, AND set JAVA_HOME.
    local java_path="$JAVA_HOME/bin"
    if env JAVA_HOME="$JAVA_HOME" PATH="$java_path:$PATH" SKIP_JDK_VERSION_CHECK=1 \
            avdmanager list avd 2>/dev/null | grep -q "Name: $AVD_NAME$"; then
        log "AVD '$AVD_NAME' already exists"
    else
        log "Creating AVD '$AVD_NAME'..."
        echo "no" | env JAVA_HOME="$JAVA_HOME" PATH="$java_path:$PATH" SKIP_JDK_VERSION_CHECK=1 \
            avdmanager create avd \
                --name "$AVD_NAME" \
                --package "$SYSTEM_IMAGE" \
                --device "pixel_8" \
                --force
    fi

    # 6. Print env line + instructions
    log "Done. To make these tools available in new shells, append to ~/.zshrc:"
    print_env | sed 's/^/    /'
    log "Then run:  $0 boot"
}

# ---------- dispatch ----------

case "${1:-setup}" in
    setup)  cmd_setup ;;
    status) cmd_status ;;
    boot)   cmd_boot ;;
    env)    print_env ;;
    *)      err "usage: $0 [setup|status|boot|env]" ;;
esac
