# O que dá para tirar da GPU neste port (culling, LOD, upscaling)

Documento de análise, não de teste. A pergunta que ele responde: dos pedidos de
"culling na GPU", "LOD" e "upscaler leve (ARM ASR / Snapdragon GSR)", o que é
possível num **tradutor** — um container que roda um binário ARM32 do Minecraft PE
1.2.8 sem o código-fonte do jogo.

## 1. A fronteira: o que o container vê

O jogo chama `glDrawArrays`/`glDrawElements` com buffers de vértice, índices e
uniforms que ele mesmo montou. O container:

- vê **draws prontos**, não uma cena: não existe lista de objetos, câmera,
  frustum, nem semântica de vértice (não sabemos qual atributo é posição, nem
  onde o chunk termina);
- traduz o código do jogo (JIT) e as chamadas de plataforma (HLE), nada mais;
- não tem os shaders do motor em forma editável — só o texto que o jogo compila,
  que é usado para casar precisão (§2.13 do `TESTES.md`), não para reescrever a
  renderização.

Tudo o que depende de *o que* está sendo desenhado cai do lado do jogo. Culling e
LOD são exatamente isso.

## 2. Culling na GPU

O pedido: parar de decidir o que aparece na CPU e deixar a GPU decidir.

- Em GLES 2.0 (o contexto que este jogo usa) **não existe compute shader nem
  draw indirect**: a GPU só desenha o que mandarem. Culling na GPU é uma técnica de
  motor com compute (GLES 3.1+) ou com consultas de oclusão, e as duas exigem que
  o motor emita os draws de outro jeito.
- MCPE 1.2.8 já faz frustum culling e culling de chunks na CPU, dentro do jogo.
  Substituir isso a partir do container significaria ler os buffers de vértice,
  adivinhar o formato, calcular AABB por draw e descartar draws — caro, e errado no
  primeiro formato exótico (posição comprimida, morph target, geometria instanciada).
  Um draw descartado por engano é um buraco na tela, não um frame mais rápido.
- O ganho que culling traria aqui é pequeno: o gargalo medido neste port é
  **banda de memória e CPU do próprio jogo** (assets, geometria, JIT), não
  quantidade de draw calls.

Conclusão: não é implementável fora do motor com segurança. O que existe de real
nessa direção é o item 5.

## 3. LOD

Mesma fronteira, com um agravante: LOD em Minecraft é **geração de malha** —
decidir, por distância, com que detalhe cada chunk é tesselado. Isso acontece no
código do jogo (traduzido pelo JIT) e o resultado chega ao container como um buffer
de vértices pronto. Não há ponto de interceptação: não há como "pedir menos
detalhe" a um buffer que já foi montado.

O que existe hoje no port e se parece com LOD é a **escala de renderização**
(`Lenix.Config.scale`): renderiza menos pixels e o painel estica. É redução de
resolução, não de geometria — custa nitidez, e é opt-in por isso.

## 4. Upscalers (ARM ASR e Snapdragon GSR)

### ARM Accuracy Super Resolution

- Licença MIT, biblioteca genérica, roda em qualquer GPU; tem caminho GLES 3.2
  ("tight integration" com `FFXM_FSR2_OPENGL_ES_3_2`).
- Mas é um upscaler **temporal** derivado do FSR2: para funcionar ele precisa, por
  frame, de **jitter na projeção**, **motion vectors** e **depth** na mesma
  resolução, além de a resolução de render mudar. Quem produz isso é o motor, no
  momento em que monta a matriz de projeção e desenha a cena.
- Num tradutor não existe motion vector: o jogo não os gera e nós não temos como
  derivá-los de draws opacos. Alimentar o ASR sem eles é pior que um bilinear —
  ele reprojeta histórico errado e a imagem "borra" ao mover a câmera.
- Conclusão: integrar ASR aqui exigiria modificar o motor do jogo. Não é possível
  por HLE.

### Snapdragon Game Super Resolution

- É **espacial** (um frame, sem histórico): tecnicamente é a classe que faria
  sentido num container, porque só precisa da cor final.
- Mas é uma SDK **Vulkan** proprietária (licença e download próprios), e o guest
  aqui desenha em **GLES** no contexto do host. Usá-la exigiria contexto Vulkan
  compartilhado com o GLES (interop EGL/VK, semântica de fence e layout de imagem),
  mais calibração por GPU — trabalho grande, dependente de aparelho, e com um
  binário que não pode ser redistribuído no APK sem a licença.

### O upscaler leve que cabe neste port

O que GSR/FSR1 fazem, na prática, é: renderiza em resolução menor e reconstrói a
imagem com um filtro espacial melhor que o bilinear do compositor. O port **já tem
as duas metades** desse caminho:

- `image::Present` (`runtime/src/hle/image_enhance.cpp`): o frame do jogo é
  desenhado num alvo nosso e composto no backbuffer com um shader de tela cheia —
  é exatamente o ponto onde um upscaler espacial entra;
- `scale`: o jogo pode renderizar menos pixels que o painel.

Isso virou o **upscale Catmull-Rom** (detalhe em `TESTES.md` §2.18):

1. a superfície entregue ao compositor tem o tamanho do painel;
2. o `glViewport`/`glScissor` do jogo é reduzido à `scale%` da janela e o
   composite estica exatamente o retângulo desenhado com um kernel **Catmull-Rom
   4×4** (16 taps) em vez do bilinear do compositor;
3. a opção está no painel (aba Tela), junto da escala que já existia.

Dá o efeito visual de um upscaler espacial sem SDK, sem Vulkan e sem licença, e
sem tocar no que o jogo desenha. Liga-se um ao outro: com a opção desligada, a
escala continua sendo o canvas menor esticado pelo sistema.

## 5. O que já foi feito nesta direção

- **Menu a 30 fps** (§2.16): corta o desperdício de redesenhar tela parada.
- **Invalidação de depth/stencil** (§2.17): corta a escrita de tiles que ninguém lê
  — a otimização de GPU tile-based que estava faltando.
- **Upload de textura** (§2.15): estágio reaproveitado e custo separado entre
  container e driver.

## 6. Ordem recomendada

| Ordem | Item | Custo | Risco | Ganho esperado |
|---|---|---|---|---|
| 1 | Medir §2.14–§2.17 no aparelho | baixo | nenhum | saber onde atacar em seguida |
| 2 | ~~Upscale espacial Catmull-Rom no composite~~ (feito, §2.18) | médio | baixo (só visual, opt-in) | nitidez com `scale` < 100 |
| 3 | Repassar mais invalidações seguras (cor só quando o alvo não for amostrado) | médio | médio | banda |
| 4 | Culling / LOD | — | — | fora de alcance sem o motor |
| 5 | ASR / GSR | — | — | fora de alcance sem o motor (ASR) ou sem Vulkan + licença (GSR) |
