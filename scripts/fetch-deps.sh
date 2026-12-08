#!/usr/bin/env bash
# Busca as dependências que não vivem neste repositório.
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
mc="$root/mc128"
ref="${DEPS_REF:-}"

# As nossas mudanças nas dependências vivem em scripts/patches/<dependência>/*.patch,
# nunca na árvore de trabalho: third_party/ é ignorado pelo git, então uma edição
# feita ali some no próximo clone e ninguém descobre até o build quebrar. O script
# aplica os patches depois de buscar e os desfaz antes de atualizar -- o checkout
# não gosta de árvore suja, e um patch aplicado sobre outro commit é exatamente o
# conflito que se quer ver na hora.
apply_patches() {
    local dir="$1" mode="${2:-}"
    local set="$root/scripts/patches/$(basename "$dir")"
    [ -d "$set" ] || return 0
    local patch
    for patch in "$set"/*.patch; do
        [ -e "$patch" ] || continue
        local name
        name="$(basename "$patch")"
        if [ "$mode" = "--reverse" ]; then
            if git -C "$dir" apply --reverse --check "$patch" 2>/dev/null; then
                echo "   desfazendo $name"
                git -C "$dir" apply --reverse "$patch"
            elif git -C "$dir" apply --check "$patch" 2>/dev/null; then
                : # já estava no estado limpo
            else
                echo "erro: $name não desfaz em $(basename "$dir")" >&2
                exit 1
            fi
            continue
        fi
        if git -C "$dir" apply --check --reverse "$patch" 2>/dev/null; then
            echo "   $name já aplicado"
        elif git -C "$dir" apply --check "$patch" 2>/dev/null; then
            echo "   aplicando $name"
            git -C "$dir" apply "$patch"
        else
            echo "erro: $name não aplica em $(basename "$dir") (commit novo na dependência?)" >&2
            exit 1
        fi
    done
}

fetch() {
    local url="$1" path="$2"
    if [ -d "$path/.git" ]; then
        echo "== $(basename "$path") já existe, atualizando"
        apply_patches "$path" --reverse
        git -C "$path" fetch --depth 1 origin ${ref:+"$ref"} && git -C "$path" checkout --detach FETCH_HEAD
        apply_patches "$path"
        return
    fi
    echo "== $(basename "$path") <- $url"
    rm -rf "$path"
    if [ -n "$ref" ]; then
        git clone --depth 1 --branch "$ref" "$url" "$path"
    else
        git clone --depth 1 "$url" "$path"
    fi
    apply_patches "$path"
}

fetch https://github.com/dima-xd/dynarmic.git      "$mc/third_party/dynarmic"
fetch https://github.com/Vita3K/ext-boost.git      "$mc/third_party/boost"
fetch https://github.com/wolfpld/tracy.git         "$mc/third_party/tracy"
fetch https://github.com/dima-xd/bionic-sysroot.git "$mc/runtime/sysroot"

echo "Dependências prontas. Próximo passo: ./scripts/build.sh"
count="$(find "$root/scripts/patches" -name '*.patch' 2>/dev/null | wc -l)"
echo "Patches aplicados: $count arquivo(s)"
