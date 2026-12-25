// System calls by their numbers, as code makes them that has no C library under it (Go), and memory given back.
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/futex.h>
#include <sched.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/select.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/utsname.h>
#include <time.h>
#include <unistd.h>

#define JNI(ret, name) JNIEXPORT ret JNICALL Java_dev_andropkg_test_signals_MainActivity_##name
static char line[2000];
static size_t len;
static void add(const char *f, ...) {
    va_list a;
    va_start(a, f);
    len += (size_t)vsnprintf(line + len, sizeof line - len, f, a);
    va_end(a);
}
static jstring said(JNIEnv *env) { len = 0; return (*env)->NewStringUTF(env, line); }

extern long on_stack(void *sp, long nr, long a, long b, long c, long d, long e, long f);
extern long kept(void);  // 0: getpid() left every register but x0 alone
__asm__(".text\n.p2align 2\n"
        "on_stack:\n stp x29, x30, [sp, #-32]!\n str x19, [sp, #16]\n mov x19, sp\n mov sp, x0\n mov x8, x1\n mov x0, x2\n mov x1, x3\n"
        " mov x2, x4\n mov x3, x5\n mov x4, x6\n mov x5, x7\n svc #0\n mov sp, x19\n ldr x19, [sp, #16]\n ldp x29, x30, [sp], #32\n ret\n"
        "kept:\n stp x29, x30, [sp, #-80]!\n stp d8, d9, [sp, #16]\n stp d10, d11, [sp, #32]\n stp d12, d13, [sp, #48]\n stp d14, d15, [sp, #64]\n"
        ".irp n,1,2,3,4,5,6,7,9,10,11,12,13,14,15,16,17\n mov x\\n, #(\\n * 5)\n .endr\n"
        ".irp n,0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31\n movi v\\n\\().16b, #(\\n + 3)\n .endr\n"
        " mov x8, #172\n cmp x1, x1\n svc #0\n cset x8, ne\n"
        ".irp n,1,2,3,4,5,6,7,9,10,11,12,13,14,15,16,17\n sub x\\n, x\\n, #(\\n * 5)\n orr x8, x8, x\\n\n .endr\n"
        ".irp n,0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21,22,23,24,25,26,27,28,29,30,31\n"
        " umov w9, v\\n\\().b[0]\n sub w9, w9, #(\\n + 3)\n orr x8, x8, x9\n umov w9, v\\n\\().b[15]\n sub w9, w9, #(\\n + 3)\n orr x8, x8, x9\n .endr\n"
        " mov x0, x8\n ldp d8, d9, [sp, #16]\n ldp d10, d11, [sp, #32]\n ldp d12, d13, [sp, #48]\n ldp d14, d15, [sp, #64]\n ldp x29, x30, [sp], #80\n ret\n");

// A goroutine's stack: 2 KB, and what is below it belongs to somebody else.
static _Alignas(16) unsigned char small[4096];
#define RAW(nr, ...) RAW_(nr, ##__VA_ARGS__, 0, 0, 0, 0, 0, 0)
#define RAW_(nr, a, b, c, d, e, f, ...) on_stack(small + 2048 + 128, nr, (long)(a), (long)(b), (long)(c), (long)(d), (long)(e), (long)(f))

JNI(jstring, smallStack)(JNIEnv *env, jclass c) {
    memset(small, 0xee, sizeof small);
    int p[2];
    add("pipe=%ld", RAW(SYS_pipe2, p, O_CLOEXEC));
    add(" write=%ld", RAW(SYS_write, p[1], "hello", 5));
    char b[8] = "";
    add(" read=%ld,%s", RAW(SYS_read, p[0], b, 8), b);
    struct timespec t;
    add(" clock=%ld", RAW(SYS_clock_gettime, CLOCK_MONOTONIC, &t));
    long fd = RAW(SYS_openat, AT_FDCWD, "/proc/self/maps", O_RDONLY);
    char maps[256];
    add(" maps=%d,%d", fd > 0, RAW(SYS_read, fd, maps, sizeof maps) == sizeof maps);
    RAW(SYS_close, fd);
    add(" bad=%ld,%ld", RAW(SYS_read, 9999, b, 1), RAW(SYS_openat, AT_FDCWD, "/no/such/file", 0));
    errno = 5;
    RAW(SYS_close, 9999);
    add(" errno=%d", errno);
    int used = 0;
    while (used < 2048 && small[2048 + 127 - used] != 0xee) used++;
    int dirty = 0;
    for (int i = 0; i < 2048; i++) dirty += small[i] != 0xee;
    add(" stack used=%d below=%d kept=%ld", used <= 128, dirty, kept());
    close(p[0]);
    close(p[1]);
    return said(env);
}

