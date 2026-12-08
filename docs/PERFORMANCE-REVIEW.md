# Revisão de performance

O que este documento responde: por que o port roda a 144 FPS num aparelho forte e
a ~20 num Redmi/Realme/A05, o que já está no limite, o que ainda dá ganho e como
medir cada passo. Ele olha o caminho de um frame inteiro, não só o JIT.

## O frame, do guest até a tela

```
libminecraftpe.so (A32/Thumb-2 + NEONv1)
        │  blocos traduzidos pelo dynarmic
        ▼
   A32Machine::Run ──► SVC ──► HLE (gl*, egl*, libc, kernel)
                                 │  dlsym do driver
                                 ▼
                          GPU do aparelho
                                 │
                          eglSwapBuffers (HLE)
                                 │
                     SurfaceView do host (sem cópia)
```

Cada chamada de plataforma é uma travessia guest→host; cada instrução do jogo é
uma instrução traduzida. Não existe caminho nativo: o custo de CPU por frame é o
do JIT mais o das travessias.

## O que já está no limite (verificado no código)

Isto não é lista de intenções: cada item foi lido na fonte antes de entrar aqui.

| Item | Onde | Por que já está bom |
|---|---|---|
| Endereço direto no fastmem | `third_party/dynarmic/backend/arm64/a32_address_space.cpp` fixa `fastmem_address_space_bits = 32` e `silently_mirror_fastmem = true` | O acesso vira `LDR/STR [base + addr]`: sem máscara, sem compare, sem branch por acesso |
| Arena de 4 GiB | `kernel/guest_memory.cpp` (`kAddressSpace = 1ull << 32`) | Todo endereço de 32 bits do guest cai dentro da arena, que é o que torna o espelhamento acima seguro |
| Block linking, RSB, fast dispatch, IR opts | `A32Machine::Config` (`a32_machine.cpp`) + `all_safe_optimizations` | Um laço interno do jogo não volta ao dispatcher a cada bloco |
| `check_halt_on_memory_access` | `emit_arm64_memory.cpp` (só nos caminhos de fallback) | Custa no acesso que já fez chamada de host, não no fast path |
| Cache de código | `a32_machine.cpp` — 128 MiB (16 MiB no JIT aninhado) | Não há thrash de recompilação em jogo normal |
| Dispatch de HLE | `hle.cpp` — índice empacotado + cache de nome por endereço | Sem hash por chamada e sem lock no caminho quente |
| Swap | `guest_android.cpp` — `eglSwapBuffers` | Um `setpriority` quando o slider muda, um swap, um contador; nenhuma leitura de framebuffer |
| Pós-processamento | `image_enhance.cpp` — desligado por padrão | Desligado, **nenhuma** chamada de EGL/GL é feita |
| Apresentação | `GuestLauncher` — `SurfaceView` | O frame vai direto para o compositor, sem o copy de textura de um `TextureView` |
| HUD | `LenixOverlay` | Redesenha a cada 250–2000 ms, não por frame |

## O que pesa, em ordem

### 1. O guest é NEON, e NEON no dynarmic é caro

`llvm-readelf -A` no `libminecraftpe.so` do archive (45 MB) diz o que o binário
espera:

```
TagName: THUMB_ISA_use        Description: Thumb-2
TagName: FP_arch              Description: VFPv3
TagName: Advanced_SIMD_arch   Description: NEONv1
```

Meshing de chunk, matrizes, interpolação e `memcpy` do jogo passam por NEON. O
dynarmic executa A32 NEON corretamente, mas com bem menos folga que o escalar
equivalente — é o maior componente de `A32Machine::Run`, que já é o maior
componente do frame.

Consequência prática: num aparelho forte o frame cabe nos 6,9 ms de um limite de
144 Hz; num SoC de entrada (Cortex-A55/A75 em 2+6) o mesmo trabalho leva 3 a 4
vezes mais, e é exatamente aí que aparecem os ~20 FPS. Não é um bug do port, é a
física do JIT nesta classe de aparelho — o que dá para fazer é reduzir o número
de pixels (abaixo) e o número de instruções traduzidas (plano, item 5).

### 2. Pixels: o canvas era 1080p mesmo em tela 720p — **corrigido**

`GuestLauncher.virtualSize`, resolução `auto`: o canvas saía de um par fixo
1080×1920 esticado ao aspecto do painel. Numa tela de 720×1600 isso vira
2400×1080 — 2,59 MP desenhados para um painel de 1,15 MP, com o compositor
reduzindo o frame de volta. Mais que o dobro do trabalho de GPU por frame, sem
um pixel a mais na tela.

Agora o `auto` segue o lado curto do painel, com teto de 1080p:

