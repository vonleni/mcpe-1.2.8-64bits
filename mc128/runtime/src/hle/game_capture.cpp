#include "armbat/game_capture.h"

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

#include <sys/mman.h>

#include "armbat/a32_machine.h"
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
    bool event = false;
    std::uint32_t target = 0;
    std::uint32_t stub = 0;
    std::uint32_t this_cell = 0;
    std::uint32_t value_cell = 0;
    std::uint32_t arg_cell = 0;
    std::uint32_t arg2_cell = 0;
    // Contador que o próprio stub incrementa a cada chamada. Sem ele, uma
    // célula com 0xFFFFFFFF ("nunca chamou") e um valor real não se distinguem,
    // e um hook que parou de rodar parece saudável.
    std::uint32_t counter_cell = 0;
    std::uint32_t last_counter = kUnknown;
    std::uint64_t last_change_ms = 0;
    // Os oito bytes do alvo, como duas palavras -- serve para Thumb (quatro
    // meios-words) e para ARM (duas instruções).
    std::uint32_t original[2] = {0, 0};
};

std::mutex g_lock;
GuestArena* g_arena = nullptr;
void* g_image = nullptr;
A32Machine* g_machine = nullptr;
std::string g_last_error;
std::unordered_map<std::string, Entry> g_entries;
// Topo da cadeia por alvo. Duas sondas no mesmo tick (vida e armadura) têm de
// encadear na ordem de instalação; procurar "um" entry do mesmo alvo no mapa
// escolhia o stub de baixo e a sonda do meio parava de ser chamada.
std::unordered_map<std::uint32_t, std::uint32_t> g_top;
// Páginas reservadas, para soltá-las no encerramento (o "2" é o par
// código+células que ReservePages mapeia de uma vez).
std::vector<std::pair<std::uint32_t, std::uint32_t>> g_pages;

// Estado dos comandos de bloco. Os endereços vivem na página de células; a
// bandeira é escrita pelo host e limpa pelo stub do tick.
struct CommandState {
    bool ready = false;
    GuestArena* arena = nullptr;
    std::uint32_t pos = 0;
    std::uint32_t id = 0;
    std::uint32_t out = 0;
    std::uint32_t flag = 0;
    std::uint32_t entry = 0;
    std::uint32_t done = 0;
    std::uint32_t result = 0;
    std::uint32_t get_stub = 0;
    std::uint32_t set_stub = 0;
    // Chamada genérica: fn/arg/out vivem em células próprias para não
    // sobrescrever a posição nem o resultado de bloco.
    std::uint32_t action_stub = 0;
    std::uint32_t action_fn = 0;
    std::uint32_t action_arg = 0;
    std::uint32_t action_out = 0;
    // O `this` de uma ação que não é do jogador (o Options*, capturado por
    // evento): o stub com célula carrega r0 daqui em vez de herdar o jogador.
    std::uint32_t action_this = 0;
    std::uint32_t action_stub_this = 0;
};
CommandState g_command;
std::mutex g_command_lock;

// Câmera livre do freelook: o stub em volta de `setupCamera` e as células que
// ele lê (ativo, rotação livre, rotação salva e o ponteiro do jogador).
struct CameraSwap {
    bool ready = false;
    GuestArena* arena = nullptr;
    std::uint32_t stub = 0;
    std::uint32_t trampoline = 0;
    std::uint32_t active = 0;
    std::uint32_t free = 0;
    std::uint32_t saved = 0;
    std::uint32_t player = 0;
    // `this` do `setupCamera`, guardado a cada chamada: é dele que sai o
    // objeto em +0xb4c usado para chegar ao Options (probe de perspectiva).
    std::uint32_t lrp = 0;
    // Alvo e prólogo originais para a limpeza restaurar o desvio antes de
    // desmapear a página do stub.
    std::uint32_t target = 0;
    std::uint32_t original[2] = {0, 0};
    // A rotação interpolada do corpo: `getInterpolatedRotation` mistura o
    // valor atual com o anterior. Trocar só o atual no setupCamera fazia a
    // câmera piscar entre a rotação livre e a antiga; este segundo stub
    // devolve os ângulos livres inteiros para o jogador local.
    std::uint32_t rotation_stub = 0;
    std::uint32_t rotation_trampoline = 0;
    // A cabeça do modelo recebe a rotação interpolada; sem travar estes
    // argumentos, o pitch livre puxa a cabeça para cima e para baixo.
    std::uint32_t head_stub = 0;
    std::uint32_t head_trampoline = 0;
};
CameraSwap g_camera;

