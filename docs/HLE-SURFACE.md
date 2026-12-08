# A superfície que o Minecraft exige do container

O container é um emulador: ele tem que fornecer tudo o que o binário do jogo pede
para fora de si mesmo e nada mais. Este documento fixa esse "nada mais" em
números, medidos a partir dos `.so` do jogo e confirmados no aparelho.

Regenerar:

```bash
./scripts/hle-surface.sh            # resumo
./scripts/hle-surface.sh --hle      # os nomes que o HLE tem que servir
./scripts/hle-surface.sh --unused   # handlers que o jogo nunca referencia
```

## O número

O APK do jogo traz dois binários ARMv7: `libminecraftpe.so` (45 MB) e
`libfmod.so`. Juntos eles referenciam **432 símbolos indefinidos**. Cada um é
resolvido por uma de três coisas:

| quem resolve             | símbolos | o que é                                                                 |
| ------------------------ | -------- | ----------------------------------------------------------------------- |
| HLE, ligação direta      | 281      | NDK (AAsset, AInput, ANativeWindow, EGL), libc/pthread, JNI, stdio        |
| HLE, por `eglGetProcAddress` | 291  | GLES e EGL: o jogo pega os ponteiros por nome em tempo de execução, então eles **não aparecem** na tabela de símbolos |
| sysroot bionic embutido  | 68       | libc/libm/libc++/compiler-rt que o guest linka de verdade                 |
| entre os dois `.so`      | 83       | a API C++ do FMOD (`_ZN4FMOD...`) e afins                                |

O registry do container tem 828 handlers. **214 deles não são referenciados por
estes binários de nenhuma das duas formas** (`--unused`). O critério para código
novo é o inverso do que se costuma fazer: um handler só entra se o `.so` do jogo
o referencia ou se o jogo pede o nome em tempo de execução.

Sobram 42 nomes que o HLE registra e que o próprio `.so` do jogo também define:
nesses o jogo liga na definição dele e o handler nunca é consultado.

Duas ressalvas sobre o que os símbolos não mostram:

- **syscalls** não aparecem em `--dyn-syms`: são instruções `SVC` dentro do
  código, o outro lado da fronteira (ver `docs/LENIX-CLIENT.md`).
- **`eglGetProcAddress`** é a razão de o GL não estar na tabela. Um nome pedido
  por ali só é "morto" depois de se ver que o jogo nunca o pediu — é o que o
  perfil por import (`debug.armbat.profile=1`) responde, abaixo.

## O que roda de verdade (perfil por import)

Uma linha do perfil, no SM-A576B, depois de 100 s de jogo:

```
glDrawElements=2792ns/134862   eglSwapBuffers=948164ns/373
glVertexAttribPointer=248ns/441433   glBindBuffer=517ns/209068
glClear=33008ns/1037   glTexParameteri=157ns/178675
glUniformMatrix4fv=394ns/58290   AAssetManager_open=46192ns/2460
AAsset_getBuffer=158217ns/288   AAsset_close=45886ns/534
```

O que isso diz sobre o custo, e o que não diz:

- O jogo faz **~440 mil `glVertexAttribPointer` e ~210 mil `glBindBuffer`** por
  janela de perfil: ~630 chamadas de estado por frame. Cada uma atravessa o HLE
  (o `248ns` e o `517ns` são quase todos travessia, não driver). Esse é o custo
  que uma ABI mais magra ataca.
- `eglSwapBuffers` a ~0,95 ms por chamada é espera de vsync, não trabalho.
- **O que o perfil não mede é o JIT**: o tempo do código do guest rodando em
  blocos traduzidos é a maior parte do frame e não passa por import nenhum. É
  onde estão os 70 FPS com 8 chunks, e é o que a recompilação estática remove.

## Por que isso é o caminho da recompilação estática

A recompilação estática troca o JIT por código de host gerado antes do
lançamento: o que era bloco traduzido em tempo de execução vira função nativa, e
o que era uma instrução do guest vira uma chamada direta. Nesse mundo a fronteira
HLE deixa de ser uma tabela consultada por nome e passa a ser **um conjunto de
funções que o código recompilado chama**.

Consequências práticas, todas já visíveis nos números acima:

- A tabela de 828 nomes é o que a recompilação estática carregaria junto. Os 281
  de ligação direta e os 291 de proc-address são o alvo; os 214 sem referência
  são peso de manutenção.
- O que o sysroot resolve (68) continua sendo sysroot: são bibliotecas de
  verdade, não shims. Quanto menos código nosso no meio, mais perto do nativo.
- Os 83 resolvidos entre os `.so` são o teste de sanidade do carregador: se a
  recompilação estática não resolver esses, o FMOD não toca som.

Enxugar o HLE até essas listas não é limpeza cosmética: é reduzir a ABI que a
recompilação estática vai ter que reimplementar. Cada handler que sobra fora
delas é uma função que alguém vai ter que portar sem precisar.

## Estado atual

- Lista gerada por script, reproduzível a partir do APK em `assets/`.
- 214 handlers sem referência: não removidos ainda. Cada remoção é uma mudança
  pequena, verificada no aparelho, e a lista é a garantia de que nada necessário
  foi embora.
- O `simpleperf` não perfila o container sem root (o build é debuggable, mas o
  SELinux nega `perf_event_open` para o `adb shell`). O perfil por import é o que
  existe hoje, e ele mede a fronteira — não o JIT.
