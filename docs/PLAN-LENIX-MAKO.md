# Plano: port do makoclient para o MCPE 1.2.8 (Lenix)

Este é o documento de trabalho do port. Toda tarefa que entra no repositório por
causa do client deve aparecer aqui, com critério de pronto e com o commit em que
foi fechada. Se não está aqui, não está planejado — e se está marcado como feito
sem verificação, está errado.

Origem do port: `makoclient`, client de utilidade para **Minecraft Java**
(Rust, protocolo v774). Nada do código deles roda aqui: é um jogo diferente, em
outra linguagem, dentro de um container ARM32-sobre-ARM64. O que se porta é
**conceito por conceito**, não arquivo por arquivo.

---

## 1. Objetivo

Transformar o Lenix de "sobreposição que desenha números" em um **client de
verdade** no 1.2.8: HUD móvel e customizável, keystrokes, e mods que leem o
estado real do jogo (vida, armadura, item na mão, cooldown) em vez de estimar.

Critério final: com o jogo aberto num mundo, o HUD mostra vida e armadura que
**mudam quando você toma dano e veste armadura**, e o painel permite mover e
configurar cada elemento sem sair do jogo.

---

## 2. Onde o projeto está hoje (fatos, não impressão)

### Verificado na tela (screenshot)

- HUD arrastável move e salva a posição em fração da janela.
- Keystrokes acendem com `input keyevent --longpress KEYCODE_W`.
- Aba Mods lista o catálogo; painel em cartões, abas em grade 3×2.
- Mira desenhada com o mod ligado.

### Compilado e instalado, **não** reconfirmado na tela

- Correção da mira (deixou de exigir `config.crosshair`).
- `LenixHooks.install()` chamando `GuestNatives.loadHooks` no `start()` da
  sobreposição (commit `12f3c71`).

### Só compilado, sem prova de execução

- Patch de detour (`PatchGameHook`/`UnpatchGameHook`) — escreve, mas não há
  stub de guest nem tratador, então nada é desviado de fato.

Nada disso pode ser descrito como "funcionando" até aparecer no log do aparelho
e na tela.

---

## 3. Fatos do binário (levantados, não supostos)

- `libminecraftpe.so` do APK 1.2.8 **não é stripped**: 69.074 `FUNC` no
  `.dynsym`.
- `hooks/minecraft-1.2.8.json` tem **6.543** símbolos reais, extraídos por
  `tools/symbols/export_from_elf.py`. Formato: `{module, version, hooks:{mangled: "0x…"}}`.
- O mapa vai dentro do APK como asset (`app/src/main/assets/lenix/minecraft-1.2.8.json`)
  e é instalado em runtime por `LenixHooks.install(context)`.
- **Não existe** `getInstance`/`getLocalPlayer` exportado. Chegar na instância do
  jogador exige capturar `this` de um método chamado pelo próprio jogo.
- Símbolos confirmados no mapa:

| Símbolo | Endereço (base do `.so`) |
|---|---|
| `_ZNK3Mob9getHealthEv` | `0x19711d5` |
| `_ZNK3Mob12getMaxHealthEv` | `0x197b0cd` |
| `_ZN3Mob13getArmorValueEv` | `0x1978b5b` |
| `_ZNK6Player14getCarriedItemEv` | `0x199d071` |
| `_ZNK6Player15getSelectedItemEv` | `0x1995cd9` |
| `_ZN6Entity8getLevelEv` | `0x19093a7` |
| `_ZN11BlockSource12getDimensionEv` | `0x1b153d1` |
| `_ZN11LocalPlayer16getInventoryMenuEv` | `0xfea315` |

- O runtime **já sabe chamar função do jogo** do lado host:

```cpp
// runtime/include/armbat/a32_machine.h
std::uint32_t Call(std::uint32_t entry, std::initializer_list<std::uint32_t> args);
std::uint32_t CallNested(...);
std::uint32_t CallNestedPreservingRegisters(...);
```

Consequência: o problema não é "chamar", é "**com que `this`**".

---

## 4. Arquitetura do port

```
hooks/minecraft-1.2.8.json   (asset)          mapa nome -> offset
        │
        ▼
LenixHooks.install()  →  GuestNatives.loadHooks(path, versão)
        │
        ▼
GameApi (C++)                                  API que o mod enxerga
  ├─ Address(nome)                → base + offset
  ├─ Call(nome, args…)            → A32Machine::Call        [feito no runtime]
  └─ Pointer(nome) / Bind(nome, p) → instâncias capturadas     [a fazer]
        │
        ▼
Mods de estado (vida, armadura, mão, cooldown)  [a fazer]
        │
        ▼
HUD / painel (Kotlin)                           lê prefs, desenha
```

