#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APP_NAME="SwitchShelf"
APP_DIR="$ROOT_DIR/dist/${APP_NAME}.app"
CONTENTS="$APP_DIR/Contents"
MACOS_DIR="$CONTENTS/MacOS"
RES_DIR="$CONTENTS/Resources"

echo "[1/4] Running audit gate & building Web UI + Mobile PWA (Vite)..."
cd "$ROOT_DIR"
npm run audit:gate
npm run build:ui
npm run build:mobile

echo "[2/4] Rendering AppIcon.icns..."
swift "$ROOT_DIR/tools/render_icon.swift"
iconutil -c icns "$ROOT_DIR/icons/AppIcon.iconset" -o "$ROOT_DIR/icons/AppIcon.icns"

echo "[3/4] Compiling native macOS Swift binary..."
rm -rf "$APP_DIR"
mkdir -p "$MACOS_DIR" "$RES_DIR/ui" "$RES_DIR/mobile"

# The native architecture remains the default. CI can explicitly cross-build
# arm64 on an Intel Mac with the full Apple SDK and Xcode toolchain.
ARCH="${SWITCHSHELF_TARGET_ARCH:-$(uname -m)}"
case "$ARCH" in
  x86_64|arm64) SWIFT_TARGET="$ARCH-apple-macosx14.0" ;;
  *) echo "Unsupported macOS target architecture: $ARCH" >&2; exit 1 ;;
esac

swiftc -O \
  -target "$SWIFT_TARGET" \
  -framework AppKit \
  -framework WebKit \
  -framework Network \
  -framework CryptoKit \
  -framework Security \
  -framework UniformTypeIdentifiers \
  -framework UserNotifications \
  "$ROOT_DIR/macos/Sources/Models.swift" \
  "$ROOT_DIR/macos/Sources/CookieAndCrypto.swift" \
  "$ROOT_DIR/macos/Sources/MuseScripts.swift" \
  "$ROOT_DIR/macos/Sources/GroupThreadHelper.swift" \
  "$ROOT_DIR/macos/Sources/ExternalTransport.swift" \
  "$ROOT_DIR/macos/Sources/VpnTunnel.swift" \
  "$ROOT_DIR/macos/Sources/GroupEngine.swift" \
  "$ROOT_DIR/macos/Sources/Updater.swift" \
  "$ROOT_DIR/macos/Sources/DevUpdater.swift" \
  "$ROOT_DIR/macos/Sources/NativeHudToast.swift" \
  "$ROOT_DIR/macos/Sources/RelayService.swift" \
  "$ROOT_DIR/macos/Sources/UsageTracker.swift" \
  "$ROOT_DIR/macos/Sources/SkillArchive.swift" \
  "$ROOT_DIR/macos/Sources/AppController.swift" \
  "$ROOT_DIR/macos/Sources/main.swift" \
  -o "$MACOS_DIR/MuseSwitcher"

echo "[4/4] Assembling ${APP_NAME}.app bundle..."
cp "$ROOT_DIR/macos/Info.plist" "$CONTENTS/Info.plist"
if [ "${SWITCHSHELF_DEV:-0}" = "1" ]; then
  /usr/libexec/PlistBuddy -c "Set :CFBundleIdentifier com.fallahibagaskara.switchshelf.dev" "$CONTENTS/Info.plist"
  /usr/libexec/PlistBuddy -c "Set :CFBundleDisplayName SwitchShelf Dev" "$CONTENTS/Info.plist"
  /usr/libexec/PlistBuddy -c "Set :CFBundleName SwitchShelf Dev" "$CONTENTS/Info.plist"
  if [ -n "${SWITCHSHELF_DEV_BUILD:-}" ]; then
    [[ "$SWITCHSHELF_DEV_BUILD" =~ ^[1-9][0-9]{3,}$ ]] || { echo "Invalid Dev build number"; exit 1; }
    /usr/libexec/PlistBuddy -c "Set :CFBundleVersion $SWITCHSHELF_DEV_BUILD" "$CONTENTS/Info.plist"
  fi
fi
if [ "${SWITCHSHELF_DEV:-0}" = "1" ]; then
  # Embedded WireGuard, development builds only. Without it the VPN panel is hidden.
  command -v go >/dev/null || { echo "Go 1.26 or newer is required for the Dev VPN helper" >&2; exit 1; }
  case "$ARCH" in x86_64) GO_ARCH=amd64 ;; *) GO_ARCH=arm64 ;; esac
  (
    cd "$ROOT_DIR/macos/vpn-helper"
    export CGO_ENABLED=0 GOOS=darwin GOARCH="$GO_ARCH"
    go build -mod=readonly -trimpath -ldflags="-s -w" -o "$MACOS_DIR/vpn-helper" .
    # The licences of the bundled modules require their notices to ship too.
    go list -deps -f '{{with .Module}}{{if not .Main}}{{.Path}} {{.Version}}|{{.Dir}}{{end}}{{end}}' . | sort -u |
      while IFS='|' read -r module dir; do
        printf '\n===== %s =====\n' "$module"
        found=0
        for notice in "$dir"/LICENSE* "$dir"/COPYING* "$dir"/NOTICE*; do
          if [ -f "$notice" ]; then cat "$notice"; found=1; fi
        done
        [ "$found" = 1 ] || { echo "No licence file for $module" >&2; exit 1; }
      done > "$RES_DIR/vpn-helper-licenses.txt"
  )
fi
cp "$ROOT_DIR/icons/AppIcon.icns" "$RES_DIR/AppIcon.icns"
cp "$ROOT_DIR/icons/trayTemplate.png" "$RES_DIR/trayTemplate.png"
cp "$ROOT_DIR/icons/trayTemplate@2x.png" "$RES_DIR/trayTemplate@2x.png"
cp -R "$ROOT_DIR/dist-renderer/." "$RES_DIR/ui/"
cp -R "$ROOT_DIR/dist-mobile/." "$RES_DIR/mobile/"

codesign --force --deep --sign - "$APP_DIR" >/dev/null

APP_SIZE="$(du -sh "$APP_DIR" | awk '{print $1}')"
echo "Done: $APP_DIR ($APP_SIZE)"
