# mc128 — container (fork de trabalho do Armbat)

Este diretório é o container de 32 bits que executa o `libminecraftpe.so` do
Minecraft PE **1.2.8.0** em um processo arm64. Ele deriva do
[Armbat](https://github.com/dima-xd/armbat) (Apache-2.0, dima-xd); o README
original está preservado em [README.upstream.md](README.upstream.md) e a licença
em [LICENSE](LICENSE).

O que este fork muda em relação ao upstream:

| Arquivo | Mudança |
|---|---|
| `runtime/src/hle/guest_gles.cpp` | HLE de GLES para o renderer do 1.2.8: cópia de textura empacotada (unpack aplicado uma única vez), proibição de desligar atributos, element buffer resolvido pelo driver, `glTexStorage2D/3D` com formato dimensionado, versão de contexto ES 2.0 |
| `runtime/src/hle/guest_android.cpp` | ciclo de vida da Activity e EGL para o 1.2.8 |
| `app/` | package `com.mojang.minecraftpe64bits`, `versionName 1.2.8.0`, 16 KB de alinhamento, `minSdk 31` |

Documentação deste projeto: [../README.md](../README.md) e [../docs](../docs).

## Compilar

```bash
../scripts/fetch-deps.sh
../scripts/build.sh
```

O APK sai em `app/build/outputs/apk/debug/app-debug.apk`. O APK do jogo **não** é
distribuído: coloque o seu em `app/src/main/assets/minecraft.apk`.
