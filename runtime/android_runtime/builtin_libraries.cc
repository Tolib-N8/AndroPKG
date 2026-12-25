// andropkg: JNI libraries of the framework that have no file of their own. Their classes ask for them
// by System.loadLibrary when they are first used; what they do is in this library.
#include <jni.h>
#include <string.h>

void andropkg_load_audio_effects(JNIEnv* env);  // media/audio_effects.cc
void andropkg_load_face_detector(JNIEnv* env);  // media/face_detector.mm
void andropkg_load_drm_manager(JNIEnv* env);    // absent_devices.cc
void andropkg_load_media_parser(JNIEnv* env);   // absent_devices.cc
void andropkg_load_renderscript(JNIEnv* env);   // renderscript/renderscript_jni.cc

namespace {

struct Library {
  const char* name;
  void (*load)(JNIEnv*);
};
const Library kLibraries[] = {
    {"libFFTEm", andropkg_load_face_detector},
    {"libaudioeffect_jni", andropkg_load_audio_effects},
    {"libdrmframework_jni", andropkg_load_drm_manager},
    {"libmediaparser-jni", andropkg_load_media_parser},
    {"librs_jni", andropkg_load_renderscript},
};

}  // namespace

/// Asked by libnativeloader, before it looks for a file.
extern "C" __attribute__((visibility("default"))) int andropkg_load_builtin_library(JNIEnv* env, const char* name) {
  for (const auto& l : kLibraries) {
    if (strcmp(l.name, name) != 0) continue;
    if (l.load) l.load(env);
    return 1;
  }
  return 0;
}
