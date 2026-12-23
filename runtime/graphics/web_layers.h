// andropkg: web pages (WebViews) in the windows. A page is a view of iOS's own, below the display's
// picture: its WebView leaves a hole in the window's picture, and the composition keeps what is
// behind the window out of it. So what an app draws over a page (buttons, menus, dialogs, a dimmed
// screen) is over it here too.
#pragma once

#include <vector>

namespace andropkg_graphics {

struct WebRect {
  int left, top, right, bottom;  // on the display, in pixels
};

/// A page's `view` is seen in `at`, in the window with this SurfaceControl's native object, which
/// has a hole there. `covers`: views of the app's over the page that take touches. An empty `at`:
/// it isn't seen any more.
void SetWeb(void* view, long long window, WebRect at, std::vector<WebRect> covers);

/// By a WebView that gets a touch event: whether the page in `view` has seen that touch itself (the
/// host's touches on a page go to both; others are the app's own or a test's).
bool WebTouched(void* view);

}  // namespace andropkg_graphics

/// The page's view that a touch at this point of the display is for, if any.
extern "C" void* andropkg_web_at(float x, float y);

/// The touches injected from now on went to this view of a page, too (null: they didn't).
extern "C" void andropkg_touching_web(void* view);

/// (webview/wkwebview.mm) The app keeps the touches on this view from its page after all: a parent
/// scrolls with them, or a listener has used them.
extern "C" void andropkg_web_untouch(void* view);
