#include "armbat/game_capture.h"

#include <cmath>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <unordered_map>

#include <sys/mman.h>

#include "armbat/game_hooks.h"
#include "armbat/guest_arena.h"
#include "armbat/log.h"

namespace armbat {
namespace {

constexpr std::uint32_t kUnknown = 0xFFFFFFFFu;
constexpr std::uint32_t kPage = 0x1000u;
constexpr std::uint32_t kBlockStart = 0x40u;
// No stub de captura os oito bytes deslocados começam aqui (+8 = depois de
// push/ldr/str/pop).

struct Entry {
    bool thumb = false;
    bool probe = false;
    std::uint32_t target = 0;
    std::uint32_t stub = 0;
    std::uint32_t this_cell = 0;
    std::uint32_t value_cell = 0;
    // Os oito bytes do alvo, como duas palavras -- serve para Thumb (quatro
    // meios-words) e para ARM (duas instruções).
    std::uint32_t original[2] = {0, 0};
};

std::mutex g_lock;
GuestArena* g_arena = nullptr;
void* g_image = nullptr;
std::unordered_map<std::string, Entry> g_entries;

bool IsWide32(std::uint32_t halfword) {
    const std::uint32_t top = halfword & 0xF800u;
    return top == 0xE800u || top == 0xF000u || top == 0xF800u;
}


// Instrução Thumb de 16 bits que lê o PC: copiada para outro endereço, ela lê o
// endereço errado e a função começa com um valor que não existe.
bool ThumbReliesOnPc(std::uint32_t halfword) {
    const std::uint32_t top = halfword & 0xF800u;
    if (top == 0x4800u) return true;  // ldr rX, [pc, #]
    if (top == 0xA000u) return true;  // adr
    if (top == 0xE000u) return true;  // b
    if ((halfword & 0xF000u) == 0xD000u) return true;  // b condicional
    if ((halfword & 0xF500u) == 0xB100u) return true;   // cbz/cbnz
    return false;
}

bool ArmReliesOnPc(std::uint32_t word) {
    if ((word & 0x0E000000u) == 0x0A000000u) return true;
    if ((word & 0x0C000000u) == 0x04000000u && ((word >> 16) & 0xFu) == 0xFu) return true;
    if ((word & 0x0C000000u) == 0x00000000u &&
        (((word >> 16) & 0xFu) == 0xFu || ((word >> 12) & 0xFu) == 0xFu)) {
        return true;
    }
    return false;
}

// `b.w` do Thumb-2: 11110 S imm10 / 10 J1 1 J2 imm11.

void WriteWords(std::byte* base, std::uint32_t address, const std::uint32_t* words,
                std::size_t count) {
    auto* target = reinterpret_cast<std::uint32_t*>(base + address);
    for (std::size_t index = 0; index < count; ++index) {
        target[index] = words[index];
    }
}

// O segmento de código da imagem é mapeado somente-leitura: escrever direto nele
// é SEGV_ACCERR (era o crash em `alvo+4`). A página é aberta para escrita,
// recebe o patch, tem o cache de instrução derrubado e volta a RX -- o ciclo que
// um hook de verdade faz.
bool WriteCode(void* image, std::uint32_t target, const std::uint32_t* words,
               std::size_t count) {
    auto* base = static_cast<std::byte*>(image);
    auto* address = reinterpret_cast<void*>(base + target);
    const std::uintptr_t page = reinterpret_cast<std::uintptr_t>(address) & ~(kPage - 1ull);
    const std::uintptr_t end = (reinterpret_cast<std::uintptr_t>(address) + count * 4 + kPage - 1) &
                               ~(kPage - 1ull);
    // RWX numa tacada: entre um mprotect(RW) e um mprotect(RX) a página fica
    // sem execução, e a thread do jogo pode estar executando código dela.
    if (mprotect(reinterpret_cast<void*>(page), end - page,
                 PROT_READ | PROT_WRITE | PROT_EXEC) == 0) {
        WriteWords(base, target, words, count);
        __builtin___clear_cache(reinterpret_cast<char*>(address),
                                reinterpret_cast<char*>(address) + count * 4);
        return true;
    }
    if (mprotect(reinterpret_cast<void*>(page), end - page, PROT_READ | PROT_WRITE) != 0) {
        return false;
    }
    WriteWords(base, target, words, count);
    __builtin___clear_cache(reinterpret_cast<char*>(address),
                            reinterpret_cast<char*>(address) + count * 4);
    mprotect(reinterpret_cast<void*>(page), end - page, PROT_READ | PROT_EXEC);
    return true;
}

// O salto do patch é de 32 bits (`ldr.w pc, [pc, #0]` com o endereço literal),
// então o stub pode morar longe do alvo -- e precisa: o alvo está dentro dos
// 45 MB da libminecraftpe.so e não existe página livre a 16 MB dele.
//
// A página só precisa ser legível: quem executa é o JIT, que lê os bytes do
// guest e traduz. RX é o que o mapeamento de código do guest espera; RW é o que
// as células precisam para o `str` do stub.
// Dump da linha de /proc/self/maps que cobre o endereço: sem isso eu fico
// adivinhando qual página é `r--p` quando o guest cai.
void LogPerms(const char* what, void* address) {
    FILE* maps = std::fopen("/proc/self/maps", "re");
    if (maps == nullptr) {
        return;
    }
    const auto needle = reinterpret_cast<std::uintptr_t>(address);
    char line[512];
    while (std::fgets(line, sizeof line, maps) != nullptr) {
        unsigned long lo = 0;
        unsigned long hi = 0;
        if (std::sscanf(line, "%lx-%lx", &lo, &hi) != 2) {
            continue;
        }
        if (needle >= lo && needle < hi) {
            std::string text(line);
            while (!text.empty() && (text.back() == '\n' || text.back() == ' ')) {
                text.pop_back();
            }
            ARMBAT_LOG_INFO("Armbat", "%s %p -> %s", what, address, text.c_str());
            break;
        }
    }
    std::fclose(maps);
}

bool ReservePages(GuestArena& arena, std::uint32_t* code, std::uint32_t* cells) {
    for (std::uint32_t at = 0xE0000000u; at >= 0x80000000u; at -= 0x10000u) {
        if (arena.IsCommitted(at, kPage * 2)) {
            continue;
        }
        if (!arena.Map(at, kPage * 2)) {
            continue;
        }
        // W|X junto: o stub é escrito e lido (pelo JIT) na mesma página. Pedir
        // só R|X deixava a página `r--p` e o guest morria ao buscar o stub.
        if (!arena.Protect(at, kPage, PROT_READ | PROT_WRITE | PROT_EXEC)) {
            arena.Unmap(at, kPage * 2);
            continue;
        }
        std::memset(arena.Base() + at + kPage, 0xFF, kPage);
        LogPerms("code", arena.Base() + at);
        LogPerms("cells", arena.Base() + at + kPage);
        *code = at;
        *cells = at + kPage;
        return true;
    }
    return false;
}

// Os oito bytes do patch têm de ser comandos inteiros. Devolve 1 quando dá, com
// o motivo escrito quando não dá: prólogo PC-relativo, comando de 32 bits que
// terminaria no meio, ou tamanho que não fecha em oito.
// PC-relativos de 32 bits: `ldr.w Rt,[pc,#imm]` e `adr/add` com Rn=PC.
bool WideReliesOnPc(std::uint32_t wide) {
    const std::uint32_t top = wide >> 16;
    // Qualquer load/store de 32 bits com base no PC (Rn = 1111).
    if ((top & 0xF800u) == 0xF800u && (top & 0x000Fu) == 0x000Fu) {
        return true;
    }
    if ((top & 0xF800u) == 0xF000u && (wide & 0xC000u) != 0u) {
        return true;  // b.w (10) / bl (11): destino relativo ao endereço
    }
    return (top & 0xFFF0u) == 0xE8D0u ||  // tbb/tbh
           ((top & 0xFB00u) == 0xF200u && (top & 0x000Fu) == 0x000Fu);
}

bool ThumbPatchable(const std::uint16_t* code, const char** reason) {
    // O stub copia os oito bytes verbatim, então o prólogo pode ser de qualquer
    // tamanho -- `push`, `push.w`, `vpush`, o que for -- desde que cada byte seja
    // comando inteiro e nenhum leia o PC: o stub mora em outro endereço e um
    // literal relativo apontaria para o lugar errado. Um `ldr rX,[pc,#imm]` de
    // 16 bits é tolerado: ele só carrega um valor que o corpo a partir de +8
    // reescreve antes de usar.
    std::size_t at = 0;
    while (at < 4) {
        if (ThumbReliesOnPc(code[at])) {
            *reason = "prólogo Thumb tem desvio e não pode ser copiado";
            return false;
        }
        if (IsWide32(code[at])) {
            if (at + 1 >= 4) {
                *reason = "comando de 32 bits cruzaria o limite do patch";
                return false;
            }
            if (WideReliesOnPc((std::uint32_t{code[at]} << 16) | code[at + 1])) {
                *reason = "prólogo Thumb de 32 bits lê o PC";
                return false;
            }
            at += 2;
            continue;
        }
        at += 1;
    }
    return true;
}

// --- Stub Thumb-2 com relocação ---------------------------------------------
//
// O desvio copia os oito bytes do prólogo, mas `ldr rX,[pc,#imm]` e `adr` leem
// um endereço relativo a onde estão: copiados para o stub eles carregam lixo, e
// esse lixo termina em salto -- era o `instruction fetch from unmapped guest
// address 0xe003b658`. Aqui esses comandos são reescritos como `movw`/`movt` do
// valor absoluto que o original carregaria; o resto é copiado como está.
struct StubBuilder {
    std::byte* image = nullptr;
    std::uint32_t stub = 0;
    std::uint16_t code[128] = {};
    std::size_t size = 0;
    std::uint32_t slot[8] = {};
    std::uint32_t value[8] = {};
    std::size_t slots = 0;

