#include "armbat/game_hooks.h"

#include <cstdio>
#include <array>
#include <mutex>
#include <unordered_map>
#include <utility>
#include <vector>

#include <android/log.h>

#include "armbat/guest_modules.h"
#include "armbat/log.h"

namespace armbat {
namespace {

struct HookMap {
    std::string module;
    std::string version;
    std::unordered_map<std::string, std::uint32_t> entries;
    std::uint32_t base = 0;
    bool loaded = false;
};

std::mutex g_lock;
HookMap g_map;

std::string Trim(const std::string& text) {
    std::size_t first = 0;
    std::size_t last = text.size();
    while (first < last && (text[first] == ' ' || text[first] == '\t' || text[first] == '\r' ||
                            text[first] == '\n' || text[first] == '"')) {
        ++first;
    }
    while (last > first && (text[last - 1] == ' ' || text[last - 1] == '\t' ||
                            text[last - 1] == '\r' || text[last - 1] == '\n' ||
                            text[last - 1] == '"' || text[last - 1] == ',')) {
        --last;
    }
    return text.substr(first, last - first);
}

// O mapa é pequeno e de autoria própria: um parser de JSON de verdade custaria
// uma dependência inteira por um objeto raso de duas chaves e um dicionário.
std::string ValueFor(const std::string& line, const std::string& key) {
    const std::string needle = "\"" + key + "\"";
    const std::size_t at = line.find(needle);
    if (at == std::string::npos) {
        return {};
    }
    const std::size_t colon = line.find(':', at + needle.size());
    if (colon == std::string::npos) {
        return {};
    }
    return Trim(line.substr(colon + 1));
}

// "0x1234" ou 1234: o Ghidra exporta em hexadecimal, o olho humano às vezes
// edita em decimal.
bool ParseOffset(const std::string& text, std::uint32_t* out) {
    if (text.empty()) {
        return false;
    }
    try {
        std::size_t used = 0;
        const unsigned long value = std::stoul(text, &used, 0);
        if (used != text.size()) {
            return false;
        }
        *out = static_cast<std::uint32_t>(value);
        return true;
    } catch (...) {
        return false;
    }
}

std::string BaseName(const std::string& path) {
    const std::size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

}  // namespace

std::size_t LoadGameHooks(const std::string& path, const std::string& installed_version) {
    std::lock_guard<std::mutex> lock(g_lock);
    g_map = HookMap{};

    FILE* file = std::fopen(path.c_str(), "r");
    if (file == nullptr) {
        return 0;
    }
    std::string text;
    char buffer[1024];
    while (std::size_t read = std::fread(buffer, 1, sizeof(buffer), file)) {
        text.append(buffer, read);
    }
    std::fclose(file);

    HookMap map;
    std::size_t start = 0;
    while (start <= text.size()) {
        const std::size_t end = text.find('\n', start);
        const std::string line = text.substr(start, end == std::string::npos ? std::string::npos
                                                                             : end - start);
        if (line.find("\"module\"") != std::string::npos) {
            map.module = ValueFor(line, "module");
        } else if (line.find("\"version\"") != std::string::npos) {
            map.version = ValueFor(line, "version");
        } else if (line.find(':') != std::string::npos &&
                   line.find("\"hooks\"") == std::string::npos) {
            const std::size_t key_end = line.find('"', line.find('"') + 1);
            if (key_end != std::string::npos) {
                const std::string name = Trim(line.substr(line.find('"') + 1,
                                                          key_end - line.find('"') - 1));
                std::uint32_t offset = 0;
                if (ParseOffset(ValueFor(line, name), &offset) && offset != 0) {
                    map.entries[name] = offset;
                }
            }
        }
        if (end == std::string::npos) {
            break;
        }
        start = end + 1;
    }

    if (map.entries.empty()) {
        ARMBAT_LOG_INFO("Armbat", "hooks: %s sem nenhum símbolo", path.c_str());
        return 0;
    }
    if (map.module.empty()) {
        map.module = "libminecraftpe.so";
    }
    if (!map.version.empty() && !installed_version.empty() && map.version != installed_version) {
        ARMBAT_LOG_INFO("Armbat", "hooks: mapa é da versão %s, jogo é %s -- ignorado",
                        map.version.c_str(), installed_version.c_str());
        return 0;
    }

    // A base vem da tabela de imagens do próprio carregador do guest: é o
    // mmap que o jogo fez, não um palpite nosso.
    for (const GuestModule& module : GuestModules()) {
        if (BaseName(module.path) == map.module) {
            map.base = module.base;
            break;
        }
    }
    if (map.base == 0) {
        ARMBAT_LOG_INFO("Armbat", "hooks: %s não está carregado", map.module.c_str());
        return 0;
    }
    map.loaded = true;
    const std::size_t count = map.entries.size();
    ARMBAT_LOG_INFO("Armbat", "hooks: %zu símbolos de %s (versão %s, base 0x%08x)", count,
                    map.module.c_str(), map.version.c_str(), map.base);
    g_map = std::move(map);
    return count;
}

std::uint32_t GameHookAddress(const std::string& name) {
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_map.loaded) {
        return 0;
    }
    const auto found = g_map.entries.find(name);
    if (found == g_map.entries.end()) {
        return 0;
    }
    return g_map.base + found->second;
}

std::string GameHooksReport() {
    std::lock_guard<std::mutex> lock(g_lock);
    if (!g_map.loaded) {
        return "nenhum mapa carregado";
    }
    return g_map.module + " base 0x" + std::to_string(g_map.base) + ", " +
           std::to_string(g_map.entries.size()) + " símbolos";
}

namespace {

// O que foi trocado, para poder voltar atrás: alvo -> oito bytes originais.
std::mutex g_patch_lock;
std::unordered_map<std::uint32_t, std::array<std::uint32_t, 2>> g_originals;

}  // namespace

bool PatchGameHook(void* image_base, std::uint32_t target, std::uint32_t stub) {
    if (image_base == nullptr || target == 0 || stub == 0) {
        return false;
    }
    // Duas instruções e quatro bytes alinhados: qualquer outra coisa é um alvo
    // que não é começo de função.
    if ((target & 3u) != 0) {
        return false;
    }
    auto* words = reinterpret_cast<std::uint32_t*>(static_cast<unsigned char*>(image_base) + target);
    std::lock_guard<std::mutex> lock(g_patch_lock);
    if (g_originals.count(target) == 0) {
        g_originals[target] = {words[0], words[1]};
    }
    // ldr pc, [pc, #-4]: o literal está nos quatro bytes seguintes.
    words[0] = 0xE51FF004u;
    words[1] = stub;
    __builtin___clear_cache(reinterpret_cast<char*>(words),
                            reinterpret_cast<char*>(words) + 8);
    ARMBAT_LOG_INFO("Armbat", "hooks: patch 0x%08x -> stub 0x%08x", target, stub);
    return true;
}

bool UnpatchGameHook(void* image_base, std::uint32_t target) {
    if (image_base == nullptr) {
        return false;
    }
    auto* words = reinterpret_cast<std::uint32_t*>(static_cast<unsigned char*>(image_base) + target);
    std::lock_guard<std::mutex> lock(g_patch_lock);
    const auto found = g_originals.find(target);
    if (found == g_originals.end()) {
        return false;
    }
    words[0] = found->second[0];
    words[1] = found->second[1];
    __builtin___clear_cache(reinterpret_cast<char*>(words),
                            reinterpret_cast<char*>(words) + 8);
    g_originals.erase(found);
    return true;
}

void ClearGameHooks() {
    std::lock_guard<std::mutex> lock(g_lock);
    g_map = HookMap{};
}

}  // namespace armbat
