# Compilando

## Requisitos

| Ferramenta | Versão usada |
|---|---|
| Android NDK | **r29** (`$HOME/android-ndk-r29`) |
| JDK | **17** |
| Android SDK | plataforma **36**, build-tools 36 |
| CMake / Ninja | os que vêm no NDK |
| Gradle | wrapper incluído (`8.11.1`) |

O `minSdk` é 31 e o único ABI é `arm64-v8a`.

## 1. Dependências

As dependências não vivem neste repositório (são grandes e têm licença própria).
O script fixa as fontes:

```bash
./scripts/fetch-deps.sh
```

Ele clona, dentro de `mc128/`:

| Caminho | Origem |
|---|---|
| `third_party/dynarmic` | `dima-xd/dynarmic` (fork com backend A32) |
| `third_party/boost` | `Vita3K/ext-boost` |
| `third_party/tracy` | `wolfpld/tracy` |
| `runtime/sysroot` | `dima-xd/bionic-sysroot` (linker/libc de 32 bits) |

Variáveis úteis: `ANDROID_NDK_HOME` (caminho do NDK) e `DEPS_REF` (branch/tag).

## 2. O APK do jogo

Por questões legais o APK do Minecraft **não** é distribuído. Coloque o seu em:

```bash
mc128/app/src/main/assets/minecraft.apk
```

O build empacota esse arquivo como asset e o carrega em tempo de execução. Sem
ele o app compila, mas não tem o que executar.

## 3. Build

```bash
./scripts/build.sh
# equivalente a:
#   cd mc128
#   ANDROID_HOME=$HOME/Android/Sdk ./gradlew :app:assembleDebug --console=plain
```

Saída:

```
mc128/app/build/outputs/apk/debug/app-debug.apk
package: com.mojang.minecraftpe64bits
versionName: 1.2.8.0
```

## 4. Instalar

```bash
./scripts/install.sh
```

O script instala com `-r -t`, liga o log do container e abre o app.

## Problemas comuns

| Sintoma | Causa / solução |
|---|---|
| `Permission denied` ao ler o APK gerado | o arquivo saiu como `root`; `sudo chmod 644 app-debug.apk` |
| `UnsatisfiedLinkError ... is for EM_AARCH64` | você tentou rodar o APK arm64 em um Android x86_64 (veja [COMPATIBILITY.md](COMPATIBILITY.md)) |
| Build falha em `configureCMakeDebug` | NDK errado: exporte `ANDROID_NDK_HOME` e apague `mc128/app/.cxx` |
| `OutOfMemory` no Gradle | `org.gradle.jvmargs=-Xmx4g` em `mc128/gradle.properties` |
| Dependência faltando (`fmt`, `mcl`, `boost`) | rode `./scripts/fetch-deps.sh` de novo; são submódulos de terceiros |

## Sem CI de build

O build nativo leva minutos e depende de NDK, CMake e quatro dependências
grandes; ele roda na máquina de quem desenvolve (`./scripts/build.sh`), não no
GitHub Actions. O único workflow do repositório publica o changelog no Discord
([DISCORD.md](DISCORD.md)).
