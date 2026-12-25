// andropkg NDK layer — internal interfaces.
//
// Android NDK code (arm64 ELF, bionic ABI) runs in-process next to Darwin code. The loader
// (loader/) links each image; this layer supplies what the images import: the bionic libc
// ABI on top of Darwin's libSystem, the other NDK system libraries (liblog, libdl,
// libandroid, ...), and a JNI function table safe for AAPCS64 variadic callers.
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/types.h>

#include "andropkg/loader.h"

#ifdef __cplusplus
extern "C" {
#endif

#define NDK_EXPORT __attribute__((visibility("default")))
#define NDK_LOG_TAG "andropkg-ndk"

// ---- linker (linker.c) ---------------------------------------------------------------------
typedef struct ndk_lib ndk_lib;

/// Loads an app ELF library (full path, or a bare name searched next to already loaded ones
/// and in the app's native library directory) with its DT_NEEDED closure; runs initializers.
ndk_lib *ndk_load(const char *path_or_name, char *err, size_t errlen);
void *ndk_sym(ndk_lib *lib, const char *name);
/// True if `pc` lies inside a loaded Android image (code compiled for the AAPCS64 ABI).
bool ndk_is_android_pc(uintptr_t pc);
void ndk_set_library_dir(const char *dir);
/// Executables (exec.c): loaded and linked once; each run restores the pristine writable
/// segments and runs the initializers again (a fresh process image).
ndk_lib *ndk_load_executable(const char *path, char *err, size_t errlen);
void ndk_executable_begin(ndk_lib *l);
void ndk_executable_end(ndk_lib *l);
uintptr_t ndk_lib_entry(ndk_lib *l);

// ---- in-process "processes" (exec.c) -------------------------------------------------------
typedef struct ndk_proc ndk_proc;
ndk_proc *ndk_current_proc(void);
void ndk_set_current_proc(ndk_proc *p);
/// The fd a "process" thread means by 0/1/2 (its pipes), else `fd`.
int ndk_proc_fd(int fd);
/// The app's stdin, stdout, stderr (libc_stdio.c).
FILE *ndk_std_stream(int i);
/// The stream a "process" thread means by one of them, else `f`.
void *ndk_proc_stream(void *f);
/// exit() inside a "process": ends that process only. Returns if not in one.
void ndk_proc_exit(int status);
/// __cxa_atexit inside a "process": registered with it. Returns false if not in one.
bool ndk_proc_atexit(void (*fn)(void *), void *arg);

// ---- system libraries (system.c) -----------------------------------------------------------
/// The implementation of an NDK system library symbol (bionic_<name> here, or a Darwin
/// function with the identical ABI), or NULL.
void *ndk_system_impl(const char *name);
/// True if `name` is exported by some NDK system library (libc, libm, liblog, ...).
bool ndk_system_known(const char *name);
/// True if `soname` names an NDK system library (libc.so, libGLESv2.so, ...).
bool ndk_is_system_lib(const char *soname);
/// libandropkg_gl (runtime/opengl/egl.m): a GL entry point of the platform's OpenGL (ES) by its
/// GLES name, or NULL; its own bionic_<name> (EGL, GL wrappers), or NULL.
void *ndk_gl_proc(const char *name);
void *andropkg_gl_symbol(const char *name);
/// A stub that logs "<name> is not implemented" when called and returns 0.
void *ndk_trap_stub(const char *name);

// ---- logging -------------------------------------------------------------------------------
void ndk_log(int prio, const char *fmt, ...) __attribute__((format(printf, 2, 3)));
// The app's audio effects on what AAudio and OpenSL ES play (aaudio.c; runtime/media/audio_effects.h).
void *ndk_effects_new(int *session, int delay_ms);  // *session 0: a new one; below 0: none
void ndk_effects_free(void *source);
void ndk_effects_run(void *source, void *pcm, bool is_float, int channels, int frames, int rate);
// A stream's place in the audio session (aaudio.c). iOS may silence the app: a call, Siri, an alarm.
// The stream runs on then, unheard, as on Android: instead of sound(true), take() is called at its pace.
typedef struct NdkSession NdkSession;
NdkSession *ndk_session_new(bool (*sound)(void *ctx, bool on), void (*take)(void *ctx), void *ctx, int frames, int rate);
bool ndk_session_start(NdkSession *s);  // calls sound(true), or take() from now on; false: sound() failed
void ndk_session_stop(NdkSession *s);   // no call of either follows
void ndk_session_free(NdkSession *s);
int ndk_audio_device(bool input);       // the AudioDeviceInfo id in use
enum { NDK_LOG_DEBUG = 3, NDK_LOG_INFO = 4, NDK_LOG_WARN = 5, NDK_LOG_ERROR = 6 };

// ---- errno (libc_errno.c) ------------------------------------------------------------------
int ndk_errno_to_linux(int darwin_errno);
int ndk_errno_to_darwin(int linux_errno);
/// After a failed Darwin call: rewrites errno (shared storage) into the Linux value.
void ndk_fix_errno(void);

// ---- virtual kernel files (libc_extra.c) ---------------------------------------------------
const char *ndk_virtual_file(const char *path, char *buf, size_t n);
int ndk_virtual_fd(const char *content);

// ---- signals (signals.c) -------------------------------------------------------------------
int ndk_signal_to_darwin(int linux_signal);
/// Sends a signal to thread `tid` (0: to the process) with its si_code and si_value: 0 or a Linux errno.
int ndk_send_signal(int tid, int s, int code, uint64_t value);
/// The calling thread gets an alternate signal stack if it has none, as bionic gives one to each.
void ndk_signal_stack(void);
/// The signals without a Darwin counterpart which the calling thread blocks (Linux's bits).
uint64_t ndk_blocked_signals(void);
void ndk_block_signals(uint64_t set);

// ---- eventfd / epoll (libc_net.c): hooks for read/write/close/fcntl -----------------------
bool ndk_eventfd_read(int fd, void *buf, size_t n, ssize_t *ret);
ssize_t ndk_packets_end(int fd, ssize_t r);  // (libc_net.c)
bool ndk_eventfd_write(int fd, const void *buf, size_t n, ssize_t *ret);
bool ndk_eventfd_nonblock(int fd, int set, int *flags);
void ndk_eventfd_close(int fd);
void ndk_epoll_close(int fd);
void ndk_timerfd_close(int fd);  // (libc_more.c)
bool ndk_app_logger(int buffer, int prio, const char *tag, const char *msg);

/// bionic's text is UTF-8 in every locale, "C" as well: %ls, %lc and %s of a wide format need it.
struct _xlocale *ndk_utf8_locale(void);  // (va.c)

// ---- AAPCS64 varargs (va.c) ----------------------------------------------------------------
/// The arguments of an AAPCS64 variadic call: register save areas + stack.
typedef struct {
    const uint64_t *gr; int gi, gn;   // general registers (x-regs not taken by named args)
    const double *fr; int fi, fn;     // FP registers (d-regs)
    const uint8_t *vr16;              // with a real va_list: 16-byte vr slots (for long double)
    const uint64_t *stack; int si;
} ndk_va;

/// An AAPCS64 va_list as passed (by reference) to v*printf-style functions.
typedef struct {
    void *stack;
    void *gr_top;
    void *vr_top;
    int gr_offs;
    int vr_offs;
} ndk_aapcs_va_list;

void ndk_va_from_list(ndk_va *v, ndk_aapcs_va_list *ap, uint64_t *gr_buf, double *fr_buf, int max);
uint64_t ndk_va_int(ndk_va *v);
double ndk_va_double(ndk_va *v);
double ndk_va_long_double(ndk_va *v);

/// Builds a Darwin va_list (an array of 8-byte slots) for a printf format, pulling the
/// arguments from an AAPCS64 call; rewrites the format where bionic and Darwin differ (%m).
/// Returns the number of slots; `fmt_out` receives the (possibly rewritten) format.
int ndk_printf_args(const char *fmt, ndk_va *v, uint64_t *slots, int max_slots, char *fmt_out, size_t fmt_cap);

#ifdef __cplusplus
}
#endif
