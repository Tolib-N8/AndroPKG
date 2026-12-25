// The runtime's functions (runtime/**, EXPORTed as andropkg_*), looked up by name.
#pragma once
#include <dlfcn.h>
#include <string.h>

#include <string>

// Tells ART, by its environment, where Android's files are: in the app's bundle and its data. Returns the
// boot class path. (main.mm)
std::string AndropkgSetUpAndroid();

// Null until ART has loaded their library. A library can be found by name a little earlier than it
// is ready: while dyld is still at its static constructors, on ART's thread. The libraries say when
// they are done with it.
inline void* AndropkgRuntime(const char* name) {
  void* f = dlsym(RTLD_DEFAULT, name);
  Dl_info in;
  if (!f || !dladdr(f, &in) || !in.dli_fname) return nullptr;
  bool media = strstr(in.dli_fname, "libmedia_jni") != nullptr;
  auto ready = static_cast<const int*>(dlsym(RTLD_DEFAULT, media ? "andropkg_media_ready" : "andropkg_runtime_ready"));
  return ready && __atomic_load_n(ready, __ATOMIC_ACQUIRE) ? f : nullptr;
}
template <typename F>
F Runtime(const char* name) {
  return reinterpret_cast<F>(AndropkgRuntime(name));
}