struct dent { uint64_t ino; int64_t off; uint16_t size; uint8_t type; char name[]; };
static void names(long fd, size_t room) {
    char b[4096];
    int seen = 0, calls = 0, right = 0;
    unsigned sum = 0;
    for (long n; (n = RAW(SYS_getdents64, fd, b, room)) > 0; calls++)
        for (long at = 0; at < n;) {
            struct dent *d = (struct dent *)(b + at);
            if (!strncmp(d->name, "file", 4)) { seen++; sum += (unsigned)atoi(d->name + 4); right += d->type == DT_REG && d->ino && d->size % 8 == 0; }
            else if (!strcmp(d->name, "sub")) right += d->type == DT_DIR;
            at += d->size;
        }
    add(" %d/%u/%d in %s", seen, sum, right, calls == 1 ? "one" : calls > 1 ? "several" : "none");
}
struct kernel_sigaction { void *handler; uint64_t flags; void *restorer; uint64_t mask; };
static void nothing(int s) { (void)s; }

JNI(jstring, calls)(JNIEnv *env, jclass c, jstring jdir) {
    const char *dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    char path[512], b[1024];
    snprintf(path, sizeof path, "%s/dents", dir);
    mkdir(path, 0700);
    long d = RAW(SYS_openat, AT_FDCWD, path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    RAW(SYS_mkdirat, d, "sub", 0700);
    for (int i = 1; i <= 30; i++) {
        snprintf(b, sizeof b, "file%d", i);
        close((int)RAW(SYS_openat, d, b, O_CREAT | O_WRONLY, 0600));
    }
    add("getdents");
    names(d, 4096);
    add(" again=%ld", RAW(SYS_getdents64, d, b, sizeof b));
    RAW(SYS_lseek, d, 0, SEEK_SET);
    names(d, 200);
    add(" small=%ld", RAW(SYS_lseek, d, 0, SEEK_SET) == 0 ? RAW(SYS_getdents64, d, b, 8) : 1);
    struct stat st;
    memset(&st, 0, sizeof st);
    add(" | fstatat=%ld,%d", RAW(SYS_newfstatat, d, "", &st, 0x1000), S_ISDIR(st.st_mode));
    add(" access=%ld,%ld", RAW(SYS_faccessat, d, "file1", R_OK, 0xdead), RAW(SYS_faccessat, d, "nofile", R_OK, 0xdead));
    add(" chmod=%ld", RAW(SYS_fchmodat, d, "file1", 0400, 0xdead));
    fstatat((int)d, "file1", &st, 0);
    add(",%o", st.st_mode & 0777);
    RAW(SYS_close, d);
    memset(b, 0, sizeof b);
    long n = RAW(SYS_getcwd, b, sizeof b);
    add(" cwd=%d", n == (long)strlen(b) + 1 && b[0] == '/');
    add(" cwd small=%ld", RAW(SYS_getcwd, b, 0));
    uint64_t cpus = 0;
    n = RAW(SYS_sched_getaffinity, 0, 128, &cpus);
    add(" | affinity=%ld,%d", n, __builtin_popcountll(cpus) == sysconf(_SC_NPROCESSORS_ONLN));
    static _Alignas(65536) char pages[65536];
    unsigned char in[16];
    pages[0] = 1;
    add(" mincore=%ld,%ld", RAW(SYS_mincore, pages, 1, in), RAW(SYS_mincore, pages + 4096, 1, in));
    add(" priority=%d", RAW(SYS_getpriority, PRIO_PROCESS, 0) == 20 - getpriority(PRIO_PROCESS, 0));
    struct rlimit64 limit;
    add(" prlimit=%ld,%d", RAW(SYS_prlimit64, 0, RLIMIT_NOFILE, NULL, &limit), limit.rlim_cur > 100);
    struct utsname u;
    add(" uname=%ld,%s,%s", RAW(SYS_uname, &u), u.sysname, u.machine);
    add(" ids=%d,%d", RAW(SYS_gettid) == gettid(), RAW(SYS_getpid) == getpid());
    int word = 3;
    struct timespec soon = {0, 20000000}, past = {1, 0};
    add(" | futex=%ld,%ld", RAW(SYS_futex, &word, FUTEX_WAIT_PRIVATE, 3, &soon), RAW(SYS_futex, &word, FUTEX_WAIT_PRIVATE, 4, &soon));
    add(" sleep=%ld,%ld", RAW(SYS_clock_nanosleep, CLOCK_MONOTONIC, TIMER_ABSTIME, &past, NULL), RAW(SYS_nanosleep, &soon, NULL));
    int p[2];
    pipe2(p, O_NONBLOCK);
    long ep = RAW(SYS_epoll_create1, EPOLL_CLOEXEC);
    struct epoll_event e = {.events = EPOLLIN | EPOLLET, .data.u64 = 0x1234567890}, out = {0};
    n = RAW(SYS_epoll_ctl, ep, EPOLL_CTL_ADD, p[0], &e);
    add(" epoll=%ld,%ld", n, RAW(SYS_epoll_pwait, ep, &out, 1, 10, NULL, 8));
    write(p[1], "x", 1);
    n = RAW(SYS_epoll_pwait, ep, &out, 1, 1000, NULL, 8);
    add(",%ld,%d", n, out.data.u64 == 0x1234567890 && (out.events & EPOLLIN));
    fd_set r;
    FD_ZERO(&r);
    FD_SET(p[0], &r);
    sigset_t none;
    sigemptyset(&none);
    const long mask[2] = {(long)&none, 8};
    struct timespec second = {1, 0};
    add(" pselect=%ld,%d", RAW(SYS_pselect6, p[0] + 1, &r, NULL, NULL, &second, mask), FD_ISSET(p[0], &r) != 0);
    RAW(SYS_read, p[0], b, 1);
    add(" again=%ld", RAW(SYS_read, p[0], b, 1));
    close(p[0]);
    close(p[1]);
    RAW(SYS_close, ep);
    struct kernel_sigaction a = {(void *)nothing, SA_RESTART | SA_ONSTACK, NULL, 1ULL << 39}, old = {0};
    struct sigaction seen;
    n = RAW(SYS_rt_sigaction, 45, &a, NULL, 8);
    sigaction(45, NULL, &seen);
    add(" | sigaction=%ld,%d", n, seen.sa_handler == nothing && seen.sa_flags == (int)a.flags && sigismember(&seen.sa_mask, 40) == 1);
    n = RAW(SYS_rt_sigaction, 45, NULL, &old, 8);
    add(",%ld,%d", n, old.handler == a.handler && old.flags == a.flags && old.mask == a.mask);
    a.handler = SIG_DFL;
    RAW(SYS_rt_sigaction, 45, &a, NULL, 8);
    errno = 0;
    n = syscall(SYS_openat, AT_FDCWD, "/no/such/file", 0);
    add(" | libc=%ld,%d", n, errno == ENOENT);
    add(" pid=%d random=%ld", syscall(SYS_getpid) == getpid(), syscall(SYS_getrandom, b, 16, 0));
    n = syscall(425, 1, NULL);               // io_uring_setup
    add(" unknown=%ld,%d", n, errno == ENOSYS);
    (*env)->ReleaseStringUTFChars(env, jdir, dir);
    return said(env);
}

static int all(const unsigned char *p, size_t n, int v) { for (size_t i = 0; i < n; i++) if (p[i] != v) return 0; return 1; }
JNI(jstring, memory)(JNIEnv *env, jclass c, jstring jdir) {
    const size_t page = (size_t)getpagesize(), n = 64 * page;
    unsigned char *m = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    memset(m, 0xaa, n);
    int r = madvise(m + 8 * page, 16 * page, MADV_DONTNEED);
    add("dontneed=%d,%d,%d,%d", r, all(m, 8 * page, 0xaa), all(m + 8 * page, 16 * page, 0), all(m + 24 * page, 40 * page, 0xaa));
    memset(m, 0xbb, n);
    add(" written=%d", all(m, n, 0xbb));
    mprotect(m + 4 * page, 4 * page, PROT_READ);
    r = madvise(m, n, MADV_DONTNEED);        // over areas with different rights, which stay
    int zeros = all(m, n, 0);
    unsigned char in[4];
    int p[2];
    pipe(p);
    write(p[1], "abcd", 4);                  // (the kernel says what may be written, without a fault)
    add(" rights=%d,%d,%d,%d", r, zeros, read(p[0], m + 5 * page, 1) == -1 && errno == EFAULT, read(p[0], m + 9 * page, 1) == 1);
    close(p[0]);
    close(p[1]);
    r = madvise(m + 1, page, MADV_DONTNEED);
    add(" unaligned=%d,%d", r, errno == EINVAL);
    munmap(m + page, page);
    r = madvise(m, 4 * page, MADV_DONTNEED);
    add(" hole=%d,%d", r, errno == ENOMEM);
    munmap(m, n);
    void *h = NULL;
    posix_memalign(&h, page, 32 * page);
    memset(h, 0xcc, 32 * page);
    r = madvise(h, 32 * page, MADV_DONTNEED);
    add(" malloc=%d,%d", r, all(h, 32 * page, 0));
    free(h);
    int fd = memfd_create("shared", 0);
    ftruncate(fd, (off_t)(4 * page));
    unsigned char *s = mmap(NULL, 4 * page, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    memset(s, 0xdd, 4 * page);
    r = madvise(s, 4 * page, MADV_DONTNEED);  // a file's pages: read from the file again
    add(" shared=%d,%d", r, all(s, 4 * page, 0xdd));
    munmap(s, 4 * page);
    close(fd);
    (void)in;
    return said(env);
}
