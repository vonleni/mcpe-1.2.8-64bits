# A superfície que o Minecraft exige do container

O container é um emulador: ele precisa fornecer tudo o que o binário do jogo pede
para fora de si mesmo e nada mais. Este documento fixa esse "nada mais" em
números, medidos a partir dos próprios `.so` do jogo — a única fonte de verdade
sobre o que é necessário para rodar o Minecraft completo.

Regenerar:

```bash
./scripts/hle-surface.sh            # resumo
./scripts/hle-surface.sh --hle      # os nomes que o HLE tem que servir
./scripts/hle-surface.sh --unused   # handlers que o jogo nunca chama
```

## O número

O APK do jogo traz dois binários ARMv7: `libminecraftpe.so` (45 MB) e
`libfmod.so`. Juntos eles referenciam **432 símbolos indefinidos**. Cada um é
resolvido por uma de três coisas:

| quem resolve          | símbolos | o que é                                                        |
| --------------------- | -------- | -------------------------------------------------------------- |
| HLE do container      | 281      | NDK (AAsset, AInput, ANativeWindow, GLES, EGL, OpenSL), libc/pthread, JNI |
| sysroot bionic embutido | 68     | libc/libm/libc++/compiler-rt que o guest linka de verdade       |
| entre os dois `.so`   | 83       | a API C++ do FMOD (`_ZN4FMOD...`) e afins                       |

O HLE tem 828 handlers registrados. **505 deles nunca são chamados por esses
binários** (`--unused`). Isso não é lixo acidental: é a superfície Android
completa que foi implementada por segurança, mais restos de versões anteriores do
jogo. O critério para código novo é o inverso do que se costuma fazer: um handler
só entra se o `.so` do jogo o referencia.

Duas ressalvas sobre o que esses 432 não mostram:

- **syscalls** não aparecem em `--dyn-syms`: elas são instruções `SVC` dentro do
  código. Elas são o outro lado da fronteira e continuam contadas à parte
  (ver `docs/LENIX-CLIENT.md`).
- **`dlsym`**: se o jogo procurar um símbolo por nome em tempo de execução, ele
  não está na tabela dinâmica como indefinido. Não há uso conhecido no 1.2.8, mas
  é a razão de não se apagar um handler só por ele estar fora da lista sem antes
  confirmar que o nome não aparece como string nos `.so`.

## Por que isso é o caminho da recompilação estática

A recompilação estática troca o JIT por código de host gerado antes do
lançamento: o que era bloco traduzido em tempo de execução vira função nativa, e o
que era "uma instrução do guest" vira uma chamada de função direta. Nesse mundo, a
fronteira HLE deixa de ser uma tabela consultada por nome e passa a ser **um
conjunto de funções que o código recompilado chama diretamente**.

Consequências práticas, todas já visíveis nos números acima:

- A tabela de 828 nomes é o que a recompilação estática teria de carregar junto.
  Os 281 que o jogo realmente usa são o alvo; o resto é peso morto e superfície
  de manutenção.
- O que hoje é resolvido pelo sysroot (68) continua sendo sysroot: são bibliotecas
  de verdade, não shims. Elas não somem com a recompilação estática, e é bom que
  seja assim — quanto menos código nosso no meio, mais perto do nativo.
- Os 83 resolvidos entre os `.so` são o teste de sanidade do carregador: se a
  recompilação estática não resolver esses, o FMOD não toca som.

Ou seja: enxugar o HLE até a lista do `--hle` não é limpeza cosmética, é reduzir
a ABI que a recompilação estática vai ter que reimplementar. Cada handler que
sobra fora da lista é uma função que alguém vai ter que portar sem precisar.

## Estado atual

- Lista gerada por script, reproduzível a partir do APK em `assets/`.
- 505 handlers fora da lista. Não foram removidos ainda: primeiro eles viram esta
  lista, depois cada remoção é uma mudança pequena e verificada no aparelho.
- O `simpleperf` não perfila o container sem root (o build é debuggable, mas o
  SELinux nega `perf_event_open` para o `adb shell`). O perfil por import
  (`debug.armbat.profile=1`, ver `docs/PERFORMANCE.md`) é o que existe hoje.
