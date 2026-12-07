# Compatibilidade

## Alvo

| Item | Valor |
|---|---|
| ABI | `arm64-v8a` (somente) |
| `minSdk` | 31 (Android 12) |
| `targetSdk` / `compileSdk` | 36 |
| Páginas de 16 KB | ✅ todas as `.so` alinhadas em `0x4000` |
| `useLegacyPackaging` | `false` |
| GLES | contexto **3.0**; `debug.armbat.gles3=0` volta para 2.0 |
| Package | `com.mojang.minecraftpe64bits` |
| Jogo alvo | Minecraft PE **1.2.8.0**, `armeabi-v7a` |

## Por que Android 12+

O problema que o projeto resolve — aparelhos **64-bit-only** — aparece de forma
ampla a partir do Android 12. O `minSdk 31` evita prometer suporte a APIs que o
sysroot de 32 bits ainda não exercita. Reduzir para 26 é possível e está no
roadmap; exige auditar `AssetManager`, `Looper` e as APIs de input usadas pelo HLE.

## Páginas de 16 KB (Android 15+)

Todas as bibliotecas nativas são ligadas com alinhamento de `0x4000` nos segmentos
`PT_LOAD`. Sem isso, o Android 15 em aparelhos com páginas de 16 KB nem carrega o
app. Verificação rápida:

```bash
unzip -o app-debug.apk 'lib/*' -d /tmp/apk
readelf -lW /tmp/apk/lib/arm64-v8a/*.so | grep LOAD   # Align deve ser 0x4000
```

## x86_64 (Waydroid, emuladores)

O APK é arm64 e **não** roda em um Android x86_64: o ART recusa a biblioteca com
`is for EM_AARCH64 (183) instead of EM_X86_64 (62)`.

No Waydroid x86_64 existe um caminho de desenvolvimento: o app arm64 é traduzido
pelo `libndk_translation` do sistema e, dentro dele, o Dynarmic traduz o guest
ARM32 — **tradução dupla**. Funciona (foi assim que o projeto foi validado), mas
custa FPS. A solução definitiva é compilar o núcleo para x86_64
(ver [PERFORMANCE.md](PERFORMANCE.md#x86_64-e-waydroid)).

## Matriz observada

| Ambiente | Boot | Menu | Mundo | Observação |
|---|---|---|---|---|
| Android 13 x86_64 · Waydroid · Mesa radeonsi | ✅ | ✅ 60 fps | ✅ ~44 fps | tradução dupla, validação de desenvolvimento |
| Android arm64 com páginas de 16 KB | esperado ✅ | — | — | alvo de produção; sem regressão conhecida |

## O que ainda não funciona

- **Áudio**: OpenSL ES em avaliação; pode falhar ao abrir o dispositivo.
- **Multijogador / Xbox Live / loja**: dependem de serviços e bibliotecas fora do HLE.
- **Importar/exportar mundos** pelo seletor do sistema: em avaliação.

## Reportando um problema de compatibilidade

Inclua aparelho, versão do Android, `ro.product.cpu.abilist`, driver GLES
(`dumpsys SurfaceFlinger | grep GLES`) e o log:

```bash
adb logcat -s Armbat
adb shell cat /sdcard/armbat/logs/current.log
```