| Painel | Canvas antes | Canvas agora | Pixels |
|---|---|---|---|
| 720×1600 | 2400×1080 | 1600×720 | 2,59 MP → **1,15 MP** |
| 1080×2400 | 2400×1080 | 2400×1080 | igual |
| 1440×3200 | 2400×1080 | 2400×1080 | igual |

O layout não muda: a densidade virtual acompanha o lado curto (o bucket mais
próximo), então 720 px em 320 dpi e 1080 px em 480 dpi continuam dando os mesmos
360 dp de largura. Telas de 1080p para cima ficam como estavam — nelas o
limitador é a CPU, e baixar a resolução só borraria a imagem.

### 3. O alocador do guest é first-fit com mutex global

`heap/guest_heap.cpp`: lista única de blocos livres, primeira adaptação,
`std::lock_guard` em toda operação. Com o heap fragmentado por horas de jogo, um
`malloc` varre a lista até achar um bloco; e o `operator new` do jogo é esse
`malloc`. É o candidato número um a ganho de CPU real, e o único que precisa de
um perfil antes de mexer (ver "Como medir").

### 4. A fronteira HLE

Cada chamada de GL custa: SVC → índice → `HleCall` → quatro stores atômicos de
diagnóstico → `fetch_add` do censo → `std::function` → ponteiro do driver. São
dezenas de nanossegundos por chamada, e um frame do MCPE faz milhares. Não é o
grosso do frame, mas é a parte mais fácil de cortar (item 6).

### 5. Escalonamento: ninguém diz em que núcleo rodar

Em big.LITTLE o thread que apresenta pode ser escalado num A55 mesmo com um A75
ocioso, e o frame inteiro depende dele. Não há `sched_setaffinity` em lugar
nenhum do container.

## Como medir (o que falta para decidir com número, não com opinião)

1. **Perfil nativo no aparelho fraco** — é o que separa "JIT" de "driver":

   ```bash
   adb shell simpleperf record -p $(adb shell pidof com.mojang.minecrlenix) \
       --duration 20 -g -o /data/local/tmp/perf.data
   adb shell simpleperf report -i /data/local/tmp/perf.data --sort dso,symbol | head -40
   ```

2. **Perfil por import do container** (já existe, ver `docs/PERFORMANCE.md`):

   ```bash
   adb shell setprop debug.armbat.profile 1
   adb shell setprop debug.armbat.log info
   adb shell grep "gfx: profile" /sdcard/armbat/logs/current.log | tail -3
   ```

3. **Contador de swaps** (FPS real, não estimado): o container escreve
   `gfx: eglSwapBuffers N` a cada 60 swaps.

4. **Tracy**, com `./scripts/build.sh --tracy`: mostra o tempo de `guest.run`
   contra as zonas de HLE no mesmo eixo.

O que ainda **não** foi medido: a divisão exata entre JIT e HLE num aparelho de
entrada, e o custo do `malloc` do guest. Sem esses dois números, os itens 3 e 6
do plano são aposta, e por isso vêm depois dos itens 2 e 4.

## Plano, em ordem de ganho por risco

| # | Mudança | Ganho esperado | Risco | Como verificar |
|---|---|---|---|---|
| 1 | Canvas `auto` segue o painel (teto 1080p) | **até 2,5× menos pixels** em tela 720p | baixo | comparar FPS e o tamanho do canvas no log |
| 2 | Afinidade do thread que apresenta nos núcleos rápidos — **feito** (`lenix::ApplyCoreAffinity`, opção no painel) | 1,3–2× em big.LITTLE de entrada | baixo/médio | FPS no aparelho fraco, com e sem a opção |
| 3 | Escala de render automática (75%) em aparelho de entrada | 25–40% de GPU | baixo | FPS e nitidez percebida |
| 4 | Bins por tamanho no `guest_heap` | médio em jogo longo (chunks) | médio | simpleperf em `GuestHeap::Alloc` |
| 5 | Cortar store atômico e censo por chamada de GL | 1–3% | baixo | `gfx: profile` antes/depois |
| 6 | JIT: blocos maiores, inline cache de dispatch, cycle counting só sob demanda | 5–15% | alto | Tracy + selftests de A32 |

Itens 1 e 2 feitos. O item 3 é configuração e cabe no painel do Lenix; 4, 5 e 6
pedem o perfil do item 1 acima antes de começar.

As camadas maiores — paridade com o ZettaBridge, ANGLE sobre Vulkan, AOT das
funções quentes com Ghidra/Python, LOD e apresentação (upscale e frame gen) —
estão em [PLAN-PERFORMANCE.md](PLAN-PERFORMANCE.md), com metas em
milissegundos e o gate de cada uma.

## Fora de performance

O único item do roadmap que não é desempenho e continua aberto é **Xbox Live**
(login e serviços online). Som, multijogador local, armazenamento, mouse e
teclado estão de pé.
