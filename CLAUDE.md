# CLAUDE.md

As instruções deste projeto para agentes de IA ficam em **[AGENTS.md](AGENTS.md)**.
Leia o arquivo inteiro antes de propor qualquer mudança; ele é normativo.

Resumo do que não pode faltar:

- `./scripts/build.sh` antes de qualquer commit que toque C++, Gradle ou CMake.
- Mudança de render só está pronta com **screenshot** na tela; performance só com
  **número medido** (mesma cena, mesmo aparelho).
- Nunca entregue endereço de guest ao driver, nunca desligue atributo para salvar
  um draw e nunca aplique parâmetros de unpack duas vezes — os três casos estão
  detalhados em `docs/GLES-NOTES.md`.
- Nenhum binário do jogo, APK ou `.so` compilada entra no repositório.
- Commits em Conventional Commits, em português, sem trailer de coautoria de IA.
