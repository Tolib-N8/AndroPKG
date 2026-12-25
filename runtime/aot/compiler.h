// andropkg: ART's compiler as a library, libandropkg_compiler (compiler.cc): the dex code of an app ->
// arm64 machine code. AndroPkg on the iPhone uses it for the apps installed there, before it starts one
// (host-app/Sources/Compiler.mm), and scripts/aot-app.sh for those that are bundled (dalvikvm --compile).
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

struct AndropkgCompileJob {
  const char* android_root;     // the directory with apex/ and system/
  const char* boot_class_path;  // its jars, as the app will have them, separated by ":"
  const char* apk;              // the APK, jar or dex file to compile
  const char* name;             // the file name it has where it runs
  const char* odex;             // to be written: an ELF file. Next to it: the .vdex, also needed
  // Up to this many bytes of dex code, everything is compiled (machine code takes about four times as
  // much). Of a larger app, the methods in the baseline profile of its APK are, as on a phone, and those
  // that ran before. One of which neither is known stays interpreted.
  uint64_t whole;
  const char* ran;              // the file with the latter (runtime/art/method_profile.cc); there may be none
};

enum AndropkgCompileResult {
  kAndropkgCompiled,       // all of it
  kAndropkgCompiledInPart,
  kAndropkgNotCompiled,    // (or there is no dex code)
  kAndropkgCompileFailed,
};

// Needs a process without a runtime (ART): it makes one of its own, gone when this returns. `note`: what
// was compiled, or why nothing was. Uses much of the stack: at least 8 MB, as for the VM.
int andropkg_compile(const struct AndropkgCompileJob* job, char* note, size_t note_size);

// How far andropkg_compile() on another thread is: 0 to 1.
float andropkg_compile_progress(void);

#ifdef __cplusplus
}
#endif