std::uint64_t NowMs() {
    return static_cast<std::uint64_t>(std::chrono::duration_cast<std::chrono::milliseconds>(
                                          std::chrono::steady_clock::now().time_since_epoch())
                                          .count());
}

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

    // Oito bytes alinhados cabem num único store de 64 bits: a thread do jogo
    // ou vê o prólogo inteiro, ou vê o desvio inteiro -- nunca a instrução nova
    // com o literal antigo. Alvos em 4 mod 8 não têm essa garantia; ficam com
    // as duas palavras separadas e o status marca o patch como não atômico.
    const auto commit = [&] {
        if (count == 2 && (target & 7u) == 0) {
            const std::uint64_t packed = static_cast<std::uint64_t>(words[0]) |
                                         (static_cast<std::uint64_t>(words[1]) << 32);
            __atomic_store_n(reinterpret_cast<std::uint64_t*>(base + target), packed,
                             __ATOMIC_RELEASE);
        } else {
            WriteWords(base, target, words, count);
        }
        __builtin___clear_cache(reinterpret_cast<char*>(address),
                                reinterpret_cast<char*>(address) + count * 4);
        // O cache de tradução é do Dynarmic, não da CPU: sem esta invalidação
        // um bloco já traduzido continua executando o prólogo antigo abaixo do
        // patch.
        if (g_machine != nullptr) {
            g_machine->InvalidateCacheRange(target, count * 4);
        }
    };

    // RWX numa tacada: entre um mprotect(RW) e um mprotect(RX) a página fica
    // sem execução, e a thread do jogo pode estar executando código dela.
    if (mprotect(reinterpret_cast<void*>(page), end - page,
                 PROT_READ | PROT_WRITE | PROT_EXEC) == 0) {
        commit();
        return true;
    }
    if (mprotect(reinterpret_cast<void*>(page), end - page, PROT_READ | PROT_WRITE) != 0) {
        g_last_error = "página do alvo não aceita escrita (mprotect)";
        return false;
    }
    commit();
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
        g_pages.emplace_back(at, kPage * 2);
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
    if ((top & 0xF800u) == 0xF000u && (wide & 0x8000u) != 0u) {
        // Só `b.w`/`bl` (segunda meia-palavra 10xx ou 11xx). `movw` também
        // começa em 0xF2xx/0xF4xx e era recusado por engano.
        return true;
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
    std::uint16_t code[192] = {};
    std::size_t size = 0;
    std::uint32_t slot[16] = {};
    std::uint32_t value[16] = {};
    std::uint8_t reg[16] = {};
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
    void EmitLdrR1(std::uint32_t literal) { EmitLdrReg(1, literal); }

    // `ldr rN,[pc,#imm]`: N precisa ser 0..7 (codificação de 16 bits).
    void EmitLdrReg(unsigned r, std::uint32_t literal) {
        slot[slots] = static_cast<std::uint32_t>(size);
        value[slots] = literal;
        reg[slots] = static_cast<std::uint8_t>(r & 7u);
        ++slots;
        Emit(0x4800u | ((r & 7u) << 8));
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
            code[slot[index]] = static_cast<std::uint16_t>(0x4800u | (reg[index] << 8) |
                                                          (imm & 0xFFu));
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
// `halfwords` traz as quatro meias-palavras soltas (não um par de palavras
// empacotadas): empacotar de novo aqui transformava `E92D 47F0` em
// `E92D 0000`, e o guest acusava `PUSH.W {}` no primeiro comando copiado.
void RelocateBody(StubBuilder& builder, const std::uint32_t* halfwords, std::uint32_t original) {
    const auto half = [halfwords](std::size_t index) {
        return static_cast<std::uint16_t>(halfwords[index] & 0xFFFFu);
    };
    std::size_t at = 0;
    while (at < 4) {
        const std::uint32_t address = original + static_cast<std::uint32_t>(at * 2);
        if (IsWide32(half(at))) {
            if (at + 1 < 4) {
                builder.Relocate(address, half(at), half(at + 1));
            } else {
                builder.Relocate(address, half(at), 0xFFFFu);
            }
            at += 2;
        } else {
            builder.Relocate(address, half(at), 0xFFFFu);
            at += 1;
        }
    }
}

// Bloco de captura: guarda r0 (`this`) e devolve o controle ao oitavo byte.
void BuildThumbCapture(std::byte* arena, std::uint32_t stub, std::uint32_t cell,
                       std::uint32_t counter_cell, const std::uint32_t* original_halfwords,
                       std::uint32_t target, std::uint32_t command_flag = 0,
                       std::uint32_t command_entry = 0) {
    StubBuilder builder;
    builder.Start(arena, stub);
    // `push.w {r0-r12, lr}`: 56 bytes, múltiplo de 8. Salva também r9-r12: o
    // comando de bloco roda dentro deste stub e chama funções do jogo, que não
    // podem devolver ao prólogo um r9/r12 diferente do que o chamador deixou.
    builder.Emit(0xE92Du);
    builder.Emit(0x5FFFu);      // push.w {r0-r12, lr}
    builder.EmitLdrR1(cell);    // ldr r1, [pc, #…]
    builder.Emit(0x6008u);      // str r0, [r1]
    // Prova de vida: cada chamada soma um no contador. O host lê este número
    // para distinguir "o jogo nunca chamou" de "o jogo chamou e o valor é 0".
    builder.EmitLdrR1(counter_cell);
    builder.Emit(0x680Au);      // ldr r2, [r1]
    builder.Emit(0x3201u);      // adds r2, #1
    builder.Emit(0x600Au);      // str r2, [r1]
    if (command_flag != 0) {
        // Uma bandeira e um ponteiro de comando, lidos na thread do jogo: o
        // host nunca chama o guest fora do tick. `cbz` pula o comando quando
        // não há pedido pendente.
        builder.EmitLdrR1(command_flag);
        builder.Emit(0x680Au);   // ldr r2, [r1]
        const std::size_t branch = builder.size;
        builder.Emit(0xB102u);   // cbz r2, +4 bytes (corrigido abaixo)
        builder.EmitLdrR1(command_entry);
        builder.Emit(0x6809u);   // ldr r1, [r1]
        builder.Emit(0x4788u);   // blx r1
        builder.code[branch] = static_cast<std::uint16_t>(
            0xB100u | (((builder.size - branch - 2u) & 0x1Fu) << 3) | 2u);
    }
    builder.Emit(0xE8BDu);
    builder.Emit(0x5FFFu);      // pop.w {r0-r12, lr}
    RelocateBody(builder, original_halfwords, target);
    // O destino de volta também leva o bit Thumb: `alvo+8` é par e `ldr pc`
    // trocaria para ARM no meio da função (foi o que o aparelho mostrou em
    // `alvo+0x0c`, com cpsr=0x60000010).
    builder.EmitAbsoluteJump((target + 8u) | 1u);
    builder.Finish();
}

// Evento: guarda `this` (r0), o primeiro argumento (r1) e soma o contador. O
// host lê no próximo tick; o guest nunca espera pelo JavaScript.
void BuildThumbEvent(std::byte* arena, std::uint32_t stub, std::uint32_t this_cell,
                     std::uint32_t arg_cell, std::uint32_t arg2_cell,
                     std::uint32_t counter_cell, unsigned arg_register,
                     const std::uint32_t* original_halfwords, std::uint32_t target) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.Emit(0xE92Du);
    builder.Emit(0x5FFFu);      // push.w {r0-r12, lr}
    // r3 carrega os literais: r1 continua sendo o argumento do evento até ser
    // guardado. Usar r1 aqui gravava o endereço da célula como se fosse slot.
    builder.EmitLdrReg(3, this_cell);
    builder.Emit(0x6018u);      // str r0, [r3]
    builder.EmitLdrReg(3, arg_cell);
    builder.Emit(arg_register == 4 ? 0x601Cu : 0x6019u);  // str r1/r4, [r3]
    builder.EmitLdrReg(3, arg2_cell);
    builder.Emit(0x601Au);      // str r2, [r3]
    builder.EmitLdrR1(counter_cell);
    builder.Emit(0x680Au);      // ldr r2, [r1]
    builder.Emit(0x3201u);      // adds r2, #1
    builder.Emit(0x600Au);      // str r2, [r1]
    builder.Emit(0xE8BDu);
    builder.Emit(0x5FFFu);      // pop.w {r0-r12, lr}
    RelocateBody(builder, original_halfwords, target);
    builder.EmitAbsoluteJump((target + 8u) | 1u);
    builder.Finish();
}

// Comando de bloco dentro do tick. O host preenche `pos`, `id_byte` e o
// ponteiro do stub; o guest chama as funções reais e devolve em `out`.
// `getBlockID(const BlockPos&)` usa retorno por ponteiro: r0=&ret, r1=this,
// r2=&pos. `getData` devolve o byte em r0. `setBlock` recebe r2=&BlockID.
void BuildGetBlockStub(std::byte* arena, std::uint32_t stub, std::uint32_t pos_cell,
                       std::uint32_t result_cell, std::uint32_t out_cell,
                       std::uint32_t flag_cell, std::uint32_t done_cell,
                       std::uint32_t get_block_id, std::uint32_t get_data) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.Emit(0xE92Du);
    // 8 registradores (32 bytes): o blx exige SP alinhado em 8. Com 7 o guest
    // caía dentro de funções que usam NEON no setBlock.
    builder.Emit(0x47F0u);      // push.w {r4-r10, lr}
    builder.Emit(0x4604u);      // mov r4, r0
    builder.Emit(0xF8D4u);
    builder.Emit(0x0C54u);      // ldr r4, [r4, #0xc54] (BlockSource*)
    builder.EmitLdrReg(5, pos_cell);
    builder.EmitLdrReg(6, result_cell);
    builder.EmitLdrReg(0, get_block_id);
    builder.Emit(0x4621u);      // mov r1, r4
    builder.Emit(0x462Au);      // mov r2, r5
    builder.Emit(0x4780u);      // blx r0
    builder.Emit(0x7837u);      // ldrb r7, [r6]
    builder.Emit(0x4620u);      // mov r0, r4
    builder.Emit(0x4629u);      // mov r1, r5
    builder.EmitLdrReg(3, get_data);
    builder.Emit(0x4798u);      // blx r3
    builder.Emit(0xB2C0u);      // uxtb r0, r0
    builder.Emit(0x0200u);      // lsls r0, r0, #8
    builder.Emit(0x463Au);      // mov r2, r7
    builder.Emit(0x4302u);      // orrs r2, r0
    builder.EmitLdrR1(out_cell);
    builder.Emit(0x600Au);      // str r2, [r1]
    builder.EmitLdrR1(flag_cell);
    builder.Emit(0x2000u);      // movs r0, #0
    builder.Emit(0x6008u);      // str r0, [r1]
    builder.EmitLdrR1(done_cell);
    builder.Emit(0x6808u);      // ldr r0, [r1]
    builder.Emit(0x3001u);      // adds r0, #1
    builder.Emit(0x6008u);      // str r0, [r1]
    builder.Emit(0xE8BDu);
    builder.Emit(0x47F0u);      // pop.w {r4-r10, lr}
    builder.Emit(0x4770u);      // bx lr
    builder.Finish();
}

// `setBlockAndData(pos, FullBlock, flags, Entity*)`: usa o jogador como
// entidade e flags 3. O `setBlock` simples chamava o atualizador de bloco com
// entidade nula e o guest abortava em pc=0.
void BuildSetBlockStub(std::byte* arena, std::uint32_t stub, std::uint32_t pos_cell,
                       std::uint32_t id_cell, std::uint32_t out_cell,
                       std::uint32_t flag_cell, std::uint32_t done_cell,
                       std::uint32_t set_block) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.Emit(0xE92Du);
    builder.Emit(0x47F0u);      // push.w {r4-r10, lr}
    builder.Emit(0x4680u);      // mov r8, r0 (jogador, 5º argumento)
    builder.Emit(0xF8D0u);
    builder.Emit(0x4C54u);      // ldr r4, [r0, #0xc54] (BlockSource*)
    builder.EmitLdrReg(5, pos_cell);
    builder.EmitLdrReg(6, id_cell);
    builder.Emit(0x4620u);      // mov r0, r4
    builder.Emit(0x4629u);      // mov r1, r5
    builder.Emit(0x4632u);      // mov r2, r6
    builder.Emit(0x2304u);      // movs r3, #4 (escrita direta, sem update)
    builder.Emit(0xB082u);      // sub sp, #8 (mantém SP alinhado)
    builder.Emit(0xF8CDu);
    builder.Emit(0x8000u);      // str.w r8, [sp]
    builder.EmitLdrReg(7, set_block);
    builder.Emit(0x47B8u);      // blx r7
    builder.Emit(0xB002u);      // add sp, #8
    // O `setBlockAndData` devolve bool em r0; guardar o resultado real em vez
    // de dizer "ok" só porque o stub rodou.
    builder.EmitLdrR1(out_cell);
    builder.Emit(0x6008u);      // str r0, [r1]
    builder.EmitLdrR1(flag_cell);
    builder.Emit(0x2000u);      // movs r0, #0
    builder.Emit(0x6008u);      // str r0, [r1]
    builder.EmitLdrR1(done_cell);
    builder.Emit(0x6808u);      // ldr r0, [r1]
    builder.Emit(0x3001u);      // adds r0, #1
    builder.Emit(0x6008u);      // str r0, [r1]
    builder.Emit(0xE8BDu);
    builder.Emit(0x47F0u);      // pop.w {r4-r10, lr}
    builder.Emit(0x4770u);      // bx lr
    builder.Finish();
}