Regra que não se quebra: **mod que não tem símbolo não finge**. Sem símbolo, o
mod fica cinza no catálogo com o motivo escrito, em vez de mostrar número
inventado.

---

## 5. Fases

Legenda: `[x]` feito e verificado · `[~]` escrito, não verificado · `[ ]` a fazer

### F0 — Estabilidade e desempenho

- [x] Contadores de mutex/cond no HLE (`stats`) para achar contenção.
- [x] Medição de FPS pelo contador `gfx: eglSwapBuffers` (`bench.sh`).
- [x] Diagnóstico: frame limitado por CPU de **1 núcleo** (budget 143 ms: guest
      138, GL 0–4 ms). Afinidade, upscale e ANGLE não mudam isso.
- [x] `debug.armbat.mallocconf` (MALLOC_CONF do jemalloc) — lido em
  `runtime/src/bionic/bionic_boot.cpp` antes do primeiro `malloc` do guest.
      sem medição. Fechar com número ou remover.
- [x] Diagnóstico de 1 núcleo registrado em `docs/PERFORMANCE.md`.

**Pronto quando:** o número de FPS antes/depois estiver no documento, medido na
mesma cena e no mesmo aparelho.

### F1 — HUD móvel

> Redesenho completo (tokens, componentes, editor, movimento, temas):
> `docs/PLAN-LENIX-UI.md`. Os itens abaixo viram entregas daquele plano.

- [x] Modo "Mover HUD" (não rouba toque do jogo) e posição salva em fração.
- [x] Keystrokes desenhadas, acendem por evento de teclado.
- [ ] Editor por elemento: cada readout (FPS, vida, armadura, CPS) com posição e
      escala próprias — ver F7.
- [ ] Encaixe em bordas (snap) e reset para o padrão.

### F2 — Painel

> Redesenho completo (tokens, componentes, editor, movimento, temas):
> `docs/PLAN-LENIX-UI.md`. Os itens abaixo viram entregas daquele plano.

- [x] Reescrita: header, abas em grade 3×2, seções em cartões, amostras de cor.
- [x] Lado, opacidade e densidade configuráveis.
- [x] Mapa de símbolos confirmado no aparelho: `hooks: 6543 símbolos de
      libminecraftpe.so (versão 1.2.8.0, base 0x239ad000)`.
- [x] Cabeçalho, faixa de estado (mapa/vida/fps) e abas em faixa única -- visto
      na tela em 08/12.
- [ ] Estado vazio explicativo em cada aba (o que falta para o mod funcionar).

### F3 — Mapa de símbolos

- [x] Exportador `tools/symbols/export_from_elf.py` (ELF → JSON, por versão).
- [x] Mapa completo do APK (6.543 símbolos).
- [x] `hooks.json` + resolução por versão no runtime; versão errada = mapa
      recusado inteiro.
- [x] Mapa empacotado como asset e instalado no `start()` da sobreposição.
- [x] Provado no aparelho: `lenix: mapa de símbolos 1.2.8.0 -> 6543 funções`.

### F4 — GameApi (host → guest)

- [ ] `GameApi` em `runtime/src/hle/`: `Address`, `Call`, `Bind`, `Pointer`,
      com `SetGameMachine(A32Machine*)` injetado pelo container.
- [ ] `Call` valida faixa do endereço antes de saltar e devolve erro em vez de
      crashar quando o símbolo não existe.
- [ ] Ponte JNI fina para o Kotlin consultar disponibilidade de nome (sem por
      frame; só quando o painel abre).
- [ ] Cobertura do `selftest`: chamar uma função pura do guest e comparar.

**Pronto quando:** o log mostra o resultado de uma chamada real a uma função do
jogo, do host, com argumento controlado.

### F5 — Captura de instância (o bloqueio atual)

