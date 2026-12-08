# Plano de performance: de 20 FPS a 60 / 120 / 300

Este é o plano que responde à meta declarada: **60 FPS no fraco, 120 no mediano,
300 no mediano-bom, sem teto no high end**, sem capar gráfico — nada de reduzir
distância de visão, entidades, sombra ou textura. O ganho tem que vir de trabalho
que o aparelho *deixa de fazer*, não de imagem pior.

O diagnóstico de partida está em [PERFORMANCE-REVIEW.md](PERFORMANCE-REVIEW.md).
Resumo dele: o frame é dominado pelo código A32/NEON do jogo traduzido pelo
dynarmic; a GPU só passa a ser limitadora quando o canvas é grande (o que já foi
corrigido em parte). Não existe caminho nativo — é essa a conta que este plano
ataca.

## 1. As metas, em milissegundos

| FPS | Orçamento por frame | O que precisa acontecer |
|---|---|---|
| 60 | 16,7 ms | o frame do fraco sai de ~50 ms para 16,7 → **3× menos trabalho** |
| 120 | 8,3 ms | mediano com ~30–40 ms hoje → **4× a 5×** |
| 300 | 3,3 ms | high end com ~6,9 ms (medido a 144 Hz) → **2,1×** |

Nenhuma camada isolada entrega 4×. O plano é multiplicativo: cada camada corta
uma fração e as frações se compõem. Também é honesto dizer desde já: **o JIT
sozinho não chega a 300 FPS**. Ele é um tradutor genérico, e tradutor genérico
não vence código compilado para o alvo. É por isso que a camada L4 (substituir
as funções mais quentes do jogo por código AArch64 de verdade) é a única rota
realista para o topo da tabela; as outras camadas existem para somar e para
tornar o custo do JIT menor onde a substituição não alcança.

## 2. Camadas

Cada camada tem: o que é, ganho esperado, risco, e o **gate** — a medição que
decide se ela fica. Nada entra no `main` sem passar o gate.

### L0 — Pixels · feito