    void Start(std::byte* arena, std::uint32_t address) {
        image = arena;
        stub = address;
        size = 0;
        slots = 0;
    }

    std::uint32_t Address() const { return stub + static_cast<std::uint32_t>(size * 2); }

    void Emit(std::uint32_t halfword) { code[size++] = static_cast<std::uint16_t>(halfword); }

    // `ldr r1,[pc,#imm]` com o literal no pool do fim do stub.
    void EmitLdrR1(std::uint32_t literal) {
        slot[slots] = static_cast<std::uint32_t>(size);
        value[slots] = literal;
        ++slots;
        Emit(0x4900u);
    }

    void EmitMovwMovt(unsigned reg, std::uint32_t word) {
        const std::uint32_t low = word & 0xFFFFu;
        const std::uint32_t high = word >> 16;
        Emit(0xF240u | (((low >> 11) & 1u) << 10) | ((low >> 12) & 0xFu));
        Emit((((low >> 8) & 7u) << 12) | ((reg & 15u) << 8) | (low & 0xFFu));
        Emit(0xF2C0u | (((high >> 11) & 1u) << 10) | ((high >> 12) & 0xFu));
        Emit((((high >> 8) & 7u) << 12) | ((reg & 15u) << 8) | (high & 0xFFu));
    }

