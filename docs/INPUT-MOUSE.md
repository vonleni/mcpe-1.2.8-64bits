# Entrada: mouse, teclado e controle

Análise feita sobre o archive que o container executa, não sobre o código do
container: `minecraft-pe-1-2-8.apk`, membro `lib/armeabi-v7a/libminecraftpe.so`.

## Resumo

O mouse é um mouse de verdade: um evento do Android vira uma chamada do
`Mouse::feed` do próprio motor, o mesmo ponto que o mcpelauncher usa no Linux.
Não há evento de toque, captura de ponteiro nem eixo relativo inventado no
caminho.

Duas coisas faziam o mouse parecer quebrado:

1. **O movimento não chegava ao motor.** O Kotlin só chamava `Mouse::feed` no
   clique e na roda; o movimento ia como evento de toque sintético. Um clique
   acertava o menu (que lê o cursor), o mundo não girava (que lê o delta).
2. **O motor começava em modo de toque.** O esquema de controle é escolhido uma
   vez, no início, a partir do tipo de plataforma; o Android se declara celular,
   que cai em toque. Em toque o motor continua enfileirando as direções do mouse
   com `InputMode::Mouse`, mas o mapeamento em vigor é o de toque e elas são
   descartadas — o cursor do menu anda, o mundo não gira.

## Identidade do binário

- ELF32, ARM, EABI5, `ET_DYN`, *stripped* (só `.dynsym`, sem `.symtab`).
- `.text`: endereço virtual e deslocamento no arquivo iguais (`0x00a59000`), então
  os endereços de `nm -D` são também o offset no arquivo.
- `.bss`: `0x02b9b4f0`, sem bytes no arquivo (só endereço em memória).

## O caminho nativo

| Símbolo | Endereço |
| --- | --- |
| `Mouse::feed(char, char, short, short, short, short)` | `0x01688489` |
| `Mouse::feed(char, char, short, short)` | `0x0168845d` |
| `Mouse::feedRelative(char, char, short, short)` | `0x016884b9` |
| `Mouse::_instance` (BSS) | `0x02bc9f48` |
| `Mouse::next`, `getDX`, `getDY`, `getButtonState`, `reset` | `0x01688315`–`0x016883bd` |
| `AppPlatform_android::getPlatformType` | `0x00c8c881` |
| `AppPlatform_android::getDefaultInputMode` | `0x00c8db6d` |
| `Keyboard::feed(int, int)` | `0x00c93739` |
| `Keyboard::_inputs` / `_states` | `0x02bc9720` / `0x02bc9744` |

A ABI é `(char botão, char estado, short x, short y, short dx, short dy)`.
`x`/`y` são o cursor em pixels do jogo (menus) e `dx`/`dy` o olhar relativo.
`MouseDevice::feed` guarda `x,y` em `+0` e `dx,dy` em `+4`.

Quem consome a fila é o `MouseMapper::tick` (`0x01688740`): botões 1..3 viram
`enqueueRawInput`, botão 4 é a roda, e sem botão com `dx|dy != 0` ele enfileira a
direção com `InputMode::Mouse`. Sem delta, enfileira a posição do ponteiro.

O mcpelauncher no Linux usa exatamente essa entrada
(`mcpelauncher-client/src/symbols.cpp`, `window_callbacks.cpp`):

```cpp
// olhar (sem botão)
Mouse::feed(0, 0, 0, 0, (short)dx, (short)dy);
// botão
Mouse::feed((char)btn, (char)(press ? 1 : 0), (short)x, (short)y, 0, 0);
// roda
Mouse::feed(4, (char)scroll, 0, 0, (short)x, (short)y);
```

Os botões são 1-based porque é assim que a janela do launcher entrega: GLFW
`left = 0` e o launcher soma 1. Esquerdo é 1, direito 2, meio 3 — botão 0 não é
botão.

## O modo de entrada

`AppPlatform::getDefaultInputMode` (`0x0177bef4`) faz `tipo - 1`, e se o
resultado passar de 2 devolve Mouse; a tabela em `0x29f80dc` é `{2,3,3}`. Ou
seja:

| Tipo de plataforma | Modo |
| --- | --- |
| 1 | Touch |
| 2 | Gamepad |
| 3 | Gamepad |
| 4 ou mais | Mouse |

`AppPlatform_android::getPlatformType` devolve **1** (celular), então o jogo
começa em toque. No desktop o tipo é de plataforma de mesa e o modo é Mouse — é
por isso que o mcpelauncher não precisa de nada disso.