O canvas `auto` deixou de ser 1080p fixo e segue o painel (teto 1080p). Em tela
720p isso é 2,59 MP → 1,15 MP por frame, com o mesmo layout em dp. Detalhe em
[PERFORMANCE-REVIEW.md](PERFORMANCE-REVIEW.md#2-pixels-o-canvas-era-1080p-mesmo-em-tela-720p--corrigido).

### L1 — Paridade com o ZettaBridge · 10–30%

O [ZettaBridge](https://github.com/yxrxtskxy/mcpe-arm64) é a referência de
tradução em processo e de metas para este jogo. A ideia não é copiar o código, é
fechar a distância estrutural:

| Item | Onde | Por quê | Estado |
|---|---|---|---|
| Page table no JIT | `GuestArena::EnableJitPageTable`, `A32Machine::Config` | Sem tabela, um acesso a página nunca tocada vira SIGSEGV + recompilação do bloco | **feito, opcional** (`debug.armbat.pagetable=1`) |
| Blocos maiores + inline cache de dispatch | `third_party/dynarmic` (o fork tem a branch `armbat-prelude`) | Menos retorno ao dispatcher por frame; hoje o block linking cobre só destino previsível | pendente |
| `-O3` + LTO no `armbat_core` e no dynarmic | `runtime/CMakeLists.txt`, `CMakeLists.txt` | O caminho quente é C++ do runtime e do JIT | **feito** (padrão ligado, `-ParmbatOptimize=OFF` reproduz o build antigo) |
| PGO | `ARMBAT_PGO=generate` / `use` | 5–15% com um trace de jogo real | infraestrutura pronta, falta a rodada instrumentada no aparelho |
| Diff contínuo contra o upstream (`dima-xd/armbat`) | `scripts/` | Cada otimização que o upstream faz chega de graça; hoje o fork divergiu sem um registro do que é local | pendente |

O **tick por bloco** saiu e foi o primeiro ganho medido de verdade: o dynarmic
emite, no fim de cada bloco traduzido, uma chamada de host (`AddTicks`) mais a
checagem de fatia. Nada disso paga aluguel — a fatia é de 20 milhões de ticks e
só os relatórios de diagnóstico usavam o número. Desligado por padrão
(`debug.armbat.ticks=1` liga de volta), no mesmo APK `-O3`+LTO, no SM-A576B com
8 chunks: **15,3 ms de CPU por frame e 83,4 FPS com ticks** contra **13,9–14,2 ms
e 89,5–93,3 FPS sem** — cerca de 9% do trabalho do frame, sem mudar um pixel.

Sobre a page table, o que o código do dynarmic mostra (e que muda a expectativa
do plano): com `fastmem_pointer` configurado, ele **nunca** consulta a tabela —
`ShouldFastmem` vem primeiro, e só um site que já deu fault é recompilado para o
caminho da tabela. O acesso por fastmem é um único `LDR/STR [base + addr]`; pela
tabela é `UBFX + LDR + CBZ (+ AND)`. Ou seja, a tabela não acelera o caminho
quente nesta arena de 4 GiB espelhada: ela só troca, para sites que faultaram, a
chamada ao host por três instruções. Por isso ficou **opcional e desligada por
padrão**, com o A/B pronto (`./scripts/bench.sh --pagetable`) em vez de virar
padrão por fé.

Gate: perfil antes/depois dos dois builds com a mesma cena, mesma resolução e
mesmo limite de FPS, no aparelho forte (onde a CPU é o limite) e no fraco.
Bancada pronta em `scripts/bench.sh` (amostras na mesma sessão, FPS pelo contador
de swaps e CPU por frame). Medido até agora, no SM-A576B, build `-O2` sem LTO,
tela do jogo com 8 chunks: **89,4 / 71,6 / 69,6 FPS** e **16,6 / 18,2 / 21,1 ms
de CPU por frame** em três amostras de 30 s. A rodada do build `-O3`+LTO ficou
pendente (o aparelho foi desconectado no meio), então não há ganho a reportar.

### L2 — Onde o thread roda · feito (base)

O thread que apresenta agora pode ser fixado no cluster rápido
(`lenix::ApplyCoreAffinity`, opção **Núcleos rápidos** no painel, ligada por
padrão). Num big.LITTLE de entrada isso vale mais que qualquer micro-otimização,
porque o frame inteiro depende de um thread só. Falta:

- medir com e sem no aparelho fraco;
- decidir se vale fixar também os threads de trabalho do guest (hoje só o que
  apresenta é fixado, o que é o conservador);
- `cpuset` de primeiro plano: com o app em background o Android restringe os
  núcleos e a fixação é recusada — o código já trata a recusa sem repetir.

### L3 — ANGLE: GLES 3.0 sobre Vulkan · 0–40% dependendo do driver

O ANGLE é a camada de tradução do Google: implementa EGL/GLES por cima de Vulkan.
Empacotar um ANGLE **enxuto** (só backend Vulkan, só front-end GLES 2/3, sem
D3D/Metal/GL, sem testes nem utilidades) dá algo na casa de poucos MB por ABI.

Por que pode ganhar: em vários aparelhos de entrada o driver GLES é o gargalo
real (Mali-G52 com driver antigo, `glDrawElements` com overhead, compilação de
shader no meio do frame). Vulkan tem comando pré-gravado, pipeline cache e
menos validação por chamada. O ANGLE também normaliza comportamento entre
fabricantes, o que reduz o número de caminhos de código que o jogo escolhe.

Por que pode perder: em aparelho onde o driver GLES já é bom, o ANGLE é uma
camada a mais. E ele não é "leve" de graça: cada chamada GL vira validação +
estado + comando Vulkan, e o primeiro frame de cada shader paga compilação de
pipeline.

Plano:

1. trazer o ANGLE como *submódulo de build* opcional (`-DARMBAT_ANGLE=ON`), sem
   entrar no APK por padrão;
2. escolher em tempo de execução: Vulkan presente (`vkEnumeratePhysicalDevices`)
   **e** heurística de driver (fabricante/versão do GLES) apontando para o
   caminho alternativo;
3. expor no painel como **Driver: sistema / ANGLE (Vulkan)**, aplicado no
   próximo início do jogo, com o resultado do teste ao lado;
4. medir por aparelho. A decisão é por *classe de driver*, não global.

Detalhe importante: hoje o container reporta **ES 2.0** ao jogo de propósito
(evita o caminho ES 3 do `libminecraftpe.so`, que já deu problema). Com ANGLE é
tentador reportar 3.0 e ganhar VAO/instancing — mas isso muda o renderizador que
o jogo escolhe, então é um experimento separado, com o gate de imagem junto.

### L4 — AOT das funções quentes (o "recompilação estática" aplicado a este jogo) · até 3×

É a camada que pode levar a 300 FPS, e a única com esse potencial.

A ideia dos projetos de recompilação estática (N64/PS2/PSP) é: em vez de
traduzir em tempo de execução, o código do jogo é convertido **uma vez** para o
alvo. Aqui não dá para recompilar 45 MB de `libminecraftpe.so` — mas dá para
fazer isso com as **dezenas de funções que somam a maior parte do tempo**, que é
onde o método rende de verdade:

1. **Inventário** — Ghidra headless sobre o `.so` do archive (`analyzeHeadless`),
   com os símbolos que sobraram e o que o log de HLE já mostra;
2. **Lista quente** — `simpleperf` no aparelho (não no PC) com o jogo em jogo
   normal, agregando por endereço de guest. É a única forma de saber *quais*
   funções do guest consumem o frame; o guest é JIT, então o perfil sai por
   bloco traduzido — o container já sabe mapear bloco→pc do guest;
3. **Reimplementação** — para cada função do topo, uma versão AArch64 nativa
   (C++ do container, compilada com `-O3` e NEON intrínseco), registrada no
   dispatcher que já existe: o trampolim de símbolo do HLE (`kDispatchByNameSvc`)
   já entrega chamadas guest→host por nome; para funções internas do jogo o
   caminho é um patch de 4 bytes no início (`b` para um trampolim do container);
4. **Gate** — igualdade de resultado contra a versão traduzida, com um modo de
   comparação que roda as duas e aborta na primeira divergência. Sem esse gate,
   não entra.

Candidatos naturais (a confirmar no perfil, não no chute): `memcpy`/`memset` do
guest, transformação de matrizes, meshing de chunk, `sin/cos/sqrt` em lote,
descompressão de textura, e o `malloc/free` do guest (que hoje é first-fit com
mutex global — ver item 4 da revisão).

Ferramentas: Ghidra (headless + Python via `pyghidra`), o fluxo do skill REA
deste ambiente, e `scripts/` para automatizar extração → análise → patch.

Risco: alto (é binário de terceiro, sem fonte). Por isso vem depois de L1–L3 e
com o gate de equivalência.

### L5 — LOD e algoritmos no binário · 10–25% em cena aberta

LOD aqui significa **não desenhar o que não se vê**, não "desenhar pior o que se
vê":

- chunk fora do frustum com atualização de mesh adiada;
- seção de chunk que projeta menos que um pixel mantém o mesh anterior em vez de
  reconstruir;
- reconstrução de mesh em fila com orçamento por frame (o jogo faz isso no thread
  principal; espalhar corta picos sem mudar um pixel do resultado).

Isso é patch de comportamento, não de imagem: o frame que aparece é o mesmo, o
que muda é quando o trabalho é feito. O mesmo fluxo de Ghidra/Python da L4
encontra os pontos de chamada; a diferença é que aqui o alvo é uma decisão, não
uma função inteira.

### L6 — Apresentação: upscale e frame gen · 20–80% no *display*, com ressalvas

Três coisas diferentes, que não podem ser vendidas como a mesma:

| Técnica | O que faz | Ressalva honesta |
|---|---|---|
| **CAS / FSR1-EASU** (`image_enhance.cpp` já tem CAS) | desenha em 85–90% da resolução e reconstrói com nitidez | a 90% é indistinguível em tela de celular; a 70% já se nota. **É** redução de resolução — só entra como opção, nunca como padrão |
| **Interpolação de quadro (frame gen)** | mostra quadros gerados entre dois reais | sobe o número do contador, **não** a simulação; em câmera rápida aparecem fantasmas; adiciona latência de 1 quadro. Opção explícita, desligada por padrão |
| **VSync/fila de apresentação** | menos cópia e menos espera | o limite de FPS do painel já cobre o caso; sem ganho de frame time |

Como o objetivo é "não deixar o jogo feio", a regra do projeto fica: **padrão é
render nativo com CAS desligado**; upscale e frame gen são opções do painel, com
o nome do que fazem e o número de FPS ao lado.

## 3. Ordem de execução e gates

| Fase | Conteúdo | Sai quando |
|---|---|---|
| 1 | L0 (feito) + L2 (base feita) + bancada de medição | FPS medido com e sem cada uma, no forte e no fraco |
| 2 | L1: page table, flags de build, PGO, diff contra upstream | perfil antes/depois; 10% no mínimo, senão reverte |
| 3 | L4 onda 1: top 10 funções do perfil → AOT | equivalência byte a byte nos testes + ganho medido |
| 4 | L3: ANGLE opcional + decisão por classe de driver | tabela de FPS por aparelho, com e sem |
| 5 | L5: LOD/orçamento de mesh | mesmo frame visível, picos menores |
| 6 | L6: upscale e frame gen como opções | comparação visual + latência medida |

A bancada (fase 1) é pré-requisito de tudo: sem ela, cada fase vira opinião. Ela
é: cena fixa (mundo salvo, mesma posição, mesmo horário), `simpleperf` de 30 s,
contador de swaps do container, e o perfil por import (`debug.armbat.profile`).
Ver [PERFORMANCE-REVIEW.md](PERFORMANCE-REVIEW.md#como-medir-o-que-falta-para-decidir-com-número-não-com-opinião).

## 4. Não-objetivos

- Baixar distância de visão, densidade de entidades, sombra ou qualidade de
  textura como "otimização".
- Frame gen apresentado como FPS real.
- Reportar ES 3.0 ao jogo sem medir o que o renderizador dele faz com isso.
- Patch no binário sem teste de equivalência.

## 5. O que já está de pé

- Canvas `auto` seguindo o painel (L0).
- Afinidade do thread que apresenta (L2, com opção no painel).
- Fastmem com endereço direto, block linking, dispatch por índice, code cache de
  128 MB, pós-processamento desligado por padrão, `SurfaceView` sem cópia.
- `-O3` + LTO (thin) no container e no dynarmic, com PGO pronto para a rodada
  instrumentada.
- Bancada de medir (`scripts/bench.sh`) e o inventário da ABI que o jogo exige
  (`scripts/hle-surface.sh`, `docs/HLE-SURFACE.md`): 432 símbolos indefinidos nos
  dois `.so` — 281 vão para o HLE por ligação direta, 291 funções de GLES/EGL por
  `eglGetProcAddress`, 68 para o sysroot e 83 se resolvem entre os `.so`. Dos 828
  handlers do HLE, 214 não são referenciados pelo Minecraft.
- Medição: contador de swaps, perfil por import, Tracy opcional.

O resto deste documento é o caminho entre este ponto e as metas da seção 1.