    void EmitAbsoluteJump(std::uint32_t destination) {
        if ((Address() & 3u) != 0u) {
            Emit(0xBF00u);
        }
        Emit(0xF8DFu);
        Emit(0xF000u);
        Emit(destination & 0xFFFFu);
        Emit(destination >> 16);
    }

    void Relocate(std::uint32_t instruction, std::uint16_t first, std::uint16_t second) {
        const auto word_at = [this](std::uint32_t address) {
            std::uint32_t word = 0;
            std::memcpy(&word, image + address, sizeof word);
            return word;
        };
        if ((first & 0xF800u) == 0x4800u) {  // ldr Rt,[pc,#imm8]
            const std::uint32_t base = (instruction + 4u) & ~3u;
            EmitMovwMovt((first >> 8) & 7u, word_at(base + (first & 0xFFu) * 4u));
            return;
        }
        if (first == 0xF8DFu) {  // ldr.w Rt,[pc,#imm12]
            const std::uint32_t base = (instruction + 4u) & ~3u;
            EmitMovwMovt((second >> 12) & 0xFu, word_at(base + (second & 0xFFFu)));
            return;
        }
        if ((first & 0xF800u) == 0xA000u) {  // adr Rd, pc+#imm8
            const std::uint32_t base = (instruction + 4u) & ~3u;
            EmitMovwMovt(first & 7u, base + (first & 0xFFu) * 4u);
            return;
        }
        Emit(first);
        if (second != 0xFFFFu) {
            Emit(second);
        }
    }