// Chamada genérica no tick: r0 já chega com o `this` do jogador (o stub de
// captura o preserva), fn é o endereço Thumb resolvido e arg vai em r1. O
// retorno inteiro fica em `action_out`; a bandeira é limpa no fim para o host
// saber que o guest consumiu o pedido.
void BuildPlayerActionStub(std::byte* arena, std::uint32_t stub, std::uint32_t fn_cell,
                           std::uint32_t arg_cell, std::uint32_t out_cell,
                           std::uint32_t flag_cell, std::uint32_t this_cell = 0) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.Emit(0xB5F0u);      // push {r4-r7, lr}
    builder.Emit(0xB081u);      // sub sp, #4 (SP 8 alinhado para o blx)
    if (this_cell != 0) {
        // r0 deixa de ser o jogador e passa a ser o `this` guardado na célula.
        builder.EmitLdrReg(6, this_cell);
        builder.Emit(0x6830u);  // ldr r0, [r6]
    }
    builder.EmitLdrReg(4, fn_cell);
    builder.Emit(0x6824u);      // ldr r4, [r4]
    builder.EmitLdrReg(5, arg_cell);
    builder.Emit(0x6829u);      // ldr r1, [r5]
    builder.Emit(0x47A0u);      // blx r4
    builder.EmitLdrReg(5, out_cell);
    builder.Emit(0x6028u);      // str r0, [r5]
    builder.EmitLdrReg(5, flag_cell);
    builder.Emit(0x2000u);      // movs r0, #0
    builder.Emit(0x6028u);      // str r0, [r5]
    builder.Emit(0xB001u);      // add sp, #4
    builder.Emit(0xBDF0u);      // pop {r4-r7, pc}
    builder.Finish();
}

// Câmera livre: em volta de `LevelRendererPlayer::setupCamera`, troca a rotação
// do jogador pela do freelook, chama o corpo original e restaura.
//
// A câmera é montada a partir da rotação do jogador; o modelo do corpo é
// desenhado com a mesma rotação, mas fora desta chamada. Trocando só durante o
// `setupCamera`, a câmera gira e o corpo fica parado -- andar continua indo na
// direção da cabeça, não da câmera.
//
// O corpo original é chamado pelo trampolim (os oito bytes deslocados + salto
// para `alvo+8`), com `lr` apontando para a continuação aqui dentro; o epílogo
// da função devolve o controle para cá e a rotação é restaurada.
void BuildCameraSwapStub(std::byte* arena, std::uint32_t stub, std::uint32_t trampoline,
                         std::uint32_t active_cell, std::uint32_t free_cell,
                         std::uint32_t saved_cell, std::uint32_t player_cell,
                         std::uint32_t lrp_cell) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.Emit(0xE92Du);
    builder.Emit(0x5FFFu);      // push.w {r0-r12, lr}
    builder.EmitLdrReg(3, lrp_cell);
    builder.Emit(0x6018u);      // str r0, [r3] (this do setupCamera)
    const auto cbz = [&builder](unsigned reg) {
        const std::size_t at = builder.size;
        builder.Emit(0xB100u | (reg & 7u));
        return at;
    };
    const auto fix = [&builder](std::size_t at) {
        builder.code[at] = static_cast<std::uint16_t>(
            0xB100u | (((builder.size - at - 2u) & 0x1Fu) << 3) | (builder.code[at] & 7u));
    };
    builder.EmitLdrReg(3, active_cell);
    builder.Emit(0x681Bu);      // ldr r3, [r3]
    const std::size_t no_active = cbz(3);
    builder.EmitLdrReg(3, player_cell);
    builder.Emit(0x681Bu);      // ldr r3, [r3]
    const std::size_t no_player = cbz(3);
    // O `Vec2` de rotação do jogo é (x=pitch, y=yaw): `Entity::setRot` grava
    // vec.y em +0xBC e vec.x em +0xB8. Trocar aqui trocava os eixos do botão.
    builder.Emit(0xF8D3u);
    builder.Emit(0x40BCu);      // ldr.w r4, [r3, #0xbc] (yaw atual)
    builder.Emit(0xF8D3u);
    builder.Emit(0x50B8u);      // ldr.w r5, [r3, #0xb8] (pitch atual)
    builder.Emit(0xF8D3u);
    builder.Emit(0x70C4u);      // ldr.w r7, [r3, #0xc4] (yaw anterior)
    builder.EmitLdrReg(6, saved_cell);
    builder.Emit(0x6034u);      // str r4, [r6]
    builder.Emit(0x6075u);      // str r5, [r6, #4]
    builder.Emit(0x60B7u);      // str r7, [r6, #8]
    builder.Emit(0xF8D3u);
    builder.Emit(0x40C0u);      // ldr.w r4, [r3, #0xc0] (pitch anterior)
    builder.Emit(0x60F4u);      // str r4, [r6, #12]
    builder.EmitLdrReg(6, free_cell);
    builder.Emit(0x6834u);      // ldr r4, [r6] (yaw livre)
    builder.Emit(0x6875u);      // ldr r5, [r6, #4] (pitch livre)
    // A câmera interpola atual + anterior. Trocar só o atual fazia o quadro
    // seguinte misturar o ângulo livre com o salvo e piscar de volta.
    builder.Emit(0xF8C3u);
    builder.Emit(0x40BCu);      // str.w r4, [r3, #0xbc] (yaw atual)
    builder.Emit(0xF8C3u);
    builder.Emit(0x50B8u);      // str.w r5, [r3, #0xb8] (pitch atual)
    builder.Emit(0xF8C3u);
    builder.Emit(0x40C4u);      // str.w r4, [r3, #0xc4] (yaw anterior)
    builder.Emit(0xF8C3u);
    builder.Emit(0x50C0u);      // str.w r5, [r3, #0xc0] (pitch anterior)
    fix(no_active);
    fix(no_player);
    builder.EmitLdrReg(3, trampoline);
    builder.Emit(0x4798u);      // blx r3 (corpo original; volta aqui)
    builder.EmitLdrReg(3, active_cell);
    builder.Emit(0x681Bu);
    const std::size_t no_restore_active = cbz(3);
    builder.EmitLdrReg(3, player_cell);
    builder.Emit(0x681Bu);
    const std::size_t no_restore_player = cbz(3);
    builder.EmitLdrReg(6, saved_cell);
    builder.Emit(0x6834u);      // ldr r4, [r6]
    builder.Emit(0x6875u);      // ldr r5, [r6, #4]
    builder.Emit(0xF8C3u);
    builder.Emit(0x40BCu);      // str.w r4, [r3, #0xbc] (yaw atual)
    builder.Emit(0xF8C3u);
    builder.Emit(0x50B8u);      // str.w r5, [r3, #0xb8] (pitch atual)
    builder.Emit(0x68B4u);      // ldr r4, [r6, #8]
    builder.Emit(0x68F5u);      // ldr r5, [r6, #12]
    builder.Emit(0xF8C3u);
    builder.Emit(0x40C4u);      // str.w r4, [r3, #0xc4] (yaw anterior)
    builder.Emit(0xF8C3u);
    builder.Emit(0x50C0u);      // str.w r5, [r3, #0xc0] (pitch anterior)
    fix(no_restore_active);
    fix(no_restore_player);
    builder.Emit(0xE8BDu);
    builder.Emit(0x5FFFu);      // pop.w {r0-r12, lr}
    builder.Emit(0x4770u);      // bx lr
    builder.Finish();
}

// Rotação interpolada: em `Entity::getInterpolatedRotation(out, this, partial)`
// o ARM recebe o ponteiro de saída em r0, o `this` em r1 e o parcial em r2.
// Quando o freelook está ativo e o alvo é o jogador local, os dois floats de
// saída são (pitch, yaw) livres; qualquer outra entidade segue o original.
//
// Sem isto o `setupCamera` trocava apenas a rotação atual e o jogo interpolava
// com a anterior no mesmo quadro -- a câmera livre piscava de volta para a
// rotação antiga. O primeiro bloco de 8 bytes é `push`, `sub sp` e `vpush`
// inteiros, então o trampolim pode copiá-lo sem cortar instrução.
void BuildRotationSwapStub(std::byte* arena, std::uint32_t stub, std::uint32_t trampoline,
                           std::uint32_t active_cell, std::uint32_t free_cell,
                           std::uint32_t player_cell) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.EmitLdrReg(2, active_cell);
    builder.Emit(0x6812u);      // ldr r2, [r2]
    builder.Emit(0x2A00u);      // cmp r2, #0
    const std::size_t no_active = builder.size;
    builder.Emit(0xD000u);      // beq original
    builder.EmitLdrReg(2, player_cell);
    builder.Emit(0x6812u);      // ldr r2, [r2]
    builder.Emit(0x4291u);      // cmp r1, r2
    const std::size_t not_player = builder.size;
    builder.Emit(0xD101u);      // bne original
    builder.EmitLdrReg(2, free_cell);
    builder.Emit(0x6813u);      // ldr r3, [r2] (yaw)
    builder.Emit(0x6043u);      // str r3, [r0, #4] (out.y)
    builder.Emit(0x6853u);      // ldr r3, [r2, #4] (pitch)
    builder.Emit(0x6003u);      // str r3, [r0] (out.x)
    builder.Emit(0x4770u);      // bx lr
    const std::size_t original = builder.size;
    // Thumb B: o deslocamento conta a partir de PC (instrução + 4), em
    // halfwords. A versão anterior usava -2 e caía no meio do salto absoluto.
    builder.code[no_active] = static_cast<std::uint16_t>(
        0xD000u | (((original - no_active - 4u) >> 1) & 0xFFu));
    builder.code[not_player] = static_cast<std::uint16_t>(
        0xD101u | (((original - not_player - 4u) >> 1) & 0xFFu));
    builder.EmitAbsoluteJump(trampoline | 1u);
    builder.Finish();
}