> **Estado em 08/12 (2), medido no aparelho.** Três bugs reais caíram: (1) o
> patch Thumb estava escrito com os meio-words trocados (`F8DFF000` em vez de
> `F000F8DF`); (2) a página do stub era `rw-p`/`r--` e o guest morria ao buscar
> o stub -- precisa ser `PROT_READ|PROT_WRITE|PROT_EXEC`; (3) escrever no
> segmento de código exige abrir a página (`WriteCode`: mprotect RW, grava,
> `__clear_cache`, volta RX). Com isso o patch instala e o jogo roda:
> `capture: LocalPlayer alvo 0x2498fb74 (thumb) stub 0xe0000040`, e as sondas
> `vida`/`armadura` reaproveitam o stub do capture e armam.
>
> **Estado em 08/12 (3).** A volta passou a ser salto absoluto de 32 bits
> (`ldr.w pc,[pc,#0]` + literal), porque `b.w` alcança só ±16 MB e a distância é
> 1,1 GB; o literal alinhado cabe no mesmo tamanho de stub. Mesmo assim o guest
> morre com `instruction fetch from unmapped guest address 0xe003b658` uns
> 40 s depois de armar, exatamente quando o mundo carrega e o `normalTick` do
> jogador começa a rodar (com a volta antiga o endereço era o mesmo, então não é
> o salto de volta). Suspeita principal: o `blx` da sonda para `getHealth` com um
> `this` que ainda não é um jogador válido, ou o store deslocado estragando um
> registrador que o corpo usa. Passo de depuração: armar só o capture (sem
> sondas) e ver se o mundo carrega; depois ligar uma sonda por vez.
>
> **Bug anterior:** o `b.w` de volta. O trace mostra o stub executando
> `0xe0000040/44/48/4c` e então pulando para `0xe003b658` (lixo) em vez de
> `alvo+8` (`0x2498fb7c`): o encoder do salto de retorno está errado. É o único
> item entre o hook e a vida na tela. `hooks.arm=false` mantém o app estável.
>
> **Estado em 08/12, medido no aparelho.** O patch instala e o jogo cai em
> seguida com `fatal: host signal 11 si_code=2 (ACCERR) addr=0x…004a`, ou seja
> no offset `0x4a` da página do stub (bloco em `+0x40`). Suspeitas, na ordem:
> (a) a página de células não ficou gravável e o `str r0,[r1]` bate em página
> `r--p`; (b) o literal do `ldr r1,[pc,#…]` está sendo lido de um endereço
> errado, e r1 acaba sendo lixo. O passo de depuração é um stub mínimo que só
> faz `bx lr` (se o jogo não cair, o problema é o corpo do stub, não o patch) e
> um dump dos bytes do stub no log. Enquanto isso, `hooks.arm=false` mantém o
> app estável.

Sem `getLocalPlayer`, o caminho é desviar um método que o jogo já chama e ler o
`this` (r0). Duas peças:

1. **Memória de código do guest** para o stub. Preciso de uma faixa gravável e
   executável na visão do guest, com `__builtin___clear_cache` depois de
   escrever. Candidatos a conferir no container: arena do guest
   (`cpu/`), `A32Machine::LoadCode`, alocador de dados do HLE.
2. **Stub Thumb-2.** O log do aparelho mostrou que os alvos do 1.2.8 são
   **Thumb** (`LocalPlayer::normalTick` = `0xfe2b75`, bit 0 ligado): o stub tem
   de ser Thumb-2, o patch é um `b.w` de 4 bytes (não `ldr pc` ARM) e a página
   de stub precisa ficar a menos de 16 MB do alvo -- a página fixa em
   `0xE0000000` não alcança `0x23…`. O plano original de stub ARM fica abaixo
   como referência histórica.

#### Referência: stub ARM (não serve para o 1.2.8)
**Stub + syscall**. Bytes do stub (ARM, little endian), no alvo
   `LocalPlayer::normalTick`:

```
push {r0-r3, lr}     e92d 400f
mov  r7, #<id>       e3a0 7xxx
svc  #0              ef00 0000
pop  {r0-r3, lr}     e8bd 400f
<instr. original 1>  (copiada do alvo na instalação)
<instr. original 2>  (copiada do alvo na instalação)
b    alvo+8          eaff fffc (calculado)
```

O tratador do `svc` (no dispatch do HLE) lê `r0`, guarda como
`LocalPlayer*`, e o stub segue executando o prólogo original — por isso o
trampolim copia as duas instruções em vez de pular direto.

Riscos a tratar antes de escrever: instrução copiada ser PC-relativa (detectar e
abortar), cache de instrução do JIT (invalidar bloco no patch), e o alvo ser
chamado antes do mapa estar instalado.

- [x] API de alocação de código do guest com permissão de execução
      (`game_capture.cpp`: página RX para stubs, página RW para células).
- [x] Gerador de stub com verificação das instruções deslocadas
      (recusa prólogo PC-relativo; `branch`/literal calculados na instalação).
- [ ] Registro do tratador no dispatch do `svc` com id próprio.
- [x] Trampolim instalado a partir do mapa (`InstallGameCapture`/`InstallValueProbe`).
- [ ] `UnpatchGameHook` restaura os bytes e libera o stub.
- [x] Log de instalação: alvo, stub e célula (o id de `svc` não se aplica: a
  volta é salto absoluto, não syscall).

