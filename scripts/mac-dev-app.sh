#!/usr/bin/env bash
# Sign the debug .app (target/debug/bundle/macos/my-domain.app, from
# `npx tauri build --debug --bundles app`) and open it, macOS-style.
#
# Signed with the same certificate every time ("my-domain Dev Signing", a
# self-signed one in the login keychain): macOS keys Notifications, Screen
# Recording, Accessibility and the rest to the app's designated requirement,
# which is then the bundle id plus that certificate, so the permissions you
# granted survive rebuilds. An ad-hoc signature (`-s -`) is a new identity
# each build, and they're asked for again.
#
# No hardened runtime: the debug build loads Homebrew's OpenSSL, which
# library validation would refuse.
#
# Usage: scripts/mac-dev-app.sh [--no-open]
set -euo pipefail

IDENTITY="my-domain Dev Signing"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/target/debug/bundle/macos/my-domain.app"

[ -d "$APP" ] || { echo "No $APP: run npx tauri build --debug --bundles app in apps/desktop first" >&2; exit 1; }
if ! security find-identity -p codesigning | grep -q "\"$IDENTITY\""; then
  echo "No \"$IDENTITY\" certificate in the keychain (see ~/Documents/Work/secrets/README.md, my-domain)" >&2
  exit 1
fi

rm -f "$APP.tar.gz"
codesign --force --deep -s "$IDENTITY" --identifier com.landiscover.app "$APP"
codesign -v "$APP"

if [ "${1:-}" != "--no-open" ]; then
  pkill -x my-domain 2>/dev/null && sleep 2 || true
  # Through LaunchServices: notifications need it.
  open "$APP"
fi
