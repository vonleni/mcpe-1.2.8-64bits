# Testes por mudança

Documento vivo. Cada mudança que entra no container ganha aqui **o sinal que a
prova** — a linha de log, a prop ou o número da bancada — e o que ainda falta
testar. Enquanto não houver aparelho com adb, os itens marcados *aparelho* ficam
na fila; o resto se verifica por build, revisão de código e leitura do log salvo.

Estado em **08/12/2026**.

---

## 1. Props e arquivos de log

| Prop | Lida na subida do processo | Efeito |
|---|---|---|
| `debug.armbat.log` | sim | nível do log (`debug`, `info`, ...) |
| `debug.armbat.logcat` | sim | espelha o log no logcat |
| `debug.armbat.profile` | sim | censo de imports por swap + linhas `gfx: stall` |
| `debug.armbat.pcsample` | sim | amostrador de PC por bloco (JIT entrega o PC) |
| `debug.armbat.pagetable` | sim | page table inline do JIT (fallback de fastmem) |
| `debug.armbat.ticks` | sim | counting de ciclos do JIT (custo por bloco) |
| `debug.armbat.renderbridge` | sim | ponte de render (ver `docs/PLAN-NATIVE-RENDER.md`) |
| `debug.armbat.gles3` | sim | `debug.armbat.gles3=0` força o caminho GLES 2.0 |

Log: `/sdcard/armbat/logs/current.log` (processo `:guest`). Pacote
`com.mojang.minecrlenix`, activity `dev.armbat.MainActivity`.

**Toda prop de diagnóstico volta para `0` depois da medição** — uma prop esquecida
já custou uma sessão inteira de "o jogo está travando" (era `pcsample=1`).

---

## 2. Testes por mudança

### 2.1 Superfície no tamanho do painel (L0)

- **Mudou:** o canvas do guest deixou de ser 1080p fixo e passou a seguir o painel.
- **Sinal:** `gfx: eglSwapBuffers` no censo com contagem estável; sem queda de FPS.
- **Como:** abrir o jogo e ler duas amostras de `eglSwapBuffers N` separadas por
  um intervalo conhecido (delta/segundos = FPS).
- **Status:** medido (78 FPS numa cena de 8 chunks). *aparelho*: rever depois de
  cada mudança no caminho de apresentação.

### 2.2 Afinidade de cluster (L2)

- **Mudou:** a thread principal é presa ao cluster de maior desempenho.
- **Sinal:** `eglSwapBuffers` sem quedas periódicas; `top -H` no processo `:guest`
  mostrando as threads nos núcleos grandes.
- **Status:** base feita. Medido no SM-A576B (s5e8865): o jogo inteiro roda em
  ~1,2 de 8 núcleos e a thread que apresenta já está num núcleo do cluster rápido,
  então fixar afinidade não muda o frame nesse aparelho — o gargalo é CPU de um
  núcleo só (§2.19). Continua valendo para SoC em que o escalonador deixe a thread
  cair num núcleo pequeno; **falta** validar em big.LITTLE diferente. *aparelho*.

### 2.3 Page table inline do JIT (L1)

- **Mudou:** tabela de páginas opcional, usada como fallback dos sites que deram
  fault no fastmem; ligada só com `debug.armbat.pagetable=1`.
- **Gate do plano:** ≥10% de FPS ou fica desligada.
- **Sinal:** contagem de acessos que caíram no callback do container
  (`A32Machine::CallbackReads()`/`CallbackWrites()`) tem de cair, e o FPS não pode
  piorar. **Gap:** os dois contadores existem, mas nenhum log os imprime hoje —
  imprimir no `gfx: stall`/`gfx: profile` é pré-requisito do A/B.
- **Status:** implementada e desligada por padrão; **a medição A/B nunca rodou**
  porque a prop ficou zumbi em uma das sessões. *aparelho*.

### 2.4 `-O3`, LTO e PGO do próprio container

- **Mudou:** o runtime (não o guest) compila com `-O3` + LTO thin; PGO em duas
  etapas disponível. `-ParmbatOptimize=OFF` reproduz o build antigo.
- **Sinal:** `./scripts/bench.sh` com e sem; o número que importa é o FPS mediano.
- **Status:** build verificado; **falta** o A/B com bancada. *aparelho*.

### 2.5 Counting de ciclos desligado

- **Mudou:** o JIT não conta ticks por bloco; `debug.armbat.ticks=1` religa.
- **Sinal:** nenhuma linha de tick no log de perfil; FPS não cai.
- **Status:** feito e medido. Regressão a vigiar: qualquer coisa que dependa de
  `GetTicksRemaining` para fatiar blocos.

### 2.6 Amostrador de PC por bloco (`debug.armbat.pcsample=1`)

- **Mudou:** o backend do Dynarmic entrega o PC do bloco (`BlockExecuted`), o
  container agrega por página, por módulo e por thread.
- **Sinal no log:**
  ```
  pc: <endereço> <módulo>+<offset> <percentual>
  pc: modulos: ...
  pc: tid <tid> (<nome>): ...
  ```
- **Como ler:** o total é a soma das threads; `tid` separado evita acusar a thread
  de áudio pelo tempo da thread de render.
