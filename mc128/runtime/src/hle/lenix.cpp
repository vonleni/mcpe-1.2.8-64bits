#include "armbat/lenix.h"

#include <sched.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <thread>

#include "armbat/log.h"

namespace armbat::lenix {
namespace {

std::atomic<int> g_fps_limit{0};
std::atomic<int> g_menu_fps{0};

// What the frame being built has submitted so far, for the menu classification:
// a menu is a handful of quads, a world frame is the terrain underneath it.
std::atomic<std::uint64_t> g_frame_vertices{0};
std::atomic<std::uint64_t> g_frame_draws{0};

std::atomic<bool> g_vsync{true};
std::atomic<int> g_priority{-4};
std::atomic<bool> g_fast_cores{true};
std::atomic<std::uint64_t> g_swaps{0};

// Every CPU the kernel can describe. SoCs with more than 32 cores do not run
// this game, and a fixed array keeps the swap path free of allocation.
constexpr int kMaxCpus = 32;

// What a menu frame looks like, against what a world frame looks like. MCPE draws
// tens of thousands of vertices per world frame and a few hundred per menu, so the
// thresholds sit far from both: a wrong answer leaves a menu uncapped rather than
// capping the world, and the log line in PaceFrame prints the numbers that decided
// it when a frame is anywhere near the line.
constexpr std::uint64_t kMenuVertices = 4096;
constexpr std::uint64_t kMenuDraws = 512;

long ReadLong(const char* path) {
    FILE* file = std::fopen(path, "re");
    if (file == nullptr) {
        return 0;
    }
    long value = 0;
    if (std::fscanf(file, "%ld", &value) != 1) {
        value = 0;
    }
    std::fclose(file);
    return value;
}

bool CpuOnline(int cpu) {
    char path[96];
    std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/online", cpu);
    FILE* file = std::fopen(path, "re");
    if (file == nullptr) {
        // cpu0 has no online file: it is the one CPU that is never off.
        return cpu == 0;
    }
    long value = 0;
    if (std::fscanf(file, "%ld", &value) != 1) {
        value = 0;
    }
    std::fclose(file);
    return value != 0;
}

// How much work a CPU can take. cpu_capacity is the scheduler's own number for
// exactly that and is readable without root on every Android kernel; the
// maximum frequency is the fallback for kernels that hide it.
long CpuCapacity(int cpu) {
    char path[96];
    std::snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", cpu);
    const long capacity = ReadLong(path);
    if (capacity > 0) {
        return capacity;
    }
    std::snprintf(path, sizeof(path),
                  "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
    return ReadLong(path);
}

// The mask of the fastest cluster, or false when the kernel says nothing or
// every CPU is the same.
bool FastCoreMask(cpu_set_t* mask, int* chosen, int* total) {
    long capacity[kMaxCpus] = {};
    long best = 0;
    int online = 0;
    const int described = std::min(static_cast<int>(::sysconf(_SC_NPROCESSORS_CONF)), kMaxCpus);
    for (int cpu = 0; cpu < described; ++cpu) {
        if (!CpuOnline(cpu)) {
            continue;
        }
        capacity[cpu] = CpuCapacity(cpu);
        if (capacity[cpu] <= 0) {
            continue;
        }
        ++online;
        best = std::max(best, capacity[cpu]);
    }
    if (online < 2 || best <= 0) {
        return false;
    }
    CPU_ZERO(mask);
    int count = 0;
    for (int cpu = 0; cpu < described; ++cpu) {
        // Within 15% of the best core, so a cluster whose units differ by a
        // bin or two still counts as one cluster instead of a single core.
        if (capacity[cpu] > 0 && capacity[cpu] * 100 >= best * 85) {
            CPU_SET(cpu, mask);
            ++count;
        }
    }
    *chosen = count;
    *total = online;
    return count > 0 && count < online;
}

bool SetThisThreadAffinity(const cpu_set_t& mask) {
    // pid 0 is the calling thread: the rest of the process keeps whatever the
    // scheduler wants for it.
    return ::sched_setaffinity(0, sizeof(mask), &mask) == 0;
}

std::int64_t NowNs() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
               std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

}  // namespace

void SetFpsLimit(int limit) {
    // The overlay offers discrete rates; anything outside them is a mistake
    // that would turn into a busy loop or a frame per second.
    if (limit < 0) {
        limit = 0;
    }
    if (limit > 240) {
        limit = 240;
    }
    g_fps_limit.store(limit, std::memory_order_relaxed);
}

int FpsLimit() { return g_fps_limit.load(std::memory_order_relaxed); }

void SetVsync(bool on) { g_vsync.store(on, std::memory_order_relaxed); }

bool Vsync() { return g_vsync.load(std::memory_order_relaxed); }

void SetPriority(int nice) {
    g_priority.store(std::clamp(nice, -20, 19), std::memory_order_relaxed);
}

int Priority() { return g_priority.load(std::memory_order_relaxed); }

void SetFastCores(bool on) { g_fast_cores.store(on, std::memory_order_relaxed); }

bool FastCores() { return g_fast_cores.load(std::memory_order_relaxed); }

void ApplyCoreAffinity() {
    // The setting is read once per swap and acted on only when it differs from
    // what is already in force: a failed call must not become a syscall per
    // frame, so the attempt itself is what gets remembered.
    static std::atomic<int> applied{-1};
    const int wanted = g_fast_cores.load(std::memory_order_relaxed) ? 1 : 0;
    if (applied.load(std::memory_order_relaxed) == wanted) {
        return;
    }
    applied.store(wanted, std::memory_order_relaxed);

    if (wanted == 0) {
        cpu_set_t all;
        CPU_ZERO(&all);
        const int described =
            std::min(static_cast<int>(::sysconf(_SC_NPROCESSORS_CONF)), kMaxCpus);
        for (int cpu = 0; cpu < described; ++cpu) {
            if (CpuOnline(cpu)) {
                CPU_SET(cpu, &all);
            }
        }
        if (SetThisThreadAffinity(all)) {
            ARMBAT_LOG_INFO("Armbat", "gfx: affinity restored to every core");
        }
        return;
    }

    cpu_set_t fast;
    CPU_ZERO(&fast);
    int chosen = 0;
    int total = 0;
    if (!FastCoreMask(&fast, &chosen, &total)) {
        ARMBAT_LOG_INFO("Armbat",
                        "gfx: core affinity left alone (the kernel does not describe the clusters, "
                        "or every CPU is the same)");
        return;
    }
    if (!SetThisThreadAffinity(fast)) {
        ARMBAT_LOG_INFO("Armbat", "gfx: core affinity refused by the platform");
        return;
    }
    char list[96] = {};
    std::size_t used = 0;
    for (int cpu = 0; cpu < kMaxCpus; ++cpu) {
        if (CPU_ISSET(cpu, &fast) && used + 4 < sizeof(list)) {
            const int written = std::snprintf(list + used, sizeof(list) - used, "%s%d",
                                              used == 0 ? "" : ",", cpu);
            if (written > 0) {
                used += static_cast<std::size_t>(written);
            }
        }
    }
    ARMBAT_LOG_INFO("Armbat", "gfx: presenting thread pinned to the fast cores (%s: %d of %d)",
                    list, chosen, total);
}

std::uint64_t Swaps() { return g_swaps.load(std::memory_order_relaxed); }

void CountSwap() { g_swaps.fetch_add(1, std::memory_order_relaxed); }

void SetMenuFpsLimit(int limit) {
    g_menu_fps.store(std::clamp(limit, 0, 240), std::memory_order_relaxed);
    g_frame_vertices.store(0, std::memory_order_relaxed);
    g_frame_draws.store(0, std::memory_order_relaxed);
}

int MenuFpsLimit() { return g_menu_fps.load(std::memory_order_relaxed); }

void NoteDraw(std::uint64_t vertices) {
    if (g_menu_fps.load(std::memory_order_relaxed) == 0) {
        return;
    }
    g_frame_vertices.fetch_add(vertices, std::memory_order_relaxed);
    g_frame_draws.fetch_add(1, std::memory_order_relaxed);
}

void PaceFrame() {
    const int limit = g_fps_limit.load(std::memory_order_relaxed);
    const int menu = g_menu_fps.load(std::memory_order_relaxed);
    // The frame that was just presented is what classifies this one: the menu
    // limit only ever lowers the limit, so a world frame keeps the player's own
    // setting.
    int effective = limit;
    if (menu > 0) {
        const std::uint64_t vertices = g_frame_vertices.exchange(0, std::memory_order_relaxed);
        const std::uint64_t draws = g_frame_draws.exchange(0, std::memory_order_relaxed);
        const bool menu_frame = vertices <= kMenuVertices && draws <= kMenuDraws;
        // The log is the only way to check the classification on the device: it
        // prints the load of the frame that decided it, so a menu the setting
        // missed and a world it wrongly caught both show their numbers.
        static thread_local int last_verdict = -1;
        const int verdict = menu_frame ? 1 : 0;
        if (verdict != last_verdict) {
            last_verdict = verdict;
            ARMBAT_LOG_INFO("Armbat", "gfx: frame %s (%llu draws, %llu vertices): %s",
                            menu_frame ? "de menu" : "de mundo",
                            static_cast<unsigned long long>(draws),
                            static_cast<unsigned long long>(vertices),
                            menu_frame ? "limitado pelo menu" : "sem limite de menu");
        }
        if (menu_frame) {
            effective = limit > 0 ? std::min(limit, menu) : menu;
        }
    }
    // The swap path is the only caller, so the deadline is a plain local: one
    // thread presents, and a second one would have its own frame budget.
    static thread_local std::int64_t due = 0;
    const std::int64_t now = NowNs();
    if (effective > 0) {
        const std::int64_t frame = 1000000000LL / effective;
        if (due != 0 && due > now) {
            std::this_thread::sleep_for(std::chrono::nanoseconds(due - now));
        }
        // A guest that already spent more than the budget does not accumulate
        // a debt it can never pay back: the next frame starts from now.
        due = std::max(due + frame, NowNs() + frame / 2);
    } else {
        due = now;
    }
}

}  // namespace armbat::lenix
