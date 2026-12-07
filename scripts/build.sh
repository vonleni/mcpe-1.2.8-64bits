#!/usr/bin/env bash
# Compila o APK debug do container com o Minecraft 1.2.8 empacotado.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mc="$root/mc128"

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$HOME/android-ndk-r29}"

if [ ! -d "$mc/third_party/dynarmic" ] || [ ! -d "$mc/runtime/sysroot" ]; then
    echo "Dependências ausentes. Rode ./scripts/fetch-deps.sh primeiro." >&2
    exit 1
fi

if [ ! -f "$mc/app/src/main/assets/minecraft.apk" ]; then
    echo "Aviso: app/src/main/assets/minecraft.apk não existe." >&2
    echo "        O app compila, mas não terá o jogo para executar." >&2
fi

cd "$mc"
./gradlew :app:assembleDebug --console=plain --max-workers="$(nproc)"

apk="$mc/app/build/outputs/apk/debug/app-debug.apk"
echo
echo "APK: $apk"
ls -lh "$apk"
