# Arquitetura

O objetivo é rodar um `libminecraftpe.so` **ARM 32 bits** dentro de um processo
**arm64** comum, sem VM, sem segundo Android e sem reintroduzir um ABI de 32 bits
no sistema. Três peças fazem isso:

1. um **loader ELF32** que mapeia e relocaliza as bibliotecas do guest;
2. uma **CPU** (Dynarmic, backend A32) que executa o código de 32 bits;
3. uma camada de **HLE** que atende as chamadas do guest com o Android de 64 bits.

```
Java/Kotlin (app)
   │  System.loadLibrary("armbat_jni")
   ▼
runtime/src/jni/armbat_container.cpp     ← lifecycle da Activity
   │
   ├─► runtime/src/loader/               ELF32: PT_LOAD, REL, INIT_ARRAY, TLS
   ├─► runtime/src/cpu/a32_machine.cpp   executa ARM32 (Dynarmic)
   │      └─ guest_arena.cpp             memória do guest vista pelo host
   ├─► runtime/src/hle/hle.cpp           tabela de símbolos → implementação
   │      ├─ guest_libc.cpp              libc/libm de 32 bits
   │      ├─ guest_pthread.cpp           threads do guest → pthreads do host
   │      ├─ guest_android.cpp           ANativeActivity, AssetManager, Looper
   │      ├─ guest_gles.cpp              EGL/GLES 1.1 + 2.0 → driver do host
   │      ├─ guest_opensles.cpp          áudio
   │      ├─ guest_input.cpp             toque/teclado/sensores
   │      ├─ guest_jni… (jni_bridge)     ponte JNI do guest
   │      └─ image_enhance.cpp, smaa    filtros de pós-processamento
   └─► runtime/src/bionic/               boot do sysroot de 32 bits
```

## O guest

- `armeabi-v7a`, ELF32 `ET_DYN`, com C++ exceptions (ARM EHABI) e TLS.
- Zero imports de `gl*`: **todo** o GLES chega por `eglGetProcAddress`. Por isso a
  camada de HLE precisa responder `eglGetProcAddress` com os ponteiros certos, e
  não basta exportar símbolos.
- Um único módulo grande (`libminecraftpe.so`, ~45 MB, ~69 mil funções
  exportadas). O carregamento é a parte mais cara do boot.

## Memória

O guest acredita em um espaço de 32 bits. O container reserva uma **arena** e
devolve endereços de guest que não são, necessariamente, endereços de host
válidos. Toda travessia de fronteira — argumento de syscall, ponteiro de textura,
array de vértices — passa por uma conversão explícita
(`HleCall::Mapped(address, length)`).

Essa é a regra que mais gera bugs e a que mais aparece em
[GLES-NOTES.md](GLES-NOTES.md): **nunca entregue um endereço de guest ao driver**.
Ou ele está mapeado e você entrega o ponteiro de host correspondente, ou você
copia para um buffer de host com o layout que o driver espera.

## Threads

Cada thread do guest é uma thread de host com uma `A32Machine` própria
(`pthread_create` do guest → `pthread_create` do host, com TLS do guest instalado).
O JIT é por thread; código já traduzido é compartilhado por bloco.

## Boot

1. `armbat_container` cria a Activity do host e prepara o sysroot.
2. `bionic_boot` inicializa o `linker` de 32 bits, `libc`, `libm`, `libdl`.
3. O loader mapeia `libminecraftpe.so` e suas dependências, aplica relocações e
   roda os `INIT_ARRAY`.
4. O JNI bridge entrega o `JavaVM`/`JNIEnv` de 64 bits ao guest, que passa a
   chamar de volta o app — é assim que o jogo fala com a Activity e com o
   AssetManager.
5. `JNI_OnLoad` → `ANativeActivity_onCreate` → loop de eventos e de render.

## HLE

As chamadas são resolvidas por uma tabela nome→implementação
(`runtime/src/hle/hle.cpp`), com stubs gerados onde o símbolo só precisa existir.
Cada implementação segue o mesmo contrato:

- valida os ponteiros de guest antes de usá-los;
- converte structs quando o layout de 32 e 64 bits difere;
- devolve os códigos de erro que o guest espera (`errno`, `-1`, `nullptr`);
- nunca deixa uma exceção C++ atravessar a fronteira.

## Limites conhecidos

- Um ABI só: `arm64-v8a`. Em x86_64 (Waydroid/emulador) há tradução dupla e o
  desempenho cai; veja [COMPATIBILITY.md](COMPATIBILITY.md).
- Sem aceleração de vídeo/áudio por hardware além do que o guest já faz.
- Xbox Live (login e serviços online) depende de serviços que o HLE não cobre;
  sockets, DNS e LAN são atendidos.
