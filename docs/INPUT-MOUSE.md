# Entrada: mouse, teclado e controle

Análise feita sobre o archive que o container executa, não sobre o código do
container: `minecraft-pe-1-2-8.apk`, membro `lib/armeabi-v7a/libminecraftpe.so`.

## Identidade do binário

- ELF32, ARM, EABI5, `ET_DYN`, *stripped* (só `.dynsym`, sem `.symtab`).
- `.text`: endereço virtual `0x00a59000`, deslocamento no arquivo `0x00a59000`
  — iguais, então os endereços de `nm -D` são também o offset no arquivo.
- `.bss`: `0x02b9b4f0`, sem bytes no arquivo (só endereço em memória).

## O caminho nativo (o mesmo do mcpelauncher)

O 1.2.8 **exporta** a entrada de mouse do próprio motor:

| Símbolo | Endereço |
| --- | --- |
| `Mouse::feed(char, char, short, short, short, short)` | `0x01688489` |
| `Mouse::feed(char, char, short, short)` | `0x0168845d` |
| `Mouse::feedRelative(char, char, short, short)` | `0x016884b9` |
| `Mouse::_instance` (BSS) | `0x02bc9f48` |
| `Mouse::next`, `getDX`, `getDY`, `getButtonState`, `reset` | `0x01688315`–`0x016883bd` |
| `AppPlatform::hideMousePointer` / `showMousePointer` | `0x0177b31b` / `0x0177b31d` |

O mcpelauncher no Linux usa exatamente esse ponto
(`mcpelauncher-client/src/symbols.cpp` e `window_callbacks.cpp`):

```cpp
// olhar (sem botão)
Mouse::feed(0, 0, 0, 0, (short)dx, (short)dy);
// botão
Mouse::feed((char)btn, (char)(press ? 1 : 0), (short)x, (short)y, 0, 0);
// roda
Mouse::feed(4, (char)scroll, 0, 0, (short)x, (short)y);
```

A ABI é `(char botão, char estado, short x, short y, short dx, short dy)`.
`x`/`y` são o cursor em pixels do jogo (menus) e `dx`/`dy` o olhar relativo.

Isto desmente a leitura anterior, feita só pelas importações
`AMotionEvent_*`: o motor não lê botão de mouse por evento Android, mas tem a
fila de mouse interna, e é ela que o modo teclado-e-mouse consome.

## O que o container faz

- `GuestNatives.feedMouse(botão, estado, x, y, dx, dy)` resolve
  `_ZN5Mouse4feedEccssss` pelo `dlsym` do linker bionic do guest (o
  `libminecraftpe.so` é mapeado pelo linker do próprio guest, não pelo
  `DynamicLoader`) e chama a função com `GuestContainer::RunOnGuestThread`.
- O caminho é o padrão; "Mouse como toque" na aba Entrada volta à conversão em
  toque, para comparar.
- Movimento vem da captura de ponteiro (`View.requestPointerCapture`): com o
  painel fechado o sistema entrega o delta mesmo sem botão apertado, e o
  cursor do sistema some. O painel solta a captura para os controles.
- Sensibilidade (1x–10x) e "Inverter Y" são aplicados antes do `feed`, com a
  fração de pixel acumulada (sem isso, delta menor que 1 px trava a mira).
- `dispatchGenericMotionEvent` intercepta hover, clique e roda antes da árvore
  de views, porque o `SurfaceView` do guest fica no topo da janela.

## Opções na aba Entrada

| Opção | O que faz |
| --- | --- |
| Mouse | liga/desliga a rota de mouse |
| Mouse como toque | desliga o feed nativo e converte em toque |
| Sensibilidade do mouse | escala o delta relativo (1x–10x) |
| Inverter Y | troca o sinal do delta vertical |
| Esconder cursor | esconde o ponteiro do sistema sobre o jogo |
| Toque sem buffer | entrega cada movimento de toque na hora |
| Teclado / Controle | rota de teclas e eixos de gamepad |

## Evidência de execução no aparelho

```
input: Mouse::feed at 0x25035489
input: pointer capture true
input: mouse action=2 source=0x2002 ... dx=21.0 dy=-5.0 handled=true
```

O primeiro número é o endereço resolvido (base `0x249ad000` + `0x01688489`);
`handled=true` é o `RunOnGuestThread` + `feed` concluindo.

## Limites e próximos passos

- A roda e o botão direito ainda usam o botão 0/4; falta mapear botão direito
  como uso e a roda para a barra rápida.
- O cursor do jogo nos menus depende de `x`/`y`; capturado, o centro da tela é
  o cursor natural.
- Ghidra 12.2 rodou sobre o binário (import + análise) e o `rea doctor` ainda
  recusa essa versão; o que está acima veio do `.dynsym`, das strings e do
  fonte do mcpelauncher, cruzados com o teste no `SM-A576B`.
