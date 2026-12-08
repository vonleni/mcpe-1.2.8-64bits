#pragma once

#include <cstdint>

// The knobs the in-game client (Lenix) exposes to the player.
//
// Everything here is read from the swap path, which runs once per frame, so the
// values are atomics that the JNI side writes: no lock is taken on the frame
// path and a setting changed from the overlay is in force from the next frame.
namespace armbat::lenix {

// Frames per second the container paces to; zero means "as fast as the guest
// can go". The wait happens after the swap, on the thread that presents, and
// only ever sleeps the time the frame has left in its budget.
void SetFpsLimit(int limit);
int FpsLimit();

// Whether the swap is left to the display's vsync. When it is off the surface's
// swap interval is forced to zero, so eglSwapBuffers returns as soon as the
// frame is queued and the limiter above becomes the only pacing.
void SetVsync(bool on);
bool Vsync();

// The nice value of the whole process (-20..19, lower is more urgent). Applied
// from the swap path the first time it is asked and again whenever it changes.
void SetPriority(int nice);
int Priority();

// Counts of presented frames, for the client's HUD. One relaxed increment per
// swap and one relaxed read per HUD tick.
std::uint64_t Swaps();
void CountSwap();

// Sleeps whatever is left of the current frame's budget, if a limit is set.
void PaceFrame();

}  // namespace armbat::lenix