- **Custo:** uma chamada de host por bloco. **Nunca** deixar ligado em uso normal.
- **Status:** funcionando e com símbolos (top atual: `libminecraftpe.so+0x1829000`
  ~11%, `libc.so memcmp` ~8%, `Tessellator::color` ~6%).

### 2.7 Instrumentação de stall (`debug.armbat.profile=1`)

- **Mudou:** a cada swap, se o intervalo passou de 120 ms, o log diz **o que** o
  guest esperou e **quanto o JIT compilou** naquele intervalo:
  ```
  gfx: stall <ms> ms (jit <instruções> insn, <ms> ms): <import>=<ms>ms/<chamadas> ...
  ```
  Os tempos de import são amostrados 1 em 16 e multiplicados por 16; a contagem
  de instruções é exata. O tempo de JIT agora conta **só compilação**: o intervalo
  abre na primeira instrução traduzida do bloco e fecha quando o bloco começa a
  rodar (blocos compilados e nunca executados não entram — é um piso).
- **Sinal esperado num load de mundo:** um stall de 5–8 s com `AAssetManager_open`
  na casa de 1–2 s, `AAsset_getBuffer`, `AAsset_close` e `glCompileShader`
  (144–192 compilações, ~140 ms) completando a lista.
- **Sinal de shader (contagem exata, não amostrada):**
  ```
  gles: shader <compiles> compiles (<novos> texto novo, <pre-escritos>, <recompilados>) <ms> ms, <links> links <ms> ms
  ```
  `texto novo` = compilações de texto que a sessão ainda não tinha compilado. A
  diferença para `compiles` é material construído de novo — o que o cache de
  §2.13 remove.
- **Sinal de orçamento (ver §2.14 e §2.15):** linhas a mais por stall:
  ```
  gfx: budget <gap> ms: guest <ms>, import <ms>/<chamadas>, gl <ms>/<chamadas>, sys <ms>/<chamadas>, jit <ms>
  gfx: imports <ms>/<chamadas> (included in import)
  tex: <n> uploads <KB> KB: container <ms>, driver <ms>
  sys: <syscall>=<ms>/<chamadas> ...
  ```
- **Status:** rodando; números de 08/12 registrados abaixo.

### 2.8 Cache de assets e de listagem de diretório

- **Mudou:** (a) cada entrada aberta é compartilhada por nome+modo com refcount e
  posição por handle; fechar não fecha a entrada — um LRU de entradas ociosas
  fecha (hoje o teto é 8.192, o pack inteiro); (b) a listagem de diretório do APK
  é lida uma vez e servida por cursor.
- **Por quê:** `AAssetManager_open` custa ~60 µs (a plataforma varre o diretório
  do zip) e `AAssetManager_openDir` **~60 ms por chamada** no APK de 4.921 entradas.
- **Sinal no log (stall):**
  ```
  asset: cache <acertos> acertos / <erros> erros
  asset: open dividido: plataforma <ms> ms, container <ms> ms
  ```
- **Critério de aceite:** acertos ≫ erros numa janela de load (o esperado é ~4 de
  5 abrindo o mesmo nome) e `plataforma` caindo para perto de zero depois da
  primeira passada.
- **Medição de 08/12 (com o LRU de 64):** 3.010 acertos / 24.243 erros,
  plataforma 911 ms numa janela.
- **Causa, achada por código:** o teto de 64 ociosas é menor que o pack. O motor
  varre os 4.921 nomes do `assets/` umas cinco vezes no load; cada varredura
  enchia as 64 e descartava justamente o começo, que a varredura seguinte pedia
  em seguida — o cache respondia um em nove. Havia também uma corrida no
  refcount: o `++refs` acontecia *depois* de soltar a trava de lookup, então um
  trim entre o lookup e o incremento fechava a entrada sob o handle.
- **Correção:** teto de 4.096 ociosas ⇒ 8.192 (o pack inteiro, com folga: uma
  entrada Stored ociosa é só uma entrada de diretório, ~250 B, então ~2 MB no
  pior caso); uma entrada inflada (`AAsset_isAllocated`) não fica ociosa — é
  fechada ao soltar o último handle, porque aí o custo é o buffer inflado; o
  `TakeSharedLocked` faz lookup **e** `++refs` na mesma seção crítica; a
  evicção virou `find` pela chave guardada na entrada, não varredura do mapa.
- **Status:** implementado, build verde. A próxima medição é a que decide:
  acertos devem passar de erros na janela de load e `plataforma` deve cair de
  ~900 ms para dezenas de ms depois da primeira passada.

### 2.9 Instrumentação de `AAssetManager_open`

- **Mudou:** o handler mede separado o tempo dentro da plataforma e o tempo do
  container (tabela, slot, cópia do nome).
- **Como ler:** se `plataforma` domina, o custo é a varredura do zip (cache resolve);
  se `container` domina, é a tabela de handles.
- **Status:** medido: 583 ms plataforma × 11 ms container numa janela — o cache
  foi feito em cima disso.

### 2.10 AConfiguration com backend no host

- **Mudou:** cada handle de `AConfiguration` do guest agora é uma
  `AConfiguration*` da plataforma, guardada numa tabela por célula; os 40 entry
  points (get/set/copy/match/diff/isBetterThan/fromAssetManager) são a própria
  função do host, chamada por um proxy que traduz o handle do guest e o buffer de
  idioma/país (`call.Mapped`) antes de chamar.
