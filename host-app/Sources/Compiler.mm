// andropkg host — machine code for the apps installed on this iPhone.
//
// iOS runs no code that is made while an app runs, but it loads libraries that are signed by the app's own
// team. So an app is compiled the first time it opens, by ART's own compiler (runtime/aot/compiler.cc) in
// this process, before the VM starts; the result is wrapped into a library and signed with the certificate
// that AndroPkg was signed with, as native libraries are (NativeInstaller.swift). Without one, apps are
// interpreted.
//
// ART looks for it next to the APK: oat/arm64/<name>.odex and .vdex. <name>.stamp, three lines, says which
// AndroPkg made it from which APK, for which certificate, and how it went.
//
// Of a large app only a part is compiled, as Android does it: what its developers found to matter (its
// baseline profile), and what the user really used. The runtime writes the methods that it had to interpret
// to <name>.ran; when there are enough new ones, the app is compiled again the next time it opens.
#import "Compiler.h"

#include <dlfcn.h>
#include <mach-o/dyld.h>
#include <mach-o/loader.h>
#include <pthread.h>
#include <sys/mount.h>
#include <sys/stat.h>

#include <string>

#import "AndroPkgRunner-Swift.h"
#include "../../runtime/aot/compiler.h"
#include "Runtime.h"

namespace {

// Dex code up to this size is compiled whole (as with scripts/aot-app.sh; for tests, too: the environment).
uint64_t Whole() {
  const char* limit = getenv("ANDROPKG_AOT_LIMIT");
  return limit ? strtoull(limit, nullptr, 10) : 10'000'000;
}
// Tried so often if AndroPkg ends in the middle: it may have been closed, or the compiler has crashed.
constexpr int kAttempts = 2;

// Results, in the stamp.
NSString* const kCompiled = @"compiled";  // whole
NSString* const kInPart = @"in part ";    // and how many methods were in the .ran file (perhaps none is compiled)
NSString* const kStarted = @"started ";   // and how often
NSString* const kFailed = @"failed";

struct Files {
  NSString* apk;   // with the dex code
  NSString* odex;
  NSString* vdex;
  NSString* stamp;
  NSString* ran;
};

Files FilesOf(NSString* apk) {
  BOOL directory = NO;
  [NSFileManager.defaultManager fileExistsAtPath:apk isDirectory:&directory];
  Files f;
  f.apk = directory ? [apk stringByAppendingPathComponent:@"base.apk"] : apk;
  NSString* code = [[f.apk.stringByDeletingLastPathComponent stringByAppendingPathComponent:@"oat/arm64"]
      stringByAppendingPathComponent:f.apk.lastPathComponent.stringByDeletingPathExtension];
  f.odex = [code stringByAppendingPathExtension:@"odex"];
  f.vdex = [code stringByAppendingPathExtension:@"vdex"];
  f.stamp = [code stringByAppendingPathExtension:@"stamp"];
  f.ran = [code stringByAppendingPathExtension:@"ran"];
  return f;
}

void Remove(const Files& f) {
  for (NSString* path in @[ f.odex, f.vdex, f.stamp ]) unlink(path.fileSystemRepresentation);
}

int64_t MethodsThatRan(const Files& f) {
  struct stat st;
  return stat(f.ran.fileSystemRepresentation, &st) == 0 ? st.st_size / 8 : 0;  // (runtime/art/method_profile.cc)
}

// The number after one of the results above; -1: another result.
int64_t NumberOf(NSString* prefix, NSString* result) {
  return [result hasPrefix:prefix] ? [result substringFromIndex:prefix.length].longLongValue : -1;
}

// This build of ART: compiled code calls it, and reads its data, at fixed places.
NSString* ArtBuild() {
  static NSString* build = [] {
    for (uint32_t i = 0; i < _dyld_image_count(); i++) {
      const char* name = _dyld_get_image_name(i);
      if (!name || !strstr(name, "/libart.dylib")) continue;
      auto* header = reinterpret_cast<const mach_header_64*>(_dyld_get_image_header(i));
      auto* at = reinterpret_cast<const uint8_t*>(header + 1);
      for (uint32_t c = 0; c < header->ncmds; c++) {
        auto* command = reinterpret_cast<const load_command*>(at);
        if (command->cmd == LC_UUID) {
          return [[NSUUID alloc] initWithUUIDBytes:reinterpret_cast<const uuid_command*>(at)->uuid].UUIDString;
        }
        at += command->cmdsize;
      }
    }
    return @"?";
  }();
  return build;
}

NSString* Version(const Files& f) {
  struct stat st = {};
  stat(f.apk.fileSystemRepresentation, &st);
  return [NSString stringWithFormat:@" %lld %ld.%ld", st.st_size, st.st_mtimespec.tv_sec, st.st_mtimespec.tv_nsec];
}

NSString* MadeFrom(const Files& f) { return [ArtBuild() stringByAppendingString:Version(f)]; }

// The stamp's lines: made from, certificate, result. Always three.
NSArray<NSString*>* ReadStamp(const Files& f) {
  NSString* text = [NSString stringWithContentsOfFile:f.stamp encoding:NSUTF8StringEncoding error:nil];
  NSArray* lines = [text componentsSeparatedByString:@"\n"];
  return lines.count == 3 ? lines : @[ @"", @"", @"" ];
}

void WriteStamp(const Files& f, NSString* result) {
  NSString* text = [@[ MadeFrom(f), AndropkgNativeInstaller.signerID ?: @"", result ] componentsJoinedByString:@"\n"];
  [text writeToFile:f.stamp atomically:YES encoding:NSUTF8StringEncoding error:nil];
}

using CompileFunction = decltype(&andropkg_compile);
using ProgressFunction = decltype(&andropkg_compile_progress);

template <typename F>
F Compiler(const char* function) {
  static void* const library = dlopen("@rpath/libandropkg_compiler.dylib", RTLD_NOW);
  return library ? reinterpret_cast<F>(dlsym(library, function)) : nullptr;
}

struct Work {
  AndropkgCompileJob job;
  CompileFunction compile;
  int result;
  char note[1024];
};

void* CompileThread(void* arg) {
  pthread_setname_np("andropkg compiler");
  auto* w = static_cast<Work*>(arg);
  w->result = w->compile(&w->job, w->note, sizeof(w->note));
  return nullptr;
}

// ANDROPKG_TEST_COMPILE=1: also without a certificate. (iOS refuses the code then, unless it is signed
// elsewhere: scripts/test-compile-ios.sh.)
bool Testing() { return getenv("ANDROPKG_TEST_COMPILE") != nullptr; }

}  // namespace

