# Plano: redesenho completo da interface do Lenix (mobile, estilo makoclient)

Este documento substitui o que estava nas fases F1, F2 e F7 do
`PLAN-LENIX-MAKO.md` para a parte visual. Ele planeja **refazer**, não repintar:
tokens, componentes, HUD por elemento, editor com gestos, painel em folha,
movimento, temas, persistência e aceitação.

Critério final: com o jogo aberto, a interface parece um **client de utilidade
mobile** — não um menu de configurações do Android com um gráfico colado.

---

## 1. Diagnóstico: o que existe hoje (fato, lido no código)

| Fato | Número/evidência |
|---|---|
| O overlay inteiro é um único arquivo | `LenixOverlay.kt`, **1.830 linhas** |
| O HUD é **um** `TextView` com linhas de texto | `hudText`, `applyHudStyle()` (l. 238) |
| Não existe elemento independente | uma posição só (`hudX/hudY` + `hudCorner`) |
| Não existe animação no overlay | zero `ValueAnimator`/`Choreographer`; só o splash em Compose |
| Cores são literais espalhadas | 7×`0xFF4A4A4A`, 7×`0xFF232323`, `Color.argb(70,255,255,255)`… |
| Não existe token de espaço/raio/tipo | `dp()` no local, raio `8f`, `12f`… escritos à mão |
| Painel é Views empilhadas | `ScrollView` + `LinearLayout` + `switchRow/subtitle/group` |
| Abas existem, mas sem hierarquia visual | `HUD`, `Desempenho`, `Tela`, `Entrada`, `Aparência`, `Mods`, `Sobre` |
| Tema = 6 accents + 4 cores de texto do HUD | `Lenix.ACCENTS`, `hudColor()` |
| Config é uma data class achatada | `Lenix.Config` com ~50 campos `hudXxx` |

Consequência: qualquer melhoria visual hoje é um remendo dentro de 1.830 linhas
imperativas. O plano abaixo troca a fundação antes de mexer no acabamento.

---

## 2. Princípios

1. **Mobile primeiro, makoclient como referência de linguagem** — não de layout.
   No desktop o painel é uma janela; no celular ele é uma folha que sobe e cobre
   no máximo 88% da tela, com o jogo ainda visível atrás.
2. **Um sistema, não seis**. Toda cor, raio, espaço e duração sai de `LenixUi`.
   Nenhum literal de cor fora desse arquivo (um teste de gradle verifica).
3. **O HUD é dado, não texto**. Cada leitor é um elemento com identidade,
   posição, escala e opções próprias.
4. **Nada de animação decorativa**: movimento explica de onde veio o quê.
5. **Zero alocação no desenho**: o HUD roda sobre o jogo; GC visível é bug.
6. **Tudo cabe em 5" e em 144 Hz** — a decisão de layout é a mais apertada, a de
   animação é a mais rápida.

---

## 3. Sistema de design (`LenixUi.kt`)

### 3.1 Cores — papéis, não nomes

| Token | Hex | Uso |
|---|---|---|
| `bg/root` | `#0B0A10` | fundo da folha e do painel |
| `bg/scrim` | `#B806040E` | véu atrás da folha (72%) |
| `surface/1` | `#14121C` | card padrão |
| `surface/2` | `#1C1A26` | card elevado, campo, linha alternada |
| `surface/3` | `#26232F` | hover/seleção, trilho de slider |
| `stroke/subtle` | `#2E2B3A` | borda de card (1 dp) |
| `stroke/strong` | `#3C3949` | divisor, borda de foco em repouso |
| `text/primary` | `#F2F0F7` | título, valor |
| `text/secondary` | `#A9A4BC` | descrição de linha |
| `text/muted` | `#6E6980` | rótulo micro, unidade |
| `text/disabled` | `#4B475A` | indisponível |
| `accent` | `#B36BFF` | marca, seleção, trilho ativo |
| `accent/press` | `#9B4DFF` | estado pressionado |
| `accent/soft` | `#29B36BFF` | fundo de chip ativo (16%) |
| `accent/glow` | `#3DB36BFF` | anel de foco (24%) |
| `ok` | `#4ADE80` | vida cheia, sucesso |
| `warn` | `#FBBF24` | vida < 50%, atenção |
| `danger` | `#F87171` | vida < 25%, erro |
| `info` | `#60A5FA` | dica, link |

