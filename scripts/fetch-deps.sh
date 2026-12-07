#!/usr/bin/env bash
# Busca as dependências que não vivem neste repositório.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mc="$root/mc128"
ref="${DEPS_REF:-}"

fetch() {
    local url="$1" path="$2"
    if [ -d "$path/.git" ]; then
        echo "== $(basename "$path") já existe, atualizando"
        git -C "$path" fetch --depth 1 origin ${ref:+"$ref"} && git -C "$path" checkout --detach FETCH_HEAD
        return
    fi
    echo "== $(basename "$path") <- $url"
    rm -rf "$path"
    if [ -n "$ref" ]; then
        git clone --depth 1 --branch "$ref" "$url" "$path"
    else
        git clone --depth 1 "$url" "$path"
    fi
}

fetch https://github.com/dima-xd/dynarmic.git      "$mc/third_party/dynarmic"
fetch https://github.com/Vita3K/ext-boost.git      "$mc/third_party/boost"
fetch https://github.com/wolfpld/tracy.git         "$mc/third_party/tracy"
fetch https://github.com/dima-xd/bionic-sysroot.git "$mc/runtime/sysroot"

echo
echo "Dependências prontas. Próximo passo: ./scripts/build.sh"
