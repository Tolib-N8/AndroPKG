// andropkg: what the two halves of Bluetooth Low Energy share: the devices around (bluetooth.mm)
// and being one oneself (bluetooth_peripheral.mm).
#pragma once

#import <CoreBluetooth/CoreBluetooth.h>
#include <jni.h>

#include "attached_env.h"

// BluetoothImpl's natives of the peripheral side.
void andropkg_bind_bluetooth_peripheral(JNIEnv* env, jclass c);
// The user has turned the pretend radio on.
void andropkg_bluetooth_pretend_on();

namespace andropkg_bluetooth {

extern JavaVM* gVm;
extern jclass gClass;  // dev.andropkg.system.BluetoothImpl (global)

bool Pretend();
bool PretendIs(const char* what);
bool PretendRadio();  // whether it is on

// Everything of CoreBluetooth happens on this queue.
dispatch_queue_t Queue();

NSString* Str(JNIEnv* env, jstring s);
jstring JavaString(JNIEnv* env, NSString* s);
jbyteArray JavaBytes(JNIEnv* env, NSData* d);
NSData* Bytes(JNIEnv* env, jbyteArray a);  // nil for null
NSString* LongUuid(CBUUID* u);             // 128 bits, as java.util.UUID writes them
CBUUID* Uuid(NSString* s);                 // the shortest form (iOS counts the bytes of an advertisement)

template <typename F>
void WithEnv(F f) {
  if (!gClass) return;
  AttachedEnv env(gVm);
  if (!env) return;
  env->PushLocalFrame(32);
  f(env.get());
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
  env->PopLocalFrame(nullptr);
}

}  // namespace andropkg_bluetooth
