#include "armbat/render_bridge.h"

#include <android/native_window.h>
#include <sys/system_properties.h>

#include "armbat/log.h"

namespace armbat {
namespace {

// Phase 3 of docs/PLAN-NATIVE-RENDER.md, off by default. The raw path is what a
// build runs unless this asks otherwise, because the rest of the phase (the GL
// thread) is not here yet and the two have to be enabled deliberately.
bool BridgeRequested() {
    // 92 is the platform's PROPERTY_VALUE_MAX, which the NDK no longer advertises
    // on every API level.
    char value[92] = {};
    const int length = ::__system_property_get("debug.armbat.renderbridge", value);
    return length > 0 && value[0] != '0';
}

// A shared reference to the framework's window. The bridge takes its own
// reference on attach, so the caller's ownership is untouched: the container
// still decides when its reference is given back.
std::shared_ptr<ANativeWindow> MakeRef(ANativeWindow* window) {
    if (window == nullptr) {
        return nullptr;
    }
    ANativeWindow_acquire(window);
    return std::shared_ptr<ANativeWindow>(window, [](ANativeWindow* released) {
        ANativeWindow_release(released);
    });
}

}  // namespace

RenderBridge& RenderBridge::Instance() {
    static RenderBridge bridge;
    return bridge;
}

bool RenderBridge::Enabled() const {
    static const bool enabled = BridgeRequested();
    return enabled;
}

void RenderBridge::Attach(ANativeWindow* window, int width, int height) {
    if (!Enabled()) {
        return;
    }
    // The reference is taken before the lock: ANativeWindow_acquire may call into
    // the framework, and no other thread should wait on that while it holds the
    // bridge's own lock.
    std::shared_ptr<ANativeWindow> reference = MakeRef(window);
    std::shared_ptr<ANativeWindow> previous;
    {
        const std::lock_guard lock(mutex_);
        previous = std::move(window_);
        window_ = std::move(reference);
        width_ = width;
        height_ = height;
        ++generation_;
    }
    // Released outside the lock: the deleter takes the framework's mutex, and the
    // last reference to a window can run a buffer queue teardown.
    ARMBAT_LOG_INFO("Armbat", "render bridge: attached %dx%d (generation %llu)", width, height,
                    static_cast<unsigned long long>(generation_));
}

void RenderBridge::Detach() {
    if (!Enabled()) {
        return;
    }
    std::shared_ptr<ANativeWindow> previous;
    {
        const std::lock_guard lock(mutex_);
        previous = std::move(window_);
        window_ = nullptr;
        width_ = 0;
        height_ = 0;
        ++generation_;
    }
    ARMBAT_LOG_INFO("Armbat", "render bridge: detached (generation %llu)",
                    static_cast<unsigned long long>(generation_));
}

std::shared_ptr<ANativeWindow> RenderBridge::Acquire() const {
    const std::lock_guard lock(mutex_);
    return window_;
}

int RenderBridge::Width() const {
    const std::lock_guard lock(mutex_);
    return width_;
}

int RenderBridge::Height() const {
    const std::lock_guard lock(mutex_);
    return height_;
}

std::uint64_t RenderBridge::Generation() const {
    const std::lock_guard lock(mutex_);
    return generation_;
}

}  // namespace armbat