// Cabeça do modelo local: `PlayerModel::setupAnim(this, f0..f5)` recebe no
// ABI softfp os três últimos floats na pilha: f3 em [sp], f4 (yaw da cabeça)
// em [sp+4] e f5 (pitch) em [sp+8]. Durante o freelook, troca os dois últimos
// pela rotação salva do corpo. r3 é argumento (f2), por isso é empilhado e
// restaurado antes do prólogo; a pilha não pode mudar quando o original lê os
// argumentos.
void BuildHeadLockStub(std::byte* arena, std::uint32_t stub, std::uint32_t active_cell,
                       std::uint32_t saved_cell, const std::uint32_t* original_halfwords,
                       std::uint32_t target) {
    StubBuilder builder;
    builder.Start(arena, stub);
    builder.Emit(0xB408u);      // push {r3}
    builder.EmitLdrReg(3, active_cell);
    builder.Emit(0x681Bu);      // ldr r3, [r3]
    builder.Emit(0x2B00u);      // cmp r3, #0
    const std::size_t no_active = builder.size;
    builder.Emit(0xD000u);      // beq depois das escritas
    builder.EmitLdrReg(3, saved_cell);
    builder.Emit(0xED93u);
    builder.Emit(0x0A00u);      // vldr s0, [r3] (yaw salvo)
    builder.Emit(0xED93u);
    builder.Emit(0x1A01u);      // vldr s1, [r3, #4] (pitch salvo)
    // SP está 4 bytes abaixo do entry: f4/f5 ficam em [sp+8]/[sp+12].
    builder.Emit(0xED8Du);
    builder.Emit(0x0A02u);      // vstr s0, [sp, #8] (f4)
    builder.Emit(0xED8Du);
    builder.Emit(0x1A03u);      // vstr s1, [sp, #12] (f5)
    const std::size_t after_writes = builder.size;
    builder.code[no_active] = static_cast<std::uint16_t>(
        0xD000u | (((after_writes - no_active - 4u) >> 1) & 0xFFu));
    builder.Emit(0xBC08u);      // pop {r3}
    RelocateBody(builder, original_halfwords, target);
    builder.EmitAbsoluteJump((target + 8u) | 1u);
    builder.Finish();
}

// Bloco de sonda: guarda o `this`, chama a função do jogo com ele e guarda o
// retorno (s0 para float, r0 para int) -- tudo na thread do jogo.
void BuildThumbProbe(std::byte* arena, std::uint32_t stub, std::uint32_t this_cell,
                     std::uint32_t function, std::uint32_t value_cell,
                     std::uint32_t counter_cell, const std::uint32_t* original_halfwords,
                     std::uint32_t target, std::uint32_t back, bool float_result,
                     bool chained) {
    StubBuilder builder;
    builder.Start(arena, stub);
    // 56 bytes e 8 alinhados: o `blx` para a função do jogo exige SP alinhado.
    // Salva r0-r12, não só r0-r8: as getters do jogo são chamadas antes do
    // prólogo e não podem devolver ao alvo um r9/r10/r11/r12 diferente do que
    // o chamador deixou (o crash aparecia depois, no código de som).
    builder.Emit(0xE92Du);
    builder.Emit(0x5FFFu);      // push.w {r0-r12, lr}
    builder.EmitLdrR1(this_cell);
    builder.Emit(0x6008u);      // str r0, [r1]
    builder.EmitLdrR1(counter_cell);
    builder.Emit(0x680Au);      // ldr r2, [r1]
    builder.Emit(0x3201u);      // adds r2, #1
    builder.Emit(0x600Au);      // str r2, [r1]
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
    builder.Emit(0xE8BDu);
    builder.Emit(0x5FFFu);      // pop.w {r0-r12, lr}
    // O prólogo só roda UMA vez na cadeia. Se este stub salta para outro, o
    // outro é quem reexecuta o prólogo e volta a alvo+8; repetir o `push`/
    // `vpush` aqui empilhava uma moldura por stub e a função retornava com a
    // pilha baixa (o crash aparecia depois, no som, com SP deslocado).
    if (!chained) {
        RelocateBody(builder, original_halfwords, target);
    }
    // Bit Thumb: `ldr.w pc` troca de estado pelo bit 0. Sem ele, uma sonda
    // encadeada salta para o stub anterior em ARM e morre no primeiro push.
    builder.EmitAbsoluteJump((chained ? back : target + 8u) | 1u);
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
    //
    // O literal leva o bit Thumb: `ldr.w pc` faz branch-exchange pelo bit 0, e
    // com o endereço par o guest entra no stub em ARM, onde 0xE92D41FF é
    // indefinida. O sintoma no aparelho era cpsr=0x60000010 no primeiro push.
    const std::uint32_t patch[2] = {0xF000F8DFu, stub | 1u};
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
    g_last_error.clear();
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
            g_last_error = why;
            return result;
        }
        const std::uint32_t originals[4] = {halfwords[0], halfwords[1], halfwords[2], halfwords[3]};
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            g_last_error = result.reason;
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells;
        entry.counter_cell = cells + 8u;
        entry.last_change_ms = NowMs();
        entry.original[0] = originals[0] | (originals[1] << 16);
        entry.original[1] = originals[2] | (originals[3] << 16);
        BuildThumbCapture(arena.Base(), entry.stub, entry.this_cell, entry.counter_cell, originals, at);
        if (!PatchThumbJump(base, at, entry.stub)) {
            result.reason = "alvo Thumb não alinhado em 4 bytes (literal do salto)";
            g_last_error = result.reason;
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
            g_last_error = result.reason;
            return result;
        }
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            g_last_error = result.reason;
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells;
        entry.counter_cell = cells + 8u;
        entry.last_change_ms = NowMs();
        entry.original[0] = first;
        entry.original[1] = second;
        const std::uint32_t back_arm = at + 8u;
        // 14 palavras: push, captura, contador, pop, prólogo copiado e o salto
        // absoluto de volta. O `b` de 32 bits não alcança a página do stub.
        const std::uint32_t stub_words[14] = {
            0xE92D400Fu,  // push {r0-r3, lr}
            0xE59F1024u,  // ldr r1, [pc, #36]  -> célula do this
            0xE5810000u,  // str r0, [r1]
            0xE59F1020u,  // ldr r1, [pc, #32]  -> contador
            0xE5912000u,  // ldr r2, [r1]
            0xE2822001u,  // add r2, r2, #1
            0xE5812000u,  // str r2, [r1]
            0xE8BD400Fu,  // pop {r0-r3, lr}
            first, second,
            0xE51FF004u,  // ldr pc, [pc, #-4]
            back_arm,
            entry.this_cell,
            entry.counter_cell,
        };
        WriteWords(arena.Base(), entry.stub, stub_words, 14);
        __builtin___clear_cache(reinterpret_cast<char*>(arena.Base() + entry.stub),
                                reinterpret_cast<char*>(arena.Base() + entry.stub) + 56);
        const std::uint32_t patch[2] = {0xE51FF004u, entry.stub};
        if (!WriteCode(base, at, patch, 2)) {
            result.reason = "página do alvo não aceita escrita";
            g_last_error = result.reason;
            return result;
        }
        result.displaced[0] = first;
        result.displaced[1] = second;
    }

    g_arena = &arena;
    g_image = image_base;
    g_entries[name] = entry;
    g_top[at] = entry.stub;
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
    // `function` conserva o bit 0 de propósito (ver abaixo).
    // Mantém o bit 0: quem consome é o `blx r1` do stub Thumb, e ali o bit
    // escolhe ARM/Thumb. Apagar o bit entrava em Mob::getHealth em ARM sobre
    // código Thumb; o stub voltava e o jogo morria depois, em outro lugar.
    const std::uint32_t function = function_target;

    std::lock_guard<std::mutex> lock(g_lock);
    g_last_error.clear();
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
    const auto top = g_top.find(at);
    if (top != g_top.end()) {
        previous_stub = top->second;
    }
    for (const auto& [other_name, other] : g_entries) {
        (void)other_name;
        if (other.target == at && other.stub != 0) {
            // Qualquer entry do alvo carrega os bytes originais (todos os
            // copiaram do primeiro patch); o topo da cadeia vem do g_top.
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
                g_last_error = why;
                return result;
            }
            originals[0] = halfwords[0];
            originals[1] = halfwords[1];
            originals[2] = halfwords[2];
            originals[3] = halfwords[3];
        }
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            g_last_error = result.reason;
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells + 4u;
        entry.counter_cell = cells + 8u;
        entry.last_change_ms = NowMs();
        entry.original[0] = originals[0] | (originals[1] << 16);
        entry.original[1] = originals[2] | (originals[3] << 16);
        // O bit 0 do destino do `blx` escolhe ARM/Thumb: apagar o bit faria o
        // salto entrar em modo ARM no meio de uma função Thumb.
        BuildThumbProbe(arena.Base(), entry.stub, entry.this_cell, function_target,
                        entry.value_cell, entry.counter_cell, originals, at,
                        reused ? previous_stub : at + 8u, float_result, reused);
        if (!reused && !PatchThumbJump(base, at, entry.stub)) {
            result.reason = "alvo Thumb não alinhado em 4 bytes (literal do salto)";
            g_last_error = result.reason;
            return result;
        }
        // Troca do topo da cadeia: o alvo já tem `ldr.w pc`; o literal também
        // precisa do bit Thumb, senão a segunda sonda entra em ARM.
        std::uint32_t branch = entry.stub | 1u;
        if (reused && !WriteCode(base, at + 4u, &branch, 1)) {
            result.reason = "página do alvo não aceita escrita";
            g_last_error = result.reason;
            return result;
        }
    } else {
        auto* words = reinterpret_cast<const std::uint32_t*>(base + at);
        const std::uint32_t first = reused ? previous_original[0] : words[0];
        const std::uint32_t second = reused ? previous_original[1] : words[1];
        if (!reused && (ArmReliesOnPc(first) || ArmReliesOnPc(second))) {
            result.reason = "prólogo ARM lê o PC e não pode ser copiado";
            g_last_error = result.reason;
            return result;
        }
        if (!ReservePages(arena, &code, &cells)) {
            result.reason = "sem página livre no guest para o stub";
            g_last_error = result.reason;
            return result;
        }
        entry.stub = code + kBlockStart;
        entry.this_cell = cells;
        entry.value_cell = cells + 4u;
        entry.counter_cell = cells + 8u;
        entry.last_change_ms = NowMs();
        entry.original[0] = first;
        entry.original[1] = second;
        // `b` só alcança ±32 MB e o stub fica a mais de 1 GB do alvo: a volta é
        // `ldr pc,[pc,#0]` com o destino literal na palavra seguinte. Numa
        // sonda encadeada a volta é o stub anterior, como no caminho Thumb --
        // antes o ARM pulava o stub de cima e a primeira sonda parava de ler.
        const std::uint32_t back_arm = reused ? previous_stub : at + 8u;
        // O prólogo também só roda uma vez no caminho ARM: uma sonda encadeada
        // salta direto para o stub anterior, sem copiar `first`/`second`.
        if (reused) {
            // 18 palavras, literais em +56/+60/+64/+68.
            const std::uint32_t stub_words[18] = {
                0xE92D403Fu,  // push {r0-r5, lr}: 24 bytes, mantém SP 8 alinhado
                0xE59F102Cu,  // ldr r1, [pc, #44]  -> this_cell
                0xE5810000u,  // str r0, [r1]
                0xE59F1028u,  // ldr r1, [pc, #40]  -> contador
                0xE5912000u,  // ldr r2, [r1]
                0xE2822001u,  // add r2, r2, #1
                0xE5812000u,  // str r2, [r1]
                0xE59F4020u,  // ldr r4, [pc, #32]  -> função
                0xE12FFF34u,  // blx r4
                0xE59F2014u,  // ldr r2, [pc, #20]  -> value_cell
                float_result ? 0xED820A00u : 0xE5820000u,
                0xE8BD403Fu,  // pop {r0-r5, lr}
                0xE51FF004u,  // ldr pc, [pc, #-4]
                back_arm,
                entry.this_cell, entry.counter_cell, entry.value_cell, function,
            };
            WriteWords(arena.Base(), entry.stub, stub_words, 18);
            __builtin___clear_cache(reinterpret_cast<char*>(arena.Base() + entry.stub),
                                    reinterpret_cast<char*>(arena.Base() + entry.stub) + 72);
        } else {
            // 20 palavras: push, this, contador, chamada, valor, pop, prólogo e
            // salto absoluto de volta.
            const std::uint32_t stub_words[20] = {
                0xE92D403Fu,  // push {r0-r5, lr}: 24 bytes, mantém SP 8 alinhado
                0xE59F1034u,  // ldr r1, [pc, #52]  -> this_cell
                0xE5810000u,  // str r0, [r1]
                0xE59F1030u,  // ldr r1, [pc, #48]  -> contador
                0xE5912000u,  // ldr r2, [r1]
                0xE2822001u,  // add r2, r2, #1
                0xE5812000u,  // str r2, [r1]
                0xE59F4028u,  // ldr r4, [pc, #40]  -> função
                0xE12FFF34u,  // blx r4
                0xE59F201Cu,  // ldr r2, [pc, #28]  -> value_cell
                float_result ? 0xED820A00u : 0xE5820000u,
                0xE8BD403Fu,  // pop {r0-r5, lr}
                first, second,
                0xE51FF004u,  // ldr pc, [pc, #-4]
                back_arm,
                entry.this_cell, entry.counter_cell, entry.value_cell, function,
            };
            WriteWords(arena.Base(), entry.stub, stub_words, 20);
            __builtin___clear_cache(reinterpret_cast<char*>(arena.Base() + entry.stub),
                                    reinterpret_cast<char*>(arena.Base() + entry.stub) + 80);
        }
        if (reused) {
            // O alvo já salta para o stub anterior: só o literal muda, numa
            // escrita de 4 bytes alinhada.
            if (!WriteCode(base, at + 4u, &entry.stub, 1)) {
                result.reason = "página do alvo não aceita escrita";
                g_last_error = result.reason;
                return result;
            }
        } else {
            const std::uint32_t patch[2] = {0xE51FF004u, entry.stub};
            if (!WriteCode(base, at, patch, 2)) {
                result.reason = "página do alvo não aceita escrita";
                g_last_error = result.reason;
                return result;
            }
        }
    }

    g_arena = &arena;
    g_image = image_base;
    g_entries[name] = entry;
    g_top[at] = entry.stub;
    result.ok = true;
    result.stub = entry.stub;
    result.this_cell = entry.this_cell;
    result.value_cell = entry.value_cell;
    ARMBAT_LOG_INFO("Armbat", "probe: %s tick 0x%08x%s fn 0x%08x stub 0x%08x célula 0x%08x",
                    name.c_str(), at, thumb ? " (thumb)" : "", function, entry.stub,
                    entry.value_cell);
    return result;
}

