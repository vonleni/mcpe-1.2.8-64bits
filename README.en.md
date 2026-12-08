<div align="center">

<img src="screenshots/menu.png" width="820" alt="Minecraft Pocket Edition 1.2.8 running on 64-bit-only Android with correct UI text">

# Minecraft PE 1.2.8 · arm64-v8a

**Runs Minecraft Pocket Edition 1.2.8.0 — an `armeabi-v7a`-only app — on 64-bit-only Android.**
No root, no second Android, no repackaging the game.

[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Android-12%2B%20%C2%B7%20arm64--v8a-3DDC84?logo=android&logoColor=white)](#requirements)
[![CPU](https://img.shields.io/badge/CPU-Dynarmic%20A32%20JIT-8A2BE2)](docs/ARCHITECTURE.md)
[![Status](https://img.shields.io/badge/status-playable-success)](#status)

[Português](README.md) · [Architecture](docs/ARCHITECTURE.md) · [Building](docs/BUILDING.md) · [Compatibility](docs/COMPATIBILITY.md) · [Performance](docs/PERFORMANCE.md) · [GLES notes](docs/GLES-NOTES.md) · [Discord](docs/DISCORD.md) · [Native render plan](docs/PLAN-NATIVE-RENDER.md)

</div>

---

## What this is

Minecraft PE 1.2.8.0 was built for 32-bit ARM only. On modern 64-bit-only phones
the APK refuses to install. This project runs that `libminecraftpe.so` **inside a
normal arm64 process**: a JIT (Dynarmic) executes the ARM32 code, a HLE layer
answers the bionic/framework calls with the 64-bit Android underneath, and
**GLES goes straight to the device GPU**.

Nothing is recompiled, nothing is patched, and the game stays a file you own.

| Menu | In-game |
|---|---|
| <img src="screenshots/menu.png" width="420"> | <img src="screenshots/in-game.png" width="420"> |

## Status

| Area | State |
|---|---|
| ELF32 loader, relocations, TLS, C++ EHABI | ✅ |
| 32-bit bionic (libc, pthread, dl, math) | ✅ |
| Activity / AssetManager / Looper / JNI bridge | ✅ |
| EGL + GLES 1.1 / 2.0 on the host GPU | ✅ |
| Full rendering: menu, dialogs, text, world, entities, HUD | ✅ |
| Input and sensors | ✅ |
| Audio (OpenSL ES) | 🟡 under evaluation |
| Multiplayer / Xbox Live / store | ❌ out of scope for now |

## How it works

```
guest (ARM32)  ──►  Dynarmic A32 JIT  ──►  HLE (bionic + Android framework)
                                              ├─ EGL/GLES → host GPU driver
                                              ├─ AssetManager / Activity / Looper
                                              └─ JNI bridge back into the app
```

The interesting part is the pointer boundary: guest addresses are 32-bit and are
**not** host pointers. Every texture, vertex array and struct is validated and
converted — see [docs/GLES-NOTES.md](docs/GLES-NOTES.md) for the traps this
project had to solve (including the double-applied unpack parameters that made
the whole UI text render as flat rectangles).

## Requirements

- Android 12+ (`minSdk 31`), `arm64-v8a`, 64-bit-only is exactly the target
- 16 KB page support (`targetSdk 36`, all native libs aligned to `0x4000`)
- Your own Minecraft PE **1.2.8.0** APK — **no game binary is distributed here**

## Build

```bash
git clone https://github.com/vonleni/mcpe-1.2.8-64bits.git
cd mcpe-1.2.8-64bits
./scripts/fetch-deps.sh
cp /path/to/minecraft-1.2.8.0.apk mc128/app/src/main/assets/minecraft.apk
./scripts/build.sh
```

Output: `mc128/app/build/outputs/apk/debug/app-debug.apk`
(`com.mojang.minecrlenix`). Full steps in [docs/BUILDING.md](docs/BUILDING.md).

Audio, LAN multiplayer, world import/export, mouse and keyboard all work; Xbox
Live is the one thing that does not. The in-game Lenix panel (HUD, frame limiter,
resolution, input, accent colour) is documented in
[docs/LENIX-CLIENT.md](docs/LENIX-CLIENT.md).

Project site: <https://vonleni.github.io/mcpe-1.2.8-64bits/> · Releases: <https://github.com/vonleni/mcpe-1.2.8-64bits/releases> · Discord: <https://dsc.gg/leni> and <https://discord.gg/Xg6X4vbtyk>.

## Performance

Measured under Waydroid x86_64 with Mesa/radeonsi at 1080p — i.e. with **double
translation** (NDK translation on top of Dynarmic):

| Scene | FPS |
|---|---|
| Main menu (capped at 60) | **60** |
| In-world, chunks loaded | **~44** |

On real arm64 hardware one translation layer disappears. Levers and measurements
are in [docs/PERFORMANCE.md](docs/PERFORMANCE.md).

## Credits

A working fork of [Armbat](https://github.com/dima-xd/armbat) (Apache-2.0) by
**dima-xd**, which provides the 32-bit APK container, the ELF32 loader, the A32
machine and the base HLE that this project extends, fixes and packages for
Minecraft PE 1.2.8. Full list in [NOTICE](NOTICE).

## Legal

This repository contains **no** Minecraft binary and **no** Mojang asset. You need
your own legally obtained `1.2.8.0` APK. "Minecraft" is a trademark of Mojang
Studios / Microsoft; this is an unaffiliated compatibility project.
