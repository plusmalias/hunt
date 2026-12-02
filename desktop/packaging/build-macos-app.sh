#!/usr/bin/env bash
set -euo pipefail

# Builds a true standalone native macOS application bundle (`Hunt Desktop.app`):
#   - Compiles native Swift/AppKit WKWebView window binary (`HuntDesktop`) — ZERO browser tabs, ZERO localhost bar!
#   - Generates crisp AppIcon.icns via CoreGraphics + iconutil
#   - Embeds the Gradle `:desktop:installDist` Kotlin RF/ADS-B/BLE/SQLite engine privately inside the bundle
#   - Ad-hoc signs the bundle cleanly for local execution
#
# Usage: ./desktop/packaging/build-macos-app.sh [output_dir]
#   Default output: desktop/build/Hunt Desktop.app

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
DIST_DIR="$REPO_ROOT/desktop/build/install/hunt-desktop"
OUT_ROOT="${1:-$REPO_ROOT/desktop/build}"
APP_DIR="$OUT_ROOT/Hunt Desktop.app"
SWIFT_SRC="$SCRIPT_DIR/macos/HuntDesktopApp.swift"
ICON_SRC="$SCRIPT_DIR/macos/gen-icon.swift"

if [[ ! -d "$DIST_DIR/lib" ]]; then
  echo "Error: $DIST_DIR not found. Run ':desktop:installDist' first." >&2
  exit 1
fi

# Stage into a clean temp bundle first (strips macOS Finder extended attributes & stale _CodeSignature)
STAGE_DIR="$(mktemp -d /tmp/hunt-app-stage.XXXXXX)"
STAGE_APP="$STAGE_DIR/Hunt Desktop.app"
mkdir -p "$STAGE_APP/Contents/MacOS" "$STAGE_APP/Contents/Resources/app"
cp -RX "$DIST_DIR/bin" "$STAGE_APP/Contents/Resources/app/"
cp -RX "$DIST_DIR/lib" "$STAGE_APP/Contents/Resources/app/"

# 1. Compile the native macOS Swift/AppKit + WKWebView + CoreLocation standalone window executable
echo "Compiling native macOS window binary (Swift + AppKit + WKWebView + CoreLocation)…"
swiftc -O -parse-as-library \
  -framework AppKit -framework WebKit -framework Foundation -framework CoreLocation \
  "$SWIFT_SRC" -o "$STAGE_APP/Contents/MacOS/HuntDesktop"

# 2. Generate crisp AppIcon.icns using built-in CoreGraphics + iconutil
TMP_ICON_DIR="$(mktemp -d /tmp/hunt-icon.XXXXXX)"
ICONSET="$TMP_ICON_DIR/AppIcon.iconset"
swiftc -framework AppKit -framework CoreGraphics "$ICON_SRC" -o "$TMP_ICON_DIR/gen-icon"
"$TMP_ICON_DIR/gen-icon" "$ICONSET"
iconutil -c icns "$ICONSET" -o "$STAGE_APP/Contents/Resources/AppIcon.icns"

# 3. Write Info.plist pointing to the native Mach-O binary & icon
cat > "$STAGE_APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key>
  <string>Hunt Desktop</string>
  <key>CFBundleDisplayName</key>
  <string>Hunt Desktop</string>
  <key>CFBundleIdentifier</key>
  <string>com.hunt.desktop</string>
  <key>CFBundleVersion</key>
  <string>1.0.0</string>
  <key>CFBundleShortVersionString</key>
  <string>1.0.0</string>
  <key>CFBundleExecutable</key>
  <string>HuntDesktop</string>
  <key>CFBundleIconFile</key>
  <string>AppIcon</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>LSMinimumSystemVersion</key>
  <string>12.0</string>
  <key>NSHighResolutionCapable</key>
  <true/>
  <key>NSLocationUsageDescription</key>
  <string>Hunt Desktop uses your location only locally on-device to center the Capture Map and anchor Local CPR 1090 MHz ADS-B aircraft positions.</string>
  <key>NSLocationWhenInUseUsageDescription</key>
  <string>Hunt Desktop uses your location only locally on-device to center the Capture Map and anchor Local CPR 1090 MHz ADS-B aircraft positions.</string>
  <key>NSAppTransportSecurity</key>
  <dict>
    <key>NSAllowsLocalNetworking</key>
    <true/>
  </dict>
</dict>
</plist>
PLIST

# Strip any extended attributes in staging, sign cleanly, then install atomically to target directory
xattr -cr "$STAGE_APP" 2>/dev/null || true
codesign --force --deep --sign - "$STAGE_APP"
mkdir -p "$OUT_ROOT"
if [[ -d "$APP_DIR" ]]; then
  ditto --norsrc "$STAGE_APP" "$APP_DIR"
  xattr -cr "$APP_DIR" 2>/dev/null || true
  codesign --force --deep --sign - "$APP_DIR"
else
  ditto --norsrc "$STAGE_APP" "$APP_DIR"
fi
touch "$APP_DIR"

echo "Built standalone native macOS app: $APP_DIR"
