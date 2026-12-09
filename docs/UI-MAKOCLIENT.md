# Leitura da interface do makoclient

Estudo feito em 09/12 a partir de duas fontes primárias:

1. **`makoclient/docs/15-in-game-ui.md`** (185 linhas, o documento que o próprio
   client usa para especificar menu, editor de HUD, perfis e temas).
2. **Cinco screenshots oficiais** em `docs/images/` (`mods-menu`, `mods-mixed`,
   `mods-settings`, `mods-hud`, `mods-hud-editor`), baixados e medidos pixel a
   pixel; as cores abaixo foram amostradas dos PNGs.

O objetivo deste documento é um só: parar de "inventar um visual de client" e
copiar **a estrutura e as proporções** de um client que funciona, adaptando para
toque.

---

## 1. A janela

Medida no screenshot de 1280×720 (GUI scale 3):

| Item | Medida | Em % da tela |
|---|---|---|
| Janela | ~840 × 460 px | 65,6 % × 63,9 % |
| Canto | raio 8 px, borda 1 px clara | — |
| Posição | centralizada, não encostada em borda | — |
| Marca | topo-esquerda, ~24 px de altura | — |
| Abas | duas pílulas (MODS, SETTINGS), 26 px de altura | — |
| Fechar | quadrado 24×24 no topo-direita | — |
| Sidebar | 150 px de largura | 11,7 % da tela |
| Busca | 40 px de altura, largura do conteúdo | — |
| Grade | 4 cartões por linha, cartão ~137×104, gap 8 | — |
| Rodapé (página do mod) | dois botões largos, 40 px de altura | — |

O fundo é **vidro escuro azulado** sobre o jogo desfocado: não é uma folha
opaca, mas também não é transparente a ponto de o mundo atrapalhar. A amostra
deu `#2C3440` a 65–75 % sobre o desfoque, com borda `#FFFFFF` a ~8 %.

> Nossa janela hoje: **88 % de altura e largura até 400 dp**, encostada na borda,
> sem scrim. Ou seja: ocupa a tela quase toda e flutua sobre um mundo claro —
> o oposto da referência.

---

## 2. Cores (amostradas + documentadas)

| Papel | Valor | Origem |
|---|---|---|
| Accent padrão | `#27A9E1` (amostra `#24A8E0`) | doc §Themes |
| Accent da marca ("CLIENT") | `#5AA2FF` | doc §Mod menu |
| Vidro base | `#2C3440` @ ~70 % | amostra |
| Vidro selecionado (sidebar/aba) | `#485460` + barra `#27A9E1` 3 px na borda esquerda | amostra |
| Pílula ENABLED | `#386078` (accent a ~35 %) | amostra |
| Texto principal | `#FCFCFC` | amostra |
| Texto secundário | `#9AA6B8`-ish (contagens da sidebar, placeholder) | amostra |
| Borda | branco 8 % | amostra |

Regra de ouro do doc: **nunca rosa**. Um destaque só, calmo, em todo o menu.

---

## 3. Anatomia do menu de mods

```
┌──────────────────────────────────────────────────────────────┐
│ 🦈 MAKO CLIENT    [ MODS ] [ settings ]                 [ ✕ ]│
├──────────────┬───────────────────────────────────────────────┤
│ ▍All      14 │  🔍 Search mods                               │
│  Favorites 0 │  ┌────────┐ ┌────────┐ ┌────────┐ ┌────────┐  │
│  HUD      11 │  │Keystr.♡│ │ CPS   ♡│ │ FPS   ♡│ │Armor  ♡│  │
│  Visual    3 │  │  ⌨     │ │  🖱    │ │  ◔     │ │  🛡     │  │
│  Server    0 │  │[ENABLED]⚙│ │[ENABLED]⚙│ …                │  │
│              │  └────────┘ └────────┘ └────────┘ └────────┘  │
│              │  ┌────────┐ ┌────────┐ …                     │
└──────────────┴───────────────────────────────────────────────┘
```

