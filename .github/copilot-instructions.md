# Instruções para o GitHub Copilot

As regras deste repositório estão em [../AGENTS.md](../AGENTS.md). Leia antes de
sugerir código.

Pontos que mais importam aqui:

- A camada `mc128/runtime/src/hle/` traduz chamadas de um guest ARM32 para o
  Android 64 bits: **todo ponteiro precisa de `call.Mapped()`**, e parâmetros de
  unpack de textura são aplicados **uma única vez**.
- Nunca proponha `glDisableVertexAttribArray` para "resolver" um draw.
- Correções de render exigem verificação visual (screenshot); alegações de
  performance exigem medição.
- Sem binário do jogo, APK ou `.so` no diff. Commits em Conventional Commits.

Detalhes técnicos: [../docs/GLES-NOTES.md](../docs/GLES-NOTES.md) e
[../docs/ARCHITECTURE.md](../docs/ARCHITECTURE.md).
