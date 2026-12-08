#!/usr/bin/env python3
"""Gera hooks.json a partir do libminecraftpe.so, sem Ghidra.

O APK 1.2.8 (armeabi-v7a) traz 69 mil funcoes com nome no .dynsym -- a analise
de simbolos que normalmente seria feita no Ghidra ja esta no binario. Este script
le o ELF com readelf, filtra os nomes que interessam ao cliente e escreve o mapa
no formato que o runtime carrega (ver docs/HOOKS.md).

Uso:
  export_from_elf.py <libminecraftpe.so> <saida.json> <versao> [padroes...]

Os padroes sao pedacos do nome mangled (sem o prefixo _ZN), como "6Entity" ou
"12LocalPlayer".
"""
import json
import re
import subprocess
import sys

DEFAULT = [
    "6Entity", "6Player", "11LocalPlayer", "12ServerPlayer", "5Actor",
    "3Mob", "5Level", "11BlockSource", "12ClientInstance", "10ScreenContext",
    "3Hud", "24MinecraftUIRenderContext", "13LevelRenderer", "10RenderChunk",
    "6Chunk", "10Inventory", "4Item", "6Camera", "9GameMode", "7Options",
    "11GuiData", "6Screen", "8UIControl", "4Font",
]


def symbols(path):
    out = subprocess.check_output(["readelf", "-sW", path], text=True)
    for line in out.splitlines():
        parts = line.split()
        # Num: Valor Tam Tipo Lig Ndx Nome
        if len(parts) < 8 or parts[3] != "FUNC" or parts[6] == "UND":
            continue
        name = parts[7]
        if not name.startswith("_ZN"):
            continue
        yield int(parts[1], 16), name


def main():
    if len(sys.argv) < 4:
        print(__doc__)
        return 1
    source, target, version = sys.argv[1], sys.argv[2], sys.argv[3]
    patterns = sys.argv[4:] or DEFAULT
    hooks = {}
    for address, name in symbols(source):
        if any(pattern in name for pattern in patterns):
            hooks[name] = "0x%x" % address
    document = {
        "module": "libminecraftpe.so",
        "version": version,
        "hooks": dict(sorted(hooks.items())),
    }
    with open(target, "w") as handle:
        json.dump(document, handle, indent=1)
    print("%d simbolos em %s (de %d padroes)" % (len(hooks), target, len(patterns)))
    return 0


sys.exit(main())
