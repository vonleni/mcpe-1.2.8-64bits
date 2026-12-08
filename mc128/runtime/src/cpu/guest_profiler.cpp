#include "armbat/guest_profiler.h"

#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <algorithm>
#include <cstdio>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "armbat/guest_modules.h"
#include "armbat/log.h"

namespace armbat {
namespace {

// Quantas amostras entre dois relatórios. Uma amostra por bloco traduzido, então
// isto é uma linha a cada poucos segundos de jogo.
constexpr std::uint64_t kReportEvery = 4'000'000;
// Um histograma por thread não pode crescer sem limite: um jogo que passa por
// código gerado em massa encheria a memória com PCs que aparecem uma vez.
constexpr std::size_t kMaxPagesPerThread = 8192;
constexpr std::uint32_t kPageShift = 12;

struct ThreadCounters {
    std::unordered_map<std::uint32_t, std::uint64_t> pages;
    std::uint64_t samples = 0;
    pid_t tid = 0;
};

struct Profiler {
    std::mutex mutex;
    // Nunca liberados: uma thread do guest que morre no meio do jogo deixaria um
    // ponteiro pendurado no relatório seguinte, e o vazamento é de um histograma
    // por thread -- 256 threads no limite do container.
    std::vector<ThreadCounters*> threads;
    std::uint64_t samples = 0;
    std::uint64_t next_report = 0;
};

Profiler& Instance() {
    static Profiler profiler;
    return profiler;
}

// Por thread, sem lock: um mutex por bloco traduzido serializa as threads do
// guest e faz qualquer spin-loop dominar o histograma. Isto é o caminho quente
// do perfil, não do jogo: só existe quando debug.armbat.pcsample=1.
thread_local ThreadCounters* t_counters = nullptr;

bool ReadSwitch() {
    char value[92] = {};
    return ::__system_property_get("debug.armbat.pcsample", value) > 0 && value[0] == '1';
}

void ReportLocked(Profiler& profiler, const char* why) {
    std::unordered_map<std::uint32_t, std::uint64_t> merged;
    for (const ThreadCounters* counters : profiler.threads) {
        if (counters == nullptr) {
            continue;
        }
        for (const auto& [page, count] : counters->pages) {
            merged[page] += count;
        }
    }
    if (merged.empty() || profiler.samples == 0) {
        return;
    }

    {
        std::string modules = "pc: modulos:";
        for (const GuestModule& module : GuestModules()) {
            char entry[128] = {};
            std::snprintf(entry, sizeof(entry), " %s@0x%08x+0x%x", module.path.c_str(),
                          module.base, module.end - module.base);
            modules += entry;
        }
        ARMBAT_LOG_INFO("Armbat", "%s", modules.c_str());
    }

    std::vector<std::pair<std::uint32_t, std::uint64_t>> rows;
    rows.reserve(merged.size());
    for (const auto& [page, count] : merged) {
        rows.emplace_back(page, count);
    }
    std::sort(rows.begin(), rows.end(), [](const auto& a, const auto& b) {
        return a.second != b.second ? a.second > b.second : a.first < b.first;
    });

    const std::size_t shown = std::min<std::size_t>(rows.size(), 14);
    std::string line = std::string(why) + " (amostras=" + std::to_string(profiler.samples) + "):";
    for (std::size_t index = 0; index < shown; ++index) {
        char entry[200] = {};
        const double percent =
            100.0 * static_cast<double>(rows[index].second) / static_cast<double>(profiler.samples);
        std::snprintf(entry, sizeof(entry), " %.1f%%@%s", percent,
                      DescribeGuestAddress(rows[index].first << kPageShift).c_str());
        line += entry;
    }
    ARMBAT_LOG_INFO("Armbat", "pc: %s", line.c_str());

    // O total mistura render, áudio e rede: um PM em cada thread mostra o que
    // pesa no frame, que é a thread do render.
    std::vector<const ThreadCounters*> threads;
    for (const ThreadCounters* counters : profiler.threads) {
        if (counters != nullptr && counters->samples != 0) {
            threads.push_back(counters);
        }
    }
    std::sort(threads.begin(), threads.end(), [](const ThreadCounters* a, const ThreadCounters* b) {
        return a->samples > b->samples;
    });
    const std::size_t thread_shown = std::min<std::size_t>(threads.size(), 6);
    for (std::size_t t = 0; t < thread_shown; ++t) {
        const ThreadCounters& counters = *threads[t];
        std::vector<std::pair<std::uint32_t, std::uint64_t>> top(counters.pages.begin(),
                                                                counters.pages.end());
        std::sort(top.begin(), top.end(), [](const auto& a, const auto& b) {
            return a.second != b.second ? a.second > b.second : a.first < b.first;
        });
        const std::size_t count = std::min<std::size_t>(top.size(), 5);
        std::string per_thread = "pc: tid " + std::to_string(counters.tid) + " (" +
                                 std::to_string(counters.samples) + " amostras," +
                                 std::to_string(counters.pages.size()) + " paginas):";
        for (std::size_t index = 0; index < count; ++index) {
            char entry[200] = {};
            std::snprintf(entry, sizeof(entry), " %.1f%%@%s",
                          100.0 * static_cast<double>(top[index].second) /
                              static_cast<double>(counters.samples),
                          DescribeGuestAddress(top[index].first << kPageShift).c_str());
            per_thread += entry;
        }
        ARMBAT_LOG_INFO("Armbat", "%s", per_thread.c_str());
    }
}

}  // namespace

bool GuestProfilingEnabled() {
    // Lido uma vez: a propriedade não muda no meio de um jogo, e o caminho quente
    // não pode pagar um getprop por bloco.
    static const bool enabled = ReadSwitch();
    return enabled;
}

void SampleGuestPc(std::uint32_t pc) {
    if (pc == 0) {
        return;
    }
    if (t_counters == nullptr) {
        Profiler& profiler = Instance();
        ThreadCounters* counters = new ThreadCounters();
        counters->tid = static_cast<pid_t>(::syscall(SYS_gettid));
        const std::lock_guard lock(profiler.mutex);
        profiler.threads.push_back(counters);
        t_counters = counters;
    }
    ThreadCounters& counters = *t_counters;
    const std::uint32_t page = pc >> kPageShift;
    auto it = counters.pages.find(page);
    if (it != counters.pages.end()) {
        ++it->second;
    } else if (counters.pages.size() < kMaxPagesPerThread) {
        counters.pages.emplace(page, 1);
    }
    ++counters.samples;

    // O relatório é decidido no contador global, para não depender de qual thread
    // chegou primeiro a um múltiplo.
    Profiler& profiler = Instance();
    if (counters.samples == 1 || counters.samples % 4096 == 0) {
        const std::uint64_t total = [&] {
            std::uint64_t sum = 0;
            const std::lock_guard lock(profiler.mutex);
            for (const ThreadCounters* other : profiler.threads) {
                sum += other != nullptr ? other->samples : 0;
            }
            profiler.samples = sum;
            if (sum >= profiler.next_report) {
                profiler.next_report = sum + kReportEvery;
                return sum;
            }
            return std::uint64_t{0};
        }();
        if (total != 0) {
            const std::lock_guard lock(profiler.mutex);
            ReportLocked(profiler, "topo");
        }
    }
}

void DumpGuestProfile(const char* why) {
    Profiler& profiler = Instance();
    const std::lock_guard lock(profiler.mutex);
    ReportLocked(profiler, why);
}

}  // namespace armbat
