# Notas de GLES — as armadilhas da fronteira 32 → 64 bits

Este documento existe porque o caminho de GL foi, de longe, o que mais custou
tempo neste projeto. Cada item abaixo é uma armadilha real, com o sintoma que ela
produz na tela e a regra que a evita. Se você for portar outro jogo por este
container, leia antes de depurar um frame preto.

## 1. O guest não fala `gl*`

O `libminecraftpe.so` de 1.2.8 tem **zero imports `gl*`**. Tudo chega por
`eglGetProcAddress` (e por `dlsym`). Consequência: não basta exportar símbolos;
`eglGetProcAddress` **precisa** devolver os ponteiros da nossa tabela, para
qualquer nome que o jogo pergunte — inclusive nomes de extensões.

> Sintoma quando falha: nada aparece e `glGetString(GL_EXTENSIONS)` volta sem as
> extensões que o renderer espera.

## 2. Endereço de guest ≠ endereço de host

O container mantém uma arena; um ponteiro válido de guest **não é** um ponteiro
válido no processo.

```cpp
// ERRADO: entrega um endereço de 32 bits ao driver
glTexImage2D(..., (const void*)call.Arg(8));

// CERTO: converta ou copie
if (auto* host = call.Mapped(address, length)) {
    glTexImage2D(..., host);
} else {
    /* copie para um staging com o layout que o driver espera */
}
```

> Sintoma quando falha: `SIGSEGV` dentro de `memmove`/`libgallium_dri`, com `pc`
> em um endereço de 4 GB (a faixa do guest). Foi assim que descobrimos isso.

## 3. Parâmetros de unpack aplicados **duas vezes** (a causa do texto em retângulos)

Este é o bug mais instrutivo do projeto.

`GL_UNPACK_ROW_LENGTH`, `GL_UNPACK_SKIP_PIXELS`, `GL_UNPACK_SKIP_ROWS` e
`GL_UNPACK_ALIGNMENT` descrevem **onde a imagem começa** no buffer do guest. Um
atlas de glifos é enviado em sub-retângulos, então o jogo usa esses parâmetros o
tempo inteiro.

Ao copiar o bloco para um staging, o container **aplicava esses parâmetros na
cópia** (para achar o retângulo) — e o driver, com os mesmos parâmetros ainda
setados, **aplicava de novo** sobre a cópia. O resultado é a imagem deslocada em
uma linha e alguns pixels: cada glifo cai fora do texel e o sampler devolve uma
cor chapada.

> Sintoma: **todo** o texto da interface vira barras escuras com a largura exata
> da palavra; botões, ícones e o mundo ficam perfeitos (esses são blits grandes,
> sem skip).

Regra: **ou** você entrega o buffer do guest e deixa os parâmetros do guest
valerem, **ou** você empacota a cópia e zera os parâmetros durante a chamada.
Nunca os dois.

```cpp
// cópia empacotada: linhas em width * pixel, sem skip
packed->resize(height * row_bytes);
/* ...copia linha a linha respeitando stride/skip do guest... */

UnpackDefaults defaults(/*packed=*/true, store);   // ALIGNMENT=1, ROW_LENGTH=0, SKIP_*=0
glTexImage2D(..., packed->data());
// destrutor restaura os parâmetros do guest
```

O mesmo vale para `glTexImage3D`/`glTexSubImage3D` (com `IMAGE_HEIGHT` e
`SKIP_IMAGES`).

## 4. Nunca desligue um atributo para "salvar" o draw

Quando o array de um atributo não parecia mapeado, a primeira versão chamava
`glDisableVertexAttribArray` e marcava o atributo como desligado **para sempre**.
Generoso na intenção, desastroso na prática: o shader passa a ler o valor
constante `(0,0,0,1)`. Para um quad de glifo isso significa **UV (0,0)** em todos
os vértices — um quad de cor sólida.

> Sintoma: idêntico ao item 3 (texto chapado), o que custou horas de diagnóstico
> errado. E era permanente: como `glVertexAttribPointer` não religa um atributo,
> ele ficava desligado até o fim da sessão.

