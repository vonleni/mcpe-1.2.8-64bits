# Entrada: mouse, teclado e controle

Análise feita sobre o archive que o container executa, não sobre o código do
container: `minecraft-pe-1-2-8.apk`, membro `lib/armeabi-v7a/libminecraftpe.so`.

## Identidade do binário

- ELF32, ARM, EABI5, `ET_DYN`, *stripped* (sem tabela de símbolos internos).
- `.text`: endereço virtual `0x00a59000`, deslocamento no arquivo `0x00a59000`
  — iguais, então os endereços de `nm -D` são também o offset no arquivo.
- `.bss`: `0x02b9b4f0`, sem bytes no arquivo (só endereço em memória).

## Evidência estática

Pontos de entrada exportados (offset no arquivo):

| Simbolo | Offset |
| --- | --- |
| `Java_com_mojang_minecraftpe_input_JellyBeanDeviceManager_onInputDeviceAddedNative` | `0x00c96701` |
| `..._onInputDeviceChangedNative` | `0x00c96711` |
| `..._onInputDeviceRemovedNative` | `0x00c96715` |
| `..._setCreteControllerNative` | `0x00c96729` |
| `..._setDoubleTriggersSupportedNative` | `0x00c96725` |
| `_classInputManager` (BSS) | `0x02ba220c` |
| `mMethodHideKeyboard` (BSS) | `0x02ba2294` |

Importações do sistema de entrada (não definidas no binário):
`AInputQueue_attachLooper`, `AInputQueue_detachLooper`, `AInputQueue_getEvent`,
`AInputQueue_preDispatchEvent`, `AInputQueue_finishEvent`,
`AInputEvent_getType`, `AInputEvent_getSource`, `AInputEvent_getDeviceId`.

Strings do próprio motor:

- `keyboard_and_mouse_supported`, `keyboard_and_mouse_tab`,
  `keyboard_mouse_sensitivity`, `keyboard_mouse_invert_y_axis`,
  `keyboard_mouse_toggle_crouch`, `keyboard_mouse_autojump`
- `should_steal_mouse`, `mousedown`, `mouseup`,
  `mouse_left_button`, `mouse_middle_button`, `mouse_right_button`
- `ctrl_invertmouse`, `invertYMouse`

O que isso estabelece: o 1.2.8 **tem** modo teclado e mouse, lê eventos pela
`AInputQueue` (o mesmo caminho dos toques) e tem opções próprias de
sensibilidade e inversão do eixo Y. A câmera de um mouse é alimentada pelos
eixos relativos que o Android reporta (`AMOTION_EVENT_AXIS_RELATIVE_X/Y`, 48 e
49), e não pela posição absoluta do cursor.

## O que o container faz agora

- `GuestNatives.motion(event, dx, dy)` enfileira um `AInputEvent` com os 64
  eixos do evento e sobrescreve os eixos relativos 48/49 com o deslocamento
  calculado desde o evento anterior (a posição absoluta vem nos eixos 0/1).
- A sensibilidade do cliente multiplica o deslocamento (1x a 10x) e a opção
  "Inverter Y" troca o sinal do eixo vertical.
- Clique esquerdo chega como `ACTION_DOWN`/`ACTION_UP` com fonte de mouse, que
  o motor trata como o botão de ataque; a roda chega como `AXIS_VSCROLL` no
  evento genérico.
- "Esconder cursor" põe `PointerIcon.TYPE_NULL` na janela: o motor desenha o
  próprio ponteiro (`should_steal_mouse`), e dois cursores seriam um deles
  atrasado.

## Opções na aba Entrada

| Opção | O que faz |
| --- | --- |
| Mouse | liga/desliga a rota de eventos de mouse |
| Sensibilidade do mouse | escala o delta relativo (1x–10x) |
| Inverter Y | troca o sinal do delta vertical |
| Esconder cursor | esconde o ponteiro do sistema sobre o jogo |
| Toque sem buffer | entrega cada movimento de toque na hora |
| Teclado / Controle | rota de teclas e eixos de gamepad |

## Plano completo do mouse

Feito: eixos relativos, sensibilidade, inversão, clique, roda, cursor oculto.

Próximos passos, em ordem de valor:

1. **Captura do ponteiro** (`View.requestPointerCapture`, API 26) para o cursor
   não escapar da janela em modo janela.
2. **Botão direito como uso**: hoje ele é enviado como botão secundário; o
   1.2.8 espera um toque longo. A tradução é um `ACTION_DOWN` mantido por
   400 ms no ponto atual.
3. **Roda na barra rápida**: converter `AXIS_VSCROLL` em `KEYCODE_1`..`KEYCODE_9`
   para trocar o item na mão (o motor trata teclas numéricas como atalho).
4. **Curva de aceleração e zona morta** por dispositivo.
5. **Perfis por aparelho** (mouse do notebook, mouse BT, trackpad).
6. **Modo relativo puro**: esconder o cursor e mandar só os eixos 48/49, sem
   posição absoluta, quando o jogo estiver em gameplay.

## Limites desta análise

O servidor do REA não está conectado nesta sessão e o `rea doctor` reprova as
ferramentas: Ghidra 12.2 (aceito 12.1.x) e JDK 17 (exige 25), sem registro MCP
para este cliente. Portanto **não houve decompilação**: o que está acima é
evidência de símbolos, importações e strings, com os offsets vindos do próprio
ELF. Os índices de eixo que o motor lê foram inferidos do padrão do Android
(48/49) e da presença de `keyboard_and_mouse_supported`; a confirmação exigiria
trace dinâmico com o jogo rodando e um mouse conectado.
