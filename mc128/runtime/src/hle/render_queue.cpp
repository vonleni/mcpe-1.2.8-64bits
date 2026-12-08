#include "armbat/render_queue.h"

#include <sys/system_properties.h>

#include <utility>

#include "armbat/log.h"

namespace armbat {
namespace {

// Phase 3 of docs/PLAN-NATIVE-RENDER.md. `1` asks for the surface bridge alone;
// `2` (or the words below) used to ask for the render thread as well.
//
// On a real device (SM-A576B, Android 16) the thread measured about 10 fps
// against the 60 fps of the direct path, and drew with artefacts: every graphics
// import becomes a blocking round trip and a frame issues thousands of them, so
// the queue costs far more than the swap it takes off the caller. Until the
// queue carries whole batches instead of one call, the request is refused here
// and the container stays direct.
bool ThreadRequested() {
    // 92 is the platform's PROPERTY_VALUE_MAX, which the NDK no longer advertises
    // on every API level.
    char value[92] = {};
    const int length = ::__system_property_get("debug.armbat.renderbridge", value);
    if (length <= 0) {
        return false;
    }
    const bool asked = value[0] == '2' || value[0] == 't' || value[0] == 'T' || value[0] == 'q' ||
                       value[0] == 'Q';
    if (asked) {
        ARMBAT_LOG_WARN("Armbat",
                        "render thread: refused, one round trip per import costs more than it "
                        "saves; staying on the direct path");
    }
    return false;
}

}  // namespace

RenderQueue& RenderQueue::Instance() {
    static RenderQueue queue;
    return queue;
}

bool RenderQueue::Wanted() const {
    static const bool requested = ThreadRequested();
    return requested && wanted_.load(std::memory_order_acquire);
}

bool RenderQueue::Active() const {
    return active_.load(std::memory_order_acquire);
}

void RenderQueue::SetExecutor(std::function<void(std::uint32_t, HleCall&)> executor) {
    const std::lock_guard lock(start_mutex_);
    executor_ = std::move(executor);
}

void RenderQueue::Run(std::uint32_t index, HleCall& call) {
    // A handler that reaches another import runs it here: queueing from the
    // render thread would wait for a thread that is busy waiting for the job.
    if (std::this_thread::get_id() == thread_id_) {
        executor_(index, call);
        return;
    }
    Job job;
    job.index = index;
    job.call = &call;
    std::unique_lock lock(mutex_);
    jobs_.push_back(&job);
    request_.notify_one();
    job.finished.wait(lock, [&job] { return job.done; });
}

bool RenderQueue::Handoff(const std::function<void()>& release,
                          const std::function<bool()>& make_current) {
    if (!Wanted()) {
        return false;
    }
    // Already moved: whoever reached the handler directly has nothing to hand
    // over, and the work belongs to the queue.
    if (Active()) {
        return true;
    }
    {
        const std::lock_guard lock(start_mutex_);
        if (Active()) {
            return true;
        }
        // One attempt per process. A second thread taking the context while
        // another waits is how a container deadlocks against itself.
        if (started_.exchange(true, std::memory_order_acq_rel)) {
            return false;
        }
        start_result_.store(false, std::memory_order_relaxed);
        start_done_.store(false, std::memory_order_relaxed);
    }

    // The context has to leave this thread before another one can take it.
    release();

    auto start = make_current;
    // Detached: the thread lives as long as the process, which is the only
    // lifetime a context that cannot be unmapped can have anyway. Joining it would
    // mean waiting for a loop that never sees a reason to stop.
    std::thread([this, start] {
        const bool taken = start();
        if (!taken) {
            wanted_.store(false, std::memory_order_release);
            std::lock_guard done_lock(done_mutex_);
            start_result_.store(false, std::memory_order_relaxed);
            start_done_.store(true, std::memory_order_release);
            done_.notify_all();
            ARMBAT_LOG_WARN("Armbat",
                            "render thread: the context could not be moved; staying direct");
            return;
        }
        thread_id_ = std::this_thread::get_id();
        active_.store(true, std::memory_order_release);
        {
            std::lock_guard done_lock(done_mutex_);
            start_result_.store(true, std::memory_order_relaxed);
            start_done_.store(true, std::memory_order_release);
        }
        done_.notify_all();
        ARMBAT_LOG_INFO("Armbat", "render thread: started, the context follows it now");
        Loop();
    }).detach();

    {
        std::unique_lock lock(done_mutex_);
        done_.wait(lock, [this] { return start_done_.load(std::memory_order_acquire); });
    }
    return start_result_.load(std::memory_order_acquire);
}

void RenderQueue::Loop() {
    std::unique_lock lock(mutex_);
    for (;;) {
        request_.wait(lock, [this] { return !jobs_.empty(); });
        Job* job = jobs_.front();
        jobs_.pop_front();
        lock.unlock();
        // A handler that throws would leave the caller waiting forever, which is
        // worse than the fault itself: the handoff is contained here.
        try {
            executor_(job->index, *job->call);
        } catch (...) {
            ARMBAT_LOG_ERROR("Armbat", "render thread: an import threw; the caller is released");
        }
        lock.lock();
        job->done = true;
        job->finished.notify_all();
    }
}

}  // namespace armbat