- **Por quê:** antes, `getLanguage`/`getCountry` respondiam `"en"`/`"US"` fixos e
  `fromAssetManager` era no-op: o engine lia um locale que não é o do aparelho e
  uma densidade/tela que nunca foi preenchida.
- **Sinal no log:** nenhum por si só — o sinal é comportamental: idioma do jogo
  igual ao do aparelho e `screenWidthDp`/densidade iguais às do painel. Depois da
  subida, não deve aparecer `AConfiguration` novo em log de erro nem crash de
  delete (`AConfiguration_delete` de handle desconhecido é ignorado).
- **Critério de aceite:** idioma do jogo = `persist.sys.locale` do aparelho
  (ex.: pt-BR ⇒ `AConfiguration_getLanguage` = `pt`); abrir e fechar o jogo três
  vezes sem vazar handle (tabela de configurações vazia ao fim, sem crescimento
  do heap até o OOM).
- **Status:** portado do upstream `33ca7a9`, build verde, não medido.

### 2.11 Shim `libGLESv3.so`

- **Mudou:** o container passa a gerar e embutir um `libGLESv3.so` de shim (lista
  de stubs do NDK API-24 em `runtime/CMakeLists.txt`), o sysroot o escreve em
  `/system/lib/libGLESv3.so` e o loader resolve esse nome.
- **Por quê:** no aparelho o arquivo `libGLESv3.so` existe como nome próprio, e um
  binário pode listá-lo em `DT_NEEDED` sem nunca citar o v2 — o linker não segue
  alias. Sem o shim, esse binário parava em "library not found".
- **Sinal no log (subida):** a linha do sysroot passa a listar
  `lib/libGLESv3.so=<tamanho>` no inventário:
  ```
  sysroot: /data/.../armbat_sysroot (...) disk: bin/linker=..., lib/libGLESv3.so=12345, ...
  ```
  e não deve aparecer `gles: entry point ... is not on this driver` para chamadas
  ES 3.0 que antes caíam no vazio.
- **Critério de aceite:** `libGLESv3.so` no inventário com tamanho > 0; jogo abre
  normalmente; nenhuma linha `library "libGLESv3.so" not found`.
- **Status:** portado do upstream, build verde, não executado no aparelho.

### 2.12 Fila de input anunciada só com a primeira janela

- **Mudou:** `GuestContainer::SetNativeWindow` anuncia a `AInputQueue` ao guest
  (`APP_CMD_INPUT_CHANGED`, callback 11) **uma vez por lançamento**; janelas
  seguintes recebem só `created`/`resized`/`redraw` (7/8/9). O estado vive em
  `native_input_queue_with_window`, zerado quando a fila é alocada no onCreate.
- **Por quê:** o `SurfaceView` do stand-in é destacado e reanexado sempre que
  outra activity toma o conteúdo do host; a superfície que ele cria na volta é uma
  janela nova para a **mesma** activity. Como no aparelho o canal de input
  pertence à activity, e não à superfície, repetir a fila ali fazia o glue
  destacar a fila que já tinha (encerrando-a) e anexar outra no looper em que o
  callback rodasse — eventos caíam no vazio depois de qualquer ida e volta do
  jogo para segundo plano.
- **Sinal no log:** uma linha `native activity: callback 11 at 0x...` por
  lançamento. Se aparecer uma segunda depois de trocar de app e voltar, a fila
  foi reanunciada.
- **Critério de aceite:** com a janela já criada, trocar de app e voltar: o toque
  continua chegando (menu responde) e **não** aparece um segundo callback 11.
- **Status:** portado do upstream `33ca7a9` (guardado no lugar, ordenação da fila
  antes da janela preservada do nosso lado), build verde, não executado no
  aparelho.

### 2.13 Custo de shader no load

- **Mudou:** duas coisas, uma de medida e uma de trabalho:
  1. contagem **exata** de compilação e link (`stats::shader_*`), impressa no
     resumo de stall junto com o tempo dentro do driver (ver §2.7). O profiler de
     import amostra 1 em 16 e multiplica; não dá para decidir cache com esse
     número.
  2. o texto que fez um material linkar fica guardado. Quando o link de uma
     `glLinkProgram` é recusado porque as duas etapas declaram um uniform com
     precisões diferentes, `MatchUniformPrecision` reescreve o texto, compila,
     linka e **recompila de volta** o texto do guest — e a próxima construção do
     mesmo material pagava tudo isso outra vez. Agora, na primeira vez que esse
     par linka, o texto reescrito é anotado por hash do texto do guest
     (`g_shader_rewrites`, máx. 256 entradas). Quando o guest entrega o **mesmo
     texto** a `glShaderSource`, o driver recebe direto o texto já reescrito: uma
     compilação, um link, sem recusa. Texto diferente não casa — a reescrita nunca
     é aplicada a texto em que ela não foi aprendida.
- **Por quê:** o engine constrói o mesmo material muitas vezes (por conjunto de
  uniforms, por passe, por dimensão); hoje cada construção repetida de um material
  "difícil" custava 1 link recusado + 2 compilações extras.
