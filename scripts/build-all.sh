#!/usr/bin/env bash
# Builds both macOS and Android apps into the dist/ directory.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MAC_VERSION=${MAC_VERSION:-$(cat "$ROOT_DIR/macos/VERSION" 2>/dev/null || echo "0.0.0")}
MAC_BUILD_NUMBER=${MAC_BUILD_NUMBER:-$(git -C "$ROOT_DIR" rev-list --count HEAD)}
GIT_HASH=$(git -C "$ROOT_DIR" rev-parse --short HEAD 2>/dev/null || echo "unknown")
DIST_DIR="$ROOT_DIR/dist"
MAC_PROJECT_DIR="$ROOT_DIR/macos/ClipRelayMac"
ANDROID_PROJECT_DIR="$ROOT_DIR/android"

# EdDSA public key for Sparkle update signature verification.
# This is the verification (public) key — safe to commit. Override via SPARKLE_PUBLIC_KEY env var if needed.
SPARKLE_PUBLIC_KEY="${SPARKLE_PUBLIC_KEY:-MvvTVBZwmJX4xjRViW6SBISRMDdzdVkVdO5KVB/7z8I=}"
SPARKLE_PLIST_KEYS="<key>SUPublicEDKey</key>
    <string>${SPARKLE_PUBLIC_KEY}</string>"

BUILD_MAC=true
BUILD_ANDROID=true
ANDROID_RELEASE=false
MAC_CONFIGURATION=release

usage() {
  cat <<'EOF'
Usage: ./scripts/build-all.sh [options]

Builds the macOS app bundle and Android app artifacts.

Options:
  --mac-only       Build only macOS app
  --android-only   Build only Android artifacts
  --release        Build Android release AAB/APK instead of debug APK
  --debug          Build the macOS app in debug configuration (enables the
                   smoke-test CLI used by scripts/hardware-smoke-test.sh)
  -h, --help       Show this help message
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mac-only)
      BUILD_ANDROID=false
      shift
      ;;
    --android-only)
      BUILD_MAC=false
      shift
      ;;
    --release)
      ANDROID_RELEASE=true
      shift
      ;;
    --debug)
      MAC_CONFIGURATION=debug
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage
      exit 1
      ;;
  esac
done

if [[ "$BUILD_MAC" == false && "$BUILD_ANDROID" == false ]]; then
  echo "Nothing to build. Pick at least one target." >&2
  exit 1
fi

mkdir -p "$DIST_DIR"

