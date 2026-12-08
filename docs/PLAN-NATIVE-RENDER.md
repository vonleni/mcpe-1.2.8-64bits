# Plano: renderização nativa (ponte JNI → GLES direto)

> Objetivo: o desenho do jogo sai do container o mais direto possível para o
> driver GLES do aparelho, com **zero cópia** na fronteira e **zero ida ao Java
> por frame**. O que continua traduzido é a CPU do jogo (isso é o projeto);
> tudo o que envolve GPU passa a ser caminho nativo.

## 1. Onde estamos

Hoje o caminho de um `glDrawElements` do jogo é:

```
guest ARM32 (JIT)
  └─ PLT → stub de 8 bytes  [SVC #id][BX LR]
        └─ trap: o JIT sai do bloco traduzido
              └─ Dispatch(index) → std::function<void(HleCall&)>
                    └─ handler em guest_gles.cpp
                          ├─ call.Arg(i)          (lê r0..r3 / pilha)
                          ├─ valida ponteiro       (call.Mapped)
                          └─ driver GLES do host
```

E a apresentação:

```
eglSwapBuffers (guest)
  └─ image::Present  → blit de pós-processamento (image_enhance/SMAA)
        └─ eglSwapBuffers do host
```

### Custo por chamada (a medir antes de otimizar)

| Etapa | Custo esperado | Observação |
|---|---|---|
| saída do bloco traduzido (SVC) | dezenas de ns | inevitável na arquitetura |
| `DispatchIndex` | ~poucos ns | índice em `std::vector` |
| `std::function` | ~2–5 ns + sem inline | indireção dupla, impede inline do handler |
| `call.Arg(i)` | ~1 ns cada | leitura de registrador/pilha |
| handler + validação | depende | `Mapped()` faz busca de faixa |
| driver GLES | dominante | trabalho real |

Referência de escala: o mundo em 1.2.8 emite **~200 mil draws** em poucos
minutos e o menu a 60 fps já satura um núcleo com a tradução.

## 2. O que "nativo via JNI" significa aqui

Não é reescrever o renderer do jogo. É mudar **quem é dono da superfície e do
contexto** e **como a chamada atravessa a fronteira**:

1. **Superfície e contexto EGL vivem no código nativo do app** (`ANativeWindow`
   obtido uma vez de `Surface` via JNI), num **thread de render dedicado**.
2. O Java só recebe **eventos de ciclo de vida** — `surfaceCreated`,
   `surfaceChanged`, `surfaceDestroyed`, `lowMemory`, `pause/resume`.
   **Nenhuma chamada Java por frame.**
3. As chamadas GLES do guest continuam resolvidas por ponteiro de host (já é o
   caso), mas o **despacho** deixa de pagar `std::function` e a validação pesada
   no caminho quente.
4. `image_enhance`/SMAA só roda se o custo do blit se pagar: o padrão passa a ser
   desenhar direto na superfície.

## 3. Fases

Cada fase é independente e entra sozinha, com medição antes/depois. A ordem é por
ganho sobre risco.

### Estado da execução (2026-12-07)

Nada foi medido: a validação em aparelho está adiada de propósito, então a fase 0
entrega o instrumento, não o número.

