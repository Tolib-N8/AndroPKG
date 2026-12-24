// andropkg: the host's keyboard as the app's input method. The host has a text view with the text
// around the cursor of the focused Android editor (andropkg_host_text) and tells what iOS has made
// of it (andropkg_ime_update); the difference goes to dev.andropkg.system.HostIme as an edit.
#include "ime.h"

#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <algorithm>
#include <deque>
#include <mutex>

#define LOG_TAG "andropkg"
#include <log/log.h>

namespace {

struct State {
  int version = 0;
  std::u16string text;
  int sel = 0, selTo = 0, mark = -1, markTo = -1;
};
std::mutex gLock;
State gHost;               // what the host's text view has, as far as is known
std::deque<State> gSent;   // texts it has been given and has not come back to yet

template <typename F>
F Host(const char* name) {
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}

// The stand-in for the host's text view, in tests on the Mac.
State gFake;
bool gFakeShown, gFakeNewline;

bool Faked() {
  static const bool faked = !Host<void*>("andropkg_host_keyboard");
  return faked;
}

bool Trail(char16_t c) { return (c & 0xFC00) == 0xDC00; }  // the second half of a surrogate pair

void Update(const State& now) {
  ImeEdit e;
  {
    std::lock_guard<std::mutex> g(gLock);
    for (; !gSent.empty() && gSent.front().version <= now.version; gSent.pop_front()) gHost = gSent.front();
    const State& old = gHost;
    if (old.text == now.text && old.sel == now.sel && old.selTo == now.selTo && old.mark == now.mark && old.markTo == now.markTo) return;
    // What is the same at the front and at the back; not beyond the cursors, so that of equal
    // letters the one at the cursor has come or gone.
    size_t a = old.text.size(), b = now.text.size();
    size_t front = 0, back = 0;
    if (old.text == now.text) front = a;  // another selection
    size_t most = size_t(std::max(std::min(old.sel, now.sel), 0));
    while (front < std::min({most, a, b}) && old.text[front] == now.text[front]) front++;
    most = std::min({a - std::min(a, size_t(old.selTo)), b - std::min(b, size_t(now.selTo)), a - front, b - front});
    while (back < most && old.text[a - 1 - back] == now.text[b - 1 - back]) back++;
    // No half characters.
    if (front && ((front < a && Trail(old.text[front])) || (front < b && Trail(now.text[front])))) front--;
    if (back && Trail(old.text[a - back])) back--;
    e.version = now.version;
    e.start = int(front);
    e.end = int(a - back);
    e.was = old.sel;
    e.wasTo = old.selTo;
    e.sel = now.sel;
    e.selTo = now.selTo;
    e.mark = now.mark;
    e.markTo = now.markTo;
    e.text = now.text.substr(front, b - back - front);
    gHost = now;
  }
  PostImeEdit(e);
}

void nativeKeyboard(JNIEnv* env, jclass, jstring editor) {
  const char* s = editor ? env->GetStringUTFChars(editor, nullptr) : nullptr;
  if (getenv("ANDROPKG_DEBUG_IME")) ALOGI("ime: keyboard %s%s", s ? "shown: " : "hidden", s ?: "");
  if (!Faked()) {
    Host<void (*)(const char*)>("andropkg_host_keyboard")(s);
  } else if (const char* height = getenv("ANDROPKG_TEST_KEYBOARD"); height && gFakeShown != (s != nullptr)) {
    PostImeCovers(s ? atoi(height) : 0);
  }
  gFakeShown = s != nullptr;
  gFakeNewline = s && strstr(s, "action=newline");
  if (s) env->ReleaseStringUTFChars(editor, s);
}

void nativeText(JNIEnv* env, jclass, jint version, jstring text, jint sel, jint selTo) {
  State s;
  s.version = version;
  s.text.resize(size_t(env->GetStringLength(text)));
  env->GetStringRegion(text, 0, jsize(s.text.size()), reinterpret_cast<jchar*>(s.text.data()));
  s.sel = sel;
  s.selTo = selTo;
  std::lock_guard<std::mutex> g(gLock);
  gSent.push_back(s);
  if (getenv("ANDROPKG_DEBUG_IME")) {
    ALOGI("ime: text %d \"%s\" %d-%d", version, env->GetStringUTFChars(text, nullptr), sel, selTo);
  }
  if (Faked()) {
    gFake = s;
  } else {
    static auto tell = Host<void (*)(int, const char16_t*, int, int, int)>("andropkg_host_text");
    if (tell) tell(version, s.text.data(), int(s.text.size()), sel, selTo);
  }
}

}  // namespace