- **Sinal no log:** no `gles: shader ...` da §2.7, `pre-escritos` > 0 e
  `recompilados` caindo ao longo do load; `texto novo` deve ficar bem abaixo de
  `compiles`.
- **Critério de aceite:** numa carga de mundo, `compiles` menor que a medição
  anterior (144–192, amostrada) na mesma cena, `pre-escritos` > 0 quando houver
  material repetido, e **nenhuma** mudança visual (mesmos shaders, mesma imagem) —
  a reescrita é a que já era aplicada hoje, só aplicada antes.
- **Status:** implementado, build verde, não medido no aparelho. Se
  `texto novo == compiles` no aparelho, não há material repetido e o cache não
  tem o que salvar (aí o ganho teria de vir de cache de programa binário, que é
  outro risco).

### 2.14 Orçamento do stall de load

- **Pergunta:** o stall de load medido é de 7,4–7,8 s; `AAssetManager_open` explica
  1,2–2,1 s e shader ~0,14 s. O que é o resto?
- **O que o código mostrava (as três cegueiras):**
  1. Quando a ponte de render está ativa, `HleRegistry::Call` devolve **antes** do
     bloco de perfil: todo o trabalho entregue à fila de render (upload de
     textura, buffers) não entrava em nenhuma contagem. A ponte é recusada no
     aparelho (§ nota em `render_queue.cpp`), então hoje o caminho é direto e os
     `gl*` caem no total de imports — mas diluídos com assets e JNI, sem linha
     própria. A linha `gfx: imports` separa os dois.
  2. Syscall não é import: SVC é tratado em `GuestKernel::Handle` e não passa pelo
     registro HLE. `futex`, `read`/`pread64` do level, `getdents64`, `nanosleep`
     ficavam invisíveis.
  3. A tabela de imports era **amostrada 1 em 16** e truncada nas **8 primeiras**
     linhas: o total da cauda longa não aparecia em lugar nenhum, e o número por
     import era estimativa (`×16`), não medição.
- **Mudou:** contabilização do orçamento na própria thread que troca o buffer
  (`thread_import_ns`, `thread_render_ns`, `thread_syscall_ns`), sem amostragem, e
  buckets por syscall (`stats::syscall_buckets`). O que sobra do gap vira `guest`.
- **Como ler** (`gfx: budget`):
  | Dominante | Significa | Onde atacar |
  |---|---|---|
  | `guest` | código do jogo rodando no JIT: geração de mundo, meshing, JSON/PNG | velocidade do JIT / tradução / núcleos (não é container) |
  | `gl` | uploads e montagem de buffers na thread de render | caminho de textura (`glTexImage2D`, formato, mipmap) |
  | `sys` futex | o load está esperando outra thread do próprio jogo | estrutura de threads do engine, não há o que otimizar do nosso lado |
  | `sys` read/pread64 | leitura de arquivos do mundo em pedaços pequenos | buffer de leitura do kernel/libc do guest |
  | `import` | chamadas de plataforma (assets, EGL, JNI) | já medido em §2.8/§2.9 |
- **Cuidados:** `sys` e `import` podem se sobrepor se um handler de import fizer
  syscall na thread do guest; `guest` é calculado como resto e nunca fica negativo
  (satura em 0). O `jit` continua sendo global, não por thread.
- **Critério de aceite:** num load, as três parcelas somadas mais `jit` devem
  chegar perto do `gap` (o `guest` é o resto), e a linha `sys:` deve dizer em qual
  syscall o carregamento esperou.
- **Status:** instrumentação pronta, build verde, não medida no aparelho.

### 2.15 Custo de upload de textura

- **Pergunta:** se o orçamento de §2.14 mostrar gráficos dominando, o custo é o
  driver copiando pixels (não há o que fazer daqui) ou é o container preparando o
  upload (há)?
- **Instrumentação:** as quatro chamadas de upload (`glTexImage2D`,
  `glTexSubImage2D`, `glTexImage3D`, `glTexSubImage3D`) marcam dois tempos por
  chamada: **container** (tudo antes de o driver ver os pixels — mapear a faixa do
  guest, empacotar quando ela está fragmentada, o `glPixelStorei` do caminho
  empacotado) e **driver** (a chamada em si). Também contam uploads e KB.
  ```
  tex: 412 uploads 18320 KB: container 96 ms, driver 240 ms
  ```
- **O que já foi corrigido por código:** o caminho empacotado alocava um
  `std::vector` do tamanho da imagem **por upload** (para um atlas de 16 MB:
  `malloc`, falta de página e `free` na frente da leitura do driver). O estágio
  passou a ser um bloco por thread reaproveitado (`ImageStaging()`), mesma
  ideia do `ThreadStagingPool` já existente para buffers. Nada muda no que o
  driver recebe: mesmos bytes, mesmo layout.
- **Como ler:**
  | Resultado | Conclusão |
  |---|---|
  | `container` ≪ `driver` | o custo é memória/GPU do driver; otimizar daqui não rende |
  | `container` comparável a `driver` | há trabalho nosso por upload; o próximo passo é o empacotamento página a página (`ImagePixels`) |
  | `KB` muito maior que o tamanho dos atlas do pack | o jogo reenvia textura que não mudou; aí sim um cache de upload seria ganho real |
