# Changelog

Todas as mudanças relevantes deste projeto. O formato segue
[Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/) e o versionamento
[SemVer](https://semver.org/lang/pt-BR/).

## [Não publicado]

### Adicionado

- **Merge do upstream (50 commits)**: o gerenciador de pacotes responde os
  componentes e as permissões do próprio arquivo, Ads/Play Services e TLS
  entram no guest, `eglQueryContext` e ETC1 no container, GLESv3 no sysroot,
  `AConfiguration` completo, futex com timeout validado e sinais entregues em
  fatias, e o updater volta a poder instalar o APK baixado.
- **Botões de toque clicáveis**: o overlay entrega o toque aos botões antes de
  encaminhá-lo ao jogo, e o botão responde na hora (anel e círculo) ao dedo.
- **Retorno do seletor de arquivos**: o resultado da tela aberta pelo host
  (skin, mundo, captura) volta para a atividade do jogo que pediu.
- **Hooks no `libminecraftpe.so`**: o desvio é feito no lugar (8 bytes:
  `ldr.w pc,[pc,#0]` + literal), com o corpo deslocado reconstruído por um
  gerador de stub que reloca comandos PC-relativos. Cada alvo aceita mais de uma
  sonda: a nova tem bloco e células próprios e termina saltando para a anterior.
- **Captura de instância**: `LocalPlayer` é obtido desviando uma função que o
  jogo chama todo tick, sem depender de um `getLocalPlayer` exportado.
- **Mapa de símbolos** embarcado (6.543 funções) e conferido contra a versão
  instalada; versão diferente não arma nada.
- **Status do hook** (`LenixHooks.status()`): estado (`sem_mapa` → `mapa_ok` →
  `captura_ok` → `sonda_ok`/`sem_tick`), símbolos, alvo, stubs, leituras e o
  motivo da última recusa, com uma linha só no log de arranque.
- **Contador por stub**: vida, armadura e captura provam que o jogo chamou o
  alvo (leitura crescente) em vez de depender de uma célula que nasceu com NaN.
- **Mods de PvP do catálogo**: sprint e sneak usam `LocalPlayer::setSprinting`/`setSneaking` no tick; zoom usa `Player::setFieldOfViewModifier`; armadura mostra a contagem de efeitos lida do vetor `Mob+0xf38`; combo conta os ataques do hook; cooldown usa o instante do ataque. O HUD ganhou combo, barra/número de cooldown e cantos de mira, e cada um dos oito mods tem tela de ajuste com valores persistidos. Limitações desta build: hitbox é um contorno de tela (o jogo não expõe a caixa do alvo), freelook gira a câmera do jogador (a terceira pessoa é a do próprio jogo, em Configurações > Vídeo) e armadura ainda não lê durabilidade por peça.
- **Mods estilo ModPE (P0)**: Rhino no processo do host, `initSafeStandardObjects`
  + `ClassShutter` fechado, orçamento de 250 ms por callback e um contexto por
  mod. Scripts em `/sdcard/armbat/mods/*.js`; `modTick()` a 20 Hz derivado do
  contador real de `normalTick`, `ModPE.log`, `print` e
  `Player.getHealth/getArmor`. Um mod com erro é recusado sem afetar os outros.
  Verificado no SM-A576B: 20 ticks/s, `java.*` negado, loop infinito cortado e
  jogo vivo. Eventos e classes seguintes em `mc128/docs/MODPE-PLAN.md`.

### Mudado

- **Sondas de vida e armadura ligadas por padrão**: sonda é o comportamento
  normal; `hooks.probe=false`/`hooks.float=false` viram kill switch.
- **Instalação com retentativa**: mapa, captura e sondas avançam em passos
  separados, com backoff de 250 ms a 30 s, em vez de marcar `installed=true`
  antes de saber se a captura armou.
- **Versão real do APK**: o launcher passa o `versionName` do arquivo que está
  rodando; a constante do mapa deixou de ser comparada consigo mesma.
- **Patch com invalidação do JIT**: todo `WriteCode` chama
  `A32Machine::InvalidateCacheRange`, e alvos alinhados em 8 bytes recebem o
  desvio num único store de 64 bits.
- **Custo ocioso do overlay**: o ticker dos mods caiu de 20 Hz para 10 Hz e só
  existe enquanto um mod de estado está ligado; efeitos são lidos a 2 Hz e
  sprint/sneak são reaplicados a 5 Hz. CPU, RAM e bateria só são amostrados
  quando o widget correspondente está visível, e a temperatura é cacheada por
  30 s. Sem script ModPE, o host não mantém mais um ticker de 50 ms.
- **Suporte nativo independente do ModPE**: eventos de ataque e comandos de
  ação agora são instalados pelo próprio runtime dos mods quando a captura já
  existe, em vez de depender de um script `.js` carregado.

### Corrigido

- **Caminho da skin fora da árvore do guest**: o framework devolve o caminho
  real do arquivo escolhido (`_data`), mas o mapeador nativo o aninhava em
  `/storage/emulated/0/armbat/...`; o jogo abria um arquivo inexistente e
  recusava a skin. Caminhos absolutos do armazenamento compartilhado que
  existem no host agora passam direto; os que não existem continuam isolados.
- **Skin recusada depois do seletor**: o Minecraft 1.2.8 consulta a coluna
  `_data` da URI e passa o caminho para o código nativo. O Google Fotos devolve
  uma URI sem arquivo local, então o jogo recebia um caminho vazio e dizia que
  a imagem não era uma skin. A imagem escolhida agora é copiada para o
  MediaStore e o jogo recebe uma URI com caminho real, preservando os bytes.
- **Seletor de arquivo sem retorno**: a atividade do jogo tem a `GuestActivity`
  como `mParent`, então `startActivityForResult` chega em
  `startActivityFromChild`, não na `Instrumentation`. Esse caminho abria o
  seletor pela plataforma sem guardar a atividade que pediu; ao escolher a skin,
  o resultado não tinha para quem voltar. Agora ele passa pelo mesmo código de
  resultado do host e guarda o `child` até o arquivo ser escolhido.
- **Botão com o dedo já no jogo**: o popup recebia o gesto inteiro, mas a
  decisão usava sempre o dedo 0 (`ev.x/ev.y`); um segundo dedo num botão era
  testado na posição do primeiro e ia para o jogo. O gesto agora é dividido por
  *pointer id*: os dedos que acertam um botão vão para os botões, o resto
  continua no fluxo do jogo, com eventos próprios e coerentes para cada lado.
- **Crash ao tocar com dois dedos**: o evento do segundo dedo ia como
  `ACTION_POINTER_DOWN` com um ponteiro só e índice 1; o `ViewGroup` do jogo
  chamava `getPointerId(1)` e derrubava o processo com
  `IllegalArgumentException: invalid pointerIndex 1`. O evento agora leva todos
  os ponteiros do jogo, e um índice fora da lista é recusado antes de sair.
- **Freelook pulando para o norte**: apertar o botão antes de o `LocalPlayer`
  ser capturado começava em yaw 0 e o primeiro arrasto jogava a câmera para o
  norte. A leitura inicial é tentada de novo no primeiro arrasto e, sem ela,
  nada é escrito.
- **Travamento ao gerar o mundo**: a captura de `Options` desviava
  `Options::getGamma`, um getter chamado no meio da carga; a thread do jogo
  ficava presa em "Gerando mundo". O gancho foi removido do arranque.
- **Crash ao entrar no mundo**: `InstallGameEvent` arma o stub *e chama a
  função de novo*; armado no meio de um getter, o `this` (Options+4) não era um
  objeto e o guest caía. Nenhum evento é armado fora da entrada da função.
- **Troca de perspectiva**: sem um `Options*` seguro, `ModSetPerspective`
  devolve 0 e nunca posta comando. O freelook fica só com a rotação de câmera e
  a tela de ajuste não promete mais terceira pessoa automática.
- **Painel com `NullPointerException`**: `clearFocus()` antes de
  `removeAllViews()` no `buildContent`, quando um campo tinha o foco.
- Logs de diagnóstico (`fprintf(stderr, "comando: ...")` e as linhas
  `freelook:` do JNI) saíram do caminho de produção.
- **Mods sem script**: o suporte nativo saía cedo quando `LenixScripts` não
  tinha nenhum mod, deixando combo e sprint sem evento/comando. O runtime agora
  garante a instalação e reinicia o estado quando o guest é liberado.
- **Ticker após fechar o painel**: `LenixOverlay.stop()` não removia o ticker
  de 100 ms; ele continuava acordando a thread principal com o overlay fechado.
- **Temperatura no primeiro sample**: o cache de 30 s deixava o primeiro valor
  em 0 quando o aparelho tinha menos de 30 s de uptime.
- Stub Thumb usava `push {r0-r7, lr}` (36 bytes) e `pop {r0-r7, pc}`: a pilha
  ficava em 4 mod 8 e o `pop` **retornava ao chamador antes do prólogo copiado**,
  então a função desviada nunca executava o corpo. Agora é
  `push.w/pop.w {r0-r12, lr}` (56 bytes), com o LR restaurado sem PC; salvar
  r9-r12 é necessário porque as getters rodam antes do prólogo do alvo.
- Stub ARM de sonda empilhava 5 palavras (20 bytes) e chamava o jogo com SP
  desalinhado; passou a empilhar 6 (24 bytes).
- **Cadeia de stubs reexecutava o prólogo**: cada sonda copiava `push {r4-r10,lr}`
  + `vpush {d8-d9}` e a função desviada empilhava uma moldura por stub. Com três
  stubs a volta acontecia com SP 96 bytes abaixo, e o jogo morria em
  `Entity::_playMovementSound` (`NoExecuteFault` em `0x1e`, `lr=+0x190cb8b`).
  Só o primeiro stub da cadeia executa o prólogo; os encadeados saltam direto
  para o anterior (`ldr.w pc, [pc, #0]`, `0xF8DFF000`, no Thumb).
- Saltos ARM usavam `ldr pc,[pc,#0]`, que lê duas palavras à frente e caía na
  célula errada; agora é `ldr pc,[pc,#-4]` (`0xE51FF004`), com o destino logo
  após a instrução.
- `Mob::getHealth` devolve `int` em `r0`, não `float` em `s0`; a sonda de vida
  passou a guardar `r0` e o Kotlin converte para `Float`.
- Encadeamento ARM de duas sondas voltava sempre para `alvo+8`, pulando o stub
  anterior; agora volta para o topo da cadeia, como no caminho Thumb.
- `installed` travava depois de uma falha transitória e não havia restauração no
  encerramento; `ClearGameCaptures` agora devolve os prólogos, solta as páginas
  e é chamado ao fechar o guest.
- O patch legado `PatchGameHook`/`UnpatchGameHook` (sem invalidação do JIT e sem
  uso) foi removido; só `game_capture.cpp` escreve nos alvos.
- `WriteCode` deixava a página do jogo sem execução entre dois `mprotect`.
- Duas comparações de relocação eram tautológicas e nunca disparavam.

### Conhecido

- O patch de 8 bytes só é atômico em alvo alinhado em 8; em 4 mod 8 são dois
  stores de 32 bits. A suspensão de threads do fallback ainda não existe.
- Falta o autoteste de ABI (stub falso, float/int, `lr`/`sp`). No aparelho, a
  cadeia foi confirmada em jogo (7 stubs, 2 sondas, `sonda_ok`, posição do
  jogador lida a cada tick) e o mundo carregou sem travar.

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