    void Finish() {
        while ((Address() & 3u) != 0u) {
            Emit(0xBF00u);
        }
        for (std::size_t index = 0; index < slots; ++index) {
            const std::uint32_t literal = Address();
            Emit(value[index] & 0xFFFFu);
            Emit(value[index] >> 16);
            const std::uint32_t instruction = stub + slot[index] * 2u;
            const std::uint32_t base = (instruction + 4u) & ~3u;
            const std::uint32_t imm = (literal - base) / 4u;
            code[slot[index]] = static_cast<std::uint16_t>(0x4900u | (imm & 0xFFu));
        }
        auto* out = reinterpret_cast<std::uint16_t*>(image + stub);
        for (std::size_t index = 0; index < size; ++index) {
            out[index] = code[index];
        }
        __builtin___clear_cache(reinterpret_cast<char*>(image + stub),
                                reinterpret_cast<char*>(image + stub) + size * 2);
    }
};

// Copia os oito bytes do prólogo para o stub, relocando o que depende do PC.
void RelocateBody(StubBuilder& builder, const std::uint32_t* packed, std::uint32_t original) {
    const std::uint16_t halfwords[4] = {
        static_cast<std::uint16_t>(packed[0] & 0xFFFFu),
        static_cast<std::uint16_t>(packed[0] >> 16),
        static_cast<std::uint16_t>(packed[1] & 0xFFFFu),
        static_cast<std::uint16_t>(packed[1] >> 16),
    };
    std::size_t at = 0;
    while (at < 4) {
        const std::uint32_t address = original + static_cast<std::uint32_t>(at * 2);
        if (IsWide32(halfwords[at])) {
            builder.Relocate(address, halfwords[at], halfwords[at + 1]);
            at += 2;
        } else {
            builder.Relocate(address, halfwords[at], 0xFFFFu);
            at += 1;
        }
    }
}

// Bloco de captura: guarda r0 (`this`) e devolve o controle ao oitavo byte.
void BuildThumbCapture(std::byte* arena, std::uint32_t stub, std::uint32_t cell,
                       const std::uint32_t* original_halfwords, std::uint32_t target) {
    StubBuilder builder;
    builder.Start(arena, stub);
    // Dez palavras = 40 bytes: múltiplo de 8, então o alinhamento que o jogo
    // espera na pilha continua valendo dentro do stub e no prólogo reexecutado.
    builder.Emit(0xB5FFu);      // push {r0-r7, r12, lr}
    builder.EmitLdrR1(cell);    // ldr r1, [pc, #…]
    builder.Emit(0x6008u);      // str r0, [r1]
    // O pop tem de desfazer o push inteiro (`pop {r0-r3, lr}`): com
    // `pop {r0-r3}` sobravam quatro bytes na pilha a cada tick e o lr do
    // chamador era perdido.
    builder.Emit(0xBDFFu);      // pop {r0-r7, r12, lr}
    RelocateBody(builder, original_halfwords, target);
    builder.EmitAbsoluteJump(target + 8);
    builder.Finish();
}

// Bloco de sonda: guarda o `this`, chama a função do jogo com ele e guarda o
// retorno (s0 para float, r0 para int) -- tudo na thread do jogo.
void BuildThumbProbe(std::byte* arena, std::uint32_t stub, std::uint32_t this_cell,
                     std::uint32_t function, std::uint32_t value_cell,
                     const std::uint32_t* original_halfwords, std::uint32_t target,
                     std::uint32_t back, bool float_result) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.Emit(0xB5FFu);      // push {r0-r7, r12, lr}: 40 bytes
    builder.EmitLdrR1(this_cell);
    builder.Emit(0x6008u);      // str r0, [r1]
    builder.EmitLdrR1(function);
    builder.Emit(0x4788u);      // blx r1
    builder.EmitLdrR1(value_cell);
    if (float_result) {
        builder.Emit(0xED81u);  // vstr s0, [r1]
        builder.Emit(0x0A00u);
    } else {
        builder.Emit(0x6008u);  // str r0, [r1]
    }
    // O `blx` acima deixou lr apontando para dentro do stub. Se lr não voltar ao
    // valor do chamador antes de reexecutar o prólogo, o `push {…, lr}` do jogo
    // grava um retorno falso e o `pop {…, pc}` da função salta para lixo -- era
    // o `instruction fetch from unmapped guest address 0xe003b658`.
    builder.Emit(0xBDFFu);      // pop {r0-r7, r12, lr}
    RelocateBody(builder, original_halfwords, target);
    builder.EmitAbsoluteJump(back);
    builder.Finish();
}

bool PatchThumbJump(std::byte* image, std::uint32_t target, std::uint32_t stub) {
    // ldr.w pc, [pc, #0] lê o literal em alvo+4, que é onde o PC aponta quando o
    // alvo está alinhado em 4 bytes.
    if ((target & 3u) != 0) {
        return false;
    }
    // Meios-words na ordem que o processador busca: F000 F8DF = ldr.w pc,[pc,#0].
    // Escrito como 0xF8DFF000 o little-endian entrega F000 F8DF e o alvo vira
    // um b.w para lugar nenhum -- foi o que derrubou o jogo em stub+0xa.
    const std::uint32_t patch[2] = {0xF000F8DFu, stub};
    return WriteCode(image, target, patch, 2);
}

bool RestoreTarget(const Entry& entry) {
    if (g_image == nullptr) {
        return false;
    }
    return WriteCode(g_image, entry.target, entry.original, 2);
}

}  // namespace