O override do Android (`0x00c8db6c`) é um veneer de duas instruções (`b.w` para
um stub de interworking) que salta para o PLT de
`AppPlatform::getDefaultInputMode`. O container substitui **as duas** por
`movs r0, #1; bx lr` (Mouse), com a página aberta pela `GuestArena::Protect`,
antes de a atividade do archive começar — a da plataforma, que é a que está na
vtable, e a base, para onde ela cai.

O override aparece em duas vtables, nas entradas `0x2aaab04` e `0x2aab128`
(relocações `.rel.dyn` contra o símbolo), e o slot é o mesmo nos dois: `0x98`
bytes depois da entrada de `getPlatformType`.

- Kotlin: `GuestNatives.mouseInput(config.mouse)`, logo depois de `loadArchive`.
- Nativo: `ApplyMouseInputMode()`, chamado em `create()` antes de
  `StartNativeActivity`. Só vale para o caminho guest (armv7); o caminho de
  imagem de 64 bits (`dist/mcpe128`) não recebe o patch.

A opção é lida no início: trocar "Mouse" no painel no meio da partida pede
reiniciar o jogo.

## O que o container faz

- `GuestLauncher.mouseEvent` traduz o evento do Android no que o motor lê:
  - hover e movimento: delta desde o evento anterior (escalado pela
    sensibilidade, com "Inverter Y", e a fração de pixel acumulada) mais a
    posição do cursor em pixels do guest; botão 0.
  - clique: botão 1/2/3 com estado 1 (apertado) ou 0 (solto). O
    `dispatchTouchEvent` traz o esquerdo, o `dispatchGenericMotionEvent` traz
    `ACTION_BUTTON_PRESS/RELEASE` do direito e do meio.
  - roda: botão 4 com o número de dentes no estado, de `AXIS_VSCROLL`.
  - `ACTION_HOVER_ENTER/EXIT`: a referência do delta é descartada (um delta
    calculado ali seria um salto).
- `GuestNatives.feedMouse` resolve `_ZN5Mouse4feedEccssss` pelo `Export` das
  imagens já mapeadas (o `libminecraftpe.so` é mapeado pelo linker do guest, não
  pelo `DynamicLoader`) e chama a função com `RunOnGuestThread`.
- O mouse é interceptado antes da árvore de views, porque o `SurfaceView` do
  guest fica no topo da janela e engoliria o hover.

## O que saiu

- Conversão de mouse em toque e captura de ponteiro (`View.requestPointerCapture`).
- `feedKey`: escrevia no `Keyboard::_inputs` do motor com o keycode do Android.
  O `Keyboard::feed` do 1.2.8 é o teclado *legacy* de 12 bytes por evento
  (`evento`, `tecla`, `controllerId`, stride 12) e tem um chamador só
  (`engine_handle_cmd+0x8a0`), que espera o keycode interno do jogo, não o do
  Android. As teclas vão pelo caminho normal, `GuestNatives.key` →
  `AINPUT_EVENT_TYPE_KEY` na fila do motor.
- `mouseRelative` e os eixos `AXIS_RELATIVE_X/Y` (`axes[48]`/`[49]`) junto com o
  override de source `0x2002`: `AMotionEvent_getAxisValue` não é o caminho do
  olhar, e o evento reescrito escondia isso.

## Opções na aba Entrada

| Opção | O que faz |
| --- | --- |
| Mouse | liga a rota de mouse e o modo de entrada do motor (no início do jogo) |
| Sensibilidade do mouse | escala o delta relativo (1x–10x) |
| Inverter Y | troca o sinal do delta vertical |
| Esconder cursor | esconde o ponteiro do sistema sobre o jogo |
| Toque sem buffer | entrega cada movimento de toque na hora |
| Teclado / Controle | rota de teclas e eixos de gamepad |

## O que o log mostra

```
input: mouse input mode on
input: Mouse::feed at 0x25035489
input: default input mode forced to mouse at 0x2503xxxx (was 0xe59fc0xx)
input: motion action=7 source=0x2002 x=... y=... pushed=true   (gamepad)
```

Os três primeiros vêm do caminho do mouse; o último, do gamepad. O endereço do
`Mouse::feed` é o resolvido (base `0x249ad000` + `0x01688489`). O log do patch
mostra o endereço e o conteúdo anterior: um valor antigo de `0x47702001`
significa que a entrada já era nossa.

## Limites e próximos passos

- A roda ainda é só a roda do motor; falta confirmar se a barra rápida responde
  ao botão 4 ou pede um vínculo no mapeamento.
- O `getDX`/`getDY` do motor podem ser lidos por PTY para provar que o delta
  chegou, se algum dia o olhar voltar a falhar.
- Ghidra 12.2 rodou sobre o binário (import + análise) e o `rea doctor` ainda
  recusa essa versão; o que está acima veio do `.dynsym`, da desmontagem com
  capstone, cruzado com o fonte do mcpelauncher.