namespace {

// Lê o contador que o stub incrementa e anota quando ele mudou pela última vez.
// O `volatile` é o que impede o compilador de ler uma vez só e concluir que o
// hook parou quando ele está rodando.
void Observe(Entry& entry) {
    if (g_arena == nullptr || entry.counter_cell == 0) {
        return;
    }
    const auto counter = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + entry.counter_cell);
    if (counter != entry.last_counter) {
        entry.last_counter = counter;
        entry.last_change_ms = NowMs();
    }
}

}  // namespace

void SetGameCaptureMachine(A32Machine* machine) {
    std::lock_guard<std::mutex> lock(g_lock);
    g_machine = machine;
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
    Observe(found->second);
    const auto value = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.this_cell);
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
    Observe(found->second);
    const auto bits = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.value_cell);
    if (bits == kUnknown) {
        return std::numeric_limits<float>::quiet_NaN();
    }
    float value = 0.0f;
    std::memcpy(&value, &bits, sizeof value);
    return value;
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
    Observe(found->second);
    const auto value = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.value_cell);
    return value == kUnknown ? -1 : static_cast<int>(value);
}

std::string GameCaptureReport() {
    const GameCaptureStatus status = QueryGameCaptureStatus();
    return std::to_string(status.stubs) + " stubs, " + std::to_string(status.captured) +
           " capturados, " + std::to_string(status.reads) + " leituras";
}

GameCaptureStatus QueryGameCaptureStatus() {
    std::lock_guard<std::mutex> lock(g_lock);
    GameCaptureStatus status;
    status.last_error = g_last_error;
    if (g_arena == nullptr) {
        return status;
    }
    std::uint64_t newest = 0;
    for (auto& [name, entry] : g_entries) {
        (void)name;
        Observe(entry);
        status.stubs += 1;
        if (entry.probe) {
            status.probes += 1;
        }
        const auto value = *reinterpret_cast<const volatile std::uint32_t*>(
            g_arena->Base() + entry.this_cell);
        if (value != kUnknown) {
            status.captured += 1;
        }
        if (entry.last_counter != kUnknown) {
            status.reads += static_cast<std::uint64_t>(entry.last_counter) + 1u;
        }
        if (entry.last_change_ms > newest) {
            newest = entry.last_change_ms;
        }
    }
    if (newest != 0) {
        const std::uint64_t now = NowMs();
        status.since_last_tick_ms = now > newest ? now - newest : 0;
    }
    return status;
}

GameEventResult InstallGameEvent(GuestArena& arena, void* image_base, std::uint32_t target,
                                 const std::string& name, unsigned arg_register) {
    GameEventResult result;
    std::lock_guard<std::mutex> lock(g_lock);
    const std::uint32_t at = target & ~1u;
    const auto existing = g_entries.find(name);
    if (existing != g_entries.end()) {
        result.ok = true;
        result.stub = existing->second.stub;
        result.this_cell = existing->second.this_cell;
        result.arg_cell = existing->second.arg_cell;
        result.reason = "já instalado";
        return result;
    }
    for (const auto& [other_name, other] : g_entries) {
        (void)other_name;
        if (other.target == at) {
            result.reason = "alvo já tem stub";
            g_last_error = result.reason;
            return result;
        }
    }
    if ((at & 3u) != 0) {
        result.reason = "alvo Thumb não alinhado em 4 bytes";
        g_last_error = result.reason;
        return result;
    }
    auto* base = static_cast<std::byte*>(image_base);
    const auto* halfwords = reinterpret_cast<const std::uint16_t*>(base + at);
    const char* why = "";
    if (!ThumbPatchable(halfwords, &why)) {
        result.reason = why;
        g_last_error = why;
        return result;
    }
    std::uint32_t originals[4] = {halfwords[0], halfwords[1], halfwords[2], halfwords[3]};
    std::uint32_t code = 0;
    std::uint32_t cells = 0;
    if (!ReservePages(arena, &code, &cells)) {
        result.reason = "sem página livre no guest para o evento";
        g_last_error = result.reason;
        return result;
    }
    Entry entry;
    entry.thumb = true;
    entry.event = true;
    entry.target = at;
    entry.stub = code + kBlockStart;
    entry.this_cell = cells;
    entry.arg_cell = cells + 4u;
    entry.arg2_cell = cells + 8u;
    entry.counter_cell = cells + 12u;
    entry.original[0] = originals[0] | (originals[1] << 16);
    entry.original[1] = originals[2] | (originals[3] << 16);
    // O evento começa zerado (o host conta deltas a partir do primeiro alerta).
    *reinterpret_cast<volatile std::uint32_t*>(arena.Base() + entry.this_cell) = kUnknown;
    *reinterpret_cast<volatile std::uint32_t*>(arena.Base() + entry.arg_cell) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(arena.Base() + entry.arg2_cell) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(arena.Base() + entry.counter_cell) = 0;
    BuildThumbEvent(arena.Base(), entry.stub, entry.this_cell, entry.arg_cell,
                    entry.arg2_cell, entry.counter_cell, arg_register, originals, at);
    if (!PatchThumbJump(base, at, entry.stub)) {
        result.reason = "página do alvo não aceita o desvio";
        g_last_error = result.reason;
        return result;
    }
    g_entries[name] = entry;
    result.ok = true;
    result.stub = entry.stub;
    result.this_cell = entry.this_cell;
    result.arg_cell = entry.arg_cell;
    ARMBAT_LOG_INFO("Armbat", "evento %s em %08x -> %08x", name.c_str(), at, entry.stub);
    return result;
}

