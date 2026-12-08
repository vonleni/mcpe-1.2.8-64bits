# Hooks no jogo: mapa de símbolos primeiro

O container interpõe **imports** (tudo que o jogo pede ao sistema passa pelo
HLE). Chamar `Player::getHealth` ou ler o HUD do próprio jogo é outro problema:
são funções internas do `libminecraftpe.so`, que é stripped.

## O contrato

`imagem + deslocamento`, amarrado a uma versão. O arquivo `hooks.json`:

```json
{
  "module": "libminecraftpe.so",
  "version": "1.2.8.0",
  "hooks": {
    "Player::getHealth": "0x123456"
  }
}
```

O container carrega o mapa (`GuestNatives.loadHooks(path, versao)`), confere a
versão contra o arquivo instalado e responde endereço por nome. Versão diferente
não carrega nada — melhor um mod a menos do que um salto para o meio de uma
instrução.

## Gerar o mapa (Ghidra)

1. Importe `libminecraftpe.so` no Ghidra (versão do APK que está instalado) e
   deixe a análise automática rodar.
2. Rode o exportador:

```
analyzeHeadless /tmp/ghidra-proj mcpe \
  -import libminecraftpe.so \
  -postScript tools/ghidra/export_symbols.py /tmp/hooks.json 1.2.8.0
```

Sem padrões ele exporta tudo que casa com Player, Entity, Level, Hud, Mob,
Inventory, Item, Camera, World, Screen, Gui, ScreenContext, Options, Recipe,
Block, Chunk, Actor e Render. Com padrões no fim do comando, só o que interessa.

O que não tiver nome não entra no mapa: nome inventado vira hook no lugar errado.

## Próximo passo do runtime

O mapa já resolve endereço. Falta o **detour**: salvar as duas primeiras
instruções ARM do alvo, escrever `ldr pc, [pc, #-4]` + literal com o endereço do
handler e pular de volta pelo trampolim. Isso precisa de escrita na imagem (que
o loader do guest mapeou) e de `__builtin___clear_cache`; entra junto com o
primeiro mod que dependa de estado do jogo (armour/potion, cooldown, waypoints).
