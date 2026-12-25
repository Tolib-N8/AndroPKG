// andropkg: the app's sound among the phone's (audio_session.mm, in libandroid_runtime).
//
// iOS gives an app one audio session. Whatever plays or records in the app (AudioTrack, MediaPlayer,
// SoundPool, the NDK's AAudio and OpenSL ES, the microphone) is a member of it: it says when it starts
// and stops, and hears when iOS takes the sound away (a call, an alarm, headphones that are pulled out)
// and gives it back. What the session is like follows from Android's side: the audio focus that the app
// holds, its mode, the device it has chosen (dev.andropkg.system.AudioServiceImpl).
#pragma once
#include <jni.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
  /// Its sound stands still: iOS has stopped the queue, or it is to pause it itself.
  ANDROPKG_AUDIO_LOST = 0,
  /// Go on. (Also to one that never stopped.)
  ANDROPKG_AUDIO_BACK = 1,
  /// Another device is in use now.
  ANDROPKG_AUDIO_ROUTE = 2,
};
/// LOST and BACK come to those that are started, ROUTE to all; on a thread of the session's own.
typedef void (*andropkg_audio_fn)(void* ctx, int event);

/// `records`: it needs the microphone.
void* andropkg_audio_join(int records, andropkg_audio_fn fn, void* ctx);
/// Before its queue starts. 0: iOS does not let it sound now (a call); ANDROPKG_AUDIO_BACK says when it does.
int andropkg_audio_start(void* member);
void andropkg_audio_stop(void* member);
/// No event follows once it returns. (None of these may be called with a lock held that `fn` takes.)
void andropkg_audio_leave(void* member);

/// The device in use (AudioDeviceInfo.getId()).
int andropkg_audio_output(void);
int andropkg_audio_input(void);
/// How much later than its queue says a sound is heard, in microseconds: headphones without a wire take their time.
int andropkg_audio_latency(void);
/// AudioManager.setMicrophoneMute.
int andropkg_microphone_muted(void);

/// The app's MediaSession plays: the lock screen is its, and other apps' sound stops.
void andropkg_audio_now_playing(int on);
/// The app is in front again.
void andropkg_audio_returned(void);
/// What a test makes happen ("audio" in ANDROPKG_TEST_SCRIPT).
void andropkg_test_audio(const char* command);

#ifdef __cplusplus
}

/// Binds the natives of dev.andropkg.system.AudioServiceImpl.
void andropkg_bind_audio(JNIEnv* env, jclass c);
/// An AudioRecord has started or stopped: for AudioManager.getActiveRecordingConfigurations.
void andropkg_audio_records(JNIEnv* env, bool on, int session, int source, int rate, int channels, int encoding);

#include <dlfcn.h>
#include <stdlib.h>

namespace andropkg_audio {
/// The volume of a queue or a player. ANDROPKG_MUTE=1: all goes as it does, but nobody hears it.
inline float Heard(float volume) {
  static const bool mute = getenv("ANDROPKG_MUTE") != nullptr;
  return mute ? 0 : volume;
}
}  // namespace andropkg_audio

/// For the libraries that are not linked with libandroid_runtime.
namespace andropkg_audio {
#define ANDROPKG_AUDIO_API(X) X(join) X(start) X(stop) X(leave) X(output) X(latency)
struct Api {
#define X(name) decltype(&andropkg_audio_##name) name = reinterpret_cast<decltype(name)>(dlsym(RTLD_DEFAULT, "andropkg_audio_" #name));
  ANDROPKG_AUDIO_API(X)
#undef X
};
inline const Api& api() {
  static const Api a;
  return a;
}
}  // namespace andropkg_audio
#endif
