#!/usr/bin/env bash
# Instala o APK em um aparelho conectado e abre com log ligado.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
apk="${1:-$root/mc128/app/build/outputs/apk/debug/app-debug.apk}"
pkg="com.mojang.minecraftpe64bits"

if [ ! -f "$apk" ]; then
    echo "APK não encontrado: $apk" >&2
    echo "Rode ./scripts/build.sh antes." >&2
    exit 1
fi

adb wait-for-device
adb install -r -t "$apk"
adb shell setprop debug.armbat.log info || true
adb shell am force-stop "$pkg" || true
adb shell am start -n "$pkg/dev.armbat.MainActivity"

echo
echo "Log do container: adb logcat -s Armbat"
echo "Log em arquivo:   adb shell tail -f /sdcard/armbat/logs/current.log"