Os 6 accents atuais (`ACCENTS`) continuam: eles **trocam** o token `accent` e
derivam `press/soft/glow` por HCT (matiz + 8% escuro / 16% alfa). Nada mais no
código consulta `ACCENTS` diretamente.

### 3.2 Tipografia

| Papel | Fonte | Tamanho | Peso | Uso |
|---|---|---|---|---|
| `hud/num` | monospace, dígitos tabulares | 13 sp | 500 | FPS, vida, CPS, coords |
| `hud/label` | sans | 9 sp, caixa alta, `letterSpacing 0.08` | 600 | unidade/rótulo do elemento |
| `ui/title` | sans | 15 sp | 600 | título de aba, cabeçalho da folha |
| `ui/body` | sans | 13 sp | 400 | linha de configuração |
| `ui/desc` | sans | 11,5 sp | 400 | segunda linha da opção |
| `ui/label` | sans | 10 sp, caixa alta, `0.10` | 600 | cabeçalho de seção |
| `ui/micro` | monospace | 10 sp | 500 | versão, rodapé, badges |

Escala do HUD: `0.75× / 1.0× / 1.25× / 1.5×` (substitui o contínuo 0.7–1.8, que
hoje gera meias-pixels e texto borrado).

### 3.3 Espaço, raio, traço

- Espaço: `2, 4, 8, 12, 16, 24, 32` dp. Padding padrão de card: `12`.
- Raio: `6` chip · `10` card/botão · `14` folha · `999` pílula · `4` barra.
- Traço: borda `1 dp`; barra de progresso `3 dp` (trilho) / `3 dp` (preenchido);
  gráfico `1,5 dp`.
- Área de toque mínima: `44 dp` (mesmo que o visual seja 24).

### 3.4 Elevação e vidro

Sem sombra borrada no HUD (custa GPU sobre o jogo): o HUD usa **fundo sólido
translúcido + borda 1 dp**. A folha do painel usa sombra de 8 dp + véu.

---

## 4. Arquitetura nova

```
LenixUi            tokens + helpers (dp, sp, cor por papel, raio, traço)
LenixTheme         accent aplicado, derived colors, "reduced motion"
HudModel           lista de HudElement (id, tipo, x, y, escala, opções, visível)
HudLayout          posição, colisão, snap, safe-area, ordem z
HudRenderer        Canvas: um passe, sem alocação, texto cacheado
HudAnimator        Choreographer: interpolação de valores (contagem, pulso)
HudEditor          gestos, guias, seleção, sheet do elemento, undo
PanelSheet         folha + abas + cards + componentes
LenixWidgets       switch, slider, chip, swatch, field, segbar, badge, graph
LenixStore         prefs schema 2 (JSON por elemento) + migração da v1
```

### 4.1 Decisão técnica: continuar em Views/Canvas

**Não** trazer Compose para o overlay. Motivos, todos concretos:

- o overlay vive num `PopupWindow` fora do ciclo de vida de Activity; Compose ali
  exige `LifecycleOwner`/`SavedStateRegistryOwner` falsos e um
  `ViewCompositionStrategy` — mais risco que ganho;
- o HUD precisa de um passe de desenho previsível sobre o `SurfaceView` do jogo;
  Canvas dá controle direto de alocação e de `invalidate`;
- o launcher continua em Compose (`LaunchScreen.kt`); a linguagem visual é
  compartilhada pelos **tokens**, não pelo framework.

Compose fica como opção para o painel **só** se o `PanelSheet` em Views passar de
~700 linhas; até lá, Views + `LenixWidgets` desenhados em Canvas.

### 4.2 Modelo do HUD

```kotlin
data class HudElement(
    val id: String,          // "fps", "vida", "keys", "watermark"…
    val x: Float, val y: Float,   // fração 0..1 do lado seguro
    val scale: Float = 1f,
    val visible: Boolean = true,
    val options: Map<String, String> = emptyMap(),
)
```

`HudModel` guarda `List<HudElement>` + `themeId` + `accent`. O renderer desenha
**elementos**, não linhas de texto: cada tipo sabe seu tamanho intrínseco e é
posicionado individualmente.

