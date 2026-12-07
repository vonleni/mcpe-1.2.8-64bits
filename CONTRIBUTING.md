# Contribuindo

Obrigado pelo interesse. Este é um projeto de engenharia de compatibilidade:
preferimos uma correção pequena e explicada a uma reescrita grande.

## Antes de abrir uma issue

- Rode `./scripts/build.sh` e confirme que o problema acontece no build atual.
- Cole a saída de `adb logcat -s Armbat` e o trecho de
  `/sdcard/armbat/logs/current.log` em volta do erro.
- Diga o aparelho, a versão do Android, se ele é 64-bit-only e qual driver GLES.

## Antes de abrir um pull request

- Um PR, um assunto. Mudanças de comportamento vêm com o **porquê** no commit.
- Código nativo em `mc128/runtime/` segue o estilo existente (C++20, sem
  exceções na fronteira do guest, comentário explicando a causa — não o sintoma).
- Nada de binário do jogo, APK, `.so` compilada ou dump de memória no commit.
- Se mexer no caminho de GLES, descreva no PR **como você verificou na tela**
  (screenshot antes/depois) e qual aparelho foi usado.

## Áreas abertas

| Área | O que falta |
|---|---|
| Áudio | `guest_opensles.cpp`: buffers, underrun, latência |
| Performance | prioridade da thread de render, cache de estado, menos idas ao driver |
| Armazenamento | importar/exportar mundos via `AssetManager`/`DocumentFile` |
| Compatibilidade | `minSdk 26`, teste em Mali/Adreno/PowerVR reais |
| x86_64 | build do ZettaBridge para Waydroid sem tradução dupla |

## Licença

Ao contribuir você concorda que o código entra sob a **Apache-2.0**, a mesma
licença do Armbat, de quem este projeto deriva.
