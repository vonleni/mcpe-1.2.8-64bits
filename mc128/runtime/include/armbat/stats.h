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

// Time guest threads spend parked on a lock the guest owns. A pool that never
// fills is either idle (waiting on a condition for work that does not exist) or
// serialised (waiting on a mutex held by the thread that presents): the two ask
// for different fixes, so the condition and the mutex are counted apart. Only a
// wait that actually parked is counted, written by the thread that parked.
inline std::atomic<std::uint64_t> cond_waits{0};
inline std::atomic<std::uint64_t> cond_wait_ns{0};
inline std::atomic<std::uint64_t> mutex_waits{0};
inline std::atomic<std::uint64_t> mutex_wait_ns{0};

// Set with translation_timing. Splits the cost of AAssetManager_open between the
// platform's own call (which walks the archive's directory) and everything the
// container does around it, because the two answer to different fixes.
inline std::atomic<bool> asset_timing{false};inline std::atomic<std::uint64_t> asset_open_platform_ns{0};
inline std::atomic<std::uint64_t> asset_open_overhead_ns{0};
// Whether the container answered an open without walking the archive. A cache
// that never hits is a table nobody asked again for.
inline std::atomic<std::uint64_t> asset_cache_hits{0};
inline std::atomic<std::uint64_t> asset_cache_misses{0};

// What building a world's shaders costs, counted exactly instead of sampled: the
// import profiler sees one call in sixteen and multiplies, so it cannot say how
// many of those compiles were text the driver had already been given.
inline std::atomic<std::uint64_t> shader_compiles{0};
inline std::atomic<std::uint64_t> shader_compile_ns{0};
// Compiles of text this session had not compiled before. The rest are a material
// built again, which is the work a cache of the learned text removes.
inline std::atomic<std::uint64_t> shader_new_texts{0};
inline std::atomic<std::uint64_t> shader_links{0};
inline std::atomic<std::uint64_t> shader_link_ns{0};
// Compiles the container itself added while patching a uniform's precision:
// recompiling a stage with the patch and recompiling it back to the guest's text.
inline std::atomic<std::uint64_t> shader_recompiles{0};
// Compiles answered with text learned from an earlier patched link, so the
// program it belongs to links on the first try.
inline std::atomic<std::uint64_t> shader_prewritten{0};

// Set with the other timing flags. Same reasoning as translation_timing: a normal
// run pays one predictable branch and never reads a clock.
inline std::atomic<bool> stall_timing{false};

// The load stall is a gap between two buffer swaps, so only what the thread that
// swapped did can add up to it. These are that thread's own totals: the same
// import on the loading thread is real work, but it happens beside the gap, not
// inside it.
inline thread_local std::uint64_t thread_import_ns = 0;
inline thread_local std::uint64_t thread_import_calls = 0;
// Graphics calls handed to the render thread. The profiler returns before timing
// that path, so a load that uploads textures was completely invisible: this is
// where those seconds are.
inline thread_local std::uint64_t thread_render_ns = 0;
inline thread_local std::uint64_t thread_render_calls = 0;
// Graphics imports, which on the direct path (the bridge is refused) is where
// every gl* call is measured. Kept apart from the rest of the imports because
// "the platform" and "the driver" answer to different fixes: an atlas upload is
// the driver's memory bandwidth, an AAssetManager_open is our archive walk.
inline thread_local std::uint64_t thread_graphics_ns = 0;
inline thread_local std::uint64_t thread_graphics_calls = 0;
// Texture uploads: what the container did before the driver saw the pixels
// (staging a fragmented guest range, juggling unpack state) against what the
// driver's own call cost. Only the first is ours to remove, so a report that
// does not split them cannot say whether there is anything to fix.
inline thread_local std::uint64_t thread_texture_container_ns = 0;
inline thread_local std::uint64_t thread_texture_driver_ns = 0;
inline thread_local std::uint64_t thread_texture_calls = 0;
inline thread_local std::uint64_t thread_texture_bytes = 0;
// Inside the guest's kernel syscalls. An SVC is never an import either, so a load
// parked in futex or reading a file 4 KB at a time shows up nowhere else.
inline thread_local std::uint64_t thread_syscall_ns = 0;
inline thread_local std::uint64_t thread_syscall_calls = 0;

// Where the syscall time went, by bucket, for the thread that reports it.
//
// Per thread and not one table for the process: the budget printed beside these
// numbers describes a single frame of a single thread, and a shared table summed
// the loading threads as well -- which showed up as 67 s of futex waits inside an
// 857 ms frame. The question is what this thread waited on, and a syscall made
// elsewhere is work happening beside the frame, not inside it.
struct SyscallBucket {
    const char* name = "other";
    std::atomic<std::uint64_t> ns{0};
    std::atomic<std::uint64_t> calls{0};
};
inline thread_local SyscallBucket syscall_buckets[] = {
    {"futex"},      {"read"},          {"pread64"},   {"write"},      {"ioctl"},
    {"mmap2"},      {"mprotect"},      {"getdents64"}, {"nanosleep"}, {"poll"},
    {"epoll_wait"}, {"clock_gettime"}, {"other"}};

}  // namespace armbat::stats
