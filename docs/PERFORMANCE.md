# Performance

## Medições

Ambiente de desenvolvimento: Waydroid **x86_64**, Mesa/radeonsi, 1920×1080, sem
aceleração de vídeo — ou seja, **tradução dupla** (NDK translation + Dynarmic).

| Cena | FPS |
|---|---|
| Menu principal (limitado a 60) | **60** |
| Dentro do mundo, chunks carregados | **~44** |
| Carregamento de mundo (picos de I/O) | 5–15 |

Em arm64 real o caminho tem uma tradução a menos, e é aí que os números mudam de
patamar. No aparelho de teste (arm64, tela de 144 Hz), lendo o mesmo contador em
10 912 amostras de sessões reais:

| Situação | FPS |
|---|---|
| Limite em 60 Hz | mediana **59,9** (mín. 57, máx. 60,6) |
| Limite em 144 Hz | trechos sustentados de **143–145** |
| Limite em 120 Hz | trechos de **112–120** |

Ou seja: a taxa acompanha o limite escolhido no painel — a parede é a tela, não
o container. As quedas (20–50 FPS, e picos isolados menores) aparecem em troca
de tela, abertura de mundo e carregamento de chunks.

Como medir (o container registra um contador a cada 60 swaps):

```bash
adb shell grep "gfx: eglSwapBuffers" /sdcard/armbat/logs/current.log | tail -2
```

## Onde o tempo vai

1. **JIT** — o jogo é grande e quente; cada frame atravessa dezenas de milhares de
   blocos traduzidos. Dynarmic compila por bloco, com cache compartilhado.
2. **Fronteira HLE** — cada chamada de GL e de libc é uma travessia com validação
   de ponteiros. Chamadas triviais (`glGetIntegerv`, `glBindBuffer`) custam mais
   aqui do que no aparelho.
3. **Upload de textura** — atlas grandes copiados do guest para o host.
4. **Tradução dupla** (só no Waydroid) — o app arm64 inteiro é traduzido antes.

## Perfil por import (`debug.armbat.profile`)

O container sabe dizer quanto tempo cada chamada de plataforma custa. O custo de
um relógio por chamada é maior que o de várias das chamadas medidas, então a
amostragem é de uma em cada dezesseis:

```bash
adb shell setprop debug.armbat.profile 1     # precisa reiniciar o app
adb shell setprop debug.armbat.log info
adb shell grep "gfx: profile" /sdcard/armbat/logs/current.log | tail -3
```

A linha sai a cada 600 swaps (dez segundos a 60 Hz) e traz os dez imports mais
caros no formato `nome=custo_médio_ns/amostras`, somando todas as threads. Sem a
propriedade, `profile` fica `none` e o caminho quente não lê relógio nenhum.

## O que já foi feito

- Atributo de client array não mapeado **não recusa** mais o frame (a tela preta).
- Uploads de textura copiados em layout **empacotado**, com os parâmetros de
  unpack neutralizados durante a chamada: sem trabalho extra do driver e sem
  deslocamento de atlas.
- `glDrawElements` resolve o element buffer uma vez e reutiliza.
- Formatos de textura não dimensionados traduzidos no `glTexStorage*` com
  fallback, evitando `GL_INVALID_ENUM` e realocação.
- Strings de versão coerentes com o contexto (ES 2.0), o que evita caminhos de
  código ES 3 do jogo no driver.
- `image_enhance` desligado por padrão (custo de cópia por frame sem ganho).
- Canvas `auto` segue o lado curto do painel (teto 1080p) em vez de 1080p fixo:
  numa tela 720p isso é 2,59 MP → 1,15 MP por frame, com o mesmo layout em dp.
- O thread que apresenta pode ser fixado no cluster mais rápido do aparelho
  (opção **Núcleos rápidos** no painel, ligada por padrão).
- O caminho de GL/EGL saiu do anel de chamadas recentes: eram milhares de
  registros por frame empurrando para fora as chamadas do sistema que um
  relatório de falha precisa ler.
- `Mapped()` guarda por thread a última faixa validada, invalidada pela geração
  da arena. Um draw pergunta pela mesma faixa em cada atributo e um upload pela
  mesma textura em cada mip level; o caminho de páginas era pago de novo a cada
  pergunta.
