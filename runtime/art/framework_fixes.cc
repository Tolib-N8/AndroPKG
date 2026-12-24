// andropkg: bugs of the device image's framework, corrected in its dex code as it is mapped (the
// jars stay as they are).
#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>

#include <android-base/logging.h>

#include "art_method-inl.h"
#include "dex/code_item_accessors-inl.h"
#include "dex/dex_file-inl.h"
#include "dex/dex_instruction-inl.h"
#include "instrumentation.h"
#include "jni/jni_internal.h"
#include "runtime.h"
#include "scoped_thread_state_change-inl.h"

namespace art {

// The first release of Android 14: ViewGroup.dispatchGenericPointerEvent asks for
//   x = event.getXDispatchLocation(0); y = event.getXDispatchLocation(0);
// so a mouse's wheel and its buttons' events look for their view at (x, x). The second call becomes
// getYDispatchLocation. To be called before the method has run (nterp remembers what it called).
static bool FixGenericPointerDispatch(JNIEnv* env) {
  jclass view_group = env->FindClass("android/view/ViewGroup");
  jmethodID id = view_group ? env->GetMethodID(view_group, "dispatchGenericPointerEvent", "(Landroid/view/MotionEvent;)Z")
                            : nullptr;
  if (id == nullptr) {
    env->ExceptionClear();
    return false;
  }
  ScopedObjectAccess soa(env);
  ArtMethod* method = jni::DecodeArtMethod(id);
  const DexFile& dex = *method->GetDexFile();
  uint16_t* second = nullptr;
  uint32_t x_index = 0;
  for (const DexInstructionPcPair& i : method->DexInstructions()) {
    if (i->Opcode() != Instruction::INVOKE_VIRTUAL) continue;
    std::string_view name = dex.GetMethodName(dex.GetMethodId(i->VRegB_35c()));
    if (name == "getYDispatchLocation") return false;  // as it should be
    if (name != "getXDispatchLocation") continue;
    if (x_index == i->VRegB_35c()) second = const_cast<uint16_t*>(reinterpret_cast<const uint16_t*>(&i.Inst()));
    x_index = i->VRegB_35c();
  }
  if (second == nullptr) return false;
  const dex::MethodId& x = dex.GetMethodId(x_index);
  const dex::StringId* y_name = dex.FindStringId("getYDispatchLocation");
  const dex::MethodId* y =
      y_name ? dex.FindMethodId(dex.GetTypeId(x.class_idx_), *y_name, dex.GetProtoId(x.proto_idx_)) : nullptr;
  if (y == nullptr) return false;
  // (A private mapping of the jar: only these pages get their own copy.)
  uintptr_t page = reinterpret_cast<uintptr_t>(second) & ~static_cast<uintptr_t>(getpagesize() - 1);
  size_t length = reinterpret_cast<uintptr_t>(second + 2) - page;
  if (mprotect(reinterpret_cast<void*>(page), length, PROT_READ | PROT_WRITE) != 0) {
    PLOG(WARNING) << "andropkg: the framework stays as it is";
    return false;
  }
  second[1] = static_cast<uint16_t>(dex.GetIndexForMethodId(*y));
  mprotect(reinterpret_cast<void*>(page), length, PROT_READ);
  // Machine code made ahead of time comes from the jar as it is: this method is interpreted.
  Runtime::Current()->GetInstrumentation()->InitializeMethodsCode(method, /*aot_code=*/ nullptr);
  return true;
}

}  // namespace art

extern "C" __attribute__((visibility("default"))) void andropkg_fix_pointer_dispatch(JNIEnv* env) {
  if (art::FixGenericPointerDispatch(env)) LOG(INFO) << "andropkg: ViewGroup.dispatchGenericPointerEvent corrected";
}
