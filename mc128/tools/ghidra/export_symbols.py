# /// script
# Exporta de um programa aberto no Ghidra os endereços das funções que interessam
# ao Lenix, no formato que o container lê (runtime/src/hle/game_hooks.cpp).
#
# Uso (Ghidra headless, com o libminecraftpe.so importado e analisado):
#   analyzeHeadless /tmp/ghidra-proj mcpe \
#     -import libminecraftpe.so \
#     -postScript export_symbols.py /tmp/hooks.json 1.2.8.0 [padrões...]
#
# Sem padrões, exporta todas as funções cujo nome bate com os assuntos do
# cliente: Player, Entity, Level, Hud, Mob, Inventory, Item, Camera, World,
# Packet, Screen, Gui, ScreenContext, Options, Recipe, Block, Chunk, Actor.
#
# O Ghidra 11 ainda entrega os nomes de símbolos de um binário stripped que veio
# com a tabela de imports (o do MCPE tem), então o mapa sai com Player::... nos
# endereços certos. O que não tiver nome não entra: um deslocamento adivinhado
# é pior que um hook faltando.
# ///

import json
import sys

from ghidra.program.model.symbol import SymbolType

DEFAULT_PATTERNS = [
    "Player", "Entity", "Level", "Hud", "Mob", "Inventory", "Item", "Camera",
    "World", "Packet", "Screen", "Gui", "ScreenContext", "Options", "Recipe",
    "Block", "Chunk", "Actor", "Render",
]


def main():
    args = getScriptArgs()
    if len(args) < 2:
        print("uso: export_symbols.py <saida.json> <versao> [padroes...]")
        return
    out_path, version = args[0], args[1]
    patterns = args[2:] or DEFAULT_PATTERNS

    image_base = currentProgram.getImageBase().getOffset()
    table = currentProgram.getFunctionManager()
    hooks = {}
    for function in table.getFunctions(True):
        symbol = function.getSymbol()
        if symbol is None or symbol.getSymbolType() != SymbolType.FUNCTION:
            continue
        name = function.getName()
        if not any(pattern.lower() in name.lower() for pattern in patterns):
            continue
        offset = function.getEntryPoint().getOffset() - image_base
        if offset <= 0:
            continue
        hooks[name] = "0x%x" % offset

    document = {
        "module": currentProgram.getName(),
        "version": version,
        "hooks": dict(sorted(hooks.items())),
    }
    with open(out_path, "w") as handle:
        json.dump(document, handle, indent=2)
    print("exportados %d símbolos para %s" % (len(hooks), out_path))


main()
