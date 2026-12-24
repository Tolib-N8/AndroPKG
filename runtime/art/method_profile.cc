// andropkg: which Java methods the interpreter ran, for the compiler. Only interpreted calls are counted
// (nterp's hotness counters): what is compiled already does not show up.
//
// ANDROPKG_RAN=<dir>/oat/arm64/<name>.ran: the methods of an app, <dir>/<name>.apk, which is then compiled
// by them (runtime/aot/compiler.cc). AndroPkg sets it for the large apps installed on the iPhone (host-app/
// Sources/Compiler.mm). New ones are added at the end of the file: pairs of 32-bit numbers, the checksum of
// a dex file and the method's index in it.
//
// ANDROPKG_METHOD_PROFILE=<file>: every method, added to <file>, one a line, in the text form of ART's
// profiles ("H" is a method worth compiling): HLandroid/view/View;->draw(Landroid/graphics/Canvas;)V
// To be used with ANDROPKG_NO_AOT=1. scripts/aot-profile.sh runs the test apps with it.
#include <fcntl.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <unistd.h>

#include <functional>
#include <mutex>
#include <set>
#include <string>
#include <utility>
#include <vector>

#include "art_method-inl.h"
#include "class_linker.h"
#include "dex/dex_file-inl.h"
#include "jit/jit.h"
#include "mirror/class-inl.h"
#include "runtime.h"
#include "scoped_thread_state_change-inl.h"
#include "thread.h"

namespace art {

using Use = std::function<void(const DexFile& dex, uint32_t method)>;

class RunMethods : public ClassVisitor {
 public:
  RunMethods(uint16_t untouched, const Use& use) : untouched_(untouched), use_(use) {}

  bool operator()(ObjPtr<mirror::Class> klass) override REQUIRES_SHARED(Locks::mutator_lock_) {
    if (klass->IsProxyClass() || klass->IsArrayClass() || klass->IsPrimitive() || !klass->IsResolved()) return true;
    for (ArtMethod& method : klass->GetDeclaredMethods(kRuntimePointerSize)) {
      if (!method.IsInvokable() || method.IsNative() || !method.CounterHasChanged(untouched_)) continue;
      use_(*method.GetDexFile(), method.GetDexMethodIndex());
    }
    return true;
  }

 private:
  const uint16_t untouched_;
  const Use& use_;
};

// (Any thread, also one of the host's.)
static void ForEachMethodThatRan(const Use& use) {
  Runtime* runtime = Runtime::Current();
  if (runtime == nullptr) return;
  const bool attach = Thread::Current() == nullptr;
  if (attach && !runtime->AttachCurrentThread("method profile", /*as_daemon=*/ true, nullptr, /*create_peer=*/ false)) return;
  {
    RunMethods visitor(runtime->GetJITOptions()->GetWarmupThreshold(), use);
    ScopedObjectAccess soa(Thread::Current());
    runtime->GetClassLinker()->VisitClasses(&visitor);
  }
  if (attach) runtime->DetachCurrentThread();
}

static void Append(const char* path, const void* data, size_t size) {
  int fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
  if (fd < 0) return;
  const char* at = static_cast<const char*>(data);
  while (size != 0) {
    ssize_t n = write(fd, at, size);
    if (n <= 0) break;
    at += n;
    size -= static_cast<size_t>(n);
  }
  close(fd);
}

static void WriteMethodProfile(const char* path) {
  std::string text;
  ForEachMethodThatRan([&](const DexFile& dex, uint32_t method) {
    const dex::MethodId& id = dex.GetMethodId(method);
    text += "H";
    text += dex.GetMethodDeclaringClassDescriptor(id);
    text += "->";
    text += dex.GetMethodName(id);
    text += dex.GetMethodSignature(id).ToString();
    text += "\n";
  });
  Append(path, text.data(), text.size());
}

static void WriteMethodsThatRan(const std::string& path) {
  using Method = std::pair<uint32_t, uint32_t>;
  static std::set<Method> known;  // those in the file
  static_assert(sizeof(Method) == 8);
  if (known.empty()) {
    struct stat st;
    int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd >= 0 && fstat(fd, &st) == 0) {
      std::vector<Method> old(static_cast<size_t>(st.st_size) / sizeof(Method));
      ssize_t n = read(fd, old.data(), old.size() * sizeof(Method));
      if (n > 0) known.insert(old.begin(), old.begin() + n / static_cast<ssize_t>(sizeof(Method)));
    }
    if (fd >= 0) close(fd);
  }
  std::string apk = path;  // <dir>/oat/arm64/<name>.ran -> <dir>/<name>.apk
  const size_t oat = apk.rfind("/oat/arm64/");
  const size_t dot = apk.rfind('.');
  if (oat == std::string::npos || dot < oat) return;
  apk = apk.substr(0, oat) + apk.substr(oat + 10, dot - oat - 10) + ".apk";
  std::vector<Method> added;
  const DexFile* last = nullptr;
  bool wanted = false;
  ForEachMethodThatRan([&](const DexFile& dex, uint32_t method) {
    if (&dex != last) {
      last = &dex;
      wanted = dex.GetLocation().compare(0, apk.size(), apk) == 0;  // (or <apk>!classes2.dex)
    }
    if (!wanted) return;
    Method m(dex.GetLocationChecksum(), method);
    if (known.insert(m).second) added.push_back(m);
  });
  if (!added.empty()) Append(path.c_str(), added.data(), added.size() * sizeof(Method));
}

}  // namespace art

// Called where the process ends itself (JVM_Halt, a finished test), and by the host when the app goes to the
// background: iOS may end it there.
extern "C" __attribute__((visibility("default"))) void andropkg_write_method_profile() {
  static std::mutex* const lock = new std::mutex;
  std::lock_guard<std::mutex> one_at_a_time(*lock);
  if (const char* path = getenv("ANDROPKG_METHOD_PROFILE")) art::WriteMethodProfile(path);
  if (const char* path = getenv("ANDROPKG_RAN")) art::WriteMethodsThatRan(path);
}
