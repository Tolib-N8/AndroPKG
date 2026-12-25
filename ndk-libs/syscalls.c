// andropkg NDK layer — Linux system calls by number (arm64): syscall(), and code that traps with `svc #0` itself (Go's
// runtime and its whole library, Rust's rustix, anti-tamper code), which the converter sends to shim/src/syscall.c.
//
// Most are the C library's functions of the same name here, with the same arguments, structures and flags. Where the
// kernel's call differs from the library's, there is a function for it below.
#include <errno.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <sys/select.h>
#include <sys/times.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#include "andropkg/syscall.h"
#include "ndk_internal.h"

typedef long (*sysfn)(long, long, long, long, long, long);
static long failing(int e) { errno = e; return -1; }
static long result(long r) { if (r == -1) ndk_fix_errno(); return r; }

// ---- where the kernel's call is not the library's ------------------------------------------------------------------

extern long ndk_rt_sigaction(), ndk_tkill(), ndk_getdents64();
extern int bionic_faccessat(int, const char *, int, int), bionic_fchmodat(int, const char *, mode_t, int),
    bionic_openat(int, const char *, int, int), bionic_fstat(int, void *), bionic_fstatat(int, const char *, void *, int),
    bionic_futimens(int, const struct timespec *), bionic_utimensat(int, const char *, const struct timespec *, int),
    bionic_clock_nanosleep(int, int, const struct timespec *, struct timespec *), bionic_getpriority(int, int),
    bionic_posix_fadvise(int, off_t, off_t, int), bionic_sched_getaffinity(int, size_t, void *), bionic_gettid(void),
    bionic_pselect(int, fd_set *, fd_set *, fd_set *, const struct timespec *, const void *);
extern char *bionic_getcwd(char *, size_t);
extern ssize_t bionic_preadv2(int, const struct iovec *, int, off_t, int), bionic_pwritev2(int, const struct iovec *, int, off_t, int);

static long sys_getcwd(char *b, size_t n) { return n == 0 ? failing(34) : bionic_getcwd(b, n) ? (long)strlen(b) + 1 : -1; }
static long sys_faccessat(int d, const char *p, int mode) { return bionic_faccessat(d, p, mode, 0); }
static long sys_fchmodat(int d, const char *p, mode_t mode) { return bionic_fchmodat(d, p, mode, 0); }
static long sys_openat2(int d, const char *p, const uint64_t how[3]) { return bionic_openat(d, p, (int)how[0], (int)how[1]); }
static long sys_newfstatat(int d, const char *p, void *st, int flags) {
    return (flags & 0x1000) && p && !*p ? bionic_fstat(d, st) : bionic_fstatat(d, p, st, flags);  // AT_EMPTY_PATH
}
static long sys_utimensat(int d, const char *p, const struct timespec *t, int flags) {
    return p ? bionic_utimensat(d, p, t, flags) : bionic_futimens(d, t);
}
static long sys_clock_nanosleep(int c, int flags, const struct timespec *t, struct timespec *left) {
    int e = bionic_clock_nanosleep(c, flags, t, left);
    return e ? failing(e) : 0;
}
static long sys_fadvise64(int fd, off_t from, off_t n, int advice) {
    int e = bionic_posix_fadvise(fd, from, n, advice);
    return e ? failing(e) : 0;
}
static long sys_getpriority(int which, int who) { return 20 - bionic_getpriority(which, who); }
static long sys_sched_getaffinity(int tid, size_t n, void *set) {  // how many bytes it wrote
    size_t have = n < 8 ? n : 8;
    return n & 7 ? failing(22) : bionic_sched_getaffinity(tid, have, set) ? -1 : (long)have;
}
static long sys_pselect6(int n, fd_set *r, fd_set *w, fd_set *e, const struct timespec *t, void *const mask[2]) {
    return bionic_pselect(n, r, w, e, t, mask ? mask[0] : NULL);
}
static long sys_preadv2(int fd, const struct iovec *v, int n, off_t at, long high, int flags) { (void)high; return bionic_preadv2(fd, v, n, at, flags); }
static long sys_pwritev2(int fd, const struct iovec *v, int n, off_t at, long high, int flags) { (void)high; return bionic_pwritev2(fd, v, n, at, flags); }
static long sys_rt_sigqueueinfo(int pid, int s, const int32_t *info) {
    if (pid != getpid()) return failing(3);
    int e = ndk_send_signal(0, s, info[2], *(const uint64_t *)(info + 6));
    return e ? failing(e) : 0;
}
static long sys_rt_tgsigqueueinfo(int pid, int tid, int s, const int32_t *info) {
    if (pid != getpid()) return failing(3);
    int e = ndk_send_signal(tid, s, info[2], *(const uint64_t *)(info + 6));
    return e ? failing(e) : 0;
}
static long sys_sync(void) { sync(); return 0; }
static long sys_times(struct tms *t) { return result((long)times(t)); }
static long sys_getpgid(int pid) { return result(getpgid(pid)); }
static long sys_getsid(int pid) { return result(getsid(pid)); }
static long sys_set_tid_address(void) { return bionic_gettid(); }
static long sys_nothing(void) { return 0; }     // set_robust_list

