// andropkg: the host's keyboard as the app's input method (ime.cc, dev.andropkg.system.HostIme).
#pragma once
#include <jni.h>

#include <string>

// What the host's text view has changed, in UTF-16 units of the text with this version: `text`
// instead of start..end; the selection before and after; what is being composed after (-1: nothing).
struct ImeEdit {
  int version = 0;
  int start = 0, end = 0;
  int was = 0, wasTo = 0;
  int sel = 0, selTo = 0;
  int mark = -1, markTo = -1;
  std::u16string text;
};

// In window_jni.cc: to HostIme.edit on the focused window's Looper, HostApp.keyboardCovers on the
// main one.
void PostImeEdit(const ImeEdit& edit);
void PostImeCovers(int height);

void RegisterIme(JNIEnv* env, jclass host_ime);

// The test script's "ime ..." commands: what iOS's text view would do (where there is none).
void TestIme(const std::string& command);
