// andropkg: the microphone (audio_input.mm, in libandroid_runtime). AudioRecord, MediaRecorder
// (libmedia_jni) and the NDK's AAudio and OpenSL ES (ndk-libs, by dlsym) record through this.
#pragma once
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// `frames` interleaved float frames; `time_ns` is when the first one was captured, on
/// System.nanoTime()'s clock. On the microphone's own thread.
typedef void (*andropkg_mic_fn)(void* ctx, const float* pcm, int frames, int64_t time_ns);

/// Starts recording at `rate` with `channels` (the one microphone in each) in blocks of
/// `block_frames` (0: 20 ms). NULL if there is no microphone or iOS does not allow it.
/// `source` is what for (MediaRecorder.AudioSource, AAUDIO_INPUT_PRESET_*): VOICE_COMMUNICATION is
/// without echoes and noise. So is what has effects for that in its audio session, `session`.
void* andropkg_mic_open(int rate, int channels, int block_frames, int source, int session, andropkg_mic_fn fn, void* ctx);
/// No call to `fn` follows once it returns, and none is still running (unless it is called from
/// `fn` itself).
void andropkg_mic_close(void* mic);
/// iOS's (or the test microphone's) permission.
int andropkg_mic_allowed(void);

#ifdef __cplusplus
}
#endif