bool ReadGameEvent(const std::string& name, std::uint32_t* self, std::uint32_t* arg,
                   std::uint64_t* count, std::uint32_t* arg2) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return false;
    }
    const auto found = g_entries.find(name);
    if (found == g_entries.end() || !found->second.event) {
        return false;
    }
    auto* base = g_arena->Base();
    const auto value = *reinterpret_cast<const volatile std::uint32_t*>(base + found->second.this_cell);
    const auto argument = *reinterpret_cast<const volatile std::uint32_t*>(base + found->second.arg_cell);
    const auto argument2 = *reinterpret_cast<const volatile std::uint32_t*>(base + found->second.arg2_cell);
    const auto counter = *reinterpret_cast<const volatile std::uint32_t*>(base + found->second.counter_cell);
    if (self != nullptr) {
        *self = value == kUnknown ? 0 : value;
    }
    if (arg != nullptr) {
        *arg = argument == kUnknown ? 0 : argument;
    }
    if (arg2 != nullptr) {
        *arg2 = argument2 == kUnknown ? 0 : argument2;
    }
    if (count != nullptr) {
        *count = counter;
    }
    return true;
}

std::uint64_t GameCaptureTicks() {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return 0;
    }
    const auto found = g_entries.find("LocalPlayer");
    if (found == g_entries.end()) {
        return 0;
    }
    const auto counter = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.counter_cell);
    return counter == kUnknown ? 0 : static_cast<std::uint64_t>(counter) + 1u;
}

bool PlayerPosition(float out[3]) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr || out == nullptr) {
        return false;
    }
    const auto found = g_entries.find("LocalPlayer");
    if (found == g_entries.end()) {
        return false;
    }
    const auto self = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.this_cell);
    if (self == 0 || self == kUnknown) {
        return false;
    }
    constexpr std::uint32_t kPosOffset = 0x88u;
    if (!g_arena->IsMapped(self + kPosOffset, sizeof(float) * 3u)) {
        return false;
    }
    std::memcpy(out, g_arena->Base() + self + kPosOffset, sizeof(float) * 3u);
    return true;
}

bool InstallModCommands(GuestArena& arena, void* image_base, std::uint32_t get_block_id,
                        std::uint32_t get_data, std::uint32_t set_block) {
    std::lock_guard<std::mutex> lock(g_lock);
    std::lock_guard<std::mutex> command_lock(g_command_lock);
    if (g_command.ready) {
        return true;
    }
    const auto found = g_entries.find("LocalPlayer");
    if (found == g_entries.end() || found->second.event || found->second.probe) {
        g_last_error = "captura do jogador não instalada";
        return false;
    }
    Entry& capture = found->second;
    std::uint32_t code = 0;
    std::uint32_t cells = 0;
    if (!ReservePages(arena, &code, &cells)) {
        g_last_error = "sem página livre no guest para os comandos";
        return false;
    }
    g_command.arena = &arena;
    g_command.pos = cells + 0x10u;
    g_command.id = cells + 0x20u;
    g_command.out = cells + 0x24u;
    g_command.flag = cells + 0x28u;
    g_command.entry = cells + 0x2Cu;
    g_command.done = cells + 0x30u;
    g_command.result = cells + 0x34u;
    g_command.get_stub = code + 0x200u;
    g_command.set_stub = code + 0x300u;
    g_command.action_stub = code + 0x400u;
    g_command.action_fn = cells + 0x40u;
    g_command.action_arg = cells + 0x44u;
    g_command.action_out = cells + 0x48u;
    g_command.action_this = cells + 0x50u;
    g_command.action_stub_this = code + 0x500u;
    auto* base = arena.Base();
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.pos) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.pos + 4u) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.pos + 8u) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.id) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.out) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.flag) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.entry) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.done) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.result) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_fn) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_arg) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_out) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_this) = 0;
    // O `blx` usa o bit 0 para escolher Thumb: mascarar o endereço aqui entrava
    // em ARM no meio da função e derrubava o guest.
    BuildGetBlockStub(base, g_command.get_stub, g_command.pos, g_command.result,
                      g_command.out, g_command.flag, g_command.done, get_block_id, get_data);
    BuildSetBlockStub(base, g_command.set_stub, g_command.pos, g_command.id, g_command.out,
                      g_command.flag, g_command.done, set_block);
    BuildPlayerActionStub(base, g_command.action_stub, g_command.action_fn,
                          g_command.action_arg, g_command.action_out, g_command.flag);
    BuildPlayerActionStub(base, g_command.action_stub_this, g_command.action_fn,
                          g_command.action_arg, g_command.action_out, g_command.flag,
                          g_command.action_this);
    const std::uint32_t originals[4] = {
        capture.original[0] & 0xFFFFu, capture.original[0] >> 16,
        capture.original[1] & 0xFFFFu, capture.original[1] >> 16};
    BuildThumbCapture(base, capture.stub, capture.this_cell, capture.counter_cell, originals,
                      capture.target, g_command.flag, g_command.entry);
    g_command.ready = true;
    ARMBAT_LOG_INFO("Armbat", "comandos de bloco instalados (get=%08x set=%08x)",
                    g_command.get_stub, g_command.set_stub);
    (void)image_base;
    return true;
}

bool ModGetBlock(int x, int y, int z, int* value) {
    std::lock_guard<std::mutex> command_lock(g_command_lock);
    if (!g_command.ready || g_command.arena == nullptr || value == nullptr) {
        return false;
    }
    auto* base = g_command.arena->Base();
    auto* flag = reinterpret_cast<std::uint32_t*>(base + g_command.flag);
    if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) != 0) {
        return false;
    }
    auto* pos = reinterpret_cast<std::uint32_t*>(base + g_command.pos);
    pos[0] = static_cast<std::uint32_t>(x);
    pos[1] = static_cast<std::uint32_t>(y);
    pos[2] = static_cast<std::uint32_t>(z);
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.out) = 0;
    __atomic_store_n(reinterpret_cast<std::uint32_t*>(base + g_command.entry),
                     g_command.get_stub | 1u, __ATOMIC_RELEASE);
    __atomic_store_n(flag, 1u, __ATOMIC_RELEASE);
    for (int spin = 0; spin < 250; ++spin) {
        if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) == 0) {
            *value = static_cast<int>(
                *reinterpret_cast<volatile std::uint32_t*>(base + g_command.out));
            return true;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return false;
}

bool ModSetBlock(int x, int y, int z, int id, int meta) {
    std::lock_guard<std::mutex> command_lock(g_command_lock);
    if (!g_command.ready || g_command.arena == nullptr) {
        return false;
    }
    auto* base = g_command.arena->Base();
    auto* flag = reinterpret_cast<std::uint32_t*>(base + g_command.flag);
    if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) != 0) {
        return false;
    }
    auto* pos = reinterpret_cast<std::uint32_t*>(base + g_command.pos);
    pos[0] = static_cast<std::uint32_t>(x);
    pos[1] = static_cast<std::uint32_t>(y);
    pos[2] = static_cast<std::uint32_t>(z);
    *reinterpret_cast<volatile std::uint8_t*>(base + g_command.id) =
        static_cast<std::uint8_t>(id & 0xFF);
    *reinterpret_cast<volatile std::uint8_t*>(base + g_command.id + 1u) =
        static_cast<std::uint8_t>(meta & 0xFF);
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.out) = 0;
    __atomic_store_n(reinterpret_cast<std::uint32_t*>(base + g_command.entry),
                     g_command.set_stub | 1u, __ATOMIC_RELEASE);
    __atomic_store_n(flag, 1u, __ATOMIC_RELEASE);
    for (int spin = 0; spin < 250; ++spin) {
        if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) == 0) {
            return *reinterpret_cast<volatile std::uint32_t*>(base + g_command.out) != 0;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return false;
}