### 4.3 Persistência (schema 2)

`lenix.ui.v2` = JSON:

```json
{ "theme": "obsidiana", "accent": 0,
  "elements": [ {"id":"fps","x":0.02,"y":0.03,"scale":1.0,"visible":true} ] }
```

Migração: se `v2` não existe, ler `Lenix.Config` (v1), converter o bloco de HUD
num único elemento `stack` na posição antiga e salvar `v2`. Ninguém perde
configuração; o formato antigo continua legível por uma release.

---

## 5. Inventário de componentes

Cada um com estado normal / pressionado / foco / desabilitado:

| Componente | Medida | Estados | Notas |
|---|---|---|---|
| `Card` | largura cheia, raio 10 | repouso, selecionado (borda accent) | agrupa linhas |
| `RowSwitch` | 56 dp alto | on/off com mola | trilho 40×22, thumb 18 |
| `RowSlider` | 64 dp | arrastando (bolha de valor) | trilho 3 dp, thumb 14, passo |
| `RowChoice` | 44 dp | aberto | abre `PopupWindow` de opções |
| `Chip` | 28 dp alto | ativo (accent/soft), inativo | pílula, 1 dp |
| `Swatch` | 28 dp | escolhido (check + anel glow) | 6 accents + 3 neutros |
| `SegBar` | 36 dp | aba atual (pílula accent) | abas do painel |
| `Field` | 44 dp | foco (borda accent) | texto/valor numérico |
| `Badge` | 18 dp | ok / warn / off | bolinha + rótulo micro |
| `Graph` | 80×36 dp | — | 60 amostras, sem alocação |
| `ProgressBar` | 3 dp | ok/warn/danger | vida, cooldown |
| `Sheet` | 88% altura | arrastando, aberta | handle 36×4, raio 14 no topo |
| `Toast` | 40 dp | entra 180 ms, sai 120 | canto inferior, 1 por vez |
| `IconButton` | 44 dp | hover (na verdade, pressed) | marca e fechar |

Ícones: `Path` vetorial em código (`LenixIcons`), 24×24, traço 1,8 dp. Nada de
emoji e nada de PNG.

---

## 6. Telas

### 6.1 HUD em jogo

Canto superior esquerdo por padrão: `watermark` (LENIX + versão, micro) e, abaixo,
`stack` com FPS, frame-time e gráfico. Direita: `modlist` (módulos ligados, um por
linha, alinhado à direita, accent à esquerda de cada um). Inferior esquerdo:
`keys`. Centro-baixo: `cps`/`timer`. Vida e armadura só aparecem quando a sonda
de valores estiver estável — antes disso o elemento mostra `—` e um badge `off`.

Regras visuais do HUD:

- fundo `rgba(6,4,14,0.55)` **por elemento** (não um bloco único), raio 6, borda
  `accent @ 10%`;
- números monoespaçados tabulares para não dançar a cada tick;
- sombra desligada; contraste mínimo 4,5:1 medido;
- `scale` por elemento, não global (some a necessidade do 0.7–1.8 global).

### 6.2 Painel (folha)

- abre por toque no botão flutuante ou arrasto da borda direita;
- topo: handle, título "LENIX" + versão + badge de estado (mapa/hooks/mods), e
  um ícone de busca;
- abaixo: `SegBar` com 6 abas (**Geral, HUD, Aparência, Desempenho, Entrada,
  Mods**) + "Sobre" atrás do ícone de info;
- conteúdo: cards com 12 dp de gap, cabeçalho de seção em caps micro;
- rodapé fixo: "Editor de HUD" e "Restaurar padrão".

Mapa de cada aba para as opções de hoje (nada se perde):

| Aba | Recebe |
|---|---|
| Geral | overlay on/off, botão flutuante, posição do botão, temas |
| HUD | elementos (lista com drag handle + olho), opacidade, fundo, intervalo |
| Aparência | tema, accent, escala, cores do HUD, fonte |
| Desempenho | limite de FPS, resolução, gráfico, CPU/temp/RAM/bateria |
| Entrada | teclado, teclas na tela, cursor/mouse, deadzone |
| Mods | catálogo com busca, estado e motivo quando indisponível |
| Sobre | versão, mapa de símbolos, licenças, diagnóstico |

### 6.3 Editor