// ---- the table -----------------------------------------------------------------------------------------------------

// N: the call returns an int, whose upper half is undefined in a register. L: a long or a pointer.
#define CALLS(N, L) \
    N(5, setxattr) N(6, lsetxattr) N(7, fsetxattr) L(8, getxattr) L(9, lgetxattr) L(10, fgetxattr) L(11, listxattr) \
    L(12, llistxattr) L(13, flistxattr) N(14, removexattr) N(15, lremovexattr) N(16, fremovexattr) \
    N(19, eventfd) N(20, epoll_create1) N(21, epoll_ctl) N(22, epoll_pwait) N(23, dup) N(24, dup3) N(25, fcntl) \
    N(26, inotify_init1) N(27, inotify_add_watch) N(28, inotify_rm_watch) N(29, ioctl) N(32, flock) N(33, mknodat) \
    N(34, mkdirat) N(35, unlinkat) N(36, symlinkat) N(37, linkat) N(38, renameat) N(43, statfs) N(44, fstatfs) \
    N(45, truncate) N(46, ftruncate) N(47, fallocate) N(49, chdir) N(50, fchdir) N(52, fchmod) N(54, fchownat) \
    N(55, fchown) N(56, openat) N(57, close) N(59, pipe2) L(62, lseek) L(63, read) L(64, write) L(65, readv) \
    L(66, writev) L(67, pread64) L(68, pwrite64) L(69, preadv) L(70, pwritev) L(71, sendfile) N(73, ppoll) \
    L(78, readlinkat) N(80, fstat) N(82, fsync) N(83, fdatasync) N(84, sync_file_range) N(85, timerfd_create) \
    N(86, timerfd_settime) N(87, timerfd_gettime) N(90, capget) N(94, _exit) N(95, waitid) N(101, nanosleep) \
    N(102, getitimer) N(103, setitimer) N(113, clock_gettime) N(114, clock_getres) L(117, ptrace) \
    N(118, sched_setparam) N(119, sched_setscheduler) N(120, sched_getscheduler) N(121, sched_getparam) \
    N(122, sched_setaffinity) N(124, sched_yield) N(125, sched_get_priority_max) N(126, sched_get_priority_min) \
    N(127, sched_rr_get_interval) N(129, kill) N(131, tgkill) N(132, sigaltstack) N(133, sigsuspend) \
    N(135, sigprocmask) N(136, sigpending) N(137, sigtimedwait) N(140, setpriority) N(143, setregid) N(144, setgid) \
    N(145, setreuid) N(146, setuid) N(147, setresuid) N(148, getresuid) N(149, setresgid) N(150, getresgid) \
    N(158, getgroups) N(160, uname) N(163, getrlimit) N(164, setrlimit) N(165, getrusage) N(166, umask) N(167, prctl) \
    N(169, gettimeofday) N(172, getpid) N(173, getppid) N(174, getuid) N(175, geteuid) N(176, getgid) N(177, getegid) \
    N(178, gettid) N(179, sysinfo) N(198, socket) N(199, socketpair) N(200, bind) N(201, listen) N(202, accept) \
    N(203, connect) N(204, getsockname) N(205, getpeername) L(206, sendto) L(207, recvfrom) N(208, setsockopt) \
    N(209, getsockopt) N(210, shutdown) L(211, sendmsg) L(212, recvmsg) L(213, readahead) N(215, munmap) \
    L(216, mremap) L(222, mmap) N(226, mprotect) N(227, msync) N(228, mlock) N(229, munlock) N(230, mlockall) \
    N(231, munlockall) N(232, mincore) N(233, madvise) N(242, accept4) N(243, recvmmsg) N(260, wait4) \
    N(261, prlimit64) N(267, syncfs) N(269, sendmmsg) L(270, process_vm_readv) L(271, process_vm_writev) \
    N(276, renameat2) L(278, getrandom) N(279, memfd_create) N(284, mlock2) L(285, copy_file_range) N(291, statx) \
    N(436, close_range) N(439, faccessat)