| Fase | Estado | O que existe no código |
|---|---|---|
| 0 Instrumentação | ✅ | `debug.armbat.profile=1` arma a contagem de tempo por import, amostrada 1 em 16, e imprime `gfx: profile …` a cada 600 swaps com os dez mais caros. Desligada por padrão: um `clock_gettime` em toda chamada custa mais que as chamadas baratas. |
| 1 Despacho sem `std::function` | 🟡 | A entrada sem type erasure existe: `AddFast` guarda um ponteiro de função e `DispatchIndex` o chama direto. **25 handlers** já estão nela, sem mover uma linha de corpo: `glBindBuffer`, `glDrawArrays` e `glDrawElements`; os 15 de atributo e client array (`glVertexAttribPointer`, `glVertexAttribIPointer`, `glEnable/DisableVertexAttribArray`, `glEnable/DisableClientState`, `glVertexPointer`, `glColorPointer`, `glTexCoordPointer`, `glNormalPointer`, `glPointSizePointerOES`, `glMatrixIndexPointerOES`, `glWeightPointerOES`, `glPixelStorei`, `glReadPixels`), que leem `g_gles_state`; os 4 de textura sem captura (`glBindTexture`, `glActiveTexture`, `glTexParameteri`, `glGenerateMipmap`); e os 3 uploads (`glTexImage2D`, `glTexSubImage2D`, `glCompressedTexImage2D`), que leem o registry de `g_gles_registry`. Os demais continuam em `std::function`: a receita é a mesma, mas só vale para quem captura nada além do estado, e sem execução de validação o resto não paga o risco. |
| 2 Trap curto | 🟡 | Caminho de GL/EGL fora do anel de chamadas recentes (continua no `last_index_`, que é o que relatórios de falha leem) e classificação por import decidida no registro, em vez de `rfind` por chamada. `Mapped()` guarda por thread a última faixa validada, com a geração da arena como chave. O cache de `Entry*` no GOT não foi feito. |
| 3 Ponte de superfície nativa | 🟡 | As duas metades estão escritas, atrás de `debug.armbat.renderbridge` (desligado por padrão). `armbat::RenderBridge` (`runtime/src/jni/render_bridge.cpp`) dá `1`: a janela é um `shared_ptr` com referência e geração próprias, `windowCreated`/`windowDestroyed` anexam e desanexam, e um swap sem superfície é recusado em vez de ir ao driver com uma janela morta. `armbat::RenderQueue` (`runtime/src/hle/render_queue.cpp`) dava `2`: no primeiro `eglMakeCurrent` o contexto era liberado na thread do guest e tomado por uma thread de render, e a partir daí `DispatchIndex` transformava todo import gráfico (e o swap) em RPC para ela, com o chamador bloqueado. Medido em aparelho: ~10 fps contra 60 do caminho direto, com artefatos de desenho; o pedido agora é recusado e o caminho direto fica. A ponte (`=1`) rodou a 60 fps no menu e em mundo. |
| 4 Estado e cópias | 🟡 | O staging de upload agora vem de um bloco por thread, reaproveitado, em vez de uma alocação na arena por mip level (com queda para a arena quando o bloco já está em uso). Shadow state de binds não foi feito. |
| 5 JIT e threads | 🟡 | A thread que apresenta pede prioridade de exibição (`setpriority -4`) uma vez, sem falhar a inicialização se o sistema recusar. Blocos de JIT, fastmem e promoção de blocos quentes não foram tocados: alto risco e sem perfil em mãos. |
| 6 x86_64 | ⏳ | Nada. Depende de um build x86_64 do container + ZettaBridge, que não é produzido por este repositório. |

### Fase 0 — Instrumentação (0,5 dia)

- Contador por função com custo (ns) acumulado: amostrar 1 em cada N chamadas.
- `CallSummary()` já existe; estender para **chamadas por frame** e **tempo por
  frame** separando: CPU do JIT, HLE, driver (via `glFinish` só em perfil).
- Meta de saída: tabela base com as 15 chamadas mais caras e o total de HLE por
  frame.

**Aceite**: relatório `docs/PERFORMANCE.md` com números de "antes" reprodutíveis
em duas execuções seguidas com desvio < 5%.

### Fase 1 — Despacho sem `std::function` (1 dia)

- Trocar `std::vector<HleFunction>` por `std::vector<Entry>` com
  `void (*fn)(HleCall&)` para handlers sem captura e, para os que precisam de
  estado, `void* context + void (*fn)(void*, HleCall&)`.
- Handlers de GL usam apenas estado de módulo, então viram ponteiro cru.
- Manter o caminho antigo atrás de um alias para não reescrever 300 handlers de
  uma vez: `AddFn("glX", &Handler)`.

**Ganho esperado**: 3–8% de CPU do host no caminho de GL.
**Risco**: baixo (puramente mecânico).
**Aceite**: fps do mundo não cai, `draws refused=0`, menu 60.

### Fase 2 — Trap curto para GL (1–2 dias)

- Criar uma segunda página de stubs dedicada a "chamada de plataforma" que leva
  direto ao `Entry*`, sem passar pelo anel de chamadas recentes (`Record`) nem
  pelo censo (`CensusCall`) no caminho quente; esses diagnósticos ficam para
  `imports de sistema` e para modo debug.
- Cachear o `Entry*` no GOT do guest (8 bytes por import já existem; usar os 4
  bytes do `SVC` como índice continua valendo, mas o dispatch vira
  `entries_[id].fn` com uma carga).
- `Mapped()` ganha um cache por thread da última faixa (um draw reusa o mesmo
  buffer centenas de vezes).

**Ganho esperado**: 5–12% no caminho de GL; menos jitter.
**Risco**: médio (mexe no trap; exige rodar a suíte de imports de libc).