/// The host's text view, which had been given `version` last, holds this now (UTF-16).
extern "C" __attribute__((visibility("default"))) void andropkg_ime_update(int version, const char16_t* text, int length,
                                                                          int sel, int selTo, int mark, int markTo) {
  Update({version, std::u16string(text, size_t(length)), sel, selTo, mark, markTo});
}

/// The keyboard covers the lowest `height` pixels of the display; 0: it is hidden, -1: by the user.
extern "C" __attribute__((visibility("default"))) void andropkg_ime_covers(int height) { PostImeCovers(height); }

extern "C" void andropkg_ime_enter();
extern "C" void andropkg_ime_delete_backward();

void RegisterIme(JNIEnv* env, jclass host_ime) {
  static const JNINativeMethod kMethods[] = {
      {"nativeKeyboard", "(Ljava/lang/String;)V", reinterpret_cast<void*>(nativeKeyboard)},
      {"nativeText", "(ILjava/lang/String;II)V", reinterpret_cast<void*>(nativeText)},
  };
  env->RegisterNatives(host_ime, kMethods, sizeof kMethods / sizeof *kMethods);
}

void TestIme(const std::string& command) {
  size_t space = command.find(' ');
  std::string op = command.substr(0, space), arg = space == std::string::npos ? "" : command.substr(space + 1);
  if (auto type = Host<void (*)(const char*)>("andropkg_host_type")) {
    type(command.c_str());
    return;
  }
  if (op == "away") {  // the user puts the keyboard away
    gFakeShown = false;
    PostImeCovers(-1);
    return;
  }
  auto utf16 = [](const std::string& s) {
    std::u16string r;
    for (size_t i = 0; i < s.size();) {
      auto c = static_cast<unsigned char>(s[i]);
      int n = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
      char32_t u = n == 1 ? c : c & (0xFF >> (n + 1));
      for (int k = 1; k < n && i + size_t(k) < s.size(); k++) u = u << 6 | (static_cast<unsigned char>(s[i + size_t(k)]) & 0x3F);
      i += size_t(n);
      if (u < 0x10000) r += char16_t(u);
      else r += char16_t(0xD7C0 + (u >> 10)), r += char16_t(0xDC00 | (u & 0x3FF));
    }
    return r;
  };
  State s;
  {
    std::lock_guard<std::mutex> g(gLock);
    s = gFake;
  }
  int n = atoi(arg.c_str()), from = s.mark >= 0 ? s.mark : s.sel, to = s.mark >= 0 ? s.markTo : s.selTo;
  std::u16string with;
  bool marks = false;
  if (op == "enter" && !gFakeNewline) {
    andropkg_ime_enter();
    return;
  } else if (op == "back" && to == 0) {
    andropkg_ime_delete_backward();
    return;
  } else if (op == "enter") {
    with = u"\n";
  } else if (op == "type") {  // (what was marked is typed over)
    with = utf16(arg);
  } else if (op == "mark") {
    with = utf16(arg);
    marks = true;
  } else if (op == "unmark") {
    with = s.text.substr(size_t(from), size_t(to - from));
  } else if (op == "back") {  // N characters before the cursor
    from = s.sel == s.selTo ? std::max(s.sel - n, 0) : s.sel;
    to = s.selTo;
  } else if (op == "correct") {  // "N,TEXT": instead of the N characters before the cursor
    from = std::max(s.sel - n, 0);
    with = utf16(arg.substr(arg.find(',') + 1));
  } else if (op == "select") {
    from = to = 0;
    sscanf(arg.c_str(), "%d,%d", &s.sel, &s.selTo);
  } else {
    ALOGW("test: ime %s?", op.c_str());
    return;
  }
  if (op != "select") {
    s.text.replace(size_t(from), size_t(to - from), with);
    s.sel = s.selTo = from + int(with.size());
  }
  s.mark = marks && !with.empty() ? from : -1;
  s.markTo = marks && !with.empty() ? s.sel : -1;
  {
    std::lock_guard<std::mutex> g(gLock);
    gFake = s;
  }
  Update(s);
}