#define OWN(X) \
    X(17, sys_getcwd) X(48, sys_faccessat) X(53, sys_fchmodat) X(61, ndk_getdents64) X(72, sys_pselect6) \
    X(79, sys_newfstatat) X(81, sys_sync) X(88, sys_utimensat) X(96, sys_set_tid_address) X(99, sys_nothing) \
    X(115, sys_clock_nanosleep) X(123, sys_sched_getaffinity) X(130, ndk_tkill) X(134, ndk_rt_sigaction) \
    X(138, sys_rt_sigqueueinfo) X(141, sys_getpriority) X(153, sys_times) X(155, sys_getpgid) X(156, sys_getsid) \
    X(223, sys_fadvise64) X(240, sys_rt_tgsigqueueinfo) X(286, sys_preadv2) X(287, sys_pwritev2) X(437, sys_openat2)

// Only the addresses of the library's functions are of interest here, not their types.
#define DECLARE(nr, name) extern const char call_##name[] __asm__("_bionic_" #name);
CALLS(DECLARE, DECLARE)

static struct { sysfn fn; bool is_int; } g_calls[440];

static bool emulated(long nr) { return nr >= 0 && nr < 440 && g_calls[nr].fn; }
static long call(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    long r = g_calls[nr].fn(a0, a1, a2, a3, a4, a5);
    return g_calls[nr].is_int ? (long)(int)r : r;
}

/// What the converted `svc` instructions reach: the result, or -errno.
static long svc_call(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    static int trace = -1;
    if (trace < 0) trace = getenv("ANDROPKG_LOG_SVC") != NULL;
    const int before = errno;
    long r = ANDROPKG_SYSCALL_UNHANDLED;
    if (emulated(nr)) {
        errno = 0;
        r = call(nr, a0, a1, a2, a3, a4, a5);
        if (r == -1 && errno != 0) r = -(long)errno;  // (already Linux's number)
    }
    if (trace) ndk_log(NDK_LOG_INFO, "svc %ld (%#lx, %#lx, %#lx, %#lx) = %#lx", nr, a0, a1, a2, a3, r);
    errno = before;                                   // (the kernel does not know of errno)
    return r;
}

__attribute__((constructor)) static void install(void) {
#define INT(nr, name) g_calls[nr].fn = (sysfn)(uintptr_t)call_##name, g_calls[nr].is_int = true;
#define LONG(nr, name) g_calls[nr].fn = (sysfn)(uintptr_t)call_##name;
#define SPECIAL(nr, name) g_calls[nr].fn = (sysfn)name;
    CALLS(INT, LONG)
    OWN(SPECIAL)
    andropkg_syscall_hook = svc_call;
}

NDK_EXPORT long bionic_syscall(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    if (emulated(nr)) return call(nr, a0, a1, a2, a3, a4, a5);  // (errno set by it)
    long r = andropkg_syscall(nr, a0, a1, a2, a3, a4, a5);
    if (r < 0 && r > -4096) {
        if (r == -38) ndk_log(NDK_LOG_WARN, "syscall %ld is not emulated", nr);
        errno = (int)-r;
        return -1;
    }
    return r;
}
