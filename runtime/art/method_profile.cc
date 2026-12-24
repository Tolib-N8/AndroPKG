// andropkg: ANDROPKG_METHOD_PROFILE=<file> adds, when the process exits, every Java method that the
// interpreter ran to <file>, one a line, in the text form of ART's profiles ("H" is a method worth
// compiling): HLandroid/view/View;->draw(Landroid/graphics/Canvas;)V
// To be used with ANDROPKG_NO_AOT=1: only interpreted calls are counted (nterp's hotness counters).
// scripts/aot-profile.sh runs the test apps with it.
#include <fcntl.h>
#include <stdlib.h>
#include <unistd.h>

#include <string>

#include "art_method-inl.h"
#include "class_linker.h"
#include "dex/dex_file-inl.h"
#include "jit/jit.h"
#include "mirror/class-inl.h"
#include "runtime.h"
#include "scoped_thread_state_change-inl.h"
#include "thread.h"

namespace art {

class RunMethods : public ClassVisitor {
 public:
  explicit RunMethods(uint16_t untouched) : untouched_(untouched) {}

  bool operator()(ObjPtr<mirror::Class> klass) override REQUIRES_SHARED(Locks::mutator_lock_) {
    if (klass->IsProxyClass() || klass->IsArrayClass() || klass->IsPrimitive() || !klass->IsResolved()) return true;
    for (ArtMethod& method : klass->GetDeclaredMethods(kRuntimePointerSize)) {
      if (!method.IsInvokable() || method.IsNative() || !method.CounterHasChanged(untouched_)) continue;
      const DexFile* dex = method.GetDexFile();
      const dex::MethodId& id = dex->GetMethodId(method.GetDexMethodIndex());
      text_ += "H";
      text_ += dex->GetMethodDeclaringClassDescriptor(id);
      text_ += "->";
      text_ += dex->GetMethodName(id);
      text_ += dex->GetMethodSignature(id).ToString();
      text_ += "\n";
    }
    return true;
  }

  const std::string& Text() const { return text_; }

 private:
  const uint16_t untouched_;
  std::string text_;
};

static void WriteMethodProfile(const char* path) {
  Runtime* runtime = Runtime::Current();
  if (runtime == nullptr) return;
  if (Thread::Current() == nullptr &&
      !runtime->AttachCurrentThread("method profile", /*as_daemon=*/ true, nullptr, /*create_peer=*/ false)) {
    return;
  }
  Thread* self = Thread::Current();
  RunMethods methods(runtime->GetJITOptions()->GetWarmupThreshold());
  {
    ScopedObjectAccess soa(self);
    runtime->GetClassLinker()->VisitClasses(&methods);
  }
  int fd = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0644);
  if (fd < 0) return;
  const std::string& text = methods.Text();
  for (size_t at = 0; at < text.size();) {
    ssize_t n = write(fd, text.data() + at, text.size() - at);
    if (n <= 0) break;
    at += static_cast<size_t>(n);
  }
  close(fd);
}

}  // namespace art

// Called where the process ends itself (JVM_Halt, a finished test).
extern "C" __attribute__((visibility("default"))) void andropkg_write_method_profile() {
  if (const char* path = getenv("ANDROPKG_METHOD_PROFILE")) art::WriteMethodProfile(path);
}