- **Cuidados:** no caminho empacotado o `~UnpackDefaults` restaura 4
  `glPixelStorei` **depois** da marca, então eles entram no tempo de `driver` (~µs
  por upload, desprezível diante do `memcpy`); chamadas comprimidas
  (`glCompressedTexImage2D`/`3D`) ainda não são contadas nesta linha.
- **Status:** instrumentação e correção prontas, build verde, não medido no aparelho.

### 2.16 Menu a 30 fps

- **Pergunta:** menu é tela parada, mas o jogo a redesenha na taxa do painel — o
  mesmo calor de um mundo vivo para uma imagem que não muda.
- **Como decide:** cada quadro apresentado é classificado pelo que ele desenhou,
  somado no próprio caminho dos draws (`lenix::NoteDraw`, chamado pelo
  `CountDraw` do `guest_gles.cpp`). Frame de menu ≤ 4096 vértices e ≤ 512 draws;
  frame de mundo em MCPE passa de dezenas de milhares de vértices.
- **O que faz:** só quando o quadro é de menu o limite efetivo cai para
  `menuFps` (30 por padrão), e nunca abaixo do limite global se ele já for menor.
  Frame de mundo continua exatamente na taxa do jogador — o limite de menu só
  **diminui**, nunca aumenta nem impõe taxa à cena.
- **Onde mexe:** `lenix::PaceFrame()` depois do swap (mesma espera que o limite
  global já usava); nenhum trabalho é adicionado ao frame além de dois `atomic`
  no caminho dos draws, e só enquanto o limite de menu estiver armado.
- **Onde se ajusta:** painel do cliente → aba Desempenho → **"Menu a 30 fps"**
  (`Lenix.Config.menuFps`, 0 = desligado; o JNI `GuestNatives.lenix` leva o valor).
- **Como conferir no log** (uma linha por troca de veredito, com os números que a
  decidiram):
  ```
  gfx: frame de menu (37 draws, 812 vertices): limitado pelo menu
  gfx: frame de mundo (214 draws, 41820 vertices): sem limite de menu
  ```
- **Cuidado conhecido:** um frame de mundo muito vazio (só céu, por exemplo) pode
  cair abaixo do limiar e ser limitado a 30. Se isso acontecer, a linha acima
  mostra a contagem real: desligue a opção e anote o número no item da §4.
- **Status:** pronto e compilado; **não medido no aparelho**.

### 2.17 Invalidação de depth/stencil (GPU tile-based)

- **Pergunta:** numa GPU tile-based (todo Adreno e Mali) um render pass que termina
  sem invalidar escreve os tiles de depth/stencil de volta na memória. O jogo não
  invalida; o container agora invalida no lugar dele — mas só onde é seguro.
- **Duas metades:**
  1. **Do jogo:** `glInvalidateFramebuffer`/`glInvalidateSubFramebuffer` deixaram de
     ser no-op. Só os anexos de **depth e stencil** são repassados; cor continua
     engolida (foi a cor que deixou a janela preta no caso do Unity documentado no
     código).
  2. **Do nosso alvo:** ao compor o frame (nitidez/SMAA), o container descarta
     depth/stencil do próprio alvo antes de desenhar no backbuffer — ele sabe que
     só a textura de cor é lida depois.
- **Por que é seguro:** o guest já vive com essa semântica. Com
  `EGL_BUFFER_DESTROYED` (o padrão), depth e stencil do frame são indefinidos depois
  do swap; quem dependesse deles só funcionava em driver que os preservava.
- **Desligar:** `debug.armbat.preservedepth=1` faz o container voltar a preservar
  (útil se algum driver reclamar; o resto do jogo não muda).
- **Como medir:** é banda de memória, não tempo de CPU — comparação A/B de
  temperatura/consumo e de frametime com a bancada (§4), com e sem a prop.
- **Status:** compilado; **não medido no aparelho**.

### 2.18 Upscale Catmull-Rom (escala de render dentro do container)

- **Pergunta:** a "escala de renderização" reduz pixels, mas quem estica é o
  compositor com filtro bilinear — e o jogo ainda precisa ser *layoutado* para uma
  tela menor. Dá para reduzir os pixels desenhados e ampliar aqui dentro?
- **Mudou:**
  1. `guest_gles.cpp`: com a opção ligada, `glViewport` e `glScissor` são
     reduzidos por `escala/100` **só quando o framebuffer lógico do jogo é 0** (a
     janela). O retângulo que o jogo cobriu vira `image::NoteWindowViewport`, em
     frações da janela. Dentro dos FBOs do próprio jogo nada é tocado.
  2. `image_enhance.cpp`: um pass de tela cheia lê exatamente esse retângulo
     (16 taps Catmull-Rom, `u_uv` + `u_uv_span`) e escreve na janela inteira. A
     superfície entregue ao compositor volta a ser do tamanho do painel.
  3. `Enabled()` passou a incluir o upscale: com a opção ligada o alvo offscreen
     é interposto mesmo com efeito de imagem "Off".
  4. Painel (aba **Tela**): switch **Upscale Catmull-Rom**. A porcentagem é a
     mesma da "Escala de renderização".
- **Por que é melhor que o caminho antigo (canvas menor):** o layout e a
  densidade continuam os do painel (menu não é desenhado para um celular menor),
  o esticamento é cúbico em vez de bilinear, e o pass só estica quando o jogo
  realmente desenhou menor — um jogo que define o viewport uma única vez, antes de
  o container assumir a janela, aparece inteiro em vez de recortado.