- O staging de upload vem de um bloco reaproveitado por thread, em vez de uma
  alocação na arena (com lock e mapeamento de páginas) por mip level.
- `-O3` com LTO thin no container e no dynarmic (`-ParmbatOptimize=OFF`
  reproduz o build antigo, para A/B), e PGO pronto
  (`ARMBAT_PGO=generate`/`use`) para a rodada instrumentada no aparelho.
- Tick por bloco desligado: o JIT não chama mais o host no fim de cada bloco só
  para contar tempo. No SM-A576B, 8 chunks, mesmo APK: 13,9–14,2 ms de CPU por
  frame e 89,5–93,3 FPS, contra 15,3 ms e 83,4 FPS com o tick ligado.
- A thread que apresenta pede prioridade de exibição uma vez, no primeiro swap.
  Sem perfil medido ainda, o efeito é desconhecido: nos aparelhos em que o limite
  de `nice` do processo permite, reduz jitter; onde não permite, a chamada é
  recusada e registrada em `debug`.

O plano completo — paridade com o ZettaBridge, ANGLE sobre Vulkan, AOT das
funções quentes do binário, LOD e apresentação — está em
[PLAN-PERFORMANCE.md](PLAN-PERFORMANCE.md). A revisão que o originou está em
[PERFORMANCE-REVIEW.md](PERFORMANCE-REVIEW.md).

## Próximas alavancas

| Alavanca | Ganho esperado | Risco |
|---|---|---|
| Prioridade da thread de render (`setpriority -16` no primeiro swap) | reduz jitter com carga de chunks | baixo |
| Contador atômico de client arrays em vez de varredura com lock por draw | médio em cenas com muitos draws | baixo |
| Cache do binding de element buffer por VAO | baixo/médio | médio (estado por VAO) |
| Reuso de buffers de staging (hoje cada cópia aloca) | médio em uploads | baixo |
| Blocos de JIT maiores / inline cache | alto | alto |

### x86_64 e Waydroid

Compilar `libzbridge`/container para **x86_64** elimina uma das traduções e é o
maior ganho isolado em ambientes de teste. O ZettaBridge já possui backend x64 do
Dynarmic (usado no build de testes dele); falta empacotar o app com
`abiFilters += "x86_64"`.

## Bancada de medir

`scripts/bench.sh` mede o container no aparelho sem nenhuma ferramenta externa:
o FPS sai do contador de swaps que o próprio runtime incrementa, e o custo de CPU
por frame sai de `/proc/<pid>/stat` do processo `:guest` (todos os threads). Com
vsync ligado o FPS satura no painel, então o número que compara builds é o CPU
por frame.

```bash
./scripts/bench.sh 30 --samples 3 --label antes     # 3 amostras, mesma sessão
./scripts/bench.sh 30 --pagetable                   # A/B da page table do JIT
./scripts/bench.sh 30 --settle 60                   # esperar mais o carregamento
```

Para comparar flags de compilação, o mesmo comando nos dois builds:

```bash
./gradlew :app:assembleDebug -ParmbatOptimize=OFF   # -O2 sem LTO (o de antes)
./gradlew :app:assembleDebug                        # -O3 + LTO (o de agora)
```

## Perfil

O build aceita Tracy (`third_party/tracy`). Para perfil de CPU:

```bash
./scripts/build.sh --tracy   # habilita as zonas de instrumentação
```

O gargalo aparece concentrado em `A32Machine::Run` e nas entradas de HLE de GL.

## O gargalo do 1.2.8: um núcleo só

Medido com o contador de `gfx: eglSwapBuffers` e com os contadores de
mutex/cond do HLE (`stats`). O frame não é limitado pela GPU nem pela tradução:
é limitado por **um núcleo de CPU**. O guest faz o trabalho todo numa thread e
o `budget` de 143 ms por frame (≈7 fps em 60 Hz) é gasto quase inteiro nela.

Consequências práticas:

- mexer no renderizador não muda o FPS: quem espera é a thread do guest;
- `MALLOC_CONF` do jemalloc é lido de `debug.armbat.mallocconf` antes do
  primeiro `malloc` do guest (`runtime/src/bionic/bionic_boot.cpp`), porque o
  purge padrão devolve páginas ao kernel e transforma alocação em I/O;
- medir em x86_64 (Waydroid) custa uma tradução extra: os números de FPS de lá
  são piso, não teto.
