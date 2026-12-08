# AGENTS.md

Instruções para agentes de IA (Codex, Claude Code, Copilot, Cursor, Gemini CLI e
similares) que trabalham **neste repositório**. Leia antes de propor mudanças.
O arquivo mais próximo do diretório em que você está tem precedência.

Este arquivo é normativo: as regras em **Nunca** e **Sempre** não são sugestões.

---

## 1. O que é este projeto

Um container que executa o `libminecraftpe.so` do **Minecraft PE 1.2.8.0**
(binário ARM 32 bits, `armeabi-v7a`) dentro de um processo **arm64-v8a**, sem
root, sem segundo Android e sem recompilar o jogo:

- **CPU**: Dynarmic, backend A32 (JIT ARM32 → ARM64);
- **Sistema**: HLE de bionic (libc, pthread, dl) e do framework Android
  (Activity, AssetManager, Looper, JNI);
- **GPU**: EGL/GLES 1.1 e 2.0 vão direto para o driver do host — a GPU desenha,
  o JIT não desenha nada.

O projeto deriva do [Armbat](https://github.com/dima-xd/armbat) (Apache-2.0).
Nada de binário da Mojang entra no repositório.

Vocabulário usado no código e nas issues:

| Termo | Significado |
|---|---|
| **guest** | o código ARM32 do jogo e sua visão de mundo (endereços de 32 bits) |
| **host** | o processo arm64, o Android real, o driver GLES real |
| **HLE** | camada que atende as chamadas do guest (`runtime/src/hle/`) |
| **arena** | memória reservada pelo container para o guest |
| **staging** | cópia de host de um buffer do guest, quando não dá para entregar o original |
| **barra chapada** | sintoma clássico do texto quebrado: cada glifo vira um retângulo de cor sólida |

## 2. Mapa do repositório

```
mc128/app/                app Android (Kotlin/Java), JNI, empacotamento, assets
mc128/runtime/src/
  cpu/                    A32Machine (Dynarmic) e arena do guest
  loader/                 ELF32, relocações, TLS, INIT_ARRAY
  hle/                    guest_gles.cpp, guest_android.cpp, guest_libc.cpp, ...
  jni/                    ponte JNI do guest
  bionic/                 boot do sysroot de 32 bits
mc128/runtime/guest/      stubs de guest (boot, attach, props, net)
mc128/third_party/        dependências (via scripts/fetch-deps.sh)
docs/                     arquitetura, build, compatibilidade, performance, GLES
scripts/                  fetch-deps.sh, build.sh, install.sh
```

Regra de ouro: **mudança de comportamento em `runtime/src/hle/` exige leitura de
`docs/GLES-NOTES.md`** antes de escrever código. Quase todo bug de render deste
projeto é um dos casos documentados ali.

## 3. Comandos

```bash
# dependências (uma vez por clone)
./scripts/fetch-deps.sh

# build do APK (debug, arm64-v8a)
./scripts/build.sh
#   equivalente: cd mc128 && ANDROID_HOME=$HOME/Android/Sdk ./gradlew :app:assembleDebug

# instalar e abrir com log
./scripts/install.sh

# logs
adb logcat -s Armbat
adb shell grep -a "gfx: eglSwapBuffers" /sdcard/armbat/logs/current.log | tail -2

# FPS (uma linha a cada 60 swaps)
adb shell grep -a "gfx: eglSwapBuffers" /sdcard/armbat/logs/current.log | tail -1

# alinhamento de 16 KB das bibliotecas
unzip -o app-debug.apk 'lib/*' -d /tmp/apk && readelf -lW /tmp/apk/lib/arm64-v8a/*.so | grep LOAD
```

Não existe suíte de testes automatizada para o runtime. O `runtime/src/selftest/`
e o `mc128/tests/` são o que há; trate-os como testes de fumaça, não como cobertura.

## 4. O que significa "pronto"

Uma mudança só está concluída quando **todos** os itens do nível aplicável passam.

| Tipo de mudança | Verificação obrigatória |
|---|---|
| Documentação, comentário, README | revisão do texto; links relativos resolvem |
| Build, Gradle, CMake, empacotamento | `./scripts/build.sh` termina com `BUILD SUCCESSFUL` e o APK existe |
| C++ que não toca render | build + `./scripts/install.sh` sobe o app sem crash no log |
| **Render / GLES / input** | build + instalar + **screenshot na tela** (menu e mundo) + FPS antes/depois |
| Performance | número medido antes e depois, mesma cena, mesmo aparelho; registrar em `docs/PERFORMANCE.md` |
| Compatibilidade | `readelf` do alinhamento e checagem de `abiFilters`/`minSdk` |

**Compilar não é verificar render.** Se você não olhou a tela, diga que não olhou.
Nunca escreva "corrigido" para um sintoma visual sem uma captura que mostre o
antes e o depois.

## 5. Regras da fronteira guest ↔ host (as que mais doem)

1. **Nunca entregue um endereço de guest ao driver.** `call.Mapped(addr, len)`
   devolve o ponteiro de host; se não estiver mapeado, copie para staging.
   Entregar o endereço cru causa `SIGSEGV` dentro de `memmove`/`libgallium_dri`.
2. **Parâmetros de unpack valem uma vez só.** Se você empacota a cópia, zere
   `GL_UNPACK_ALIGNMENT/ROW_LENGTH/SKIP_ROWS/SKIP_PIXELS` durante a chamada
   (`UnpackDefaults`). Se entrega o buffer do guest, **não** mexa neles.
3. **Nunca desligue um atributo para "salvar" um draw.** O shader passa a ler
   `(0,0,0,1)` e cada glifo vira uma cor chapada. O draw lê na GPU: passe o draw.
4. **Element buffer**: resolva por `glGetIntegerv(GL_ELEMENT_ARRAY_BUFFER_BINDING)`;
   bind dentro de VAO não passa pela tabela do container.
5. **Formato de storage** é sempre dimensionado (`GL_RGBA` → `GL_RGBA8`), com
   fallback para `glTexImage2D`.
6. **Contrato de erro**: devolva `errno`, `-1`, `nullptr` exatamente como o guest
   espera. Nunca deixe uma exceção C++ atravessar a fronteira.
7. **Structs de 32 vs 64 bits** diferem em tamanho e alinhamento; converta campo
   a campo e nunca `memcpy` de um layout para o outro.
8. **Toda entrada nova de HLE precisa de validação de faixa** antes de qualquer
   leitura, e de um contador/log de diagnóstico barato (não por frame).

## 6. Estilo de código

- C++20, sem exceções na fronteira, sem RTTI novo, sem `iostream`.
- Nomes: `snake_case` para funções e variáveis, `PascalCase` para tipos;
  membros de struct sem prefixo.
- Prefira `static const auto fn = Gl<...>("glFoo")` (resolvido uma vez) a
  `dlsym` por chamada.
- **Comentário explica a causa, não o sintoma.** Exemplo bom:
  "os parâmetros de unpack já foram aplicados na cópia; se ficarem setados, o
  driver aplica de novo e o atlas desloca uma linha".
- Nada de log por frame. Contadores agregados (`CountDraw`) e logs de primeira
  ocorrência são o padrão.
- Não reformate arquivo inteiro em um PR de correção: o diff precisa ser revisável.
- Kotlin/Java seguem o estilo existente em `mc128/app/src/main/java`.
- Markdown: uma frase por linha, links relativos, sem HTML além de `<div>`/`<img>`
  para layout.

## 7. Git e commits

**Sempre** commite trabalho verificado, em commits pequenos e temáticos.

- Formato: [Conventional Commits](https://www.conventionalcommits.org/pt-br/)
  — `feat:`, `fix:`, `perf:`, `docs:`, `ci:`, `build:`, `refactor:`, `test:`, `chore:`.
- Assunto no imperativo, ≤ 72 caracteres, em português (o repositório é PT-BR).
- Corpo explica **por que**, não o que o diff já mostra; cite o sintoma na tela
  quando for bug de render.
- Um assunto por commit. Não misture refactor com correção.
- **Não** adicione trailer de coautoria de IA nem "Generated with" — este projeto
  não usa atribuição automática em commits.
- Nunca commite: `build/`, `.gradle/`, `.cxx/`, APK, `.so`/`.a`, `minecraft.apk`,
  logs, `local.properties`, segredos.
- Branch: `main` é a linha publicada. Trabalhe em `feat/…`, `fix/…`, `perf/…`.
- `git push` para `main` só com pedido explícito do mantenedor.

Antes de commitar, rode o nível de verificação da seção 4 e inclua no corpo o que
foi executado. Se um passo não pôde rodar, diga isso no commit/PR — não invente.

## 8. Documentação é parte da entrega

| Mudou | Atualize |
|---|---|
| Comportamento visível | `CHANGELOG.md` (seção `Não publicado`) |
| Arquitetura, módulo, fluxo | `docs/ARCHITECTURE.md` |
| Números de FPS | `docs/PERFORMANCE.md` |
| Requisito de Android, ABI, alinhamento | `docs/COMPATIBILITY.md` |
| Bug de GLES e sua causa | `docs/GLES-NOTES.md` |
| Comando de build/instalação | `docs/BUILDING.md`, `scripts/` |
| Andamento do client (HUD, mods, hooks) | `docs/PLAN-LENIX-MAKO.md` |
| Regra nova para agentes | este arquivo |

Se você corrigiu o agente, **atualize o AGENTS.md** para a correção não se perder.

## 9. Nunca

- Distribuir, commitar ou hospedar o APK do jogo, assets da Mojang ou dumps.
- "Consertar" um teste, asserção ou validação de HLE enfraquecendo a checagem
  para o build passar. Corrija a causa.
- Declarar ganho de performance sem medição (mesma cena, mesmo aparelho).
- Mexer em `*/generated/*` sem rodar o gerador correspondente
  (`mc128/tools/gen_gles.py`) e commitar o resultado junto.
- Alterar `minSdk`, ABI ou alinhamento de 16 KB sem atualizar
  `docs/COMPATIBILITY.md` e o `CHANGELOG.md`.
- `git push --force`, `git reset --hard`, deletar branch ou reescrever histórico
  sem autorização explícita.
- Adicionar dependência nova de produção sem justificar no PR (tamanho, licença,
  alternativa já presente).
- Deixar `TODO` sem issue/descrição do porquê.

## 10. Sempre

- Antes de mudar algo grande, leia `docs/GLES-NOTES.md` e o módulo em volta.
- Prefira a menor mudança que corrige a causa; diga o que ficou de fora.
- Rode o build depois de editar C++ e o app depois de editar HLE.
- Para render: **screenshot** antes/depois; para performance: **dois números**.
- Deixe o repositório verde: build + APK + documentação coerente.
- Ao terminar, resuma: o que mudou, o que foi verificado e o que **não** foi.

## 11. Checklist de PR

- [ ] Um assunto, diff revisável, sem reformatação gratuita
- [ ] Build passa (`./scripts/build.sh`)
- [ ] Render verificado com screenshot, se aplicável
- [ ] FPS medido antes/depois, se aplicável
- [ ] `CHANGELOG.md` e docs afetados atualizados
- [ ] Sem binário do jogo, APK ou segredo no diff
- [ ] Mensagem de commit no formato Conventional Commits

## 12. Referências

Convenções usadas para escrever este arquivo:

- [agents.md](https://agents.md/) — formato aberto, sem esquema obrigatório
- [OpenAI Codex — custom instructions with AGENTS.md](https://developers.openai.com/codex/guides/agents-md)
- [GitHub Blog — lições de 2.500 AGENTS.md](https://github.blog/ai-and-ml/github-copilot/how-to-write-a-great-agents-md-lessons-from-over-2500-repositories)
- [Claude Code — memória e CLAUDE.md](https://docs.anthropic.com/en/docs/claude-code/memory)
- [Conventional Commits](https://www.conventionalcommits.org/pt-br/)
- [Keep a Changelog](https://keepachangelog.com/pt-BR/1.1.0/)