- **Sinal:** `image: upscale at N% of the window`, `image: upscale pass ready`,
  `image: upscaling the presented frame WxH from a reduced frame`.
- **Interação:** ligado, o pass **substitui** nitidez/SMAA (o log avisa:
  `image: the upscale pass replaces the output effect`). Um kernel CAS ou a
  máscara de bordas do SMAA pressupõem que origem e destino têm a mesma grade de
  pixels.
- **Custo:** 16 amostras por pixel de saída num pass de tela cheia; o raster do
  jogo cai com o quadrado da escala (75% ⇒ ~44% dos pixels).
- **Critério de aceite:** menu e mundo com a mesma composição de antes (nada
  recortado, nada em canto), texto do menu legível com 75%, e frametime menor que
  com a escala antiga na mesma porcentagem.
- **Status:** compilado; **não medido no aparelho**.


### 2.19 Instrumentação fora do caminho do frame (e o que ela mentia)

- **Mudou:** o orçamento do `gfx: stall` passou a descrever o mesmo intervalo que
  o gap que ele reporta, os buckets de syscall passaram a ser **por thread**, e o
  log por chamada de EGL deixou de pagar mutex, mapa e montagem de string quando o
  nível de log não pede Debug. O scaffolding do ANGLE (`host_gl`) foi removido:
  era caminho de driver que, com GL em 0–4 ms por frame, não muda gargalo nenhum.
- **O que estava errado antes:** os instantâneos de `import/tex/sys` só eram
  atualizados quando havia stall, então o delta cobria segundos; e os buckets de
  syscall eram uma tabela global, somando as threads de carregamento. Foi assim
  que o log mostrou `gfx: budget 222 ms ... import 1974 ms/743218, sys 1299 ms` e
  `sys: futex=67495ms/210` dentro de um frame de 857 ms.
- **Sinal:** a soma dos componentes de `gfx: budget` tem de dar o gap
  (`budget 142 ms: guest 134, import 6, gl 0, sys 2`), e nenhum `sys:` pode passar
  do gap.
- **Pesado, para nunca deixar ligado em uso normal:** `debug.armbat.pcsample=1`
  força `enable_cycle_counting` no Dynarmic (contagem de ciclos por bloco) para
  poder amostrar PC; `debug.armbat.profile=1` paga um relógio por import para
  preencher os buckets. Os dois são de diagnóstico.
- **Medição no aparelho (SM-A576B, 2026-12-08), build limpo e props em zero:**
  `./scripts/bench.sh 30 --settle 100 --samples 2 --label limpo` →
  63,6 FPS / 37,8 ms de CPU por frame (amostra 1, mundo ainda fazendo streaming) e
  75,5 FPS / 18,7 ms de CPU por frame (amostra 2).
- **Diagnóstico que sobrou desta sessão:** o frame é **um núcleo só** de código do
  guest (`budget 143 ms: guest 138`) com o processo inteiro em ~1,2 de 8 núcleos;
  GL responde por 0–4 ms. Afinidade de cluster, invalidação de depth/stencil,
  upscale e troca de driver não podem mover esse custo — o alvo real é o tempo de
  CPU do guest (L4).
- **Status:** medido no aparelho.

---

## 3. Fila de código (sem aparelho)

| # | Item | Onde | Critério de pronto |
|---|---|---|---|
| 1 | ~~Build verificado depois do último lote~~ | `mc128` (`./gradlew :app:assembleDebug`) | **feito** — build verde em 08/12 |
| 2 | ~~Commit do lote (amostrador, stall, caches)~~ | — | **feito** — `29b758a` em `main` |
| 3 | ~~Patch do Dynarmic rastreado~~ | `scripts/patches/dynarmic/block-executed.patch` | **feito** — `fetch-deps.sh` aplica/desfaz, árvore limpa testada |
| 4 | ~~Por que o cache de assets acerta pouco~~ | `runtime/src/hle/guest_android.cpp` | **feito por código** — teto de ociosas 64⇒8192 (pack inteiro), refcount na seção crítica, evicção O(1); falta medir (§2.8) |
| 5 | ~~AConfiguration com backend no host~~ | `guest_android.cpp` | **feito** — 40 entry points são a função da plataforma (§2.10) |
| 6 | ~~Shim `libGLESv3.so`~~ | `runtime/CMakeLists.txt`, `guest_sysroot.cpp`, `elf32_loader.cpp` | **feito** — gerado do stub do NDK e embutido (§2.11) |
| 7 | ~~Fila de input só com a primeira janela~~ | `guest_container.cpp` (`SetNativeWindow`) | **feito** — um callback 11 por lançamento (§2.12) |
| 8 | ~~Custo de shader no load (144–192 compilações)~~ | `guest_gles.cpp` | **feito** — contagem exata + texto aprendido aplicado no `glShaderSource` (§2.13); falta medir |
| 9 | ~~O que domina o stall além de assets e shaders~~ | `hle.cpp`, `guest_kernel.cpp` | **feito** — orçamento por thread (import/gl/sys/guest) e buckets de syscall (§2.14); falta medir |
| 10 | ~~Custo de upload de textura: container × driver~~ | `guest_gles.cpp` | **feito** — tempo separado por upload, uploads/KB contados e estágio reaproveitado (§2.15); falta medir |
| 11 | ~~Upscale espacial no composite~~ | `guest_gles.cpp`, `image_enhance.cpp`, painel | **feito** — Catmull-Rom 4×4 sobre o retângulo que o jogo desenhou, canvas do tamanho do painel (§2.18); falta medir |

