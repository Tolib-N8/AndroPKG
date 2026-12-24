// andropkg (macOS dev loop): dalvikvm runs the VM on a secondary thread and keeps the process
// main thread in CFRunLoopRun(), as the iOS host does with UIKit. Apple frameworks that deliver
// work through the main queue (AVFoundation's player, notifications) then behave as on iOS.
//
//   dalvikvm [-Xbootclasspath:...] --compile <apk> <name> <odex> <bytes> [options and class to run]
// compiles an app first, in this process, as AndroPkg does on the iPhone (runtime/aot/compiler.h). Above
// that size, also by the methods that ran before (ANDROPKG_RAN, runtime/art/method_profile.cc).
#include <CoreFoundation/CoreFoundation.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <string>
#include <vector>

#include "../aot/compiler.h"

int andropkg_dalvikvm_main_cxx(int argc, char** argv);  // AOSP dalvikvm.cc main(), renamed

namespace {
std::vector<char*> gArgs;

// Takes --compile and its values out of the arguments. False: only that was asked for.
bool CompileFirst(int* result) {
  size_t at = 1;
  std::string boot_class_path;
  while (at < gArgs.size() && strcmp(gArgs[at], "--compile") != 0) {
    if (strncmp(gArgs[at], "-Xbootclasspath:", 16) == 0) boot_class_path = gArgs[at] + 16;
    if (gArgs[at][0] != '-') return true;  // (the class, then its arguments)
    at++;
  }
  if (at + 4 >= gArgs.size()) return true;
  void* library = dlopen("@rpath/libandropkg_compiler.dylib", RTLD_NOW);
  auto compile = library ? reinterpret_cast<decltype(&andropkg_compile)>(dlsym(library, "andropkg_compile")) : nullptr;
  if (compile == nullptr) {
    fprintf(stderr, "no compiler: %s\n", dlerror());
    exit(1);
  }
  char** v = &gArgs[at + 1];
  AndropkgCompileJob job = {getenv("ANDROPKG_ANDROID_ROOT"), boot_class_path.c_str(), v[0], v[1], v[2],
                            strtoull(v[3], nullptr, 10), getenv("ANDROPKG_RAN")};
  char note[1024] = "";
  *result = compile(&job, note, sizeof(note));
  fprintf(stderr, "%s: %s\n", job.name, note);
  gArgs.erase(gArgs.begin() + at, gArgs.begin() + at + 5);
  return at < gArgs.size();
}

void* RunVm(void*) {
  int result = 0;
  if (!CompileFirst(&result)) exit(result == kAndropkgCompileFailed ? 1 : 0);
  gArgs.push_back(nullptr);
  exit(andropkg_dalvikvm_main_cxx(static_cast<int>(gArgs.size() - 1), gArgs.data()));
}
}  // namespace

int main(int argc, char** argv) {
  gArgs.assign(argv, argv + argc);
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setstacksize(&attr, 8 << 20);  // the main thread's default
  pthread_t vm;
  if (pthread_create(&vm, &attr, RunVm, nullptr) != 0) return 1;
  CFRunLoopRun();
  return 0;
}