bool ModPostPlayerAction(std::uint32_t function, int argument, std::uint32_t this_value) {
    std::lock_guard<std::mutex> command_lock(g_command_lock);
    if (!g_command.ready || g_command.arena == nullptr || function == 0) {
        return false;
    }
    auto* base = g_command.arena->Base();
    auto* flag = reinterpret_cast<std::uint32_t*>(base + g_command.flag);
    // O tick pode estar no meio de um pedido anterior (o FOV do zoom posta a
    // cada 100 ms). Esperar alguns milissegundos vale mais que perder a troca
    // de perspectiva, que só acontece no toque.
    for (int spin = 0; spin < 100; ++spin) {
        if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) == 0) {
            break;
        }
        std::this_thread::sleep_for(std::chrono::microseconds(100));
    }
    if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) != 0) {
        return false;
    }
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_fn) = function;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_arg) =
        static_cast<std::uint32_t>(argument);
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_out) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_this) = this_value;
    const std::uint32_t stub =
        this_value != 0 ? g_command.action_stub_this : g_command.action_stub;
    __atomic_store_n(reinterpret_cast<std::uint32_t*>(base + g_command.entry),
                     stub | 1u, __ATOMIC_RELEASE);
    __atomic_store_n(flag, 1u, __ATOMIC_RELEASE);
    return true;
}

// `PlayerLook` e `ModSetPlayerLook` usam os mesmos dois campos que
// `Entity::setRot` grava no 1.2.8 (yaw em +0xb8, pitch em +0xbc). Não chamam o
// guest: o dump do `setRot` mostra que são exatamente esses, e o tick do jogo lê
// os dois a cada frame.
bool PlayerLook(float* yaw, float* pitch) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr || yaw == nullptr || pitch == nullptr) {
        return false;
    }
    const auto found = g_entries.find("LocalPlayer");
    if (found == g_entries.end()) {
        return false;
    }
    const auto self = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.this_cell);
    if (self == 0 || self == kUnknown) {
        return false;
    }
    // `Vec2` de rotação: x (pitch) em +0xb8, y (yaw) em +0xbc -- é o que
    // `Entity::setRot` grava e o que `getRotation` devolve.
    constexpr std::uint32_t kPitchOffset = 0xB8u;
    constexpr std::uint32_t kYawOffset = 0xBCu;
    if (!g_arena->IsMapped(self + kPitchOffset, sizeof(float) * 2u)) {
        return false;
    }
    std::memcpy(pitch, g_arena->Base() + self + kPitchOffset, sizeof(float));
    std::memcpy(yaw, g_arena->Base() + self + kYawOffset, sizeof(float));
    return true;
}

bool ModSetPlayerLook(float yaw, float pitch) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return false;
    }
    const auto found = g_entries.find("LocalPlayer");
    if (found == g_entries.end()) {
        return false;
    }
    const auto self = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.this_cell);
    if (self == 0 || self == kUnknown) {
        return false;
    }
    constexpr std::uint32_t kPitchOffset = 0xB8u;
    constexpr std::uint32_t kYawOffset = 0xBCu;
    if (!g_arena->IsMapped(self + kPitchOffset, sizeof(float) * 2u)) {
        return false;
    }
    std::memcpy(g_arena->Base() + self + kPitchOffset, &pitch, sizeof(float));
    std::memcpy(g_arena->Base() + self + kYawOffset, &yaw, sizeof(float));
    return true;
}

// Instala a captura do `Options` em `getGamma` na primeira vez que o botão é
// usado, e não no arranque: durante a geração do mundo o getter é chamado numa
// thread de carga, e o desvio ali travava o jogo em "Gerando mundo". Com o
// mundo já carregado a captura é segura (é a mesma que funcionava antes).
bool EnsureOptionsCapture() {
    GuestArena* arena = nullptr;
    void* image = nullptr;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        arena = g_arena;
        image = g_image;
    }
    if (arena == nullptr || image == nullptr) {
        return false;
    }
    const std::uint32_t getter = GameHookAddress("_ZNK7Options8getGammaEv");
    if (getter == 0) {
        return false;
    }
    InstallGameCapture(*arena, image, getter, "options");
    return CapturedThis("options") != 0;
}

bool ModSetPerspective(int perspective) {
    if (perspective < 0 || perspective > 2) {
        return false;
    }
    const std::uint32_t function =
        GameHookAddress("_ZN7Options24setPlayerViewPerspectiveEi");
    if (function == 0) {
        return false;
    }
    std::uint32_t options = CapturedThis("options");
    if (options == 0) {
        // Primeiro toque: arma a captura agora. O valor só aparece no próximo
        // quadro; o Kotlin tenta de novo enquanto o botão está pressionado.
        EnsureOptionsCapture();
        options = CapturedThis("options");
    }
    if (options == 0) {
        return false;
    }
    // O `blx` do stub troca de estado pelo bit 0: sem ele a chamada cai em ARM.
    return ModPostPlayerAction(function | 1u, perspective, options);
}

bool InstallFreelookCamera(GuestArena& arena, void* image_base, std::uint32_t setup_camera,
                           std::uint32_t player_cell) {
    if (image_base == nullptr || setup_camera == 0 || player_cell == 0) {
        return false;
    }
    if ((setup_camera & 1u) == 0) {
        g_last_error = "setupCamera não é Thumb";
        return false;
    }
    const std::uint32_t at = setup_camera & ~1u;
    if ((at & 3u) != 0) {
        g_last_error = "setupCamera não alinhado em 4 bytes";
        return false;
    }
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_camera.ready) {
        return true;
    }
    auto* base = static_cast<std::byte*>(image_base);
    const auto* halfwords = reinterpret_cast<const std::uint16_t*>(base + at);
    const char* why = "";
    if (!ThumbPatchable(halfwords, &why)) {
        g_last_error = why;
        return false;
    }
    std::uint32_t code = 0;
    std::uint32_t cells = 0;
    if (!ReservePages(arena, &code, &cells)) {
        g_last_error = "sem página livre no guest para a câmera";
        return false;
    }
    const std::uint32_t originals[4] = {halfwords[0], halfwords[1], halfwords[2], halfwords[3]};
    g_camera.target = at;
    g_camera.original[0] = originals[0] | (originals[1] << 16);
    g_camera.original[1] = originals[2] | (originals[3] << 16);
    g_camera.stub = code + 0x40u;
    g_camera.trampoline = code + 0x100u;
    g_camera.active = cells;
    g_camera.free = cells + 4u;
    g_camera.saved = cells + 12u;
    g_camera.player = player_cell;
    // `saved` agora guarda atual e anterior (16 bytes); o lrp vem depois para
    // não sobrescrever a rotação anterior.
    g_camera.lrp = cells + 44u;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.lrp) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.active) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.free) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.free + 4u) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.saved) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.saved + 4u) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.saved + 8u) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_camera.saved + 12u) = 0;
    // O `blx` escolhe ARM/Thumb pelo bit 0 do destino: sem ele o trampolim era
    // executado em ARM e o guest levantava exceção no primeiro `push`.
    BuildCameraSwapStub(base, g_camera.stub, g_camera.trampoline | 1u, g_camera.active,
                        g_camera.free, g_camera.saved, player_cell, g_camera.lrp);
    StubBuilder trampoline;
    trampoline.Start(base, g_camera.trampoline);
    for (std::size_t index = 0; index < 4; ++index) {
        trampoline.Emit(originals[index]);
    }
    trampoline.EmitAbsoluteJump((at + 8u) | 1u);
    trampoline.Finish();
    if (!PatchThumbJump(base, at, g_camera.stub)) {
        g_last_error = "página do setupCamera não aceita escrita";
        return false;
    }
    // A câmera também lê a rotação interpolada (atual + anterior). O stub
    // acima cobre o setupCamera; este cobre quem interpola fora dele, que era
    // a troca visível entre a câmera livre e a antiga. Se o símbolo não existir
    // ou o prólogo não for copiável, o freelook continua pelo setupCamera.
    // O desvio global de rotação fazia a cabeça seguir a câmera. A rotação
    // anterior agora é trocada dentro do setupCamera, então a interpolação da
    // câmera usa os dois ângulos livres e o modelo continua com os salvos.
    const std::uint32_t rotation_symbol = 0;
    if (rotation_symbol != 0) {
        const std::uint32_t rotation_at = rotation_symbol & ~1u;
        const auto* rotation_halfwords =
            reinterpret_cast<const std::uint16_t*>(base + rotation_at);
        const char* rotation_why = "";
        if ((rotation_at & 3u) == 0 && ThumbPatchable(rotation_halfwords, &rotation_why)) {
            g_camera.rotation_stub = code + 0x140u;
            g_camera.rotation_trampoline = code + 0x1C0u;
            const std::uint32_t rotation_originals[4] = {
                rotation_halfwords[0], rotation_halfwords[1],
                rotation_halfwords[2], rotation_halfwords[3],
            };
            BuildRotationSwapStub(base, g_camera.rotation_stub,
                                  g_camera.rotation_trampoline,
                                  g_camera.active, g_camera.free, player_cell);
            StubBuilder rotation_trampoline;
            rotation_trampoline.Start(base, g_camera.rotation_trampoline);
            for (std::size_t index = 0; index < 4; ++index) {
                rotation_trampoline.Emit(rotation_originals[index]);
            }
            rotation_trampoline.EmitAbsoluteJump((rotation_at + 8u) | 1u);
            rotation_trampoline.Finish();
            if (PatchThumbJump(base, rotation_at, g_camera.rotation_stub)) {
                ARMBAT_LOG_INFO("Armbat", "rotação livre instalada (stub 0x%08x)",
                                g_camera.rotation_stub);
            } else {
                ARMBAT_LOG_INFO("Armbat", "rotação livre recusada: %s", rotation_why);
            }
        } else {
            ARMBAT_LOG_INFO("Armbat", "rotação livre não copiável: %s", rotation_why);
        }
    }
    g_camera.arena = &arena;
    // Cabeça travada: o `getInterpolatedRotation` devolve o pitch livre para a
    // câmera, mas o mesmo valor alimenta o modelo. O setupAnim do jogador é o
    // ponto em que a cabeça recebe esse pitch; aqui ele volta para a rotação
    // salva enquanto o botão está pressionado.
    // Desativado na revisão: este desvio mexia no modelo e deixava o jogo
    // instável. O caminho da câmera não depende dele.
    const std::uint32_t head_symbol = 0;
    if (head_symbol != 0) {
        const std::uint32_t head_at = head_symbol & ~1u;
        const auto* head_halfwords = reinterpret_cast<const std::uint16_t*>(base + head_at);
        const char* head_why = "";
        if ((head_at & 3u) == 0 && ThumbPatchable(head_halfwords, &head_why)) {
            g_camera.head_stub = code + 0x240u;
            g_camera.head_trampoline = code + 0x2C0u;
            const std::uint32_t head_originals[4] = {
                head_halfwords[0], head_halfwords[1],
                head_halfwords[2], head_halfwords[3],
            };
            BuildHeadLockStub(base, g_camera.head_stub, g_camera.active, g_camera.saved,
                              head_originals, head_at);
            StubBuilder head_trampoline;
            head_trampoline.Start(base, g_camera.head_trampoline);
            for (std::size_t index = 0; index < 4; ++index) {
                head_trampoline.Emit(head_originals[index]);
            }
            head_trampoline.EmitAbsoluteJump((head_at + 8u) | 1u);
            head_trampoline.Finish();
            if (PatchThumbJump(base, head_at, g_camera.head_stub)) {
                ARMBAT_LOG_INFO("Armbat", "cabeça travada no freelook (stub 0x%08x)",
                                g_camera.head_stub);
            } else {
                ARMBAT_LOG_INFO("Armbat", "cabeça não travada: %s", head_why);
            }
        } else {
            ARMBAT_LOG_INFO("Armbat", "cabeça não travada: %s", head_why);
        }
    }
    g_camera.ready = true;
    ARMBAT_LOG_INFO("Armbat", "câmera livre instalada (stub 0x%08x)", g_camera.stub);
    return true;
}