O draw lê os vértices **na GPU**, não na CPU do driver. Um ponteiro ruim vira um
texel ruim; ele não derruba o processo. A regra é: passe o draw, não encolha o
frame.

## 5. `glDrawElements` e VAOs

O binding de `GL_ELEMENT_ARRAY_BUFFER` que o app fez dentro de um VAO **não**
passa pela nossa tabela. Se tratarmos o último argumento como ponteiro de guest,
o draw lê lixo; se tratarmos como offset com o buffer errado, o draw lê lixo do
mesmo jeito. Pergunte ao driver:

```cpp
glGetIntegerv(GL_ELEMENT_ARRAY_BUFFER_BINDING, &binding);
```

Com o buffer conhecido, o argumento é offset. Sem ele, é endereço de guest.

## 6. `glTexStorage2D` só aceita formato dimensionado

Um renderer escrito para ES 2 chama `glTexStorage2D(GL_TEXTURE_2D, levels,
GL_RGBA, w, h)`. Em ES 3 isso é `GL_INVALID_ENUM`, nada é alocado, e **todos** os
`glTexSubImage2D` seguintes são descartados: a textura amostra uma cor chapada.

Traduza antes de chamar, com fallback para `glTexImage2D`:

| não dimensionado | dimensionado |
|---|---|
| `GL_RGBA` | `GL_RGBA8` |
| `GL_RGB` | `GL_RGB8` |
| `GL_ALPHA` | `GL_ALPHA8` |
| `GL_LUMINANCE` | `GL_LUMINANCE8` |
| `GL_LUMINANCE_ALPHA` | `GL_LUMINANCE_ALPHA8` |

## 7. Níveis de mipmap não definidos = textura incompleta

Se o storage foi criado com `levels > 1`, os níveis acima de zero existem mas não
têm conteúdo. Com um `min filter` de mipmap, o sampler pode amostrar nível
indefinido. Prefira declarar poucos níveis (`levels = 1`) ou preencher a cadeia
com `glGenerateMipmap` logo após a alocação.

## 8. A versão do contexto

O container cria um contexto **ES 3.0** e anuncia `OpenGL ES 3.0` +
`GLSL ES 3.00`, com `GL_MAJOR_VERSION`/`GL_MINOR_VERSION` coerentes. Um engine
que lê a versão resolve a superfície 3.0 inteira (`glBindVertexArray`,
instancing, samplers, UBOs, `glTexStorage*`, `glMapBufferRange`…), e uma função
faltando nessa tabela é um ponteiro nulo longe da causa — por isso o núcleo 3.0
inteiro é servido em `guest_gles.cpp`.

Duas armadilhas aprendidas na prática:

1. **A string tem que descrever o contexto que existe.** Anunciar 3.0 sobre um
   contexto 2.0 faz o engine escolher caminhos ES 3 que o driver recusa: foi
   assim que o texto do 1.2.8 virou retângulo numa tentativa anterior. Agora
   contexto e string andam juntos.
2. **ES 2 continua funcionando** dentro de um contexto 3.0: as chamadas 2.0 são
   subconjunto das 3.0. Para um driver que recuse o contexto 3.0 existe
   `debug.armbat.gles3=0`, que volta ao clamp de 2.0 e às strings de 2.0.

## 9. Buffers de pixel (`PIXEL_UNPACK_BUFFER`)

Com um PBO ligado, o último argumento é **offset**, não ponteiro — e não há
memória de guest envolvida. Misturar os dois casos produz uploads de lixo e,
pior, leituras fora do mapeamento.

## 10. Ordem prática de depuração

1. `glGetError()` depois de cada chamada suspeita, com o nome da função.
2. Quantos draws foram executados × recusados (contador no HLE).
3. Se o frame está preto: o problema é *estado* (atributo, buffer, textura)?
4. Se o frame está certo e o texto não: suspeite de **layout de textura**
   (itens 2, 3, 6) antes de suspeitar do shader.
5. Se só *alguns* elementos falham: compare os parâmetros de unpack do upload
   que funciona com o que falha.
