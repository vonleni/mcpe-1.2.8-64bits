#include "armbat/game_capture.h"

#include <cmath>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include <sys/mman.h>

#include "armbat/game_hooks.h"
#include "armbat/guest_arena.h"
#include "armbat/log.h"

namespace armbat {
namespace {

constexpr std::uint32_t kUnknown = 0xFFFFFFFFu;
constexpr std::uint32_t kPage = 0x1000u;
// Duas páginas: código em uma, células na outra. Ficam longe do que o loader usa
// (imagem baixa, heap logo acima, pilhas no topo) e a escolha é confirmada com
// IsCommitted antes de mapear.
constexpr std::uint32_t kFirstCandidate = 0xE0000000u;
constexpr std::uint32_t kLastCandidate = 0x80000000u;
constexpr std::uint32_t kStep = 0x10000u;
constexpr std::uint32_t kCodeStart = 0x40u;
constexpr std::uint32_t kBlockSize = 64u;
constexpr std::uint32_t kMaxBlocks = (kPage - kCodeStart) / kBlockSize;

struct Capture {
    std::uint32_t target = 0;
    std::uint32_t stub = 0;
    std::uint32_t cell = 0;
};

std::mutex g_lock;
GuestArena* g_arena = nullptr;
void* g_image = nullptr;
std::uint32_t g_code = 0;
std::uint32_t g_cells = 0;
std::size_t g_used = 0;
std::unordered_map<std::string, Capture> g_captures;

struct Probe {
    std::uint32_t stub = 0;
    std::uint32_t this_cell = 0;
    std::uint32_t value_cell = 0;
};

std::unordered_map<std::string, Probe> g_probes;

// Instrução que depende do PC do lugar onde está: copiada para outro endereço,
// ela lê o endereço errado. Desviar uma função assim quebraria a função em vez
// de observá-la, então a recusa é parte do contrato.
bool ReliesOnPc(std::uint32_t word) {
    // B, BL, BLX imediato.
    if ((word & 0x0E000000u) == 0x0A000000u) {
        return true;
    }
    // LDR/STR com Rn = r15 (literal pool).
    if ((word & 0x0C000000u) == 0x04000000u && ((word >> 16) & 0xFu) == 0xFu) {
        return true;
    }
    // Processamento de dados lendo ou escrevendo r15.
    if ((word & 0x0C000000u) == 0x00000000u && (((word >> 16) & 0xFu) == 0xFu || ((word >> 12) & 0xFu) == 0xFu)) {
        return true;
    }
    return false;
}

bool ReservePages(GuestArena& arena) {
    for (std::uint32_t at = kFirstCandidate; at >= kLastCandidate; at -= kStep) {
        if (arena.IsCommitted(at, kPage * 2)) {
            continue;
        }
        if (!arena.Map(at, kPage * 2)) {
            continue;
        }
        if (!arena.Protect(at, kPage, PROT_READ | PROT_EXEC)) {
            arena.Unmap(at, kPage * 2);
            continue;
        }
        // A célula nasce com o sentinela: zero é um r0 possível, e "ainda não
        // chamado" não pode ser confundido com "capturou zero".
        auto* cells = reinterpret_cast<std::uint32_t*>(arena.Base() + at + kPage);
        std::memset(cells, 0xFF, kPage);
        g_code = at;
        g_cells = at + kPage;
        g_arena = &arena;
        return true;
    }
    return false;
}

}  // namespace

bool PrepareGameCaptures(GuestArena& arena) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == &arena && g_code != 0) {
        return true;
    }
    g_used = 0;
    if (!ReservePages(arena)) {
        ARMBAT_LOG_INFO("Armbat", "capture: nenhuma faixa livre de 8 KiB no guest");
        return false;
    }
    ARMBAT_LOG_INFO("Armbat", "capture: código 0x%08x, células 0x%08x", g_code, g_cells);
    return true;
}

