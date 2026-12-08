#pragma once

#include <atomic>
#include <cstdint>

// Counters shared by the JIT and the container's own reporting.
//
// A long frame is either the guest burning host cycles, the container blocked
// inside a platform call, or the JIT compiling the code the guest just reached
// for the first time. The first two need no counter; the third does, because
// translated code becomes invisible once the block is cached -- the only trace
// is a burst of translation. The values here are relaxed atomics written on the
// translating thread only.
namespace armbat::stats {

// Set while the container is profiling (debug.armbat.profile), so a normal run
// pays one predictable branch per translated instruction instead of a clock
// read.
inline std::atomic<bool> translation_timing{false};
// Instructions the translator has seen. A burst of these is fresh code, not
// work the guest repeats.
inline std::atomic<std::uint64_t> translated_instructions{0};
// Wall time inside translation: one interval per compiled block, opened at its
// first instruction and closed when the block starts running.
inline std::atomic<std::uint64_t> translation_ns{0};

// Set with translation_timing. Splits the cost of AAssetManager_open between the
// platform's own call (which walks the archive's directory) and everything the
// container does around it, because the two answer to different fixes.
inline std::atomic<bool> asset_timing{false};
inline std::atomic<std::uint64_t> asset_open_platform_ns{0};
inline std::atomic<std::uint64_t> asset_open_overhead_ns{0};
// Whether the container answered an open without walking the archive. A cache
// that never hits is a table nobody asked again for.
inline std::atomic<std::uint64_t> asset_cache_hits{0};
inline std::atomic<std::uint64_t> asset_cache_misses{0};

}  // namespace armbat::stats
