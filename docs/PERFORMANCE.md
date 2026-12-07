# Performance

## Medições

Ambiente de desenvolvimento: Waydroid **x86_64**, Mesa/radeonsi, 1920×1080, sem
aceleração de vídeo — ou seja, **tradução dupla** (NDK translation + Dynarmic).

| Cena | FPS |
|---|---|
| Menu principal (limitado a 60) | **60** |
| Dentro do mundo, chunks carregados | **~44** |
| Carregamento de mundo (picos de I/O) | 5–15 |

Em arm64 real o caminho tem uma tradução a menos; o número tende a ser melhor,
mas ainda não medimos em aparelho.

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

## Perfil

O build aceita Tracy (`third_party/tracy`). Para perfil de CPU:

```bash
./scripts/build.sh --tracy   # habilita as zonas de instrumentação
```

O gargalo aparece concentrado em `A32Machine::Run` e nas entradas de HLE de GL.