bool PrepareGameCaptures(GuestArena& arena) {
    std::lock_guard<std::mutex> lock(g_lock);
    g_arena = &arena;
    return true;
}

GameCaptureResult InstallGameCapture(GuestArena& arena, void* image_base,
                                     std::uint32_t target, const std::string& name) {
    GameCaptureResult result;
    if (image_base == nullptr || target == 0) {
        result.reason = "símbolo ausente do mapa";
        return result;
    }
    const bool thumb = (target & 1u) != 0;
    const std::uint32_t at = target & ~1u;

    std::lock_guard<std::mutex> lock(g_lock);
    const auto existing = g_entries.find(name);
    if (existing != g_entries.end()) {
        result.ok = true;
        result.stub = existing->second.stub;
        result.cell = existing->second.this_cell;
        result.reason = "já instalado";
        return result;
    }

    auto* base = static_cast<std::byte*>(image_base);
    std::uint32_t code = 0;
    std::uint32_t cells = 0;
    Entry entry;
    entry.thumb = thumb;
    entry.target = at;

    if (thumb) {
        const auto* halfwords = reinterpret_cast<const std::uint16_t*>(base + at);
        const char* why = "";
        if (!ThumbPatchable(halfwords, &why)) {
            result.reason = why;
            return result;
        }
        const std::uint32_t originals[4] = {halfwords[0], halfwords[1], halfwords[2], halfwords[3]};
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells;
        entry.original[0] = originals[0] | (originals[1] << 16);
        entry.original[1] = originals[2] | (originals[3] << 16);
        BuildThumbCapture(arena.Base(), entry.stub, entry.this_cell, originals, at);
        if (!PatchThumbJump(base, at, entry.stub)) {
            result.reason = "alvo Thumb não alinhado em 4 bytes (literal do salto)";
            return result;
        }
        result.displaced[0] = originals[0];
        result.displaced[1] = originals[1];
    } else {
        auto* words = reinterpret_cast<const std::uint32_t*>(base + at);
        const std::uint32_t first = words[0];
        const std::uint32_t second = words[1];
        if (ArmReliesOnPc(first) || ArmReliesOnPc(second)) {
            result.reason = "prólogo ARM lê o PC e não pode ser copiado";
            return result;
        }
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells;
        entry.original[0] = first;
        entry.original[1] = second;
        const std::int32_t back = static_cast<std::int32_t>(at + 8) -
                                  static_cast<std::int32_t>(entry.stub + 32);
        const std::uint32_t stub_words[9] = {
            0xE92D400Fu, 0xE59F1014u, 0xE5810000u, 0xE8BD400Fu,
            first, second,
            0xEA000000u | (static_cast<std::uint32_t>(back >> 2) & 0x00FFFFFFu),
            0xE1A00000u, entry.this_cell,
        };
        WriteWords(arena.Base(), entry.stub, stub_words, 9);
        __builtin___clear_cache(reinterpret_cast<char*>(arena.Base() + entry.stub),
                                reinterpret_cast<char*>(arena.Base() + entry.stub) + 36);
        const std::uint32_t patch[2] = {0xE51FF004u, entry.stub};
        if (!WriteCode(base, at, patch, 2)) {
            result.reason = "página do alvo não aceita escrita";
            return result;
        }
        result.displaced[0] = first;
        result.displaced[1] = second;
    }

    g_arena = &arena;
    g_image = image_base;
    g_entries[name] = entry;
    result.ok = true;
    result.stub = entry.stub;
    result.cell = entry.this_cell;
    ARMBAT_LOG_INFO("Armbat", "capture: %s alvo 0x%08x%s stub 0x%08x célula 0x%08x",
                    name.c_str(), at, thumb ? " (thumb)" : "", entry.stub, entry.this_cell);
    return result;
}