- **Sidebar**: lista vertical de categorias com **contagem à direita**; a ativa
  tem fundo sutil **e uma barra de accent de 3 px na borda esquerda**. O
  ponteiro pode fixá-la aberta (seta no rodapé dela).
- **Abas** (MODS/SETTINGS) são pílulas: a ativa tem preenchimento suave + rótulo
  branco; a inativa é só ícone/rótulo apagado. **Sem sublinhado.**
- **Busca** sempre visível, com lupa à esquerda e placeholder cinza.
- **Cartão de mod**: nome no topo-esquerda, coração no topo-direita, **ícone
  grande no centro**, e no rodapé uma **pílula de estado** (`ENABLED` azulada,
  `DISABLED` escura) + engrenagem. Mod bloqueado por servidor ganha uma barra
  `Locked` com o motivo.
- **Página do mod**: voltar + ícone + nome + descrição de uma linha, pílula
  `ENABLED` à direita; coluna esquerda com seções `OPTIONS` e `STYLE` (rótulos
  em caixa alta apagados), linhas com rótulo à esquerda e controle à direita;
  coluna direita com **Preview ao vivo** do widget; rodapé com `RESET` e
  `EDIT POSITION`.
- **Hover de 0,35 s** abre um painel ao lado com nome, descrição e uma prévia
  desenhada pelo próprio código do mod.

---

## 4. Tipografia e densidade

- Rótulos de seção e abas em **caixa alta com letter-spacing** (~0,08–0,12 em).
- Nome de mod ~9–10 unidades de GUI; descrição 1 unidade menor, cinza.
- Números e ícones são o peso visual, não o texto.
- Densidade: 4 cartões por linha em 840 px → cada cartão tem 137 px, com 8 px de
  respiro. Nada de listas longas de 56 dp por linha como a nossa.

> Nosso painel: 32 interruptores em lista, texto de 9,5–10,5 sp e 7 abas em
> pílula numa faixa rolável. É um menu de **configurações**, não um menu de
> **mods**.

---

## 5. Movimento (números do doc)

| Evento | Valor |
|---|---|
| Troca de aba (pílula alarga/estreita + rótulo desliza) | **0,18 s** |
| Hover de ajuda | **0,35 s** |
| Widget arrastado no editor (marca central cai para 40 %) | **0,16 s** |
| Fade da imagem de papel de parede | **0,35 s** |
| Scroll do editor: 1 % por passo, 10 % com Shift | — |

Nosso `LenixMotion` já usa 180 ms em estados e 240/180 na folha: alinhado.

---

## 6. HUD em jogo

- Fonte **vanilla do Minecraft**, na escala de GUI — não é fonte de sistema.
- Cada widget é **uma caixa própria**: fundo translúcido escuro (~55 %), canto
  ~6 px, respiro 4–6 px. Vários widgets empilhados no canto esquerdo (FPS,
  CPS, ms, coordenadas, efeitos) e no direito (armadura/durabilidade).
- Cada leitor tem **estilo próprio**: fundo ligado/desligado, desfoque atrás,
  cor de fundo, cor do texto, borda, cor da borda, *match theme* (usa o accent
  nos rótulos e na borda) e **escala 50–300 %**.
- Posições salvas como **fração do espaço livre da tela**; alinhamento a centro
  ou borda se mantém quando a janela/widget muda de tamanho.
- Cores salvas como `#rrggbbaa`.

## 7. Editor de HUD

- Todo widget ligado aparece com **contorno e quatro alças nos cantos**.
- Arrastar move; alça/scroll redimensiona (o canto oposto fica parado);
  clique-direito reseta.
- **Engrenagem discreta** no canto inferior-direito do widget sob o cursor abre
  as configurações daquele mod.
