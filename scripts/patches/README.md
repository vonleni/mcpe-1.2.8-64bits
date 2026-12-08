# Patches das dependências

As dependências de `mc128/third_party/` e `mc128/runtime/sysroot/` são clonadas
pelo `scripts/fetch-deps.sh` e **são ignoradas pelo git**. Qualquer mudança nelas
que o build precise tem de existir aqui, como patch — senão ela vive só na árvore
de trabalho e some no próximo clone, com o build quebrando longe da causa.

## Convenção

- Um diretório por dependência, com o mesmo nome da pasta clonada:
  `scripts/patches/dynarmic/*.patch`, `scripts/patches/boost/*.patch`, ...
- Um assunto por arquivo, com nome em kebab-case (`block-executed.patch`).
- Patch gerado com `git -C <dependência> diff > scripts/patches/<dependência>/<assunto>.patch`,
  sem cabeçalho de comentário: o `git apply` só entende o diff.
- Caminhos em `a/… b/…` (é o que `git diff` produz); o script aplica com
  `git -C <dependência> apply`, então não use `-p` diferente.

## O que o `fetch-deps.sh` faz

1. Se a dependência já existe, **desfaz** os patches conhecidos antes do
   `git fetch`/`checkout` (árvore suja atrapalha o checkout).
2. Busca o commit/HEAD configurado.
3. **Aplica** os patches: se já estiverem aplicados, não faz nada; se não
   aplicarem (a dependência mudou de commit), o script para com erro em vez de
   seguir com um build que não corresponde ao código.

## Patch atual

| Arquivo | Dependência | O que faz |
|---|---|---|
| `dynarmic/block-executed.patch` | dynarmic (`dima-xd/dynarmic`, `dee4fc9`) | `UserConfig::profile_block_pcs` + `UserCallbacks::BlockExecuted(pc)`, emitido na entrada de cada bloco com o PC do guest como constante de compilação. É o que alimenta o amostrador de PC (`debug.armbat.pcsample=1`); sem ele, o amostrador não compila. |

Ao subir o commit da dependência, o patch tem de ser revalidado: se ele não
aplicar, o `fetch-deps.sh` falha de propósito.
