#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <thread>

namespace armbat {

class HleCall;

// Phase 3 of docs/PLAN-NATIVE-RENDER.md, second half: the thread that owns the
// EGL context.
//
// EGL allows a context to be current on one thread at a time. The guest creates
// it on whichever thread calls eglMakeCurrent first; from there every draw, bind
// and swap becomes an RPC to this thread, which runs the same handler with the
// same HleCall while the caller waits. That is what makes the thread legal: the
// context is current in exactly one place, and no two GL handlers run at once.
//
// Handing over is a negotiation, not a move: the caller releases the context, the
// new thread makes it current, and a failure puts it back on the caller and
// leaves the container on the direct path for good.
//
// Off unless `debug.armbat.renderbridge` is 2 (or starts with "thread"/"queue"),
// and refused even then: see ThreadRequested() in render_queue.cpp for the
// measurement that took the mode off the table.
// The direct path stays the default because every mistake in a queue like this is
// a hang or a wrong-thread GL call, and none of it has been exercised on a device
// yet.
class RenderQueue {
public:
    static RenderQueue& Instance();

    // Whether the property asked for the thread. Also false once a handoff has
    // failed: a failed move is not retried on every frame.
    bool Wanted() const;

    // True once the context lives on the render thread. Read on every graphics
    // call, so it is one atomic load.
    bool Active() const;

    // Runs `index` on the render thread and waits for it. A call made by the
    // render thread itself (a handler that reaches another import) runs in place.
    void Run(std::uint32_t index, HleCall& call);

    // Moves the context. `release` runs on this thread and gives the context up,
    // `make_current` runs on the render thread and takes it. False when the thread
    // is not wanted, already started, or the move failed -- in which case the
    // caller is expected to make the context current again with its own copy of
    // the arguments.
    bool Handoff(const std::function<void()>& release,
                 const std::function<bool()>& make_current);

    // How the queue reaches a handler. The registry installs this once, before any
    // handoff, and never changes it after.
    void SetExecutor(std::function<void(std::uint32_t, HleCall&)> executor);

private:
    RenderQueue() = default;

    struct Job {
        std::uint32_t index = 0;
        HleCall* call = nullptr;
        bool done = false;
        std::condition_variable finished;
    };

    void Loop();

    std::mutex mutex_;
    std::condition_variable request_;
    std::deque<Job*> jobs_;

    // Serialises the handoff itself, not the queue.
    std::mutex start_mutex_;
    std::mutex done_mutex_;
    std::condition_variable done_;
    std::function<void(std::uint32_t, HleCall&)> executor_;

    std::thread::id thread_id_;
    std::atomic<bool> active_{false};
    // Cleared for good when the move failed.
    std::atomic<bool> wanted_{true};
    std::atomic<bool> started_{false};
    std::atomic<bool> start_result_{false};
    std::atomic<bool> start_done_{false};
};

}  // namespace armbat