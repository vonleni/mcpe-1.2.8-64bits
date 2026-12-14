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
// Última recusa, para o status: um 0 sem motivo obriga a abrir o logcat.
std::string g_last_error;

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
    g_last_error.clear();

    FILE* file = std::fopen(path.c_str(), "r");
    if (file == nullptr) {
        g_last_error = "mapa não encontrado: " + path;
        return 0;
    }
    std::string text;
    char buffer[1024];
    while (std::size_t read = std::fread(buffer, 1, sizeof(buffer), file)) {
        text.append(buffer, read);
    }
    std::fclose(file);

    HookMap map;
    bool in_hooks = false;
    std::size_t start = 0;
    while (start <= text.size()) {
        const std::size_t end = text.find('\n', start);
        const std::string line = text.substr(start, end == std::string::npos ? std::string::npos
                                                                             : end - start);
        if (line.find("\"module\"") != std::string::npos) {
            map.module = ValueFor(line, "module");
        } else if (line.find("\"version\"") != std::string::npos) {
            map.version = ValueFor(line, "version");
        } else if (line.find("\"hooks\"") != std::string::npos) {
            // Só o dicionário `hooks` carrega símbolos; um `:` de header antes
            // dele não pode virar nome de função.
            in_hooks = true;
        } else if (in_hooks && line.find(':') != std::string::npos) {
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
        g_last_error = "mapa sem símbolos (formato inesperado?): " + path;
        ARMBAT_LOG_INFO("Armbat", "hooks: %s sem nenhum símbolo", path.c_str());
        return 0;
    }
    if (map.module.empty()) {
        map.module = "libminecraftpe.so";
    }
    // Sem a versão instalada não há como saber se os deslocamentos valem:
    // aplicar um mapa de outro build salta para o meio de uma instrução. Falha
    // fechada é mais útil que um hook que derruba o jogo às vezes.
    if (installed_version.empty()) {
        g_last_error = "versão do jogo não informada; mapa não aplicado";
        ARMBAT_LOG_INFO("Armbat", "hooks: versão do jogo desconhecida -- mapa ignorado");
        return 0;
    }
    if (!map.version.empty() && map.version != installed_version) {
        g_last_error = "mapa é da versão " + map.version + ", jogo é " + installed_version;
        ARMBAT_LOG_INFO("Armbat", "hooks: mapa é da versão %s, jogo é %s -- ignorado",
                        map.version.c_str(), installed_version.c_str());
        return 0;
    }

    // A base vem da tabela de imagens do próprio carregador do guest: é o
    // mmap que o jogo fez, não um palpite nosso.
    std::uint32_t module_size = 0;
    for (const GuestModule& module : GuestModules()) {
        if (BaseName(module.path) == map.module) {
            map.base = module.base;
            module_size = module.end - module.base;
            break;
        }
    }
    if (map.base == 0) {
        g_last_error = map.module + " não está carregado";
        ARMBAT_LOG_INFO("Armbat", "hooks: %s não está carregado", map.module.c_str());
        return 0;
    }
    // Um offset fora da imagem é um símbolo de outro build ou um asset
    // corrompido; aceitar o resto do mapa esconderia exatamente o símbolo que
    // interessa.
    for (const auto& [name, offset] : map.entries) {
        if (offset >= module_size) {
            char buffer[160];
            std::snprintf(buffer, sizeof buffer,
                          "%s+0x%x fora da imagem (tamanho 0x%x)", name.c_str(), offset,
                          module_size);
            g_last_error = buffer;
            ARMBAT_LOG_INFO("Armbat", "hooks: %s -- mapa ignorado", buffer);
            return 0;
        }
    }
    map.loaded = true;
    const std::size_t count = map.entries.size();
    ARMBAT_LOG_INFO("Armbat", "hooks: %zu símbolos de %s (versão %s, base 0x%08x, tamanho 0x%x)",
                    count, map.module.c_str(), map.version.c_str(), map.base, module_size);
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
    char buffer[96];
    std::snprintf(buffer, sizeof buffer, "%s base 0x%08x, %zu símbolos", g_map.module.c_str(),
                  g_map.base, g_map.entries.size());
    return buffer;
}

std::string GameHooksMapVersion() {
    std::lock_guard<std::mutex> lock(g_lock);
    return g_map.loaded ? g_map.version : std::string();
}

std::string GameHooksLastError() {
    std::lock_guard<std::mutex> lock(g_lock);
    return g_last_error;
}

void ClearGameHooks() {
    std::lock_guard<std::mutex> lock(g_lock);
    g_map = HookMap{};
    g_last_error.clear();
}

}  // namespace armbat