GameCaptureResult InstallGameCapture(GuestArena& arena, void* image_base,
                                     std::uint32_t target, const std::string& name) {
    GameCaptureResult result;
    if (image_base == nullptr || target == 0) {
        result.reason = "símbolo ausente do mapa";
        return result;
    }
    if ((target & 3u) != 0) {
        result.reason = "alvo não está alinhado em 4 bytes (ou é Thumb)";
        return result;
    }
    if (!PrepareGameCaptures(arena)) {
        result.reason = "sem página de código no guest";
        return result;
    }

    std::lock_guard<std::mutex> lock(g_lock);
    const auto existing = g_captures.find(name);
    if (existing != g_captures.end()) {
        result.ok = true;
        result.stub = existing->second.stub;
        result.cell = existing->second.cell;
        result.reason = "já instalado";
        return result;
    }
    if (g_used >= kMaxBlocks) {
        result.reason = "página de stubs cheia";
        return result;
    }

    auto* words = reinterpret_cast<std::uint32_t*>(static_cast<unsigned char*>(image_base) + target);
    const std::uint32_t first = words[0];
    const std::uint32_t second = words[1];
    if (ReliesOnPc(first) || ReliesOnPc(second)) {
        result.reason = "prólogo usa o PC e não pode ser copiado";
        return result;
    }

    const std::uint32_t stub = g_code + kCodeStart + static_cast<std::uint32_t>(g_used) * kBlockSize;
    const std::uint32_t cell = g_cells + static_cast<std::uint32_t>(g_used) * 4u;
    const std::int64_t branch = (static_cast<std::int64_t>(target) + 8) -
                                (static_cast<std::int64_t>(stub) + 32);
    if (branch % 4 != 0 || branch < -(1 << 25) * 4 || branch > ((1 << 25) - 1) * 4) {
        result.reason = "alvo longe demais para um desvio direto";
        return result;
    }
    const std::uint32_t branch_word = 0xEA000000u |
        (static_cast<std::uint32_t>(branch >> 2) & 0x00FFFFFFu);

    auto* code = reinterpret_cast<std::uint32_t*>(arena.Base() + stub);
    code[0] = 0xE92D400Fu;   // push {r0-r3, lr}
    code[1] = 0xE59F1014u;   // ldr r1, [pc, #20]
    code[2] = 0xE5810000u;   // str r0, [r1]
    code[3] = 0xE8BD400Fu;   // pop {r0-r3, lr}
    code[4] = first;
    code[5] = second;
    code[6] = branch_word;
    code[7] = 0xE1A00000u;   // nop
    code[8] = cell;
    __builtin___clear_cache(reinterpret_cast<char*>(code),
                            reinterpret_cast<char*>(code) + kBlockSize);

    if (!PatchGameHook(image_base, target, stub)) {
        result.reason = "patch recusado";
        return result;
    }
    g_used += 1;
    g_captures[name] = Capture{target, stub, cell};
    result.ok = true;
    result.stub = stub;
    result.cell = cell;
    result.displaced[0] = first;
    result.displaced[1] = second;
    ARMBAT_LOG_INFO("Armbat", "capture: %s alvo 0x%08x stub 0x%08x célula 0x%08x (%08x %08x)",
                    name.c_str(), target, stub, cell, first, second);
    return result;
}

std::uint32_t CapturedThis(const std::string& name) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return 0;
    }
    const auto found = g_captures.find(name);
    if (found == g_captures.end()) {
        return 0;
    }
    const auto value = *reinterpret_cast<const std::uint32_t*>(g_arena->Base() + found->second.cell);
    return value == kUnknown ? 0 : value;
}

std::string GameCaptureReport() {
    std::lock_guard<std::mutex> lock(g_lock);
    std::size_t captured = 0;
    for (const auto& entry : g_captures) {
        const auto value = *reinterpret_cast<const std::uint32_t*>(g_arena->Base() + entry.second.cell);
        if (value != kUnknown) {
            captured += 1;
        }
    }
    for (const auto& entry : g_probes) {
        const auto value = *reinterpret_cast<const std::uint32_t*>(g_arena->Base() + entry.second.this_cell);
        if (value != kUnknown) {
            captured += 1;
        }
    }
    return std::to_string(g_captures.size() + g_probes.size()) + " stubs, " + std::to_string(captured) + " capturados";
}

