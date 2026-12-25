// andropkg: effects on what the app plays (audio_effects.cc, in libandroid_runtime).
//
// Whatever plays (AudioTrack, MediaPlayer, SoundPool, the NDK's AAudio and OpenSL ES) has a source
// here, in an audio session, and passes its sound through it: that applies the effects that the app
// made for the session (android.media.audiofx), then those of session 0, the output mix. The other
// libraries find these functions by dlsym.
#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Audio session ids are unique in the app, whoever makes them.
int andropkg_new_audio_session(void);

/// Something that plays. `delay_ms`: how long after andropkg_effects_process it is heard (what a
/// Visualizer shows is as old).
void* andropkg_effects_source(int session, int delay_ms);
void andropkg_effects_source_session(void* source, int session);
void andropkg_effects_source_delay(void* source, int delay_ms);
/// The auxiliary effect (a reverb of session 0) that gets the source's sound at `level`; 0: none.
/// False if there is no such effect.
int andropkg_effects_source_send(void* source, int effect_id, float level);
void andropkg_effects_source_free(void* source);

/// Applies the effects, in place: `count` channels, whose samples are `stride` floats apart.
/// Costs nothing while there are none. On the source's own audio thread.
void andropkg_effects_process(void* source, float* const* channels, int count, int stride, int frames, int rate);
/// The same for interleaved samples, floats or 16-bit integers.
void andropkg_effects_process_pcm(void* source, void* pcm, int is_float, int channels, int frames, int rate);

/// Whether the source's session (or the output mix) has effects.
int andropkg_effects_wanted(void* source);
/// Calls `fn` whenever an effect is made or a pre-processing one changes, on the thread that did it,
/// until ctx is unwatched (not from `fn`): no call follows then.
void andropkg_effects_watch(void (*fn)(void* ctx), void* ctx);
void andropkg_effects_unwatch(void* ctx);

/// The pre-processing that a recording session has (android.media.audiofx.AcousticEchoCanceler,
/// NoiseSuppressor, AutomaticGainControl), and when that changes.
enum { ANDROPKG_VOICE_AEC = 1, ANDROPKG_VOICE_NS = 2, ANDROPKG_VOICE_AGC = 4 };
int andropkg_effects_voice(int session);

#ifdef __cplusplus
}

#include <dlfcn.h>

/// For the libraries that are not linked with libandroid_runtime.
namespace andropkg_effects {
#define ANDROPKG_EFFECTS_API(X) X(source) X(source_session) X(source_delay) X(source_send) X(source_free) X(process) X(wanted) X(watch) X(unwatch)
struct Api {
#define X(name) decltype(&andropkg_effects_##name) name = reinterpret_cast<decltype(name)>(dlsym(RTLD_DEFAULT, "andropkg_effects_" #name));
  ANDROPKG_EFFECTS_API(X)
#undef X
  decltype(&andropkg_new_audio_session) new_session =
      reinterpret_cast<decltype(new_session)>(dlsym(RTLD_DEFAULT, "andropkg_new_audio_session"));
};
inline const Api& api() {
  static const Api a;
  return a;
}
}  // namespace andropkg_effects
#endif
