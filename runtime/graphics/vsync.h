// andropkg: the screen's clock. Everything that draws frame by frame goes by it: Choreographer and
// the NDK's, the render thread's own animations, games that wait in eglSwapBuffers.
//
// On an iPhone the screen itself ticks (the host's CADisplayLink: up to 120 times a second on one
// with ProMotion), and only while somebody waits for a frame. Without a host, and while iOS shows
// something else and the link stands still, a timer does: Android's clock never stops, and a main
// thread that waits for its frame does nothing else (ViewRootImpl's sync barrier).
#pragma once
#include <cstdint>
#include <functional>

namespace andropkg_vsync {

struct Tick {
  int64_t time;    // ns of systemTime(SYSTEM_TIME_MONOTONIC)
  int64_t period;  // until the one after it
};

// Calls `f` once, at the next tick, on the clock's thread: it is to be quick.
void AtNext(std::function<void(const Tick&)> f);

// How long a frame is, at the rate the display has now.
int64_t Period();
// ... which is told to `f` whenever it changes, on any thread. For good.
void OnRate(std::function<void(int64_t period)> f);

// The display's rate, or less if the visible window wants it (0: 60).
void SetRate(float hz);
// The rate that surfaces on the screen ask for (Surface.setFrameRate): no more is needed. 0: none does.
void SetSurfaceRate(float hz);

// A frame had to wait for the screen, which has as many as it takes.
void ScreenFull();

// Whether the app is on the screen.
void SetVisible(bool visible);

}  // namespace andropkg_vsync

// For a swap chain: returns when the frame after `last` (what it returned before; 0 at first) may
// be drawn, `interval` ticks later. One that comes too late does not wait.
extern "C" int64_t andropkg_vsync_pace(int64_t last, int interval);