GameProbeResult InstallValueProbe(GuestArena& arena, void* image_base,
                                  std::uint32_t tick_target, std::uint32_t function_target,
                                  const std::string& name) {
    GameProbeResult result;
    if (image_base == nullptr || tick_target == 0 || function_target == 0) {
        result.reason = "símbolo ausente do mapa";
        return result;
    }
    if ((tick_target & 3u) != 0) {
        result.reason = "alvo do tick não está alinhado";
        return result;
    }
    if (!PrepareGameCaptures(arena)) {
        result.reason = "sem página de código no guest";
        return result;
    }

    std::lock_guard<std::mutex> lock(g_lock);
    const auto existing = g_probes.find(name);
    if (existing != g_probes.end()) {
        result.ok = true;
        result.stub = existing->second.stub;
        result.this_cell = existing->second.this_cell;
        result.value_cell = existing->second.value_cell;
        result.reason = "já instalado";
        return result;
    }
    if (g_used >= kMaxBlocks) {
        result.reason = "página de stubs cheia";
        return result;
    }

    auto* words = reinterpret_cast<std::uint32_t*>(static_cast<unsigned char*>(image_base) + tick_target);
    const std::uint32_t first = words[0];
    const std::uint32_t second = words[1];
    if (ReliesOnPc(first) || ReliesOnPc(second)) {
        result.reason = "prólogo usa o PC e não pode ser copiado";
        return result;
    }

    const std::uint32_t stub = g_code + kCodeStart + static_cast<std::uint32_t>(g_used) * kBlockSize;
    const std::uint32_t this_cell = g_cells + static_cast<std::uint32_t>(g_used) * 8u;
    const std::uint32_t value_cell = this_cell + 4u;
    const std::int64_t branch = (static_cast<std::int64_t>(tick_target) + 8) -
                                (static_cast<std::int64_t>(stub) + 48);
    if (branch % 4 != 0 || branch < -(1 << 25) * 4 || branch > ((1 << 25) - 1) * 4) {
        result.reason = "alvo longe demais para um desvio direto";
        return result;
    }
    const std::uint32_t branch_word = 0xEA000000u |
        (static_cast<std::uint32_t>(branch >> 2) & 0x00FFFFFFu);

    // Gráfico das cargas: cada `ldr rX,[pc,#n]` usa PC = endereço+8, então n é
    // `literal - (endereço + 8)`. Os literais ficam depois do desvio.
    const std::uint32_t ldr_this = 0xE59F1000u | static_cast<std::uint32_t>((48 - (4 + 8)) & 0xFFFu);
    const std::uint32_t ldr_fn = 0xE59F4000u | static_cast<std::uint32_t>((56 - (12 + 8)) & 0xFFFu);
    const std::uint32_t ldr_value = 0xE59F2000u | static_cast<std::uint32_t>((52 - (20 + 8)) & 0xFFFu);

    auto* code = reinterpret_cast<std::uint32_t*>(arena.Base() + stub);
    code[0] = 0xE92D401Fu;   // push {r0-r4, lr}
    code[1] = ldr_this;      // ldr r1, [pc, #36]
    code[2] = 0xE5810000u;   // str r0, [r1]
    code[3] = ldr_fn;        // ldr r4, [pc, #36]
    code[4] = 0xE12FFF34u;   // blx r4
    code[5] = ldr_value;     // ldr r2, [pc, #24]
    code[6] = 0xED820A00u;   // vstr s0, [r2]
    code[7] = 0xE8BD401Fu;   // pop {r0-r4, lr}
    code[8] = first;
    code[9] = second;
    code[10] = branch_word;
    code[11] = 0xE1A00000u;  // nop
    code[12] = this_cell;
    code[13] = value_cell;
    code[14] = function_target;
    code[15] = 0xE1A00000u;
    __builtin___clear_cache(reinterpret_cast<char*>(code),
                            reinterpret_cast<char*>(code) + kBlockSize);

    if (!PatchGameHook(image_base, tick_target, stub)) {
        result.reason = "patch recusado";
        return result;
    }
    g_used += 1;
    g_probes[name] = Probe{stub, this_cell, value_cell};
    result.ok = true;
    result.stub = stub;
    result.this_cell = this_cell;
    result.value_cell = value_cell;
    ARMBAT_LOG_INFO("Armbat", "probe: %s tick 0x%08x fn 0x%08x stub 0x%08x célula 0x%08x",
                    name.c_str(), tick_target, function_target, stub, value_cell);
    return result;
}

float CapturedFloat(const std::string& name) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (g_arena == nullptr) {
        return std::numeric_limits<float>::quiet_NaN();
    }
    const auto found = g_probes.find(name);
    if (found == g_probes.end()) {
        return std::numeric_limits<float>::quiet_NaN();
    }
    return *reinterpret_cast<const float*>(g_arena->Base() + found->second.value_cell);
}

bool HasCapturedFloat(const std::string& name) {
    return !std::isnan(CapturedFloat(name));
}

void ClearGameCaptures() {
    std::lock_guard<std::mutex> lock(g_lock);
    g_captures.clear();
    g_probes.clear();
    g_used = 0;
}

}  // namespace armbat