BOOL AndropkgNeedsCompiling(NSString* apk) {
  if (getenv("ANDROPKG_NO_AOT")) return NO;
  if (!AndropkgNativeInstaller.hasCertificate && !Testing()) return NO;
  if ([apk hasPrefix:NSBundle.mainBundle.bundlePath]) return NO;  // (compiled when AndroPkg was built)
  Files f = FilesOf(apk);
  NSArray<NSString*>* stamp = ReadStamp(f);
  if (![stamp[0] isEqualToString:MadeFrom(f)] || ![stamp[1] isEqualToString:AndropkgNativeInstaller.signerID ?: @""]) return YES;
  if (int64_t attempts = NumberOf(kStarted, stamp[2]); attempts >= 0) return attempts < kAttempts;
  // Enough new methods: at first some hundred, then a quarter of what there was.
  int64_t compiled = NumberOf(kInPart, stamp[2]);
  return compiled >= 0 && MethodsThatRan(f) - compiled >= MAX(500, compiled / 4);
}

void AndropkgCompile(NSString* apk, void (^progress)(float)) {
  Files f = FilesOf(apk);
  auto compile = Compiler<CompileFunction>("andropkg_compile");
  auto how_far = Compiler<ProgressFunction>("andropkg_compile_progress");
  if (!compile || !how_far) {
    NSLog(@"andropkg: no compiler: %s", dlerror());
    return;
  }
  NSFileManager* fm = NSFileManager.defaultManager;
  NSString* dir = f.odex.stringByDeletingLastPathComponent;
  [fm createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:nil];
  // (It can be made again at any time: not a part of the iPhone's backup.)
  [[NSURL fileURLWithPath:dir.stringByDeletingLastPathComponent] setResourceValue:@YES forKey:NSURLIsExcludedFromBackupKey error:nil];
  struct statfs disk = {};
  if (statfs(dir.fileSystemRepresentation, &disk) == 0 && disk.f_bavail * disk.f_bsize < 500'000'000) {
    NSLog(@"andropkg: %@ is not compiled: less than 500 MB are free", f.apk.lastPathComponent);
    return;
  }
  NSArray<NSString*>* before = ReadStamp(f);
  if (![before[0] hasSuffix:Version(f)]) unlink(f.ran.fileSystemRepresentation);  // (another version's)
  int64_t attempts = [before[0] isEqualToString:MadeFrom(f)] ? MAX(0, NumberOf(kStarted, before[2])) : 0;
  Remove(f);
  WriteStamp(f, [kStarted stringByAppendingFormat:@"%lld", attempts + 1]);

  const std::string boot_class_path = AndropkgSetUpAndroid();
  NSString* root = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"android-root"];
  NSString* elf = [NSTemporaryDirectory() stringByAppendingPathComponent:@"compiled.odex"];
  NSString* vdex = [NSTemporaryDirectory() stringByAppendingPathComponent:@"compiled.vdex"];
  Work w = {{root.fileSystemRepresentation, boot_class_path.c_str(), f.apk.fileSystemRepresentation,
             f.apk.lastPathComponent.fileSystemRepresentation, elf.fileSystemRepresentation, Whole(),
             f.ran.fileSystemRepresentation},
            compile, kAndropkgCompileFailed, ""};
  dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, dispatch_get_main_queue());
  dispatch_source_set_timer(timer, DISPATCH_TIME_NOW, NSEC_PER_SEC / 10, NSEC_PER_SEC / 50);
  dispatch_source_set_event_handler(timer, ^{ progress(how_far()); });
  dispatch_resume(timer);
  CFAbsoluteTime t0 = CFAbsoluteTimeGetCurrent();
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setstacksize(&attr, 8 << 20);
  pthread_attr_set_qos_class_np(&attr, QOS_CLASS_USER_INITIATED, 0);
  pthread_t t;
  if (pthread_create(&t, &attr, CompileThread, &w) == 0) pthread_join(t, nullptr);
  pthread_attr_destroy(&attr);
  dispatch_source_cancel(timer);
  CFAbsoluteTime t1 = CFAbsoluteTimeGetCurrent();

  NSString* result = w.result == kAndropkgCompiled ? kCompiled
                     : w.result == kAndropkgCompileFailed ? kFailed
                                                          : [kInPart stringByAppendingFormat:@"%lld", MethodsThatRan(f)];
  if (w.result == kAndropkgCompiled || w.result == kAndropkgCompiledInPart) {
    NSString* error = [AndropkgNativeInstaller signCode:elf to:f.odex unsigned:!AndropkgNativeInstaller.hasCertificate];
    NSError* moved = nil;
    if (!error && ![fm moveItemAtPath:vdex toPath:f.vdex error:&moved]) error = moved.localizedDescription;
    if (error) {
      NSLog(@"andropkg: the code of %@: %@", f.apk.lastPathComponent, error);
      Remove(f);
      result = kFailed;
    }
  }
  unlink(elf.fileSystemRepresentation);
  unlink(vdex.fileSystemRepresentation);
  WriteStamp(f, result);
  NSLog(@"andropkg: %@: %s; %@ (%.1f s, then %.1f s)", f.apk.lastPathComponent, w.note, result, t1 - t0,
        CFAbsoluteTimeGetCurrent() - t1);
}

void AndropkgUseCode(NSString* apk) {
  if ([apk hasPrefix:NSBundle.mainBundle.bundlePath]) return;
  Files f = FilesOf(apk);
  NSArray<NSString*>* stamp = ReadStamp(f);
  const bool current = [stamp[0] isEqualToString:MadeFrom(f)];
  const bool in_part = NumberOf(kInPart, stamp[2]) >= 0;
  if (current && in_part) setenv("ANDROPKG_RAN", f.ran.fileSystemRepresentation, 1);
  if ((current && (in_part || [stamp[2] isEqualToString:kCompiled])) || access(f.odex.fileSystemRepresentation, F_OK) != 0) return;
  NSLog(@"andropkg: the machine code of %@ is not of this app or this AndroPkg", f.apk.lastPathComponent);
  Remove(f);
}

void AndropkgRemoveCode(NSString* apk) {
  Files f = FilesOf(apk);
  Remove(f);
  unlink(f.ran.fileSystemRepresentation);
}
