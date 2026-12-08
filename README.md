<div align="center">

<img src="screenshots/menu.png" width="820" alt="Minecraft Pocket Edition 1.2.8 rodando em Android 64-bit, com a interface e o texto completos">

# Minecraft PE 1.2.8 · arm64-v8a

**Roda o Minecraft Pocket Edition 1.2.8.0 — que só existe como `armeabi-v7a` — em Androids 64-bit-only.**
Sem root, sem segundo Android, sem repack do jogo.

[![Licença](https://img.shields.io/badge/licen%C3%A7a-Apache--2.0-blue.svg)](LICENSE)
[![Plataforma](https://img.shields.io/badge/Android-12%2B%20%C2%B7%20arm64--v8a-3DDC84?logo=android&logoColor=white)](#requisitos)
[![JIT](https://img.shields.io/badge/CPU-Dynarmic%20A32%20JIT-8A2BE2)](docs/ARCHITECTURE.md)
[![GPU](https://img.shields.io/badge/GPU-GLES%20nativo%20no%20host-orange)](docs/ARCHITECTURE.md)
[![Status](https://img.shields.io/badge/status-jog%C3%A1vel-success)](#estado-atual)
[![Versão](https://img.shields.io/badge/vers%C3%A3o-0.2.0-informational)](CHANGELOG.md)
[![Site](https://img.shields.io/badge/site-vonleni.github.io-0A0B0C)](https://vonleni.github.io/mcpe-1.2.8-64bits/)
[![Discord](https://img.shields.io/badge/Discord-Leni%20Multiplayer-5865F2?logo=discord&logoColor=white)](https://dsc.gg/leni)

[Site](https://vonleni.github.io/mcpe-1.2.8-64bits/) · [English](README.en.md) · [Arquitetura](docs/ARCHITECTURE.md) · [Compilar](docs/BUILDING.md) · [Compatibilidade](docs/COMPATIBILITY.md) · [Performance](docs/PERFORMANCE.md) · [Notas de GLES](docs/GLES-NOTES.md) · [Discord](docs/DISCORD.md) · [Plano de render nativo](docs/PLAN-NATIVE-RENDER.md)

</div>

---

## Por que este projeto existe

O Minecraft PE 1.2.8.0 é a última versão que ainda cabe confortavelmente em aparelhos
antigos, e é a favorita de quem joga em celular fraco. O problema é que ela foi
compilada **apenas para `armeabi-v7a`** (ARM de 32 bits). Desde o Android 12, e de
forma cada vez mais comum nos aparelhos vendidos hoje, o sistema é **64-bit-only**:
o `armeabi-v7a` não existe mais, o APK se recusa a instalar e a Play Store diz que
o jogo não é compatível com o aparelho.

Este projeto dá um lugar para esse APK rodar. O `libminecraftpe.so` de 32 bits é
executado **no mesmo processo** do app, traduzido por um JIT (Dynarmic), com as
chamadas de sistema e de biblioteca atendidas por uma camada de emulação (HLE) —
e o **GLES vai direto para a GPU do aparelho**. Nada é recompilado, nada é patchado.

## Screenshots

| Menu principal | Dentro do mundo |
|---|---|
| <img src="screenshots/menu.png" width="420"> | <img src="screenshots/in-game.png" width="420"> |

Texto, atlas de glifos, panorama, blocos, água, nuvens, hotbar e controles
renderizados pelo driver do aparelho — nenhum pixel passa por software.

## Estado atual

| Área | Estado |
|---|---|
| Boot do `libminecraftpe.so` (ELF32, relocações, TLS, C++ EHABI) | ✅ |
| Bionic de 32 bits (libc, pthread, dl, matemática) | ✅ |
| Activity / AssetManager / Looper / JNI (o jogo acha que fala com o Android) | ✅ |
| EGL + GLES **1.1, 2.0 e 3.0** na GPU do host (contexto 3.0 por padrão) | ✅ |
| Render completo: menu, diálogos, texto, mundo, entidades, HUD | ✅ |
| Input: toque, **mouse e teclado**, controle e sensores | ✅ |
| Áudio (OpenSL ES) | ✅ |
| Multijogador local: LAN e servidores por endereço | ✅ |
| Armazenamento: importar e exportar mundos | ✅ |
| Xbox Live (login e serviços online) | ❌ |

Jogável do menu ao mundo, com som, teclado e mouse, e mundos indo e vindo pelo
armazenamento do aparelho. O único item que não funciona é o Xbox Live. O que
está no [roadmap](#roadmap) é o que vem depois.

## Como funciona, em um minuto

```
┌──────────────────────────── app (arm64-v8a) ────────────────────────────┐
│                                                                        │
│  Java/Kotlin ──► libarmbat_jni.so ──► container                         │
│                                        │                               │
│                                        ├─ loader ELF32  (libminecraftpe.so,
│                                        │   .so do sistema, TLS, REL)     │
│                                        ├─ CPU  Dynarmic A32 JIT          │
│                                        │   (ARM32 → ARM64, por bloco)    │
│                                        ├─ HLE  bionic + framework Android│
│                                        │   (libc, pthread, ANativeActivity,
│                                        │    AssetManager, Looper, JNI)   │
│                                        └─ GLES  EGL/GLES → driver do host
│                                            (a GPU desenha, não o JIT)   │
└────────────────────────────────────────────────────────────────────────┘
```

O guest acredita estar em um Android de 32 bits comum. Cada chamada de sistema é
traduzida para a equivalente no Android de 64 bits; cada ponteiro de guest é
convertido para um endereço de host válido antes de chegar ao driver. É nessa
fronteira — os ponteiros — que mora a maior parte da engenharia do projeto:
veja [docs/GLES-NOTES.md](docs/GLES-NOTES.md).

## Requisitos

- Android **12+** (`minSdk 31`), **arm64-v8a**, sem suporte a 32 bits — que é justamente o caso alvo
- Páginas de **16 KB** suportadas (`targetSdk 36`): todas as bibliotecas são alinhadas em `0x4000`
- O seu próprio APK do Minecraft PE **1.2.8.0** (`armeabi-v7a`). O repositório **não** distribui o jogo

## Compilar

```bash
git clone https://github.com/vonleni/mcpe-1.2.8-64bits.git
cd mcpe-1.2.8-64bits

./scripts/fetch-deps.sh        # dynarmic, boost, tracy, sysroot bionic (versões fixadas)
./scripts/build.sh             # NDK r29 + JDK 17 + SDK 36

# opcional: embutir o seu APK do jogo no build
cp /caminho/para/minecraft-1.2.8.0.apk mc128/app/src/main/assets/minecraft.apk
```

O APK sai em `mc128/app/build/outputs/apk/debug/app-debug.apk`
(package `com.mojang.minecrlenix`). Passo a passo completo, versões e
solução de problemas em [docs/BUILDING.md](docs/BUILDING.md).

## Instalar

```bash
./scripts/install.sh           # adb install + permissões + log de primeira execução
```

## Performance

Medido no aparelho de teste (arm64, tela de 144 Hz) pelo contador de swaps do
próprio container — dez mil leituras de sessões reais:

| Situação | FPS |
|---|---|
| Com o limite em 60 Hz | mediana **59,9** |
| Com o limite em 144 Hz | trechos sustentados de **143–145** |

A taxa segue o limite escolhido no painel, não uma parede do emulador: quem
decide é a tela. As quedas (20–50 FPS) aparecem nas transições de tela e no
carregamento de chunks, não em jogo contínuo.

O caminho quente é CPU, não GPU: cada frame passa pelo JIT antes de chegar ao
driver. As alavancas conhecidas — e o que já foi feito — estão em
[docs/PERFORMANCE.md](docs/PERFORMANCE.md); a revisão e o plano de otimização
(ANGLE sobre Vulkan, AOT das funções quentes, LOD, apresentação) em
[docs/PERFORMANCE-REVIEW.md](docs/PERFORMANCE-REVIEW.md) e
[docs/PLAN-PERFORMANCE.md](docs/PLAN-PERFORMANCE.md).

## Compatibilidade

- Único ABI: `arm64-v8a`; `minSdk 31`, `targetSdk 36`
- Todas as `.so` com alinhamento de **16 KB** (exigência do Android 15+)
- `useLegacyPackaging=false` (bibliotecas extraídas do APK só uma vez)
- Testado em Android 13 x86_64 via Waydroid (tradução dupla) e no alvo arm64

Detalhes e limitações por versão em [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md).

## Estrutura do repositório

```
mcpe-1.2.8-64bits/
├── mc128/                  # container (Armbat) com o nosso trabalho de HLE
│   ├── app/                # app Android, JNI, empacotamento
│   ├── runtime/            # o coração: loader ELF32, CPU, HLE, bionic
│   │   └── src/
│   │       ├── cpu/        # máquina A32 (Dynarmic) e arena de memória
│   │       ├── loader/     # ELF32, relocações, TLS
│   │       ├── hle/        # bionic, framework, EGL/GLES, OpenSL, input
│   │       ├── jni/        # ponte JNI do guest
│   │       ├── heap/       # alocador do guest
│   │       └── bionic/     # boot do sysroot de 32 bits
│   ├── runtime/guest/      # stubs de guest (boot, attach, props, net)
│   └── third_party/        # dependências (git submodule / scripts/fetch-deps.sh)
├── docs/                   # arquitetura, build, compatibilidade, performance, GLES
├── scripts/                # fetch-deps, build, install
├── site/                   # site do projeto (GitHub Pages, sem build)
├── screenshots/
└── .github/                # CI (Pages, changelog no Discord) e templates
```

## Lenix Client

O painel que abre dentro do jogo, sem permissão de sobreposição: HUD de FPS,
tempo de quadro, RAM e bateria; limite de FPS, vsync e prioridade; tela cheia e
resolução; toque sem buffer, teclado, mouse e controle; cor de destaque; e a aba
Sobre com os links do projeto. Detalhes em
[docs/LENIX-CLIENT.md](docs/LENIX-CLIENT.md).

## Comunidade

- **Discord do Leni Multiplayer** (o app da Play Store): <https://dsc.gg/leni>
- **Discord de desenvolvimento**, onde os projetos ficam: <https://discord.gg/Xg6X4vbtyk>
- **Site do projeto**: <https://vonleni.github.io/mcpe-1.2.8-64bits/>
- **Builds**: <https://github.com/vonleni/mcpe-1.2.8-64bits/releases>

Os mesmos links estão no painel do cliente, na aba **Sobre**.

## Créditos

Este projeto é um **fork de trabalho** do [Armbat](https://github.com/dima-xd/armbat)
(Apache-2.0), de **dima-xd**, que fornece o container de APKs de 32 bits, o loader
ELF32, a máquina A32 e toda a camada de HLE que aqui foi estendida, corrigida e
empacotada para o Minecraft PE 1.2.8.

| Projeto | Papel | Licença |
|---|---|---|
| [Armbat](https://github.com/dima-xd/armbat) | container, loader, CPU, HLE base | Apache-2.0 |
| [Dynarmic](https://github.com/dima-xd/dynarmic) | JIT ARM32 → ARM64 (backend A32) | 0BSD |
| [bionic-sysroot](https://github.com/dima-xd/bionic-sysroot) | linker/libc de 32 bits do guest | Apache-2.0 |
| [mcpe-arm64 / ZettaBridge](https://github.com/yxrxtskxy/mcpe-arm64) | referência de tradução em processo e de metas de performance | ver repositório |
| [ext-boost](https://github.com/Vita3K/ext-boost) | Boost headers | BSL-1.0 |
| [Tracy](https://github.com/wolfpld/tracy) | profiling | BSD-3-Clause |
| Mesa / radeonsi | driver GLES do host usado nos testes | MIT |

A lista completa, arquivo por arquivo, está em [NOTICE](NOTICE).

## Aviso legal

Este repositório **não contém** o Minecraft, nem qualquer binário da Mojang.
O APK do jogo não é distribuído, não é versionado e não é hospedado aqui: para
usar o projeto você precisa do seu próprio APK `1.2.8.0`, obtido legalmente.
"Minecraft" é marca da Mojang Studios / Microsoft; este é um projeto de
engenharia de compatibilidade, sem qualquer vínculo com elas.

## Roadmap

- [x] Boot completo do `libminecraftpe.so` em arm64
- [x] Interface e texto corretos (atlas de glifos, unpack de texturas)
- [x] Mundo renderizado com a GPU do host
- [x] Áudio OpenSL ES
- [x] Importar/exportar mundos pelo armazenamento do aparelho
- [x] Multijogador local (LAN e servidores por endereço)
- [x] Mouse e teclado com o jogo em modo de ponteiro
- [ ] Xbox Live (login e serviços online)
- [ ] Prioridade da thread de render e escalonamento de threads do JIT
- [ ] Build x86_64 do ZettaBridge para rodar em Waydroid/emulador sem tradução dupla
- [ ] Reduzir `minSdk` para 26 após auditar as APIs usadas

Contribuições são bem-vindas — leia [CONTRIBUTING.md](CONTRIBUTING.md) antes de abrir um PR.