Entrada: toque longo (400 ms) no watermark **ou** "Editor de HUD" no rodapé.
Sai com um botão "Pronto" fixo no topo e restaura a barra de status.

Enquanto ativo:

- todos os elementos ganham contorno tracejado `accent @ 60%` + etiqueta de nome;
- grade de 8 dp (linhas `#FFFFFF @ 6%`) e guias magnéticas de borda/centro/outros
  elementos (`#B36BFF @ 80%`), 1 dp;
- arrasto 1:1, sem inércia (dedo preso ao elemento), com **snap** a 8 dp e às
  guias; vibração curta ao encaixar (10 ms);
- toque (sem arrastar) abre a ficha do elemento numa mini-folha: visível, escala,
  rótulo, formato, cor;
- `undo` (20 níveis), `reset` do elemento e `reset all`;
- área do jogo ainda rola por baixo? **Não**: durante o editor os toques do jogo
  ficam bloqueados, e o véu `#40000000` sinaliza isso.

### 6.4 Launcher e splash

Mesmos tokens e a mesma tipografia; o splash anima barra de progresso (já
existe) e passa a usar `accent` do tema. Nada de novo framework.

---

## 7. Movimento (tabela fechada)

| Evento | Duração | Curva | O que move |
|---|---|---|---|
| Abrir folha | 240 ms | `cubic(0.2,0,0,1)` | tradução Y + véu em 120 ms |
| Fechar folha | 180 ms | `cubic(0.4,0,1,1)` | inverso |
| Trocar aba | 120 ms | `linear` | fade 0→1 + 8 dp no eixo X |
| Card expandir | 180 ms | `cubic(0.2,0,0,1)` | altura |
| Switch | 180 ms | mola (ζ 0.85) | thumb + trilho |
| Chip/seleção | 90 ms | `linear` | fundo e borda |
| Bolha do slider | 90 ms | `linear` | opacidade e escala 0.96→1 |
| Entrada de card na lista | 160 ms, escalonado 30 ms (máx. 5) | `ease-out` | opacidade + 8 dp |
| Toast | 180 / 120 ms | `ease-out` | Y + opacidade |
| FPS/número mudando | 200 ms | `ease-out` | interpolação do valor |
| Vida caindo | 240 ms | `ease-out` | largura da barra + cor |
| Pulso de vida crítica (<25%) | 900 ms, 2 ciclos | `sine` | opacidade 0.6↔1 do badge |
| Botão flutuante ocioso | 0 | — | **sem** pulso; só reage ao toque |
| HUD em jogo | 0 | — | valores trocam a cada `hudInterval`; sem animação por frame |

`reduced motion` (Acessibilidade do sistema ou opção própria) zera tudo acima
para 0 ms, exceto o fade do véu.

---

## 8. Performance e limites

- Orçamento do HUD: **≤ 2,0 ms** de CPU por frame de desenho, medido com
  `Choreographer` + `Debug.threadCpuTimeNanos` em build de perfil.
- `invalidate()` só quando um valor muda ou durante animação; nada de laço
  contínuo com o HUD parado.
- `HudRenderer`: zero `new` em `onDraw` (texto via `StaticLayout` cacheado por
  string; `Paint` reaproveitado; `RectF` de campo).
- Gráfico desenha 60 pontos num `Path` reusado.
- Em 120/144 Hz, animações usam o frame real (não 16 ms fixo).
- Nada de `BlurMaskFilter`/`RenderEffect` sobre o jogo: o véu é cor sólida.

---

## 9. Acessibilidade e ergonomia

- Toque mínimo 44 dp; espaçamento entre alvos ≥ 8 dp.
- Contraste AA (4,5:1) para texto; verificar `text/muted` sobre `surface/1`.
- Folha alcançável com o polegar: ações primárias nos 2/3 inferiores.
- Áreas seguras: inset de notch/barra de navegação respeitado no HUD e na folha.
- Paisagem e retrato: a folha vira 88% de altura em retrato e 92% de largura em
  paisagem (regra única, sem layout duplicado).
- Rótulos em pt-BR curtos; nada de sigla sem unidade (`ms`, `fps`, `%`).

---

## 10. Fases, entregas e critério de aceite