Itens 4–8 entram aqui de novo, um por um, com o sinal que os prova.

### 3.1 Como verificar o patch do Dynarmic sem aparelho

```bash
# o patch aplica numa árvore limpa?
git -C mc128/third_party/dynarmic apply --check --reverse scripts/patches/dynarmic/block-executed.patch
# o script reconhece "já aplicado" e não duplica
bash -n scripts/fetch-deps.sh
```

O `fetch-deps.sh` desfaz os patches antes de atualizar a dependência e os reaplica
em seguida; se um patch deixar de aplicar (commit novo no Dynarmic), ele para com
erro em vez de seguir com um build que não corresponde ao código.

## 4. Fila que exige o aparelho

| # | Item | Comando/sinal |
|---|---|---|
| A | Bancada A/B do cache de assets e diretórios | `./scripts/bench.sh 30 --settle 95 --samples 2 --label cache` |
| B | A/B da page table | mesma bancada, com e sem `debug.armbat.pagetable=1` |
| C | A/B de `-O3`/LTO/PGO | mesma bancada, `-ParmbatOptimize=OFF` como controle |
| D | Tempo de tradução real no load | `gfx: stall ... (jit ... insn, ... ms)` com `pcsample=1` |
| F | Orçamento do stall: quanto é guest, gl, sys | `gfx: budget` + `sys:` (§2.14) |
| G | Upload de textura: container ou driver | `tex: ... container ... driver ...` (§2.15) |
| H | Menu a 30 fps: o veredito acerta menu e mundo | `gfx: frame de menu/de mundo ...` (§2.16) |
| I | Invalidação de depth/stencil: ganho de banda | A/B com `debug.armbat.preservedepth=1` (§2.17) |
| J | Upscale Catmull-Rom: nitidez e frametime | `image: upscaling ... from a reduced frame` + bancada com 100% e 75% (§2.18) |
| E | Zerar as props ao fim de cada sessão | `debug.armbat.profile`, `.pcsample`, `.pagetable`, `.ticks` |

---

## 5. Todos os planos em aberto

Além da fila acima, o que está planejado e ainda não começou (detalhe nos docs
citados):

| Plano | Estado | Doc |
|---|---|---|
| L1 — paridade com o ZettaBridge (page table, flags, PGO, diff upstream) | implementado, falta medir | `PLAN-PERFORMANCE.md` |
| L2 — onde a thread roda (afinidade por cluster) | base feita, falta tuning por SoC | idem |
| L3 — ANGLE: GLES 3.0 sobre Vulkan | encanamento feito e **removido**: com GL em 0–4 ms por frame neste aparelho, trocar de driver não muda o gargalo; volta no dia em que a GPU for o limite | idem |
| L4 — AOT das funções quentes ("recompilação estática" aplicada ao jogo) | não começou; precisa do perfil com símbolos fechado | idem |
| L5 — LOD e algoritmos no binário | não começou | idem |
| L6 — apresentação: upscale espacial **feito** (§2.18), falta medir; frame gen não começou | falta medir | idem |
| Render nativo JNI → GLES (fases 0–5) | fase 3 em andamento | `PLAN-NATIVE-RENDER.md` |
| Fase 6 — build x86_64 do container como ambiente de teste | planejada, **parada por decisão** | idem |
| Ports do upstream (AConfiguration, `libGLESv3`, input) | os três portados (§2.10–§2.12) | §3 itens 5–7 |
| Cache persistente de código / tiers (FBox/FEXCore-style) | avaliado e adiado: o Dynarmic não serializa blocos e o custo a atacar é a tradução inicial, ainda não medida | — |
| Corte do supérfluo + recompilação estática do container | aspiracional | — |

## 6. Como adicionar um item

1. Escreva a mudança.
2. Acrescente uma seção em §2 com: **mudou**, **sinal** (linha de log, prop ou
   número), **critério de aceite** e **status**.
3. Se o sinal só existe com aparelho, mande para §4 em vez de §2.
4. Nunca marque "medido" sem o número colado aqui.

## 7. Roteiro de medição no aparelho (§2.14 a §2.18)

Uma sessão de logcat responde todos eles. O que muda entre os itens é a prop e a
linha que se procura.

### 7.0 Preparação (uma vez por sessão)

```bash
pkg=com.mojang.minecrlenix
adb shell setprop debug.armbat.log info
adb shell setprop debug.armbat.profile 1        # liga o relógio por import e o orçamento
adb logcat -c
adb logcat -v time -s Armbat > /tmp/sessao.log &   # ou: adb shell tail -f /sdcard/armbat/logs/current.log
adb shell am force-stop $pkg
adb shell am start -n $pkg/dev.armbat.MainActivity
```

