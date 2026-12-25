// andropkg: descriptors for what the runtime itself prints.
//
// Its log goes to stderr. Apps put pipes in the place of descriptors 1 and 2 and log what comes out of them (every
// app with Go's mobile runtime does): the log would go round in circles. So the C library's stdout and stderr of
// this process write to copies; 1 and 2 are the app's (ndk-libs/libc_stdio.c has streams on them for its code).
#include <fcntl.h>
#include <stdio.h>

__attribute__((constructor)) static void OwnStreams() {
  FILE* const own[] = {stdout, stderr};
  for (FILE* f : own) {
    int fd = -1;
    for (int from = 200; fd < 0 && from > 0; from /= 2) {  // (far from what an app would name)
      fd = fcntl(fileno(f), F_DUPFD_CLOEXEC, from);
    }
    if (fd >= 0) f->_file = static_cast<short>(fd);
  }
}