build_mac() {
  if ! command -v swift >/dev/null 2>&1; then
    echo "swift not found. Install Xcode command-line tools first." >&2
    exit 1
  fi

  echo "==> Building macOS app"
  swift build --configuration "$MAC_CONFIGURATION" --package-path "$MAC_PROJECT_DIR"

  local binary_path="$MAC_PROJECT_DIR/.build/$MAC_CONFIGURATION/ClipRelay"
  if [[ ! -x "$binary_path" ]]; then
    if [[ -x "$MAC_PROJECT_DIR/.build/arm64-apple-macosx/$MAC_CONFIGURATION/ClipRelay" ]]; then
      binary_path="$MAC_PROJECT_DIR/.build/arm64-apple-macosx/$MAC_CONFIGURATION/ClipRelay"
    elif [[ -x "$MAC_PROJECT_DIR/.build/x86_64-apple-macosx/$MAC_CONFIGURATION/ClipRelay" ]]; then
      binary_path="$MAC_PROJECT_DIR/.build/x86_64-apple-macosx/$MAC_CONFIGURATION/ClipRelay"
    else
      echo "Could not locate built macOS binary." >&2
      exit 1
    fi
  fi

  local app_dir="$DIST_DIR/ClipRelay.app"
  rm -rf "$app_dir"
  mkdir -p "$app_dir/Contents/MacOS" "$app_dir/Contents/Resources"

  cp "$binary_path" "$app_dir/Contents/MacOS/ClipRelay"

  # Copy Sparkle.framework into Frameworks/
  local sparkle_fw
  sparkle_fw=$(dirname "$binary_path")/Sparkle.framework
  if [[ -d "$sparkle_fw" ]]; then
    mkdir -p "$app_dir/Contents/Frameworks"
    cp -a "$sparkle_fw" "$app_dir/Contents/Frameworks/Sparkle.framework"
    install_name_tool -add_rpath @executable_path/../Frameworks "$app_dir/Contents/MacOS/ClipRelay"
    echo "Copying Sparkle.framework"
  else
    echo "Error: Sparkle.framework not found at $sparkle_fw" >&2
    exit 1
  fi

  # ── Share extension (Finder/App "Share" menu → Send to Android) ──
  build_share_extension "$app_dir" "$binary_path"

  # Copy app icon and menu bar icon into Resources
  local resources_src="$MAC_PROJECT_DIR/Resources"
  if [[ -f "$resources_src/AppIcon.icns" ]]; then
    cp "$resources_src/AppIcon.icns" "$app_dir/Contents/Resources/AppIcon.icns"
  fi
  for img in StatusBarIcon.png StatusBarIcon@2x.png; do
    if [[ -f "$resources_src/$img" ]]; then
      cp "$resources_src/$img" "$app_dir/Contents/Resources/$img"
    fi
  done

  cat > "$app_dir/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key>
  <string>ClipRelay</string>
  <key>CFBundleDisplayName</key>
  <string>ClipRelay</string>
  <key>CFBundleIdentifier</key>
  <string>org.cliprelay.mac</string>
  <key>CFBundleExecutable</key>
  <string>ClipRelay</string>
  <key>CFBundlePackageType</key>
  <string>APPL</string>
  <key>CFBundleIconFile</key>
  <string>AppIcon</string>
  <key>CFBundleShortVersionString</key>
  <string>${MAC_VERSION} (${GIT_HASH})</string>
  <key>CFBundleVersion</key>
  <string>${MAC_BUILD_NUMBER}</string>
  <key>ClipRelayGitHash</key>
  <string>${GIT_HASH}</string>
  <key>NSLocalNetworkUsageDescription</key>
  <string>ClipRelay sends files and images directly to your paired phone over your local Wi-Fi network.</string>
  <key>NSBluetoothAlwaysUsageDescription</key>
  <string>ClipRelay uses Bluetooth Low Energy to discover and sync clipboard text with your paired Android devices.</string>
  <key>LSUIElement</key>
  <true/>
  <key>LSMinimumSystemVersion</key>
  <string>13.0</string>
  <key>CFBundleURLTypes</key>
  <array>
    <dict>
      <key>CFBundleURLName</key>
      <string>org.cliprelay.mac.send</string>
      <key>CFBundleURLSchemes</key>
      <array>
        <string>cliprelay</string>
      </array>
    </dict>
  </array>
  <key>NSServices</key>
  <array>
    <dict>
      <key>NSMenuItem</key>
      <dict>
        <key>default</key>
        <string>Send to Android with ClipRelay</string>
      </dict>
      <key>NSMessage</key>
      <string>sendFilesToAndroid</string>
      <key>NSPortName</key>
      <string>ClipRelay</string>
      <key>NSRequiredContext</key>
      <dict/>
      <key>NSSendTypes</key>
      <array>
        <string>public.file-url</string>
      </array>
      <key>NSSendFileTypes</key>
      <array>
        <string>public.item</string>
      </array>
    </dict>
  </array>
  <key>SUFeedURL</key>
  <string>https://updates.cliprelay.org/appcast.xml</string>
  <key>SUScheduledCheckInterval</key>
  <integer>7200</integer>
  ${SPARKLE_PLIST_KEYS}
</dict>
</plist>
PLIST

  # ── Sign with entitlements + hardened runtime ──
  # Inside-out: Sparkle (deep, so its nested helpers get our identity — otherwise
  # hardened runtime refuses to load it with "different Team IDs"), then the share
  # extension with its own sandbox entitlements, then the app itself (no --deep, which
  # would strip the extension's entitlements).
  local entitlements_path="$ROOT_DIR/macos/ClipRelayMac/Resources/ClipRelay.entitlements"
  local share_entitlements="$ROOT_DIR/macos/ClipRelayShare/ClipRelayShare.entitlements"
  local dev_id="Developer ID Application: Christian Theilemann (B66YFKPUA8)"
  local sign_id="-"
  local sign_flags=(--force --options runtime)
  if security find-identity -v -p codesigning 2>/dev/null | grep -q "$dev_id"; then
    echo "Signing with Developer ID + hardened runtime..."
    sign_id="$dev_id"
    sign_flags+=(--timestamp)
  else
    echo "Developer ID not found, signing ad-hoc with hardened runtime..."
  fi
  codesign "${sign_flags[@]}" --deep --sign "$sign_id" "$app_dir/Contents/Frameworks/Sparkle.framework"
  if [[ -d "$app_dir/Contents/PlugIns/ClipRelayShare.appex" ]]; then
    codesign "${sign_flags[@]}" --sign "$sign_id" \
        --entitlements "$share_entitlements" \
        "$app_dir/Contents/PlugIns/ClipRelayShare.appex"
  fi
  codesign "${sign_flags[@]}" --sign "$sign_id" \
      --entitlements "$entitlements_path" \
      "$app_dir"
  echo "Code signing complete."

  echo "macOS app bundle created: $app_dir"
}