- Setas movem 1 px (10 com Shift); **Ctrl+Z desfaz até 64 passos**.
- **Guias** aparecem só ao arrastar perto de centro/borda ou alinhado a outro
  widget; **snap** encaixa nesses pontos e nas bordas dos outros com **2 px** de
  vão.

---

## 8. O que **não** copiar

| Item | Motivo |
|---|---|
| Papel de parede por tema (4 fotos + desfoque 3× em thread) | três passes de tela cheia por quadro; no celular over o `SurfaceView` do jogo, é FPS perdido |
| Desfoque atrás do HUD | mesmo motivo; o doc admite "três passes extras por quadro" |
| Fonte vanilla do Minecraft | legibilidade péssima em tela pequena; usar sans + mono tabular |
| Favoritos e Locker | fases de conteúdo, não de interface |
| Perfis com código `MAKO-PROFILE-1:` | depende de compartilhamento; depois do editor |

---

## 9. Diagnóstico: nossa interface contra essa referência

| # | Makoclient | Lenix hoje (visto no screenshot) | Correção |
|---|---|---|---|
| 1 | Janela 66 % × 64 %, centrada, com respiro | ~100 % da largura/altura, colada na borda | largura `min(340dp, 86 % w)`, altura 68 %, gravity lado + margem 12 dp |
| 2 | Vidro escuro ~70 % com borda clara | vidro a 60 % sobre céu claro | opacidade mínima 0,88 e **scrim** atrás da janela |
| 3 | Sidebar com 5 categorias e contagem | sem sidebar; abas numa faixa que rola e corta ("penho") | rail vertical de 88 dp, 7 itens, barra de accent à esquerda |
| 4 | Grade de cartões 4×2 | lista de linhas com interruptor | grade de 2 colunas (9:16) com cartão de mod |
| 5 | Cada mod tem página com preview | opção é uma linha `switch` anônima | página do mod (nome, estado, opções, preview) |
| 6 | Busca permanente | não existe | campo de busca no topo do conteúdo |
| 7 | Texto 9–10 GUI px, mas em janela de 840 px | 9,5–10,5 sp em tela de 1080 px | subir para 12,5–13 sp, título 15 sp |
| 8 | Contraste alto (branco sobre vidro escuro) | roxo 145 alfa sobre céu → ilegível | texto mínimo 200 alfa; remover tinta roxa do texto |
| 9 | Estado como pílula colorida | interruptor solto | pílula `LIGADO/DESLIGADO` no cartão |
| 10 | Ícone grande no cartão | sem ícone | `Path` 24 dp central (fase UI-5) |
| 11 | HUD em caixas por widget, com respiro | caixas sobrepostas (FPS em cima do gráfico) | posições por altura real do elemento, não passo fixo |
| 12 | Editor com alças e engrenagem | arrasto sem alça, sem guia | UI-2 com alças, guias e snap |

---

## 10. Plano de adoção (mobile)

1. **Janela**: 86 % de largura máxima, 68 % de altura, centrada no lado
   escolhido, margem 12 dp, raio 14 dp, scrim `#06040E` a 55 %.
2. **Estrutura**: header (marca + fechar) → busca → corpo `rail | grade` →
   rodapé. Abas de topo somem; a rail é a navegação.
3. **Rail**: 88 dp, itens de 46 dp, rótulo 10 sp em caixa alta, contagem à
   direita, barra de accent 3 dp no item ativo.
4. **Cartões**: 2 por linha, 96 dp de altura, nome 12 sp, ícone 24 dp, pílula
   de estado 10 sp, engrenagem 20 dp.
5. **Página do mod**: voltar + nome + pílula; opções à esquerda; preview à
   direita (ou abaixo, em retrato); rodapé `RESTAURAR` / `POSIÇÃO`.
6. **HUD**: um widget por leitor, passo vertical calculado pela altura real,
   caixa por widget com 6 dp de raio e 55 % de fundo.

Cada passo é verificável por screenshot; sem isso, fica `🟡` como as fases
anteriores.
