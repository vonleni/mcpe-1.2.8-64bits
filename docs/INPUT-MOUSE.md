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
// roda: um botão para cada sentido, como no X11
Mouse::feed(4, (char)notches, 0, 0, (short)x, (short)y);  // para um lado
Mouse::feed(5, (char)notches, 0, 0, (short)x, (short)y);  // para o outro
```

O sentido **não** pode ir no estado. O `MouseMapper::tick` do motor lê esse byte
sem sinal (`ldrb` seguido de `vcvt.f32.u32`) e só compara o botão com `4`: um
`-1` vira `255`, o valor entra como direção positiva, e a barra rápida anda
sempre para o mesmo lado.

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
  - roda: `AXIS_VSCROLL` acumulado em dentes inteiros (a fração de um
    touchpad não se perde); para um lado vai como botão 4, para o outro como
    botão 5, com a contagem no estado.
  - `ACTION_HOVER_ENTER/EXIT`: a referência do delta é descartada (um delta
    calculado ali seria um salto).
- O pedido de ponteiro do motor (`hideMousePointer`/`showMousePointer`) prende e
  solta o cursor do Android; o detalhe está na seção seguinte.
- `GuestNatives.feedMouse` resolve `_ZN5Mouse4feedEccssss` pelo `Export` das
  imagens já mapeadas (o `libminecraftpe.so` é mapeado pelo linker do guest, não
  pelo `DynamicLoader`) e chama a função com `RunOnGuestThread`.
- O mouse é interceptado antes da árvore de views, porque o `SurfaceView` do
  guest fica no topo da janela e engoliria o hover.

## O ponteiro preso

O motor pede o ponteiro por dois virtuais da plataforma, e não por evento do
Android: `AppPlatform::hideMousePointer()` quando o jogador assume o mundo (cursor
preso e invisível, como o `GLFW_CURSOR_DISABLED` do mcpelauncher) e
`AppPlatform::showMousePointer()` quando o menu, a pausa ou o fim da partida
devolvem o cursor. No binário do 1.2.8 as duas são `bx lr`, dois bytes cada, e
nenhum código as chama pelo nome -- nem `bl` direto nem PLT: quem as chama é o
`ClientInstance`, pela vtable.

Por isso o gancho é a vtable. Cada uma aparece em três slots (três herdeiros de
`AppPlatform`), que passam a apontar para um stub de doze bytes alocado na arena:

```
ldr  r1, [pc, #4]   ; r1 = &flag
movs r0, #1         ; (ou #0, em showMousePointer)
strb r0, [r1]
bx   lr
.word flag
```

A base do módulo sai do próprio símbolo exportado (`hide & ~1` menos o endereço
de arquivo `0x0177b31a`), e cada slot é conferido contra o conteúdo esperado antes
da escrita: num archive que não seja este 1.2.8 nada é tocado. O byte lido pelo
cliente diz se o jogo quer o ponteiro (ver `GuestNatives.mousePointer`).

Do lado do Android o pedido vira `View.requestPointerCapture`: o cursor do sistema
some, a posição deixa de mudar e cada movimento chega como delta
(`SOURCE_MOUSE_RELATIVE`, em `AXIS_RELATIVE_X/Y`), que é o que o `Mouse::feed`
recebe. O evento capturado chega ao view que pediu a captura
(`GuestFrame.onCapturedPointerEvent`), não à árvore do guest. Soltar a captura
(`releasePointerCapture`) devolve o cursor do sistema, e o pedido é relido a cada
120 ms porque ele nasce dentro do jogo, sem evento do Android.

Com o ponteiro preso, a posição que o `Mouse::feed` leva é a do último ponto fora
da captura -- o ponteiro não anda mais. A opção **Cursor lock** troca essa posição
pelo centro da tela do guest (`largura/2`, `altura/2`), então o cursor que o jogo
desenha fica no meio e o clique acerta o que está na mira, como no desktop com o
cursor preso. Desligada, a posição fica onde o cursor parou.

## Nos menus

Este port não desenha cursor nenhum. Nos menus o ponteiro visível é a seta do
Android, e quem a tira da tela é a própria captura no mundo -- não há mais
interruptor para esconder o cursor, porque escondido no menu ele deixava o botão
destacado (o foco que o motor pinta) sem nenhuma seta dizendo de onde veio.

Hover e clique são do motor, não do container: o `Mouse::feed` leva a posição
absoluta enquanto o ponteiro está solto (`mouseCursor`, do `guestPoint`), e é com
ela que a UI acha o controle sob o ponteiro e pinta o destaque; o botão 1 chega
como `ACTION_DOWN`/`ACTION_UP` da fonte do mouse, virado em `Mouse::feed(1, 1/0,
x, y, 0, 0)`. Com o ponteiro preso os cliques continuam indo pelo
`onCapturedPointerEvent`, então atirar não depende de soltar o cursor.

## O que saiu

- Conversão de mouse em toque.
- O override do source `0x2002` e a cópia do evento relativo para a fila do motor
  (`mouseRelative`): era uma segunda rota para o mesmo movimento.
- `feedKey`: escrevia no `Keyboard::_inputs` do motor com o keycode do Android.
  O `Keyboard::feed` do 1.2.8 é o teclado *legacy* de 12 bytes por evento
  (`evento`, `tecla`, `controllerId`, stride 12) e tem um chamador só
  (`engine_handle_cmd+0x8a0`), que espera o keycode interno do jogo, não o do
  Android. As teclas vão pelo caminho normal, `GuestNatives.key` →
  `AINPUT_EVENT_TYPE_KEY` na fila do motor.
- O `mouseRelative` e os eixos `axes[48]`/`[49]`: `AMotionEvent_getAxisValue`
  não é o caminho do olhar. Os eixos `AXIS_RELATIVE_X/Y` continuam valendo, mas
  só como origem do delta lido em Java, que vai pelo `Mouse::feed`.

## Opções na aba Entrada

| Opção | O que faz |
| --- | --- |
| Mouse | liga a rota de mouse e o modo de entrada do motor (no início do jogo) |
| Sensibilidade do mouse | escala o delta relativo (1x–10x) |
| Inverter Y | troca o sinal do delta vertical |
| Cursor lock | com o ponteiro preso, o cursor do jogo fica no centro da tela |
| Toque sem buffer | entrega cada movimento de toque na hora |
| Teclado / Controle | rota de teclas e eixos de gamepad |

## O que o log mostra

```
input: mouse input mode on
input: Mouse::feed at 0x25035489
input: default input mode forced to mouse at 0x2503xxxx (was 0xe59fc0xx)
input: pointer hooks at 0x02000008 (flag 0x02000038, base 0x239ad000), 6 of 6 vtable slots
input: pointer captured      (o jogo assumiu o mundo)
input: pointer released      (menu, pausa ou painel)
input: motion action=7 source=0x2002 x=... y=... pushed=true   (gamepad)
```

Os três primeiros vêm do caminho do mouse; o último, do gamepad. O endereço do
`Mouse::feed` é o resolvido (base `0x249ad000` + `0x01688489`). O log do patch
mostra o endereço e o conteúdo anterior: um valor antigo de `0x47702001`
significa que a entrada já era nossa.

## Limites e próximos passos

- A roda é entregue como os botões 4 e 5 do X11, que é o que o `MouseMapper`
  compara; o vínculo de cada botão com "próximo/anterior" vem do mapeamento do
  próprio jogo.
- O `getDX`/`getDY` do motor podem ser lidos por PTY para provar que o delta
  chegou, se algum dia o olhar voltar a falhar.
- Ghidra 12.2 rodou sobre o binário (import + análise) e o `rea doctor` ainda
  recusa essa versão; o que está acima veio do `.dynsym`, da desmontagem com
  capstone, cruzado com o fonte do mcpelauncher.