**Pronto quando:** no aparelho, entrar no mundo escreve no log o `this` do
jogador, e o valor é diferente de 0 e estável entre frames.

### F6 — Mods de estado

Dependem de F5 (precisam do `this`) + F4 (chamam a função).

- [~] **Vida**: sonda `normalTick` + `Mob::getHealth` escrita e armada no `start()`;
      falta desenhar na HUD e ver na tela.
- [ ] **Armadura**: `Mob::getArmorValue`.
- [ ] **Item na mão**: `Player::getCarriedItem` (nome/ID no HUD).
- [ ] **Dimensão/coordenadas**: `Entity::getLevel` + `BlockSource::getDimension`.
- [ ] **Cooldown de ataque** e **combo** (derivados de tick + eventos de clique).
- [ ] Cada mod com `Source {HOOKS}`, motivo escrito quando indisponível, e
      amostragem fora do frame de render (ex.: 5 Hz) para não custar FPS.

**Pronto quando:** vestir armadura muda o número na tela, e tirar dano altera a
vida, no mesmo mundo e sem reiniciar o app.

### F7 — Interface no formato do mako

> Redesenho completo (tokens, componentes, editor, movimento, temas):
> `docs/PLAN-LENIX-UI.md`. Os itens abaixo viram entregas daquele plano.

A estrutura deles vale mais que o CSS: **catálogo → config do mod → editor de
HUD → tema**. A nossa já tem catálogo e tema; falta o editor.

- [ ] `HudElemento`: lista de elementos (fps, vida, armadura, keys, cps, cronômetro,
      mira, item) com `x,y` em fração, escala, cor e visibilidade.
- [ ] Modo editor: arrastar **cada** elemento individualmente, com guia de
      alinhamento e valor em % na tela.
- [ ] Tema: paleta aplicada a painel, HUD e editor a partir de uma fonte só
      (`Lenix.ACCENTS` deixa de ser lista solta e vira tema nomeado).
- [ ] Catálogo com busca e estado (ligado/indisponível/motivo).
- [ ] Persistência em prefs versionada (migração quando o layout mudar).

### F8 — Entrada

- [ ] Keystrokes para controle novo (gatilhos, analógico, L3/R3) além do teclado.
- [ ] Layout de toque customizável (posição/tamanho dos botões do jogo) — só se o
      HLE de input permitir sem tocar no render.
- [ ] Remapeamento de tecla por mod, salvo em prefs.

### F9 — Verificação e entrega

- [ ] Screenshot de: menu, mundo, HUD com vida real, painel em cada aba.
- [ ] Log com: mapa instalado, instância capturada, chamada de função.
- [x] `CHANGELOG.md` com a seção "Não publicado" atualizada.
- [x] `docs/HOOKS.md` reescrito para o estado real (antes descrevia o
      detour como "próximo passo" e fala de Ghidra, que não é mais necessário).

---

## 6. Ordem de execução

1. F5 item 1 (memória de código do guest) — é o que destrava todo o resto.
2. F5 itens 2–6 (stub, tratador, patch, unpatch, log).
3. F4 (`GameApi` em cima do `Call` que já existe).
4. F6 vida → armadura → item.
5. F7 editor por elemento.
6. F1/F2 pendências visuais, F8, F9.

Fazer F7 antes de F5 é maquiagem: editor bonito de dados que não existem.

---

## 7. Protocolo de verificação no aparelho

```bash
# build
cd mc128 && ANDROID_HOME=$HOME/Android/Sdk ./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# log
adb shell setprop debug.armbat.log info
adb shell am force-stop com.mojang.minecrlenix
adb shell am start -n com.mojang.minecrlenix/dev.armbat.MainActivity
adb shell grep -a "lenix:" /sdcard/armbat/logs/current.log | tail -20

# FPS
adb shell grep -a "gfx: eglSwapBuffers" /sdcard/armbat/logs/current.log | tail -1
```

Screenshot em `/tmp/armbat/`. Regra do `AGENTS.md` §4: sem screenshot, um
sintoma visual **não** está corrigido.

---

## 8. Anti-metas (o que este plano não faz)

- Não reimplementa o jogo nem recompila a Mojang.
- Não usa offset chutado: endereço só entra no mapa vindo do ELF.
- Não mostra valor estimado como se fosse lido do jogo.
- Não troca o HLE de render por "solução" que apaga atributo de shader.
- Não declara ganho de FPS sem dois números.