### Fase 3 — Ponte de superfície nativa (2–3 dias)

Novo módulo `runtime/src/jni/render_bridge.cpp` (+ pequeno espelho em Kotlin):

```cpp
// chamado UMA vez, quando a Surface existe
void NativeSurfaceCreated(JNIEnv*, jobject, jobject surface, int width, int height);
void NativeSurfaceChanged(JNIEnv*, jobject, int width, int height);
void NativeSurfaceDestroyed(JNIEnv*, jobject);
// frame loop do host: nada cruza o JNI
void RenderThreadMain();
```

- `ANativeWindow_fromSurface` → `eglCreateWindowSurface`, contexto criado aqui
  (ES 3.0, ver `docs/COMPATIBILITY.md`).
- O guest continua chamando `eglSwapBuffers`; o HLE mapeia para o swap da
  *nossa* `EGLSurface` no **nosso** thread de render (hoje o swap acontece no
  thread do guest, que é quem paga a espera do vsync).
- `eglSwapInterval(1)` + fila de 1 buffer: frame pacing sem depender de
  `Choreographer`.
- `image_enhance` atrás de propriedade (`debug.armbat.enhance=1`), desligado por
  padrão quando a superfície é direta.

**Ganho esperado**: menos stutter, swap fora do thread do JIT; em aparelho real,
frame pacing estável.
**Risco**: médio-alto (ciclo de vida de Surface é o ponto clássico de crash em
`ANativeWindow` inválido). Mitigação: uma máquina de estados única, com o
container só vendo `SurfaceHandle` válido ou nulo, e todas as chamadas GL do
guest serializadas nesse thread.

**Medido em aparelho (SM-A576B, Android 16, arm64-v8a)**: a ponte (`=1`)
sustenta os 60 fps do caminho direto, no menu e em mundo, e o swap é recusado
sem superfície em vez de cair no driver. O thread (`=2`) fez ~10 fps e desenhou
com artefatos: cada import vira um RPC bloqueante e um frame emite milhares
deles, então o custo da fila é muito maior que a espera de vsync que ela tira do
chamador. `=2` passou a ser recusado no `ThreadRequested()`; a thread só volta a
fazer sentido com fila de comandos em lote (uma submissão por frame), não com
ida e volta por chamada.

**Aceite**: girar a tela 20 vezes, ir para home e voltar 20 vezes, sem crash nem
vazamento de `EGLSurface` (`dumpsys meminfo` comparado).

### Fase 4 — Estado e cópias (2 dias)

- **Shadow state**: cachear `glBindBuffer`, `glUseProgram`, `glBindTexture`,
  `glTexParameteri` por objeto e não repetir chamada idêntica ao driver.
  Contador de "chamadas evitadas" para provar o ganho.
- **Zero cópia**: hoje só há cópia quando a faixa não está mapeada. Medir a taxa
  de staging (`StagedRead`/`ImagePixels`) e eliminar as causas restantes
  (mapear a faixa inteira em vez de por página).
- **Uploads**: reusar o buffer de staging por thread (hoje aloca por upload).

**Ganho esperado**: 3–10% em cenas com muitos binds; menos pressão de alocador.

### Fase 5 — JIT e threads (3–5 dias, ganho maior)

- Prioridade da thread de render (`setpriority -16`) e do thread de áudio.
- Dynarmic: tamanho de bloco, `fastmem` quando disponível, cache de blocos por
  região (hoje por thread), e considerar **tradução antecipada** dos laços
  quentes (hot-block promotion) em vez de só tradução sob demanda.
- Separar o thread que faz swap do thread que roda o JIT do renderer do jogo:
  com a ponte da fase 3 isso é natural.

**Ganho esperado**: 20–60% de fps em cenas de mundo, dependendo do perfil.
**Risco**: alto. Só depois das fases 1–3, com perfil em mãos.

### Fase 6 — x86_64 sem tradução dupla (1–2 dias, só ambiente de teste)

- Compilar container + ZettaBridge para **x86_64** e empacotar
  `abiFilters += "x86_64"` (Dynarmic tem backend x64).
- Hoje o Waydroid traduz o app arm64 inteiro antes de o Dynarmic traduzir o
  guest: duas camadas. Isso distorce toda medição de performance.

**Aceite**: mesma cena, mesmo host, fps comparado com o build arm64.

## 4. Instrumentação e protocolo de medição

Toda fase segue o mesmo rito, senão o número não vale:

1. Cena fixa: menu parado 10 s; mundo recém-carregado 30 s; voo em linha reta 30 s.
2. `debug.armbat.log info` (nunca `debug`: o log por draw custa fps).
3. Coletar `gfx: eglSwapBuffers` (60 swaps por linha) → fps médio e p95 do
   intervalo entre swaps.
4. Coletar contadores: draws/frame, staging/frame, chamadas HLE/frame.
5. Registrar em `docs/PERFORMANCE.md` com data, host, driver e commit.

Critério de aceite global: **fps ≥ baseline, sem regressão visual** (screenshot
do menu e do mundo) e `draws refused = 0`.

## 5. O que foi descartado (e por quê)

| Ideia | Por que não |
|---|---|
| Reimplementar o renderer do jogo em C++ nativo | o formato de cena é interno do binário; custo infinito |
| Vulkan por tradução de GLES | o jogo é GLES2/3; tradutor GL→VK adiciona uma camada, não remove |
| Rodar o renderer em outro processo | Surface compartilhada exige cópia ou GPU virtual; pior que hoje |
| "Compilar o Minecraft para arm64" | não há código-fonte; só engenharia reversa completa |
| Desligar validação de ponteiro no caminho quente | foi o que produziu a tela preta e o texto em retângulos (`GLES-NOTES`) |

## 6. Ordem recomendada e esforço

| Fase | Esforço | Ganho | Risco |
|---|---|---|---|
| 0 Instrumentação | 0,5 d | — | baixo |
| 1 Despacho sem `std::function` | 1 d | 3–8% | baixo |
| 2 Trap curto + cache de faixa | 1–2 d | 5–12% | médio |
| 3 Ponte de superfície nativa | 2–3 d | estabilidade + pacing | médio-alto |
| 4 Estado e cópias | 2 d | 3–10% | baixo |
| 5 JIT e threads | 3–5 d | 20–60% | alto |
| 6 x86_64 | 1–2 d | mede de verdade | baixo |

**Marco útil**: fases 0–2 em uma semana dão o primeiro ganho honesto sem tocar no
ciclo de vida da superfície. A fase 3 é a que o usuário sente (sem stutter); a
fase 5 é a que muda a faixa de fps.

## 7. Arquivos que cada fase toca

| Fase | Arquivos |
|---|---|
| 0 | `runtime/src/hle/hle.cpp`, `runtime/src/runtime/log.cpp`, `docs/PERFORMANCE.md` |
| 1 | `runtime/include/armbat/hle.h`, `runtime/src/hle/hle.cpp`, `guest_gles.cpp` (handlers) |
| 2 | `hle.cpp` (trap/dispatch), `image_enhance.cpp` (se o blit sair), `guest_gles.cpp` |
| 3 | novo `runtime/src/jni/render_bridge.cpp`, `app/src/main/java/.../MainActivity.kt`, `guest_android.cpp` (`eglSwapBuffers`) |
| 4 | `guest_gles.cpp` (shadow state, staging), `image_enhance.cpp` |
| 5 | `runtime/src/cpu/a32_machine.cpp`, `runtime/src/hle/guest_pthread.cpp` |
| 6 | `app/build.gradle.kts`, `tools/`, `upstream/ZettaBridge` (build x86_64) |

## 8. Riscos transversais

- **Surface morta**: `ANativeWindow_release` e `eglDestroySurface` no mesmo
  ponto, com um `shared_ptr` de superfície e refcount; o guest nunca vê o
  `ANativeWindow` cru.
- **Thread-safety do GL**: um contexto, um thread dono. Chamadas GL do guest
  vindas de outros threads são enfileiradas (comandos), não executadas direto.
- **Regressão visual silenciosa**: toda fase exige screenshot comparável
  (`screenshots/`), porque o modo de falha desta base é "desenha errado", não
  "crasha".
- **Medição enganosa**: no Waydroid há tradução dupla; qualquer número de lá é
  piso, não teto. Registrar o ambiente junto com o fps.

## 9. Definição de pronto (por fase)

- [x] Build local verde (`./scripts/build.sh`) — fases 0, 2, 4 e 5 compilam
- [ ] Menu com texto correto (screenshot) — pendente: sem execução nesta rodada
- [ ] Mundo renderizando (screenshot), `draws refused = 0` — pendente
- [ ] fps medido antes/depois, mesma cena, registrado em `PERFORMANCE.md` — pendente
- [x] `CHANGELOG.md` atualizado e `AGENTS.md` revisado se a regra mudou