GameProbeResult InstallValueProbe(GuestArena& arena, void* image_base,
                                  std::uint32_t tick_target, std::uint32_t function_target,
                                  const std::string& name, bool float_result) {
    GameProbeResult result;
    if (image_base == nullptr || tick_target == 0 || function_target == 0) {
        result.reason = "símbolo ausente do mapa";
        return result;
    }
    const bool thumb = (tick_target & 1u) != 0;
    const std::uint32_t at = tick_target & ~1u;
    const std::uint32_t function = function_target & ~1u;

    std::lock_guard<std::mutex> lock(g_lock);
    const auto existing = g_entries.find(name);
    if (existing != g_entries.end()) {
        result.ok = true;
        result.stub = existing->second.stub;
        result.this_cell = existing->second.this_cell;
        result.value_cell = existing->second.value_cell;
        result.reason = "já instalado";
        return result;
    }

    auto* base = static_cast<std::byte*>(image_base);
    std::uint32_t code = 0;
    std::uint32_t cells = 0;
    Entry entry;
    entry.thumb = thumb;
    entry.probe = true;
    entry.target = at;

    // O capture já desviou este mesmo alvo: os bytes no prólogo são o nosso
    // patch, não código do jogo. Reaproveitar o bloco evita patch duplo e a
    // sonda passa a ler o `this` que o capture guardou.
    // Mais de uma sonda pode viver no mesmo alvo (vida e armadura). Cada uma
    // ganha o seu bloco e o seu par de células, e a nova termina saltando para a
    // anterior -- que reexecuta o prólogo e volta a alvo+8. Reaproveitar o bloco
    // fazia a última sonda ser a única chamada e deixava a célula da outra sem
    // escrita para sempre.
    std::uint32_t originals[4] = {0, 0, 0, 0};
    std::uint32_t previous_original[2] = {0, 0};
    std::uint32_t previous_stub = 0;
    for (const auto& [other_name, other] : g_entries) {
        (void)other_name;
        if (other.target == at && other.stub != 0) {
            previous_stub = other.stub;
            previous_original[0] = other.original[0];
            previous_original[1] = other.original[1];
            break;
        }
    }
    const bool reused = previous_stub != 0;
    if (thumb) {
        const auto* halfwords = reinterpret_cast<const std::uint16_t*>(base + at);
        if (reused) {
            originals[0] = previous_original[0] & 0xFFFFu;
            originals[1] = previous_original[0] >> 16;
            originals[2] = previous_original[1] & 0xFFFFu;
            originals[3] = previous_original[1] >> 16;
        } else {
            const char* why = "";
            if (!ThumbPatchable(halfwords, &why)) {
                result.reason = why;
                return result;
            }
            originals[0] = halfwords[0];
            originals[1] = halfwords[1];
            originals[2] = halfwords[2];
            originals[3] = halfwords[3];
        }
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells + 4u;
        entry.original[0] = originals[0] | (originals[1] << 16);
        entry.original[1] = originals[2] | (originals[3] << 16);
        // O bit 0 do destino do `blx` escolhe ARM/Thumb: apagar o bit faria o
        // salto entrar em modo ARM no meio de uma função Thumb.
        BuildThumbProbe(arena.Base(), entry.stub, entry.this_cell, function_target,
                        entry.value_cell, originals, at,
                        reused ? previous_stub : at + 8u, float_result);
        if (!reused && !PatchThumbJump(base, at, entry.stub)) {
            result.reason = "alvo Thumb não alinhado em 4 bytes (literal do salto)";
            return result;
        }
        if (reused && !WriteCode(base, at + 4u, &entry.stub, 1)) {
            result.reason = "página do alvo não aceita escrita";
            return result;
        }
    } else {
        auto* words = reinterpret_cast<const std::uint32_t*>(base + at);
        const std::uint32_t first = words[0];
        const std::uint32_t second = words[1];
        if (ArmReliesOnPc(first) || ArmReliesOnPc(second)) {
            result.reason = "prólogo ARM lê o PC e não pode ser copiado";
            return result;
        }
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells + 4u;
        entry.original[0] = first;
        entry.original[1] = second;
        // `b` só alcança ±32 MB e o stub fica a mais de 1 GB do alvo: a volta é
        // `ldr pc,[pc,#0]` com o destino literal na palavra seguinte.
        const std::uint32_t back_arm = at + 8u;
        const std::uint32_t stub_words[15] = {
            0xE92D401Fu, 0xE59F1024u, 0xE5810000u, 0xE59F4024u, 0xE12FFF34u, 0xE59F2018u,
            float_result ? 0xED820A00u : 0xE5820000u,
            0xE8BD401Fu, first, second,
            0xE59FF000u, back_arm,
            entry.this_cell, entry.value_cell, function,
        };
        WriteWords(arena.Base(), entry.stub, stub_words, 15);
        __builtin___clear_cache(reinterpret_cast<char*>(arena.Base() + entry.stub),
                                reinterpret_cast<char*>(arena.Base() + entry.stub) + 60);
        const std::uint32_t patch[2] = {0xE51FF004u, entry.stub};
        if (!WriteCode(base, at, patch, 2)) {
            result.reason = "página do alvo não aceita escrita";
            return result;
        }
    }

    g_arena = &arena;
    g_image = image_base;
    g_entries[name] = entry;
    result.ok = true;
    result.stub = entry.stub;
    result.this_cell = entry.this_cell;
    result.value_cell = entry.value_cell;
    ARMBAT_LOG_INFO("Armbat", "probe: %s tick 0x%08x%s fn 0x%08x stub 0x%08x célula 0x%08x",
                    name.c_str(), at, thumb ? " (thumb)" : "", function, entry.stub,
                    entry.value_cell);
    return result;
}

