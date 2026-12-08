# Lenix Client

O menu no jogo do container: HUD, desempenho, tela e controles, tudo dentro da
janela da atividade que hospeda o archive. Nada aqui pede `SYSTEM_ALERT_WINDOW`
ou qualquer permissão de sobreposição — o overlay é um filho da mesma janela,
acima do frame do guest, e um toque que não acerta o botão nem o painel não é
consumido (`LenixOverlay.dispatchTouchEvent`), então o jogo continua recebendo
o gesto inteiro.

## Como abrir

O botão **LENIX** aparece no canto superior direito do jogo. Arraste para
reposicionar (a posição fica salva); toque para abrir o painel. O botão pode ser
escondido em **Aparência → Botão do Lenix**.

## O que o painel oferece

| Seção | Opções |
| --- | --- |
| HUD | liga/desliga; FPS; tempo de quadro; RAM residente; bateria; canto (4 posições); opacidade (15–100%); tamanho (70–180%) |
| Desempenho | limite de FPS (livre, 30, 45, 60, 90, 120, 144); vsync; prioridade do processo (−10 a 0); núcleos rápidos |
| Tela | preencher a tela (sem barras); resolução (auto, nativa, 1080p, 720p) |
| Toque | toque sem buffer (entrega cada movimento na hora) |
| Controles | teclado; mouse; controle |
| Aparência | cor de destaque (6 opções); botão flutuante |
| Sobre | versão do cliente |

Resolução e vsync valem a partir da próxima abertura do jogo; o limite de FPS,
a prioridade e o toque são aplicados na hora.

## Como as opções chegam ao jogo

- **Limite de FPS e vsync**: `runtime/src/hle/lenix.cpp` guarda os valores em
  átomos. `eglSwapBuffers` conta o quadro e dorme o que sobra do orçamento
  (`PaceFrame`), e `eglSwapInterval` passa a valer o que o jogador escolheu, não
  o que o archive pediu.
- **Prioridade**: aplicada no primeiro swap e reaplicada quando o slider muda
  (`setpriority(PRIO_PROCESS, 0, nice)`).
- **Núcleos rápidos**: o thread que apresenta é o que o frame inteiro depende.
  Quando a opção está ligada, no primeiro swap ele lê a capacidade de cada CPU
  (`cpu_capacity`, ou a frequência máxima como reserva) e se fixa no cluster
  mais rápido com `sched_setaffinity` — só ele, o resto do processo continua
  livre. Um kernel que não descreve os clusters, ou um aparelho de núcleos
  iguais, deixa tudo como está; a recusa também não é repetida a cada quadro.
- **FPS do HUD**: vem do contador de swaps do container, não de um timer; a
  taxa é a diferença entre duas leituras, então é o que o guest realmente
  apresentou.
- **Tela cheia**: `GuestLauncher.virtualSize` estica o lado longo do canvas
  virtual para o aspecto do painel. Um 2340x1080 deixava 210 px de barra de
  cada lado com o canvas 1920x1080 de antes.
- **Toque sem buffer**: `View.requestUnbufferedDispatch` no frame do guest, para
  cada movimento chegar ao archive em vez de esperar a janela de vsync.
- **Teclado, mouse e controle**: `GuestActivity.dispatchKeyEvent` e
  `onGenericMotionEvent` entregam os eventos a `GuestNatives.key`/`motion`, que
  os põem na mesma `AInputQueue` que os toques. Um controle tem as duas metades
  — eixos em um evento de movimento, botões em eventos de tecla —, e o eixo vai
  no espaço `AMOTION_EVENT_AXIS_*` que um activity nativo lê.

## Onde fica

- `app/src/main/java/dev/armbat/Lenix.kt` — preferências e estatísticas.
- `app/src/main/java/dev/armbat/LenixOverlay.kt` — botão, HUD e painel.
- `runtime/include/armbat/lenix.h`, `runtime/src/hle/lenix.cpp` — átomos do
  caminho de swap.
- `runtime/src/jni/armbat_container.cpp` — `lenix`, `swaps` e `motion`.