| Fase | Entrega | Aceite (prova) |
|---|---|---|
| **UI-0** Fundação ✅ | `LenixUi`, `LenixTheme`, migração de cores literais, teste de gradle que proíbe literal de cor fora de `LenixUi` | **feito 09/12**: `ColorTokensTest` (2 testes) verde, build verde, sobraram literais só em `LenixUi.kt` e na arte do launcher (`Launcher`, `LauncherIcons`, `LaunchScreen`) |
| **UI-1** HUD por elemento 🟡 | `HudModel`, `HudRenderer`, elementos fps/frame/graph/keys/watermark/stack; posição por elemento salva | **código pronto 09/12** (`LenixHud.kt`, layout em `hudLayout`, arrasto por elemento no modo editor). O screenshot do aparelho mostrou **caixas sobrepostas** (FPS sob o gráfico) porque as posições padrão usam passo fixo em fração, não a altura real — corrigir antes de fechar |
| **UI-2** Editor | gestos, snap, guias, ficha do elemento, undo/reset, haptics | screenshot do editor com guias; vídeo/log de undo |
| **UI-3** Painel 🟡 | `PanelSheet`, `SegBar`, cards, todos os widgets; paridade 1:1 com as ~50 opções da v1 | **código pronto 09/12**: folha com topo e rodapé fixos, puxador, `LenixSegBar`/`LenixSwitch`/`LenixSlider` próprios e paridade conferida por contagem (32 switches, 11 sliders, 7 escolhas, 3 linhas de cor, 4 links). **Falta screenshot** de cada aba |
| **UI-4** Movimento 🟡 | `LenixMotion` + transições da tabela §7 | **código pronto 09/12**: folha entra/sai com deslocamento (240/180 ms), cascata de 160 ms + 30 ms por cartão (para no sexto), bolinha do interruptor animada em 180 ms, slider respira em 90 ms; tudo vira 0 com movimento reduzido do sistema. Faltam toast, interpolação de valores e a barra de vida (depende da F6) |
| **UI-5** Temas e marca 🟡 | 4 temas (Obsidiana, Grafite, Papel, Neon), accent derivado, ícones vetoriais, splash coerente | **paletas prontas 09/12**: `LenixPalette` + 4 paletas, seletor em Aparência, bordas/divisores do cartão tingidos pelo accent em vez de roxo fixo, HUD e mira com branco global (o Papel não apaga o HUD sobre o jogo). Faltam ícones vetoriais, splash e screenshots dos 4 temas; o rodapé da folha não se repinta ao trocar tema com o painel aberto |
| **UI-6** Mods visuais | vida/armadura como barra e escudo, CPS, timer, modlist | depende de F6; screenshot com vida real |
| **UI-7** Aceitação | revisão visual completa, medidas de FPS antes/depois, contraste | relatório com números e screenshots |

Cada fase termina com **screenshot no aparelho**; sem isso, fica `[~]` (escrito,
não verificado) — regra do `AGENTS.md`.

---

## 11. Riscos e anti-metas

Riscos:

1. **PopupWindow + folha**: foco de teclado e `back` precisam ser testados; o
   `back` deve fechar a folha, não o jogo.
2. **Toque vazando para o jogo**: qualquer pixel da folha fora do véu tem de
   consumir o evento (hoje já há tratamento; o editor muda isso).
3. **Custo de `StaticLayout`** com muitas strings: cache obrigatório.
4. **Migração de prefs**: quem já arrastou o HUD não pode perder a posição.
5. **Telas pequenas**: cards com duas linhas de descrição quebram; a regra é
   descrição opcional e truncada com `…` em 1 linha.

Anti-metas:

- não copiar o layout de desktop do makoclient (janela com abas laterais);
- não usar Compose no overlay nesta rodada;
- não adicionar mods novos que dependam de hook instável;
- não animar o HUD por frame com o jogo rodando;
- não tocar em `runtime/` — isto é só app.

---

## 12. Ordem de execução

`UI-0 → UI-3 → UI-1 → UI-2 → UI-4 → UI-5 → UI-6 → UI-7`.

Painel antes do HUD porque ele é a única superfície onde dá para validar tokens,
componentes e movimento **sem** depender do aparelho com o jogo aberto. O HUD
por elemento vem depois, já com o sistema pronto, e o editor fecha o ciclo.