bool SetFreelookCamera(bool active, float yaw, float pitch) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_camera.ready || g_camera.arena == nullptr) {
        return false;
    }
    auto* base = g_camera.arena->Base();
    std::memcpy(base + g_camera.free, &yaw, sizeof yaw);
    std::memcpy(base + g_camera.free + 4u, &pitch, sizeof pitch);
    __atomic_store_n(reinterpret_cast<std::uint32_t*>(base + g_camera.active),
                     active ? 1u : 0u, __ATOMIC_RELEASE);
    return true;
}

bool ModCallPlayerThis(std::uint32_t function, int argument, std::uint32_t this_value,
                       int* result);

// Perspectiva do jogo: pega o Options pelo `LevelRendererPlayer+0xb4c`,
// confirma com o getter (0..2) e só então chama o setter. O getter é a
// validação: se o objeto não for o Options, o valor não faz sentido e nada é
// escrito.
bool ModSetFreelookPerspective(int perspective) {
    if (perspective < 0 || perspective > 2) {
        return false;
    }
    std::uint32_t lrp = 0;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        if (!g_camera.ready || g_camera.arena == nullptr) {
            return false;
        }
        lrp = *reinterpret_cast<const volatile std::uint32_t*>(
            g_camera.arena->Base() + g_camera.lrp);
    }
    if (lrp == 0) {
        return false;
    }
    const std::uint32_t getter = GameHookAddress("_ZNK7Options24getPlayerViewPerspectiveEv");
    const std::uint32_t setter = GameHookAddress("_ZN7Options24setPlayerViewPerspectiveEi");
    if (getter == 0 || setter == 0) {
        return false;
    }
    std::uint32_t options = 0;
    {
        std::lock_guard<std::mutex> lock(g_lock);
        if (!g_camera.arena->IsMapped(lrp + 0xB4Cu, sizeof(std::uint32_t))) {
            return false;
        }
        options = *reinterpret_cast<const volatile std::uint32_t*>(
            g_camera.arena->Base() + lrp + 0xB4Cu);
    }
    if (options == 0 || options == kUnknown) {
        return false;
    }
    int current = -1;
    if (!ModCallPlayerThis(getter, 0, options, &current)) {
        return false;
    }
    if (current < 0 || current > 2) {
        return false;
    }
    if (current == perspective) {
        return true;
    }
    int applied = -1;
    return ModCallPlayerThis(setter, perspective, options, &applied);
}

std::uint32_t CapturedCell(const std::string& name) {
    std::lock_guard<std::mutex> lock(g_lock);
    const auto found = g_entries.find(name);
    return found == g_entries.end() ? 0 : found->second.this_cell;
}

// Igual a `ModCallPlayer`, mas com um `this` explícito: a função roda com r0
// vindo da célula (o Options*), não com o jogador.
bool ModCallPlayerThis(std::uint32_t function, int argument, std::uint32_t this_value,
                       int* result) {
    std::lock_guard<std::mutex> command_lock(g_command_lock);
    if (!g_command.ready || g_command.arena == nullptr || function == 0 ||
        this_value == 0 || result == nullptr) {
        return false;
    }
    auto* base = g_command.arena->Base();
    auto* flag = reinterpret_cast<std::uint32_t*>(base + g_command.flag);
    for (int spin = 0; spin < 100; ++spin) {
        if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) == 0) {
            break;
        }
        std::this_thread::sleep_for(std::chrono::microseconds(100));
    }
    if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) != 0) {
        return false;
    }
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_fn) = function;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_arg) =
        static_cast<std::uint32_t>(argument);
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_out) = 0;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_this) = this_value;
    __atomic_store_n(reinterpret_cast<std::uint32_t*>(base + g_command.entry),
                     g_command.action_stub_this | 1u, __ATOMIC_RELEASE);
    __atomic_store_n(flag, 1u, __ATOMIC_RELEASE);
    for (int spin = 0; spin < 250; ++spin) {
        if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) == 0) {
            *result = static_cast<int>(
                *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_out));
            return true;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return false;
}

bool ModCallPlayer(std::uint32_t function, int argument, int* result) {
    std::lock_guard<std::mutex> command_lock(g_command_lock);
    if (!g_command.ready || g_command.arena == nullptr || function == 0 || result == nullptr) {
        return false;
    }
    auto* base = g_command.arena->Base();
    auto* flag = reinterpret_cast<std::uint32_t*>(base + g_command.flag);
    if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) != 0) {
        return false;
    }
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_fn) = function;
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_arg) =
        static_cast<std::uint32_t>(argument);
    *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_out) = 0;
    __atomic_store_n(reinterpret_cast<std::uint32_t*>(base + g_command.entry),
                     g_command.action_stub | 1u, __ATOMIC_RELEASE);
    __atomic_store_n(flag, 1u, __ATOMIC_RELEASE);
    for (int spin = 0; spin < 250; ++spin) {
        if (__atomic_load_n(flag, __ATOMIC_ACQUIRE) == 0) {
            *result = static_cast<int>(
                *reinterpret_cast<volatile std::uint32_t*>(base + g_command.action_out));
            return true;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return false;
}

bool PlayerEffectCount(int* count) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr || count == nullptr) {
        return false;
    }
    const auto found = g_entries.find("LocalPlayer");
    if (found == g_entries.end()) {
        return false;
    }
    const std::uint32_t self = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + found->second.this_cell);
    if (self == 0 || self == kUnknown || !g_arena->IsMapped(self + 0xf38u, 8u)) {
        return false;
    }
    const auto begin = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + self + 0xf38u);
    const auto end = *reinterpret_cast<const volatile std::uint32_t*>(
        g_arena->Base() + self + 0xf3cu);
    if (end < begin || end - begin > 0x400u || ((end - begin) & 0xFu) != 0u) {
        return false;
    }
    // `getActiveEffectCount` anda o vetor em passos de 16 bytes; o tamanho do
    // vetor é a contagem de efeitos (inclusive os já expirados, que o jogo
    // remove no tick).
    *count = static_cast<int>((end - begin) / 0x10u);
    return true;
}

void ClearGameCaptures() {
    std::lock_guard<std::mutex> lock(g_lock);
    {
        std::lock_guard<std::mutex> command_lock(g_command_lock);
        g_command = CommandState{};
    }
    for (const auto& entry : g_entries) {
        RestoreTarget(entry.second);
    }
    g_entries.clear();
    g_top.clear();
    // A câmera não está em g_entries. Restaurar o setupCamera antes de
    // desmapear a página evita o salto para uma página liberada.
    if (g_camera.ready && g_image != nullptr && g_camera.target != 0) {
        WriteCode(g_image, g_camera.target, g_camera.original, 2);
    }
    g_camera = CameraSwap{};
    if (g_arena != nullptr) {
        for (const auto& [base, size] : g_pages) {
            g_arena->Unmap(base, size);
        }
    }
    g_pages.clear();
    g_last_error.clear();
    g_arena = nullptr;
    g_image = nullptr;
}

}  // namespace armbat
