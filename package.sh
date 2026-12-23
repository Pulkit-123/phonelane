#!/usr/bin/env bash
# Builds PhoneLane-Mac.zip and PhoneLane-Windows.zip for a release.
# Usage: bash build.sh && bash package.sh [output-folder]
set -e
SRC="$(cd "$(dirname "$0")" && pwd)"
D="${1:-$SRC/build/dist}"
mkdir -p "$D"; D="$(cd "$D" && pwd)"
rm -rf "$D/work" "$D"/PhoneLane-*.zip
CORE="bug_report pacing control_script controller event_log phone_client phonelane platform_support qr_encode relay report_script request_fields state_store templates traffic_rules traffic_store updater watchdog web_theme"
for os in Mac Windows; do
  P="$D/work/PhoneLane-$os/PhoneLane"; mkdir -p "$P/mac" "$P/build"
  for m in $CORE; do cp "$SRC/mac/$m.py" "$P/mac/"; done
  cp "$SRC/build/phonelane.apk" "$P/build/"
  if [ $os = Mac ]; then
    cp "$SRC/mac/qr.swift" "$P/mac/"
    cat > "$P/PhoneLane.command" <<'S'
#!/bin/bash
cd "$(dirname "$0")" || exit 1
if ! python3 -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 9) else 1)' >/dev/null 2>&1; then
  echo "PhoneLane needs Python 3. Install it from https://www.python.org/downloads/ then double-click PhoneLane again."
  open https://www.python.org/downloads/
  read -r -p "Press Enter to close..."
  exit 1
fi
exec python3 mac/phonelane.py
S
    chmod +x "$P/PhoneLane.command"
    START="1. Unzip, then right-click PhoneLane.command and choose Open. If the Mac still blocks it, go to
   System Settings > Privacy & Security and click Open Anyway. Leave the Terminal window open."
  else
    awk '{printf "%s\r\n", $0}' <(tr -d '\r' < "$SRC/PhoneLane.bat") > "$P/PhoneLane.bat"
    START="1. Right-click the zip > Extract All, then double-click PhoneLane.bat. If Windows warns, click
   More info > Run anyway. Allow it on private networks if the firewall asks. Leave the window open."
  fi
  cat > "$P/READ ME FIRST.txt" <<R
PhoneLane ($os) - early test version

Sends Claude, and sites you tick, over an Android phone's mobile data. Everything else stays on Wi-Fi.
You need: an Android phone (Android 10 or newer) and this laptop on the SAME Wi-Fi. If you have an iPhone,
ask a friend with an Android phone to scan your QR code (it spends their mobile data; default 500 MB a day).

$START
2. A page opens in your browser. Open "Pairing QR & Controls" and scan the code with the Android phone camera.
3. First time only: download the app from that page, install it (allow installs from your browser), then scan
   the code again to pair.
4. Press Start in the app. The laptop page should say Connected.

To stop: press Quit on the page. It puts your settings back.
If your internet stops working after a crash or power cut: start PhoneLane once and press Quit.
R
  if [ $os = Windows ]; then
    cat >> "$P/READ ME FIRST.txt" <<R

This version has not been tested on Windows. If it does not work for you, use the previous release:
https://github.com/Pulkit-123/phonelane/releases/tag/v1.2.0
R
  fi
  (cd "$D/work/PhoneLane-$os" && zip -qr -X "$D/PhoneLane-$os.zip" PhoneLane -x '*__pycache__*')
done