build_share_extension() {
  local app_dir="$1"
  local main_binary="$2"
  local src_dir="$ROOT_DIR/macos/ClipRelayShare"
  local appex="$app_dir/Contents/PlugIns/ClipRelayShare.appex"
  # Match the main binary's architecture(s)
  local archs
  archs=$(lipo -archs "$main_binary")
  mkdir -p "$appex/Contents/MacOS"
  local slices=()
  for arch in $archs; do
    local out="$DIST_DIR/.share-$arch"
    swiftc -O -module-name ClipRelayShare -parse-as-library -application-extension \
      -target "$arch-apple-macos13.0" \
      -sdk "$(xcrun --sdk macosx --show-sdk-path)" \
      -framework Cocoa \
      -Xlinker -e -Xlinker _NSExtensionMain \
      "$src_dir/ShareViewController.swift" -o "$out"
    slices+=("$out")
  done
  lipo -create "${slices[@]}" -output "$appex/Contents/MacOS/ClipRelayShare"
  rm -f "${slices[@]}"

  cat > "$appex/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key>
  <string>ClipRelayShare</string>
  <key>CFBundleDisplayName</key>
  <string>Send to Android</string>
  <key>CFBundleIdentifier</key>
  <string>org.cliprelay.mac.share</string>
  <key>CFBundleExecutable</key>
  <string>ClipRelayShare</string>
  <key>CFBundlePackageType</key>
  <string>XPC!</string>
  <key>CFBundleShortVersionString</key>
  <string>${MAC_VERSION}</string>
  <key>CFBundleVersion</key>
  <string>${MAC_BUILD_NUMBER}</string>
  <key>LSMinimumSystemVersion</key>
  <string>13.0</string>
  <key>NSExtension</key>
  <dict>
    <key>NSExtensionPointIdentifier</key>
    <string>com.apple.share-services</string>
    <key>NSExtensionPrincipalClass</key>
    <string>ShareViewController</string>
    <key>NSExtensionAttributes</key>
    <dict>
      <key>NSExtensionActivationRule</key>
      <string>SUBQUERY(extensionItems, \$item, SUBQUERY(\$item.attachments, \$att, ANY \$att.registeredTypeIdentifiers UTI-CONFORMS-TO "public.file-url").@count >= 1).@count >= 1</string>
    </dict>
  </dict>
</dict>
</plist>
PLIST
  echo "Share extension built: $appex"
}

build_android() {
  if [[ ! -x "$ANDROID_PROJECT_DIR/gradlew" ]]; then
    echo "Gradle wrapper missing at android/gradlew" >&2
    exit 1
  fi

  if ! command -v java >/dev/null 2>&1; then
    echo "java not found. Install JDK 17+ first." >&2
    exit 1
  fi

  if [[ "$ANDROID_RELEASE" == true ]]; then
    echo "==> Building Android release AAB/APK"
    (
      cd "$ANDROID_PROJECT_DIR"
      ./gradlew clean bundleRelease assembleRelease
    )

    local aab_path="$ANDROID_PROJECT_DIR/app/build/outputs/bundle/release/app-release.aab"
    local release_apk_path="$ANDROID_PROJECT_DIR/app/build/outputs/apk/release/app-release.apk"

    if [[ ! -f "$aab_path" ]]; then
      echo "AAB not found at $aab_path" >&2
      exit 1
    fi

    if [[ ! -f "$release_apk_path" ]]; then
      echo "Release APK not found at $release_apk_path" >&2
      exit 1
    fi

    cp "$aab_path" "$DIST_DIR/cliprelay-release.aab"
    cp "$release_apk_path" "$DIST_DIR/cliprelay-release.apk"
    echo "Android release AAB copied to: $DIST_DIR/cliprelay-release.aab"
    echo "Android release APK copied to: $DIST_DIR/cliprelay-release.apk"
  else
    echo "==> Building Android debug APK"
    (
      cd "$ANDROID_PROJECT_DIR"
      ./gradlew assembleDebug
    )

    local apk_path="$ANDROID_PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
    if [[ ! -f "$apk_path" ]]; then
      echo "APK not found at $apk_path" >&2
      exit 1
    fi

    cp "$apk_path" "$DIST_DIR/cliprelay-debug.apk"
    echo "Android APK copied to: $DIST_DIR/cliprelay-debug.apk"
  fi
}

if [[ "$BUILD_MAC" == true ]]; then
  build_mac
fi

if [[ "$BUILD_ANDROID" == true ]]; then
  build_android
fi

echo "==> Build complete"