- `debug.armbat.profile 1` é o que **faz existir** `gfx: budget`, `gfx: imports`,
  `tex:` e `sys:` — sem ele o relógio por chamada fica desligado e essas linhas não
  aparecem.
- O relógio por import custa caro: **não** compare frametime com a prop ligada.
  Para FPS/consumo use `./scripts/bench.sh` (que a desliga).
- O trabalho é do processo `:guest` (`pidof $pkg:guest`), não da Activity.

### 7.1 §2.14 — orçamento do stall (guest × import × gl × sys)

1. Deixe o jogo abrir até o menu **sem tocar na tela** (o stall de load é o que se
   quer medir) e espere uma linha `gfx: stall` com valor ≥ 1000 ms.
2. Copie a linha `gfx: stall` **e as três seguintes** (`gfx: budget`,
   `gfx: imports`, `tex:`), mais a linha `sys:` quando existir.

```bash
grep -E "gfx: stall|gfx: budget|gfx: imports|tex:|sys:" /tmp/sessao.log | tail -20
```

Critério: `import + gl + sys + jit` devem somar perto do `gfx: budget`; a
diferença é `guest` (código do jogo). Se `guest` dominar, não há mais o que tirar
do container naquele stall.

### 7.2 §2.15 — upload de textura (container × driver)

Mesma captura da 7.1. A linha é:

```
tex: <n> uploads <KB> KB: container <ms> ms, driver <ms> ms
```

- `container` é o custo **nosso** (o que a otimização pode remover);
  `driver` é o `glTexSubImage2D` em si.
- Cole duas linhas consecutivas de load e uma de mundo (pós-load). Critério: o
  `container` por upload deve ser fração de milissegundo depois do estágio
  reaproveitado; se o `driver` dominar, o gargalo é banda e não há o que fazer no
  HLE.

### 7.3 §2.16 — menu a 30 fps: o veredito acerta?

1. Painel (aba **Desempenho**): "Menu a 30 fps" ligado; limite de FPS **Livre**.
2. Fique 30 s no menu, abra um mundo, fique 30 s parado, abra o inventário, volte
   ao mundo.
3. Cole **todas** as transições de veredito:

```bash
grep "gfx: frame " /tmp/sessao.log
```

```
gfx: frame de menu (37 draws, 812 vertices): limitado pelo menu
gfx: frame de mundo (214 draws, 41820 vertices): sem limite de menu
```

Critério: durante o menu nenhuma linha "de mundo" (e o HUD mostra ~30 fps); ao
entrar no mundo, uma linha "de mundo" e o FPS sobe. Se o menu imprimir "de mundo",
os números da linha dizem qual dos dois limiares (`4096` vértices / `512` draws)
está errado — anote a linha e o momento.

### 7.4 §2.17 — invalidação de depth/stencil: ganho de banda

Não há contador para isso: mede-se consumo/temperatura e frametime, com e sem.

1. `adb shell setprop debug.armbat.preservedepth 0` (padrão: invalida) e rode a
   bancada: `./scripts/bench.sh 60 --settle 95 --samples 3 --label invalidando`.
2. `adb shell setprop debug.armbat.preservedepth 1` (preserva, como era antes) e
   rode de novo: `--label preservando`.
3. Cole os dois blocos de resultado e o modelo/SoC que o script imprime.

Critério: mesmo FPS (a bancada fixa a cena); o que muda é `CPU/frame` e o consumo
medido fora do script (bateria/temperatura depois de 10 min). Sinal de regressão
visual — qualquer coisa preta ou faltando — significa que algum driver precisava
do depth; aí a prop fica em `1` para aquele aparelho.

### 7.5 §2.18 — upscale Catmull-Rom

1. Painel (aba **Tela**): "Escala de renderização" em **75%** e "Upscale
   Catmull-Rom" **ligado**. Reabra o jogo.
2. Cole as linhas:

```bash
grep "image: " /tmp/sessao.log
```

```
image: upscale at 75% of the window
image: upscale pass ready
image: upscaling the presented frame 1080x2400 from a reduced frame
```

3. Compare, na mesma cena e mesma posição: (a) 100% sem upscale, (b) 75% com
   upscale, (c) 75% sem upscale (caminho antigo, canvas menor). Use
   `./scripts/bench.sh 45 --settle 95 --samples 2 --label 75-upscale` para cada.
4. Cole os três resultados e um print da tela do menu em cada caso.

Critério: (b) deve ser visivelmente mais nítido que (c) e com frametime próximo;
se `image: upscaling ...` não aparecer, o jogo não redefiniu o viewport depois de
o container assumir a janela (anote: significa gargalo no `glViewport` do motor,
não no pass).

### 7.6 O que colar em cada item

Para cada medição, cole no fim da seção correspondente:

1. modelo e SoC (primeira linha do `bench.sh`);
2. as linhas de log do item (§7.1–§7.5);
3. o bloco `resultado [label]` inteiro da bancada;
4. versão do app (`adb shell dumpsys package $pkg | grep versionName`) e o commit
   (`git -C mc128 log --oneline -1`).

### 7.7 Limpar as props ao fim

```bash
for p in profile pcsample pagetable ticks preservedepth; do
    adb shell setprop debug.armbat.$p 0
done
adb shell setprop debug.armbat.log warn
```

Deixar `profile` ligado muda o frametime de toda sessão seguinte.