std::uint32_t CapturedThis(const std::string& name) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return 0;
    }
    const auto found = g_entries.find(name);
    if (found == g_entries.end()) {
        return 0;
    }
    const auto value = *reinterpret_cast<const std::uint32_t*>(g_arena->Base() + found->second.this_cell);
    return value == kUnknown ? 0 : value;
}

float CapturedFloat(const std::string& name) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return std::numeric_limits<float>::quiet_NaN();
    }
    const auto found = g_entries.find(name);
    if (found == g_entries.end() || !found->second.probe) {
        return std::numeric_limits<float>::quiet_NaN();
    }
    return *reinterpret_cast<const float*>(g_arena->Base() + found->second.value_cell);
}

bool HasCapturedFloat(const std::string& name) {
    return !std::isnan(CapturedFloat(name));
}

int CapturedInt(const std::string& name) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return -1;
    }
    const auto found = g_entries.find(name);
    if (found == g_entries.end() || !found->second.probe) {
        return -1;
    }
    return static_cast<int>(*reinterpret_cast<const std::int32_t*>(
        g_arena->Base() + found->second.value_cell));
}

std::string GameCaptureReport() {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return "0 stubs, 0 capturados";
    }
    std::size_t captured = 0;
    for (const auto& entry : g_entries) {
        const auto value = *reinterpret_cast<const std::uint32_t*>(
            g_arena->Base() + entry.second.this_cell);
        if (value != kUnknown) {
            captured += 1;
        }
    }
    return std::to_string(g_entries.size()) + " stubs, " + std::to_string(captured) +
           " capturados";
}

void ClearGameCaptures() {
    std::lock_guard<std::mutex> lock(g_lock);
    for (const auto& entry : g_entries) {
        RestoreTarget(entry.second);
    }
    g_entries.clear();
}

}  // namespace armbat
