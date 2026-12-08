#include "armbat/lenix.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <thread>

namespace armbat::lenix {
namespace {

std::atomic<int> g_fps_limit{0};
std::atomic<bool> g_vsync{true};
std::atomic<int> g_priority{-4};
std::atomic<std::uint64_t> g_swaps{0};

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

std::uint64_t Swaps() { return g_swaps.load(std::memory_order_relaxed); }

void CountSwap() { g_swaps.fetch_add(1, std::memory_order_relaxed); }

void PaceFrame() {
    const int limit = g_fps_limit.load(std::memory_order_relaxed);
    // The swap path is the only caller, so the deadline is a plain local: one
    // thread presents, and a second one would have its own frame budget.
    static thread_local std::int64_t due = 0;
    const std::int64_t now = NowNs();
    if (limit > 0) {
        const std::int64_t frame = 1000000000LL / limit;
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
