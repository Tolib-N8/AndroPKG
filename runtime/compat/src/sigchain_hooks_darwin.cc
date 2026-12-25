// andropkg: bionic's optional hook consulted by ART's sigchain (weakly referenced and
// checked for nullptr there). Mach-O links need a definition; "no handler" == false.
#include <signal.h>

extern "C" bool android_handle_signal(int, siginfo_t*, void*) { return false; }

// The handlers an app's native code sets for faults (ndk-libs/signals.c) come after ART's own in its signal
// chain, and before the crash report. (libart's own sigaction() is the chain's: sigchainlib/sigchain.cc.)
extern "C" __attribute__((visibility("default"))) int andropkg_chain_sigaction(
    int signo, const struct sigaction* act, struct sigaction* old) {
  return sigaction(signo, act, old);
}
