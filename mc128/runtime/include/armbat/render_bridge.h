#pragma once

#include <cstdint>
#include <memory>
#include <mutex>

struct ANativeWindow;

namespace armbat {

// Phase 3 of docs/PLAN-NATIVE-RENDER.md: the surface the guest draws on, owned
// by the container instead of arriving as a bare pointer.
//
// Today the window reaches the guest through a framework callback and is kept as
// a raw pointer. Nothing tells a swap that the surface was just destroyed: the
// call goes into the driver with a dead window, which is the classic way this
// kind of container dies on home/resume. Here the window is one state machine
// with a generation and a reference count, and a caller takes a reference before
// using it, so the framework cannot pull the window out from under a frame.
//
// The whole path sits behind `debug.armbat.renderbridge=1` and is off by default:
// a build keeps the raw path unless the property asks for this one. What is not
// here yet is the other half of the phase -- moving the EGL context and the swap
// to a dedicated render thread -- which needs every guest GL call marshalled to
// it. Until then this module is the surface half: lifecycle, ownership and the
// refusal of a swap with no live surface.
class RenderBridge {
public:
    static RenderBridge& Instance();

    // Whether the property asked for this path. Read once, at the first call.
    bool Enabled() const;

    // Takes its own reference to `window` (the caller keeps theirs) and replaces
    // whatever was attached before. A null window detaches.
    void Attach(ANativeWindow* window, int width, int height);

    // Drops the bridge's reference. A reader that already took one keeps the
    // window alive until it is done with it.
    void Detach();

    // A reference to hold across a detach on another thread, or null when
    // nothing is attached.
    std::shared_ptr<ANativeWindow> Acquire() const;

    int Width() const;
    int Height() const;

    // Moves on every attach and detach, so a cached size can tell it went stale.
    std::uint64_t Generation() const;

private:
    RenderBridge() = default;

    mutable std::mutex mutex_;
    std::shared_ptr<ANativeWindow> window_;
    int width_ = 0;
    int height_ = 0;
    std::uint64_t generation_ = 0;
};

}  // namespace armbat