---

## 9. Registro de progresso

| Item | Commit | Verificação |
|---|---|---|
| HUD arrastável + keystrokes + painel | `ae60135` | screenshot |
| `hooks.json` + resolução por versão | `fb0cb98` | build |
| Catálogo de mods + CPS/cronômetro | `43abf14` | screenshot |
| Mira editável | `39c5c87` | screenshot |
| Patch de detour com bytes originais | `78ea665` | build |
| Mapa real do APK (6.543 símbolos) | `a310654` | inspeção do JSON |
| Mapa como asset + instalação em runtime | `12f3c71` | build (falta log no aparelho) |

## Revisão estática do hook (08/12, sem aparelho)

Revisão feita lendo `runtime/src/hle/game_capture.cpp`, o header, o JNI e
`LenixHooks.kt`, sem rodar nada no aparelho. Cada achado abaixo saiu de
aritmética de instrução ou de desbalanceamento de pilha, não de tentativa.

| # | Gravidade | Achado | Estado |
|---|---|---|---|
| S1 | crítica | `push {r0-r3, lr}` (20 B) com `pop {r0-r3}` (16 B): vazava 4 bytes de pilha **por chamada** e quebrava o alinhamento de 8 | corrigido |
| S2 | crítica | `blx` da sonda destruía `lr` antes de reexecutar o prólogo; o `push {…, lr}` do jogo gravava um retorno falso e o `pop {…, pc}` saltava para lixo (`0xe003b658`) | corrigido |
| S3 | alta | pilha do stub com 5 palavras (20 B) desalinhava a pilha para o código do jogo | corrigido (10 palavras = 40 B) |
| S4 | alta | um bloco por alvo: a segunda sonda sobrescrevia a primeira, cuja célula nunca era escrita (armadura ficaria `-1` para sempre) | corrigido (encadeamento + bloco e células próprios + patch reapontado) |
| S5 | alta | `WriteCode` fazia `mprotect(RW)` → grava → `mprotect(RX)`: entre as duas a página do jogo ficava **sem execução** | corrigido (RWX numa chamada, com fallback) |
| S6 | média | `Relocate` testava `(first & 0xFF7F) == 0xF8DF`, expressão sempre falsa: o caso `ldr.w Rt,[pc,#imm12]` nunca era relocado | corrigido (`first == 0xF8DF`) |
| S7 | média | `WideReliesOnPc` tinha cláusula tautológica e não cobria `b.w`, `bl`, `tbb`, `tbh` | corrigido (rejeita controle de fluxo de 32 bits) |
| S8 | média | `ThumbPatchable` não rejeitava desvio de 16 bits (`b`, `b<cond>`) no prólogo | corrigido |
| S9 | média | `GameCaptureReport()` desreferenciava `g_arena` nulo | corrigido |
| S10 | média | caminho ARM voltava com `b` de ±32 MB para pular 1,1 GB | corrigido (`ldr pc,[pc,#0]` + literal) |
| S11 | baixa | `value_cell` dependia de `g_entries.size() % 15`, podendo colidir | corrigido (`cells + 4`) |
| S12 | baixa | `hooks.probe` só gateava a armadura: a vida armava sempre (por isso o teste "só captura" continuou armando sonda) | corrigido (flag removido) |
| S13 | aberta | alvos com `alvo ≡ 2 (mod 4)` são recusados: o literal do `ldr.w pc` cairia no meio da instrução | pendente |
| S14 | aberta | `installed = true` antes de carregar o mapa: falha transitória desliga as leituras para sempre | pendente |
| S15 | aberta | uma página inteira por sonda | pendente (aceitável) |
| S16 | aberta | o `this` capturado não é validado contra a vtable de `LocalPlayer`; o caminho definitivo é ler o campo por offset em vez de chamar método | pendente |

S13 tem solução conhecida: reservar página a menos de 16 MB do alvo e trocar o
patch de 8 bytes por um `b.w` de 4 bytes, que aceita qualquer endereço par e
reduz o corpo deslocado de oito para quatro bytes. S16 é o que fecha o ciclo da
API de valores: `Mob::getHealth` é `vldr s0,[r0,#imm]`, então o offset de vida
sai do ELF e o HUD lê a memória pelo espelho da arena, sem chamada nenhuma.

Verificação desta rodada: build de debug verde, sem warnings em
`game_capture.cpp`. Sem teste de aparelho, por instrução explícita -- portanto
S1/S2 são a explicação mais provável do crash `0xe003b658`, ainda **não
confirmada em execução**.
