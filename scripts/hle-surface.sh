#!/usr/bin/env bash
# Lista a superfície de ABI que o Minecraft 1.2.8 realmente exige do container.
#
# Os dois .so do jogo são a única fonte de verdade sobre o que precisa existir
# para rodar o binário completo: tudo o que eles chamam de fora está em DT_NEEDED
# ou em símbolos indefinidos. Este script extrai essa lista e classifica cada
# símbolo em quem o resolve:
#
#   hle      -> o registry do container (runtime/src/hle/*.cpp)
#   fmod     -> o próprio libfmod.so, entre os dois .so do jogo
#   sysroot  -> a bionic embutida (runtime/sysroot), libc/libm/libc++/compiler-rt
#
# Uso:
#   ./scripts/hle-surface.sh            # resumo
#   ./scripts/hle-surface.sh --hle      # só a lista que o HLE tem que servir
#   ./scripts/hle-surface.sh --unused   # handlers do HLE que o jogo nunca chama
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
apk="$root/mc128/app/src/main/assets/minecraft.apk"
hle="$root/mc128/runtime/src/hle"
ndk="${ANDROID_NDK_HOME:-$HOME/android-ndk-r29}"
readelf="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"

if [ ! -x "$readelf" ]; then
    echo "llvm-readelf não encontrado em $readelf (defina ANDROID_NDK_HOME)" >&2
    exit 1
fi
if [ ! -f "$apk" ]; then
    echo "minecraft.apk não existe em $apk" >&2
    exit 1
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
unzip -o -q "$apk" 'lib/armeabi-v7a/*.so' -d "$work"

undefined() {
    "$readelf" --dyn-syms -W "$1" | awk '$7 == "UND" && $8 != "" { print $8 }' |
        sed 's/@.*//' | sort -u
}

defined() {
    "$readelf" --dyn-syms -W "$1" | awk '$7 != "UND" && $8 != "" { print $8 }' |
        sed 's/@.*//' | sort -u
}

mkdir -p "$work/lists"
for so in "$work"/lib/armeabi-v7a/*.so; do
    undefined "$so" > "$work/lists/undef-$(basename "$so").txt"
    defined "$so" > "$work/lists/def-$(basename "$so").txt"
done

cat "$work"/lists/undef-*.txt | sort -u > "$work/all.txt"
grep -rhoE 'registry\.Add\("[^"]+"' "$hle"/*.cpp | sed 's/.*Add("//' | tr -d '"' |
    sort -u > "$work/registry.txt"
# O GLES e o EGL não aparecem na tabela de símbolos do jogo: ele os pega por
# eglGetProcAddress, por nome, em tempo de execução. Tudo que o guest_gles.cpp
# registra é alcançável assim, então esse conjunto nunca conta como morto.
grep -rhoE 'registry\.Add\("[^"]+"' "$hle"/guest_gles.cpp | sed 's/.*Add("//' | tr -d '"' |
    sort -u > "$work/gles.txt"
# O que o próprio jogo resolve: o libfmod exporta a API C++ que o minecraftpe chama.
cat "$work"/lists/def-*.txt | sort -u > "$work/guestdefs.txt"

comm -23 "$work/all.txt" "$work/guestdefs.txt" | comm -12 - "$work/registry.txt" > "$work/hle.txt"
comm -13 "$work/all.txt" "$work/registry.txt" | comm -23 - "$work/gles.txt" > "$work/unused.txt"
comm -23 "$work/all.txt" "$work/guestdefs.txt" | comm -23 - "$work/registry.txt" > "$work/sysroot.txt"

case "${1:-}" in
    --hle) cat "$work/hle.txt" ;;
    --unused) cat "$work/unused.txt" ;;
    *)
        printf 'imports dos .so do jogo : %s\n' "$(wc -l < "$work/all.txt")"
        printf 'servidos pelo HLE        : %s\n' "$(wc -l < "$work/hle.txt")"
        printf 'resolvidos no sysroot    : %s\n' "$(wc -l < "$work/sysroot.txt")"
        printf 'resolvidos entre os .so  : %s\n' \
            "$(comm -12 "$work/all.txt" "$work/guestdefs.txt" | wc -l)"
        printf 'GLES/EGL por proc-address: %s\n' "$(wc -l < "$work/gles.txt")"
        printf 'handlers no HLE          : %s\n' "$(wc -l < "$work/registry.txt")"
        printf 'handlers sem referência  : %s\n' "$(wc -l < "$work/unused.txt")"
        ;;
esac
