# Changelog

Todas as mudanças relevantes deste projeto. O formato segue
[Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/) e o versionamento
[SemVer](https://semver.org/lang/pt-BR/).

## [Não publicado]

### Adicionado

- **Hooks no `libminecraftpe.so`**: o desvio é feito no lugar (8 bytes:
  `ldr.w pc,[pc,#0]` + literal), com o corpo deslocado reconstruído por um
  gerador de stub que reloca comandos PC-relativos. Cada alvo aceita mais de uma
  sonda: a nova tem bloco e células próprios e termina saltando para a anterior.
- **Captura de instância**: `LocalPlayer` é obtido desviando uma função que o
  jogo chama todo tick, sem depender de um `getLocalPlayer` exportado.
- **Mapa de símbolos** embarcado (6.543 funções) e conferido contra a versão
  instalada; versão diferente não arma nada.

### Corrigido

- Stub de captura empilhava cinco palavras e desempilhava quatro, vazando quatro
  bytes por chamada e desalinhando a pilha.
- O `blx` da sonda destruía o `lr` do chamador antes de reexecutar o prólogo, o
  que mandava o retorno da função para um endereço inválido.
- `WriteCode` deixava a página do jogo sem execução entre dois `mprotect`.
- Duas comparações de relocação eram tautológicas e nunca disparavam.

### Conhecido

- A sonda que **chama** função do jogo (`getHealth`/`getArmorValue`) ainda
  derruba o app em alguns casos; a captura de `this` sozinha roda estável por
  70 s. `hooks.probe` fica desligado por padrão até isso fechar.

## [0.2.0] - 2026-12-08

### Mudado

- **Identidade instalada**: o pacote passou de `com.mojang.minecraftpe64bits`
  para `com.mojang.minecrlenix`, e o componente
  `com.mojang.minecraftpe.MainActivity` agora responde a `minecraft://` num
  filtro público. O Android 11+ só deixa um aplicativo enxergar pacotes que
  declararam algo que ele perguntou: sem filtro, o cliente existia e não era
  encontrado pela varredura de instalações (o Lenix lê `versionName` de cada
  instalação de Minecraft, e passou a ver a `1.2.8.0`). O `namespace` continua
  `dev.armbat`, que é de onde saem as classes e os símbolos JNI. Os dados do
  jogo não se mudam: eles vivem em `armbat/android/data/<pacote do arquivo>`.
- **Splash**: o quadro de boot anima só a barra de progresso. Os anéis e os
  pontos do halo ficaram parados (eram duas transições infinitas redesenhando a
  tela inteira enquanto o archive era desempacotado) e a entrada encurtou.
- **HUD** sem o teto de FPS: o painel mostra o que mede, não a opção escolhida.
- A sessão começa com a seta do sistema à vista: o host solta o ponteiro e
  reafirma o ícone ao abrir, para o cursor não nascer escondido quando o pedido
  do motor chega antes da janela.
- **Roda do mouse** nos dois sentidos (ver Corrigido).

### Corrigido

- **A barra rápida só andava para um lado.** O estado do botão é lido sem sinal
  pelo motor: `-1` chegava como `255` e virava direção positiva. A roda agora
  usa os botões 4 e 5, um por sentido, com o número de dentes no estado.

### Adicionado

- **Aba Sobre com o projeto a um toque**: o painel do Lenix lista o Discord do
  Leni Multiplayer, o Discord de desenvolvimento e o repositório, cada um aberto
  por `ACTION_VIEW` (sem permissão nova, sem quebrar quando não há aplicativo
  para o endereço).
- **Site do projeto** em `site/`, publicado no GitHub Pages pelo workflow
  `.github/workflows/site.yml`: HTML e CSS estáticos, sem etapa de build.
- **Ponteiro preso no mundo**: o pedido de ponteiro do motor
  (`AppPlatform::hideMousePointer`/`showMousePointer`, interceptados na vtable)
  prende e solta o cursor do Android (`View.requestPointerCapture`), como o
  `GLFW_CURSOR_DISABLED` do mcpelauncher. No mundo o cursor some e o movimento
  chega como delta; no menu e na pausa ele volta.
- **Cursor lock**, opção do Lenix: com o ponteiro preso, a posição que vai para o
  `Mouse::feed` é o centro da tela do guest, e não o ponto onde o cursor parou.
- A opção **Esconder cursor** saiu: a seta do sistema é o único cursor dos menus,
  e no mundo quem a esconde é a captura que o motor pede. Escondida no menu, ela
  deixava o destaque do botão sob o ponteiro sem nenhuma seta para mirar.
- **Lenix Client**, o menu dentro da janela do jogo (`Lenix.kt`,
  `LenixOverlay.kt`), sem pedir permissão de sobreposição: botão flutuante
  arrastável, HUD de FPS, tempo de quadro, RAM e bateria, e um painel roxo
  translúcido com limite de FPS, vsync, prioridade do processo, resolução, tela
  cheia, toque sem buffer, teclado/mouse/controle e cor de destaque. O limite e
  o vsync são lidos no caminho do swap por átomos (`runtime/src/hle/lenix.cpp`).
- **Tela cheia**: o guest passa a preencher o painel por padrão. Um aparelho de
  2340x1080 recebia 1920x1080 com 210 px de barra de cada lado; agora recebe o
  aspecto do painel.
- **Teclado, mouse e gamepad**: as teclas do jogo e os eixos de um controle
  entram na fila de input do guest (`GuestNatives.key`/`motion`), com os eixos
  no espaço `AMOTION_EVENT_AXIS_*` que um activity nativo lê.
- **Perfil por import**: `debug.armbat.profile=1` arma a contagem de tempo por
  chamada de plataforma (amostrada 1 em 16) e imprime os dez mais caros a cada
  600 swaps. Desligado por padrão. Fase 0 de
  [docs/PLAN-NATIVE-RENDER.md](docs/PLAN-NATIVE-RENDER.md).
- **Cache de faixa mapeada** por thread no `HleCall::Mapped`, invalidado pela
  geração da arena (qualquer `Map`, `Unmap` ou `Protect`). Um draw reusa a mesma
  faixa em cada atributo e um upload a mesma textura em cada mip level.
- **Staging reaproveitado**: o bloco de cópia dos uploads vem de uma área por
  thread em vez de uma alocação na arena por mip level.
- **Prioridade de exibição** pedida uma vez pela thread que apresenta, sem
  falhar a inicialização quando o sistema recusa.
- **OpenGL ES 3.0**: o contexto é criado como 3.0, `GL_VERSION`/`GLSL` e
  `GL_MAJOR/MINOR_VERSION` dizem 3.0 e a superfície core 3.0 é servida —
  vertex array objects, instancing, samplers, UBOs, transform feedback,
  `glTexStorage*`, `glGetProgramResource*`, `glGetBufferSubData` e companhia.
  `debug.armbat.gles3=0` volta ao caminho 2.0 sem recompilar.

- **Ponte de superfície nativa e thread de render** (fase 3 do plano, desligada
  por padrão): `debug.armbat.renderbridge=1` liga o `RenderBridge`, que guarda a
  janela com referência e geração próprias e faz `eglSwapBuffers` recusar o
  frame quando a superfície já foi destruída, em vez de entregar uma janela
  morta ao driver. `=2` ligava também o `RenderQueue`, que movia o contexto
  para uma thread de render no primeiro `eglMakeCurrent`: em aparelho real ele
  fez ~10 fps contra 60 do caminho direto e desenhou com artefatos, então o
  pedido passou a ser recusado com aviso no log e o container fica direto.

### Alterado

- **Despacho sem `std::function`** (fase 1 do plano): `AddFast` registra um
  handler que não captura como ponteiro de função e o `DispatchIndex` o chama
  direto, sem a indireção do `std::function`. 25 handlers de GL já estão nesse
  caminho: os desenhos e o bind de buffer, os 15 de atributo e client array, os
  quatro de textura que já não capturavam nada e os três uploads de textura.
- Permissões do APK reduzidas de 25 para 11: saíram telefonia, localização,
  contatos, contas, Bluetooth, câmera, microfone, mídias do Android 13 e
  instalação de pacotes. O lock de multicast passou a ser best effort, já que a
  permissão que ele exige também saiu.
- Chamadas de GL/EGL deixaram de entrar no anel de chamadas recentes; o último
  import continua disponível para os relatórios de falha.

### Corrigido

- **Mouse de verdade no jogo**: o movimento sem botão vira uma chamada do
  `Mouse::feed` do motor, que é a fila que o olhar lê, e o jogo passa a começar
  em modo de mouse em vez de toque — em toque o cursor do menu andava e o mundo
  não girava. Botão direito e do meio e a roda também entraram. Saíram a
  conversão em toque, a captura de ponteiro e o teclado injetado no
  `Keyboard::_inputs` ([docs/INPUT-MOUSE.md](docs/INPUT-MOUSE.md)).
- Uploads 3D (`glTexImage3D`/`glTexSubImage3D`) recebem a mesma cópia empacotada
  dos uploads 2D, com os parâmetros de unpack aplicados uma única vez.

## [0.1.0] — 2026-12-07

Primeiro snapshot público: o Minecraft PE 1.2.8.0 abre, mostra o menu e entra no
mundo em um Android 64-bit-only.

### Adicionado

- Empacotamento do Minecraft PE **1.2.8.0** sobre o container Armbat, com o
  package `com.mojang.minecraftpe64bits` e `versionName 1.2.8.0`.
- Camada HLE de **GLES 1.1 e 2.0** completa o suficiente para o renderer do
  jogo: shaders, VBOs, texturas, framebuffers, `glTexStorage2D/3D`,
  `glDrawElements` com element buffer, atributos de client array.
- Tradução de formatos de textura não dimensionados (`GL_RGBA` → `RGBA8` etc.)
  para os caminhos de storage, com fallback para `glTexImage2D`.
- Empacotamento com alinhamento de **16 KB** em todas as bibliotecas nativas e
  `useLegacyPackaging=false`.
- Scripts `fetch-deps.sh`, `build.sh` e `install.sh`.
- Documentação: arquitetura, build, compatibilidade, performance e notas de GLES.

### Corrigido

- **Tela preta**: atributos com ponteiro de guest não mapeado deixaram de recusar
  o frame inteiro.
- **Texto em retângulos**: os parâmetros de unpack (`ROW_LENGTH`, `SKIP_PIXELS`,
  `SKIP_ROWS`, `ALIGNMENT`) eram aplicados duas vezes nas texturas copiadas,
  deslocando o atlas de glifos. A cópia agora é empacotada e o driver lê com os
  parâmetros padrão. Mesma correção para os caminhos 3D.
- **Atributo desligado permanentemente**: um array não mapeado não desliga mais o
  atributo para o resto da sessão (era o que achatava cada glifo em uma cor).
- `GL_VERSION`/`GLSL` anunciam **ES 2.0 / GLSL ES 1.00**, coerente com o contexto
  real, em vez de 3.0.
- `glDrawElements` resolve o element buffer pelo driver, cobrindo binds feitos
  dentro de VAOs.

### Conhecido

- Áudio OpenSL ES ainda em avaliação.
- Multijogador, Xbox Live e loja fora de escopo.
- No Waydroid x86_64 a tradução é dupla (NDK translation + Dynarmic), o que
  reduz o FPS; em arm64 real o caminho é único.
