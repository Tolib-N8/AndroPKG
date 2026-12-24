// andropkg NDK layer — the rest of bionic: what few apps call, but where a call that answers 0
// (a trap stub, system.c) would be believed. Timers, C11 threads, getopt, glob, ftw, sysinfo,
// resource usage, process functions (an iOS app has no children and no privileges), fdsan,
// terminals (none), iconv, wide characters, liblog's loggers.
#include <errno.h>
#include <fcntl.h>
#include <arpa/inet.h>
#include <arpa/nameser.h>
#include <dlfcn.h>
#include <fnmatch.h>
#include <iconv.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <resolv.h>
#include <stdatomic.h>
#include <search.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/sysctl.h>
#include <sys/time.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>
#include <wchar.h>
#include <wctype.h>

#include "ndk_internal.h"

extern const char *andropkg_translate_path(const char *path, char *buf, size_t len) __attribute__((weak));
#define PATH(p) char _pb_##p[1024]; const char *t_##p = (p && andropkg_translate_path) ? andropkg_translate_path(p, _pb_##p, sizeof _pb_##p) : p
#define RET(expr) do { __typeof__(expr) _r = (expr); if (_r == -1) ndk_fix_errno(); return _r; } while (0)
#define ARGS_UNUSED __attribute__((unused))

enum { L_EPERM = 1, L_ESRCH = 3, L_ECHILD = 10, L_EACCES = 13, L_EFAULT = 14, L_EINVAL = 22, L_ENOTTY = 25,
       L_ENOSYS = 38, L_EILSEQ = 84, L_EOPNOTSUPP = 95, L_ETIMEDOUT = 110 };
static int failing(int linux_errno) { errno = linux_errno; return -1; }

struct l_stat {  // (libc_io.c)
    uint64_t st_dev, st_ino;
    uint32_t st_mode, st_nlink, st_uid, st_gid;
    uint64_t st_rdev, pad1;
    int64_t st_size;
    int32_t st_blksize, pad2;
    int64_t st_blocks;
    struct timespec st_atim, st_mtim, st_ctim;
    uint32_t unused4, unused5;
};
struct l_dirent { uint64_t d_ino; int64_t d_off; uint16_t d_reclen; uint8_t d_type; char d_name[256]; };
struct l_timeval { int64_t tv_sec, tv_usec; };  // (Darwin's tv_usec is an int)

extern int bionic_clock_gettime(int c, struct timespec *ts);
extern int bionic_nanosleep(const struct timespec *req, struct timespec *rem);
extern int bionic_close(int fd);
extern int bionic_dup(int fd);
extern int bionic_eventfd(unsigned initval, int flags);
extern int bionic_fstatat(int dirfd, const char *p, struct l_stat *o, int flags);
extern int bionic_stat(const char *p, struct l_stat *o);
extern int bionic_lstat(const char *p, struct l_stat *o);
extern void *bionic_opendir(const char *p);
extern struct l_dirent *bionic_readdir(void *d);
extern int bionic_closedir(void *d);
extern int bionic_renameat(int a, const char *p, int b, const char *q);
extern int bionic_kill(int pid, int s);
extern int bionic_raise(int s);
extern int bionic_gettid(void);
extern int bionic_getpid(void);
extern uid_t bionic_getuid(void);
extern gid_t bionic_getgid(void);
extern int bionic___system_property_get(const char *name, char *value);
extern void bionic__exit(int status);
extern void bionic_exit(int status);
extern char *bionic_strerror(int e);

// ---- timers: timer_create (a thread each, as bionic has it for SIGEV_THREAD), timerfd ------------

typedef struct ndk_timer {
    pthread_mutex_t lock;
    pthread_cond_t changed;
    int clock, notify, signo, fd, overruns, overruns_told;
    int64_t next, interval;  // ns of `clock`; next 0: not armed
    bool dead;
    void (*fn)(uint64_t value);  // (union sigval, by value)
    uint64_t value;
} ndk_timer;
struct l_sigevent { uint64_t value; int signo, notify; void (*fn)(uint64_t); void *attr; };
struct l_itimerspec { struct timespec interval, value; };

static int64_t ns_of(struct timespec t) { return t.tv_sec * 1000000000LL + t.tv_nsec; }
static struct timespec ts_of(int64_t ns) { return (struct timespec){ns / 1000000000LL, ns % 1000000000LL}; }
static int64_t clock_now(int clock) {
    struct timespec t = {0};
    bionic_clock_gettime(clock, &t);
    return ns_of(t);
}

static void *timer_thread(void *arg) {
    ndk_timer *t = arg;
    pthread_setname_np("POSIX timer");
    pthread_mutex_lock(&t->lock);
    while (!t->dead) {
        if (t->next == 0) {
            pthread_cond_wait(&t->changed, &t->lock);
            continue;
        }
        int64_t left = t->next - clock_now(t->clock);
        if (left > 0) {
            struct timespec w = ts_of(left);
            pthread_cond_timedwait_relative_np(&t->changed, &t->lock, &w);
            continue;
        }
        int64_t times = 1;
        if (t->interval > 0) {
            times += -left / t->interval;
            t->next += times * t->interval;
        } else {
            t->next = 0;
        }
        t->overruns_told = (int)(times - 1);
        int notify = t->notify, signo = t->signo, fd = t->fd;
        if (fd >= 0) {  // (under the lock: closing the descriptor waits)
            ssize_t r;
            uint64_t n = (uint64_t)times;
            ndk_eventfd_write(fd, &n, 8, &r);
            continue;
        }
        pthread_mutex_unlock(&t->lock);
        if (notify == 2 && t->fn) t->fn(t->value);           // SIGEV_THREAD
        else if (notify == 0 || notify == 4) bionic_kill(bionic_getpid(), signo);  // SIGEV_SIGNAL, _THREAD_ID
        pthread_mutex_lock(&t->lock);
    }
    pthread_mutex_unlock(&t->lock);
    pthread_cond_destroy(&t->changed);
    pthread_mutex_destroy(&t->lock);
    free(t);
    return NULL;
}
static ndk_timer *new_timer(int clock) {
    ndk_timer *t = calloc(1, sizeof *t);
    pthread_mutex_init(&t->lock, NULL);
    pthread_cond_init(&t->changed, NULL);
    t->clock = clock;
    t->fd = -1;
    return t;
}
static int start_timer(ndk_timer *t) {
    pthread_attr_t a;
    pthread_attr_init(&a);
    pthread_attr_setdetachstate(&a, PTHREAD_CREATE_DETACHED);
    pthread_t th;
    int r = pthread_create(&th, &a, timer_thread, t);
    pthread_attr_destroy(&a);
    if (r) { free(t); return failing(11); }
    return 0;
}
static void end_timer(ndk_timer *t) {
    pthread_mutex_lock(&t->lock);
    t->dead = true;
    pthread_cond_signal(&t->changed);
    pthread_mutex_unlock(&t->lock);
}
static void timer_state(ndk_timer *t, struct l_itimerspec *o) {  // (locked)
    int64_t left = t->next ? t->next - clock_now(t->clock) : 0;
    o->interval = ts_of(t->interval);
    o->value = ts_of(t->next && left <= 0 ? 1 : left);
}
static int set_timer(ndk_timer *t, bool absolute, const struct l_itimerspec *v, struct l_itimerspec *old) {
    if (!v || v->value.tv_nsec < 0 || v->value.tv_nsec > 999999999 || v->interval.tv_nsec < 0 || v->interval.tv_nsec > 999999999)
        return failing(L_EINVAL);
    pthread_mutex_lock(&t->lock);
    if (old) timer_state(t, old);
    int64_t at = ns_of(v->value);
    t->interval = ns_of(v->interval);
    t->next = at == 0 ? 0 : absolute ? at : clock_now(t->clock) + at;
    t->overruns_told = 0;
    pthread_cond_signal(&t->changed);
    pthread_mutex_unlock(&t->lock);
    return 0;
}

NDK_EXPORT int bionic_timer_create(int clock, const struct l_sigevent *e, void **id) {
    ndk_timer *t = new_timer(clock);
    t->notify = e ? e->notify : 0;
    t->signo = e ? e->signo : 14;  // SIGALRM
    t->value = e ? e->value : (uint64_t)t;
    t->fn = e && e->notify == 2 ? e->fn : NULL;
    if (start_timer(t)) return -1;
    *id = t;
    return 0;
}
NDK_EXPORT int bionic_timer_delete(void *id) { if (!id) return failing(L_EINVAL); end_timer(id); return 0; }
NDK_EXPORT int bionic_timer_settime(void *id, int flags, const struct l_itimerspec *v, struct l_itimerspec *old) {
    return id ? set_timer(id, flags & 1, v, old) : failing(L_EINVAL);
}
NDK_EXPORT int bionic_timer_gettime(void *id, struct l_itimerspec *o) {
    ndk_timer *t = id;
    if (!t) return failing(L_EINVAL);
    pthread_mutex_lock(&t->lock);
    timer_state(t, o);
    pthread_mutex_unlock(&t->lock);
    return 0;
}
NDK_EXPORT int bionic_timer_getoverrun(void *id) { return id ? ((ndk_timer *)id)->overruns_told : failing(L_EINVAL); }

// A timerfd is an eventfd whose counter a timer raises: read() gives how often it went off.
#define MAX_TIMERFD 4096
static ndk_timer *g_timerfds[MAX_TIMERFD];
NDK_EXPORT int bionic_timerfd_create(int clock, int flags) {
    int fd = bionic_eventfd(0, flags);  // (TFD_NONBLOCK, TFD_CLOEXEC: the same bits)
    if (fd < 0) return fd;
    if (fd >= MAX_TIMERFD) { bionic_close(fd); return failing(24); }
    ndk_timer *t = new_timer(clock);
    t->fd = fd;
    if (start_timer(t)) { bionic_close(fd); return -1; }
    __atomic_store_n(&g_timerfds[fd], t, __ATOMIC_RELEASE);
    return fd;
}
static ndk_timer *timerfd_of(int fd) {
    return fd >= 0 && fd < MAX_TIMERFD ? __atomic_load_n(&g_timerfds[fd], __ATOMIC_ACQUIRE) : NULL;
}
NDK_EXPORT int bionic_timerfd_settime(int fd, int flags, const struct l_itimerspec *v, struct l_itimerspec *old) {
    ndk_timer *t = timerfd_of(fd);
    if (!t) return failing(L_EINVAL);
    int r = set_timer(t, flags & 1, v, old);
    struct pollfd p = {fd, POLLIN, 0};
    uint64_t gone;
    ssize_t n;
    if (r == 0 && poll(&p, 1, 0) == 1) ndk_eventfd_read(fd, &gone, 8, &n);  // what the old setting left
    return r;
}
NDK_EXPORT int bionic_timerfd_gettime(int fd, struct l_itimerspec *o) {
    return timerfd_of(fd) ? bionic_timer_gettime(timerfd_of(fd), o) : failing(L_EINVAL);
}
void ndk_timerfd_close(int fd) {
    ndk_timer *t = timerfd_of(fd);
    if (!t) return;
    __atomic_store_n(&g_timerfds[fd], NULL, __ATOMIC_RELEASE);
    end_timer(t);
}

static struct timeval to_tv(struct l_timeval v) { return (struct timeval){v.tv_sec, (int)v.tv_usec}; }
static struct l_timeval from_tv(struct timeval v) { return (struct l_timeval){v.tv_sec, v.tv_usec}; }
struct l_itimerval { struct l_timeval interval, value; };
NDK_EXPORT int bionic_setitimer(int which, const struct l_itimerval *v, struct l_itimerval *old) {
    struct itimerval n = {0}, o;
    if (v) n = (struct itimerval){to_tv(v->interval), to_tv(v->value)};
    if (setitimer(which, &n, &o) < 0) RET(-1);
    if (old) *old = (struct l_itimerval){from_tv(o.it_interval), from_tv(o.it_value)};
    return 0;
}
NDK_EXPORT int bionic_getitimer(int which, struct l_itimerval *o) {
    struct itimerval v;
    if (getitimer(which, &v) < 0) RET(-1);
    *o = (struct l_itimerval){from_tv(v.it_interval), from_tv(v.it_value)};
    return 0;
}
NDK_EXPORT int bionic_clock_getcpuclockid(int pid, int *clock) {
    if (pid != 0 && pid != bionic_getpid()) return L_ESRCH;
    *clock = 2;  // CLOCK_PROCESS_CPUTIME_ID
    return 0;
}
NDK_EXPORT int bionic_clock_settime(int c, const struct timespec *t) { (void)c; (void)t; return failing(L_EPERM); }
NDK_EXPORT int bionic_adjtimex(void *t) { (void)t; return failing(L_EPERM); }
NDK_EXPORT int bionic_clock_adjtime(int c, void *t) { (void)c; (void)t; return failing(L_EPERM); }

NDK_EXPORT int bionic_daylight;
NDK_EXPORT long bionic_timezone;
NDK_EXPORT char *bionic_tzname[2];
NDK_EXPORT void bionic_tzset(void) {
    tzset();
    bionic_daylight = daylight;
    bionic_timezone = timezone;
    bionic_tzname[0] = tzname[0];
    bionic_tzname[1] = tzname[1];
}

// ---- C11 threads -----------------------------------------------------------------------------------

extern int bionic_pthread_mutex_init(void *, const void *), bionic_pthread_mutex_destroy(void *), bionic_pthread_mutex_lock(void *),
    bionic_pthread_mutex_trylock(void *), bionic_pthread_mutex_unlock(void *), bionic_pthread_mutex_timedlock(void *, const struct timespec *),
    bionic_pthread_mutexattr_init(long *), bionic_pthread_mutexattr_settype(long *, int), bionic_pthread_mutexattr_destroy(long *),
    bionic_pthread_cond_init(void *, const void *), bionic_pthread_cond_destroy(void *), bionic_pthread_cond_signal(void *),
    bionic_pthread_cond_broadcast(void *), bionic_pthread_cond_wait(void *, void *),
    bionic_pthread_cond_timedwait(void *, void *, const struct timespec *), bionic_pthread_once(void *, void (*)(void)),
    bionic_pthread_key_create(int *, void (*)(void *)), bionic_pthread_key_delete(int), bionic_pthread_setspecific(int, const void *),
    bionic_pthread_create(pthread_t *, const void *, void *(*)(void *), void *), bionic_pthread_join(pthread_t, void **),
    bionic_pthread_detach(pthread_t);
extern void *bionic_pthread_getspecific(int);
extern void bionic_pthread_exit(void *);
extern pthread_t bionic_pthread_self(void);

static int thrd(int e) { return e == 0 ? 0 : e == 16 ? 1 : e == 12 ? 3 : e == L_ETIMEDOUT ? 4 : 2; }  // thrd_success, busy, nomem, timedout, error
NDK_EXPORT void bionic_call_once(void *once, void (*fn)(void)) { bionic_pthread_once(once, fn); }
NDK_EXPORT int bionic_mtx_init(void *m, int type) {
    long a[2];
    bionic_pthread_mutexattr_init(a);
    if (type & 2) bionic_pthread_mutexattr_settype(a, 1);  // PTHREAD_MUTEX_RECURSIVE
    int r = bionic_pthread_mutex_init(m, a);
    bionic_pthread_mutexattr_destroy(a);
    return thrd(r);
}
NDK_EXPORT void bionic_mtx_destroy(void *m) { bionic_pthread_mutex_destroy(m); }
NDK_EXPORT int bionic_mtx_lock(void *m) { return thrd(bionic_pthread_mutex_lock(m)); }
NDK_EXPORT int bionic_mtx_trylock(void *m) { return thrd(bionic_pthread_mutex_trylock(m)); }
NDK_EXPORT int bionic_mtx_timedlock(void *m, const struct timespec *t) { return thrd(bionic_pthread_mutex_timedlock(m, t)); }
NDK_EXPORT int bionic_mtx_unlock(void *m) { return thrd(bionic_pthread_mutex_unlock(m)); }
NDK_EXPORT int bionic_cnd_init(void *c) { return thrd(bionic_pthread_cond_init(c, NULL)); }
NDK_EXPORT void bionic_cnd_destroy(void *c) { bionic_pthread_cond_destroy(c); }
NDK_EXPORT int bionic_cnd_signal(void *c) { return thrd(bionic_pthread_cond_signal(c)); }
NDK_EXPORT int bionic_cnd_broadcast(void *c) { return thrd(bionic_pthread_cond_broadcast(c)); }
NDK_EXPORT int bionic_cnd_wait(void *c, void *m) { return thrd(bionic_pthread_cond_wait(c, m)); }
NDK_EXPORT int bionic_cnd_timedwait(void *c, void *m, const struct timespec *t) { return thrd(bionic_pthread_cond_timedwait(c, m, t)); }
struct c11_start { int (*fn)(void *); void *arg; };
static void *c11_thread(void *p) {
    struct c11_start s = *(struct c11_start *)p;
    free(p);
    return (void *)(intptr_t)s.fn(s.arg);
}
NDK_EXPORT int bionic_thrd_create(pthread_t *t, int (*fn)(void *), void *arg) {
    struct c11_start *s = malloc(sizeof *s);
    *s = (struct c11_start){fn, arg};
    int r = bionic_pthread_create(t, NULL, c11_thread, s);
    if (r) free(s);
    return thrd(r);
}
NDK_EXPORT pthread_t bionic_thrd_current(void) { return bionic_pthread_self(); }
NDK_EXPORT int bionic_thrd_equal(pthread_t a, pthread_t b) { return a == b; }
NDK_EXPORT int bionic_thrd_detach(pthread_t t) { return thrd(bionic_pthread_detach(t)); }
NDK_EXPORT void bionic_thrd_exit(int r) { bionic_pthread_exit((void *)(intptr_t)r); }
NDK_EXPORT int bionic_thrd_join(pthread_t t, int *result) {
    void *r = NULL;
    int e = bionic_pthread_join(t, &r);
    if (!e && result) *result = (int)(intptr_t)r;
    return thrd(e);
}
NDK_EXPORT int bionic_thrd_sleep(const struct timespec *d, struct timespec *left) {
    return bionic_nanosleep(d, left) == 0 ? 0 : errno == 4 ? -1 : -2;
}
NDK_EXPORT void bionic_thrd_yield(void) { sched_yield(); }
NDK_EXPORT int bionic_tss_create(int *key, void (*dtor)(void *)) { return thrd(bionic_pthread_key_create(key, dtor)); }
NDK_EXPORT void bionic_tss_delete(int key) { bionic_pthread_key_delete(key); }
NDK_EXPORT void *bionic_tss_get(int key) { return bionic_pthread_getspecific(key); }
NDK_EXPORT int bionic_tss_set(int key, void *v) { return thrd(bionic_pthread_setspecific(key, v)); }

// ---- getopt (GNU's permutation, as bionic's) --------------------------------------------------------

NDK_EXPORT char *bionic_optarg;
NDK_EXPORT int bionic_optind = 1, bionic_opterr = 1, bionic_optopt = '?', bionic_optreset;
struct l_option { const char *name; int has_arg; int *flag; int val; };
static const char *g_place = "";
static int g_first = 1;  // the first argument that is no option, passed over

static void opt_error(char **argv, const char *opts, const char *what, const char *name, int n) {
    if (bionic_opterr && *opts != ':') ndk_log(NDK_LOG_WARN, "%s: %s -- %.*s", argv[0], what, n, name);
}
// argv[from..to) goes before argv[g_first..from).
static void rotate(char **argv, int from, int to) {
    for (int i = from; i < to; i++) {
        char *a = argv[i];
        memmove(argv + g_first + 1, argv + g_first, (size_t)(i - g_first) * sizeof *argv);
        argv[g_first++] = a;
    }
    bionic_optind = g_first;
}
static int long_option(int argc, char **argv, const char *opts, const struct l_option *lo, int *index, const char *name, int at) {
    size_t n = strcspn(name, "=");
    int found = -1, hits = 0;
    for (int i = 0; lo[i].name; i++) {
        if (strncmp(lo[i].name, name, n) != 0) continue;
        if (strlen(lo[i].name) == n) { found = i; hits = 1; break; }
        found = i;
        hits++;
    }
    if (hits == 0) return -2;
    int next = at + 1, r = '?';
    if (hits > 1) {
        opt_error(argv, opts, "ambiguous option", name, (int)n);
        bionic_optopt = 0;
    } else if (name[n] == '=' && lo[found].has_arg == 0) {
        opt_error(argv, opts, "option doesn't take an argument", name, (int)n);
        bionic_optopt = lo[found].flag ? 0 : lo[found].val;
        if (*opts == ':') r = ':';
    } else {
        if (name[n] == '=') bionic_optarg = (char *)name + n + 1;
        else if (lo[found].has_arg == 1) bionic_optarg = next < argc ? argv[next++] : NULL;
        if (lo[found].has_arg == 1 && !bionic_optarg) {
            opt_error(argv, opts, "option requires an argument", name, (int)n);
            bionic_optopt = lo[found].flag ? 0 : lo[found].val;
            if (*opts == ':') r = ':';
        } else {
            if (index) *index = found;
            r = lo[found].val;
            if (lo[found].flag) *lo[found].flag = r, r = 0;
        }
    }
    rotate(argv, at, next);
    return r;
}
static int get_option(int argc, char *const *cargv, const char *opts, const struct l_option *lo, int *index, bool long_only) {
    char **argv = (char **)cargv;
    if (bionic_optreset || bionic_optind == 0) {
        bionic_optreset = 0;
        bionic_optind = bionic_optind ? bionic_optind : 1;
        g_place = "";
    }
    bionic_optarg = NULL;
    bool all = *opts == '-', stop = *opts == '+' || (!all && getenv("POSIXLY_CORRECT")) || !lo;
    if (*opts == '-' || *opts == '+') opts++;
    int at = bionic_optind;
    if (!*g_place) {
        g_first = at;
        while (at < argc && (argv[at][0] != '-' || !argv[at][1])) {
            if (all) { bionic_optind = at + 1; bionic_optarg = argv[at]; return 1; }
            if (stop) return -1;
            at++;
        }
        if (at >= argc) return -1;
        if (strcmp(argv[at], "--") == 0) { rotate(argv, at, at + 1); return -1; }
        const char *a = argv[at] + 1;
        bool two = *a == '-';
        if (lo && (two || (long_only && (a[1] || !strchr(opts, *a))))) {
            int r = long_option(argc, argv, opts, lo, index, a + two, at);
            if (r != -2) return r;
            if (two || !strchr(opts, *a)) {
                opt_error(argv, opts, "unknown option", a + two, (int)strlen(a + two));
                bionic_optopt = 0;
                rotate(argv, at, at + 1);
                return '?';
            }
        }
        g_place = a;
        bionic_optind = at;
    }
    int c = *g_place++;
    const char *spec = c == ':' ? NULL : strchr(opts, c);
    int next = at + 1, r = c;
    bool end = !*g_place;
    if (!spec) {
        opt_error(argv, opts, "unknown option", g_place - 1, 1);
        bionic_optopt = c;
        r = '?';
    } else if (spec[1] == ':') {
        if (*g_place) bionic_optarg = (char *)g_place;
        else if (spec[2] != ':') bionic_optarg = next < argc ? argv[next++] : NULL;
        if (!bionic_optarg && spec[2] != ':') {
            opt_error(argv, opts, "option requires an argument", &spec[0], 1);
            bionic_optopt = c;
            r = *opts == ':' ? ':' : '?';
        }
        end = true;
    }
    if (end) {
        g_place = "";
        rotate(argv, at, next);
    }
    return r;
}
NDK_EXPORT int bionic_getopt(int argc, char *const *argv, const char *opts) { return get_option(argc, argv, opts, NULL, NULL, false); }
NDK_EXPORT int bionic_getopt_long(int argc, char *const *argv, const char *opts, const struct l_option *lo, int *index) {
    return get_option(argc, argv, opts, lo, index, false);
}
NDK_EXPORT int bionic_getopt_long_only(int argc, char *const *argv, const char *opts, const struct l_option *lo, int *index) {
    return get_option(argc, argv, opts, lo, index, true);
}

// ---- glob, ftw (through this layer's directories: Android paths) ----------------------------------------

struct l_glob {
    size_t pathc, matchc, offs;
    int flags;
    char **pathv;
    int (*errfunc)(const char *, int);
    void *functions[5];
};
enum { G_APPEND = 1, G_DOOFFS = 2, G_ERR = 4, G_MARK = 8, G_NOCHECK = 0x10, G_NOSORT = 0x20, G_BRACE = 0x80, G_MAGCHAR = 0x100,
       G_NOMAGIC = 0x200, G_NOESCAPE = 0x2000 };
static bool has_magic(const char *s, size_t n) {
    for (size_t i = 0; i < n; i++) if (strchr("*?[", s[i]) && s[i]) return true;
    return false;
}
static int glob_add(struct l_glob *g, const char *path, bool mark) {
    size_t offs = g->flags & G_DOOFFS ? g->offs : 0;
    char **v = realloc(g->pathv, (offs + g->pathc + 2) * sizeof *v);
    if (!v) return -1;
    if (!g->pathv) memset(v, 0, offs * sizeof *v);
    g->pathv = v;
    char *s = malloc(strlen(path) + 2);
    strcpy(s, path);
    if (mark) strcat(s, "/");
    v[offs + g->pathc++] = s;
    v[offs + g->pathc] = NULL;
    g->matchc++;
    return 0;
}
// `done` is what matched so far (with its slash); `rest` the pattern still to match.
static int glob_dir(struct l_glob *g, const char *done, const char *rest) {
    size_t n = strcspn(rest, "/");
    char path[1024], part[256];
    if (n == 0 && *rest == '/') {
        while (rest[n] == '/') n++;
        snprintf(path, sizeof path, "%s%.*s", done, (int)n, rest);
        if (rest[n]) return glob_dir(g, path, rest + n);
        return glob_add(g, path, false);
    }
    const char *after = rest + n;
    size_t slashes = strspn(after, "/");
    snprintf(part, sizeof part, "%.*s", (int)n, rest);
    struct l_stat st;
    if (!has_magic(rest, n)) {
        char *o = part;
        for (const char *i = part; *i; i++) if (*i != '\\' || g->flags & G_NOESCAPE || !i[1]) *o++ = *i; else *o++ = *++i;
        *o = 0;
        snprintf(path, sizeof path, "%s%s%.*s", done, part, (int)slashes, after);
        if (after[slashes]) return glob_dir(g, path, after + slashes);
        return bionic_lstat(path, &st) == 0 ? glob_add(g, path, g->flags & G_MARK && !slashes && bionic_stat(path, &st) == 0 && S_ISDIR(st.st_mode)) : 0;
    }
    g->flags |= G_MAGCHAR;
    void *d = bionic_opendir(*done ? done : ".");
    if (!d) return (g->errfunc && g->errfunc(done, errno)) || g->flags & G_ERR ? -2 : 0;
    int r = 0;
    for (struct l_dirent *e; r == 0 && (e = bionic_readdir(d)) != NULL;) {
        if (fnmatch(part, e->d_name, FNM_PERIOD | (g->flags & G_NOESCAPE ? FNM_NOESCAPE : 0)) != 0) continue;
        snprintf(path, sizeof path, "%s%s", done, e->d_name);
        bool dir = (*after || g->flags & G_MARK) && bionic_stat(path, &st) == 0 && S_ISDIR(st.st_mode);
        if (*after && !dir) continue;
        snprintf(path, sizeof path, "%s%s%.*s", done, e->d_name, (int)slashes, after);
        r = after[slashes] ? glob_dir(g, path, after + slashes) : glob_add(g, path, dir && !slashes);
    }
    bionic_closedir(d);
    return r;
}
static int glob_braces(struct l_glob *g, const char *pattern) {
    const char *open = g->flags & G_BRACE ? strchr(pattern, '{') : NULL, *close = NULL;
    if (open && open[1] != '}') {
        int depth = 0;
        for (const char *p = open; *p; p++) {
            if (*p == '{') depth++;
            else if (*p == '}' && --depth == 0) { close = p; break; }
        }
    }
    if (!close) return glob_dir(g, "", pattern);
    const char *from = open + 1;
    int depth = 0, r = 0;
    for (const char *p = from; p <= close && r == 0; p++) {
        if (*p == '{') depth++;
        else if (*p == '}' && p != close) depth--;
        else if ((*p == ',' && depth == 0) || p == close) {
            char one[1024];
            snprintf(one, sizeof one, "%.*s%.*s%s", (int)(open - pattern), pattern, (int)(p - from), from, close + 1);
            r = glob_braces(g, one);
            from = p + 1;
        }
    }
    return r;
}
static int by_name(const void *a, const void *b) { return strcoll(*(char *const *)a, *(char *const *)b); }
NDK_EXPORT int bionic_glob(const char *pattern, int flags, int (*errfunc)(const char *, int), struct l_glob *g) {
    if (!(flags & G_APPEND)) {
        g->pathc = 0;
        g->pathv = NULL;
        if (!(flags & G_DOOFFS)) g->offs = 0;
    }
    g->flags = flags & ~G_MAGCHAR;
    g->errfunc = errfunc;
    g->matchc = 0;
    size_t before = g->pathc, offs = flags & G_DOOFFS ? g->offs : 0;
    int r = glob_braces(g, pattern);
    if (r) return r;
    if (g->pathc == before) {
        if (!(flags & G_NOCHECK) && !(flags & G_NOMAGIC && !(g->flags & G_MAGCHAR))) return -3;  // GLOB_NOMATCH
        r = glob_add(g, pattern, false);
        g->matchc = 0;
        return r;
    }
    if (!(flags & G_NOSORT)) qsort(g->pathv + offs + before, g->pathc - before, sizeof *g->pathv, by_name);
    return 0;
}
NDK_EXPORT void bionic_globfree(struct l_glob *g) {
    size_t offs = g->flags & G_DOOFFS ? g->offs : 0;
    for (size_t i = 0; g->pathv && i < g->pathc; i++) free(g->pathv[offs + i]);
    free(g->pathv);
    g->pathv = NULL;
    g->pathc = 0;
}

struct l_ftw { int base, level; };
typedef int (*ftw_fn)(const char *, const struct l_stat *, int);
typedef int (*nftw_fn)(const char *, const struct l_stat *, int, struct l_ftw *);
static int walk(const char *path, ftw_fn f, nftw_fn n, int flags, int level) {
    struct l_stat st;
    bool phys = flags & 1, depth = flags & 4;  // FTW_PHYS, FTW_DEPTH
    int type;
    memset(&st, 0, sizeof st);
    if ((phys ? bionic_lstat : bionic_stat)(path, &st) != 0)
        type = !phys && bionic_lstat(path, &st) == 0 ? (n ? 6 : 4) : 4;  // FTW_SLN (ftw has none), FTW_NS
    else
        type = S_ISDIR(st.st_mode) ? 1 : S_ISLNK(st.st_mode) ? 5 : 0;  // FTW_D, FTW_SL, FTW_F
    if (type == 4 && level == 0) return -1;
    void *d = type == 1 ? bionic_opendir(path) : NULL;
    if (type == 1 && !d) type = 2;  // FTW_DNR
    const char *slash = strrchr(path, '/');
    struct l_ftw at = {slash ? (int)(slash - path) + 1 : 0, level};
#define TELL(t) (n ? n(path, &st, (t), &at) : f(path, &st, (t)))
    int r = depth && type == 1 ? 0 : TELL(type);
    if (d) {
        for (struct l_dirent *e; r == 0 && (e = bionic_readdir(d)) != NULL;) {
            if (strcmp(e->d_name, ".") == 0 || strcmp(e->d_name, "..") == 0) continue;
            char child[1024];
            snprintf(child, sizeof child, "%s%s%s", path, path[0] && path[strlen(path) - 1] == '/' ? "" : "/", e->d_name);
            r = walk(child, f, n, flags, level + 1);
        }
        bionic_closedir(d);
        if (r == 0 && depth) r = TELL(3);  // FTW_DP
    }
#undef TELL
    return r;
}
NDK_EXPORT int bionic_ftw(const char *path, ftw_fn f, int fds) { (void)fds; return walk(path, f, NULL, 0, 0); }
NDK_EXPORT int bionic_ftw64(const char *path, ftw_fn f, int fds) { return bionic_ftw(path, f, fds); }
NDK_EXPORT int bionic_nftw(const char *path, nftw_fn f, int fds, int flags) { (void)fds; return walk(path, NULL, f, flags, 0); }
NDK_EXPORT int bionic_nftw64(const char *path, nftw_fn f, int fds, int flags) { return bionic_nftw(path, f, fds, flags); }

// ---- files -----------------------------------------------------------------------------------------------

struct l_statx_time { int64_t sec; uint32_t nsec; int32_t pad; };
struct l_statx {
    uint32_t mask, blksize; uint64_t attributes; uint32_t nlink, uid, gid; uint16_t mode, spare0;
    uint64_t ino, size, blocks, attributes_mask;
    struct l_statx_time atime, btime, ctime, mtime;
    uint32_t rdev_major, rdev_minor, dev_major, dev_minor;
    uint64_t mnt_id; uint32_t dio_mem_align, dio_offset_align; uint64_t spare3[12];
};
NDK_EXPORT int bionic_statx(int dirfd, const char *path, int flags, unsigned mask, struct l_statx *o) {
    (void)mask;
    struct l_stat s;
    if (bionic_fstatat(dirfd, path, &s, flags & 0x1100) != 0) return -1;  // AT_SYMLINK_NOFOLLOW, AT_EMPTY_PATH
    memset(o, 0, sizeof *o);
    o->mask = 0x7ff;  // STATX_BASIC_STATS
    o->blksize = (uint32_t)s.st_blksize;
    o->nlink = s.st_nlink; o->uid = s.st_uid; o->gid = s.st_gid; o->mode = (uint16_t)s.st_mode;
    o->ino = s.st_ino; o->size = (uint64_t)s.st_size; o->blocks = (uint64_t)s.st_blocks;
#define T(t) (struct l_statx_time){(t).tv_sec, (uint32_t)(t).tv_nsec, 0}
    o->atime = T(s.st_atim); o->mtime = T(s.st_mtim); o->ctime = T(s.st_ctim);
#undef T
    o->dev_major = (uint32_t)(s.st_dev >> 8) & 0xfff; o->dev_minor = (uint32_t)s.st_dev & 0xff;
    return 0;
}
static int at(int fd) { return fd == -100 ? AT_FDCWD : fd; }
NDK_EXPORT ssize_t bionic_preadv(int fd, const struct iovec *v, int n, off_t o) { RET(preadv(fd, v, n, o)); }
NDK_EXPORT ssize_t bionic_preadv64(int fd, const struct iovec *v, int n, off_t o) { RET(preadv(fd, v, n, o)); }
NDK_EXPORT ssize_t bionic_pwritev(int fd, const struct iovec *v, int n, off_t o) { RET(pwritev(fd, v, n, o)); }
NDK_EXPORT ssize_t bionic_pwritev64(int fd, const struct iovec *v, int n, off_t o) { RET(pwritev(fd, v, n, o)); }
NDK_EXPORT ssize_t bionic_preadv2(int fd, const struct iovec *v, int n, off_t o, int flags) {
    if (flags) return failing(L_EOPNOTSUPP);
    RET(o == -1 ? readv(fd, v, n) : preadv(fd, v, n, o));
}
NDK_EXPORT ssize_t bionic_preadv64v2(int fd, const struct iovec *v, int n, off_t o, int flags) { return bionic_preadv2(fd, v, n, o, flags); }
NDK_EXPORT ssize_t bionic_pwritev2(int fd, const struct iovec *v, int n, off_t o, int flags) {
    if (flags) return failing(L_EOPNOTSUPP);
    RET(o == -1 ? writev(fd, v, n) : pwritev(fd, v, n, o));
}
NDK_EXPORT ssize_t bionic_pwritev64v2(int fd, const struct iovec *v, int n, off_t o, int flags) { return bionic_pwritev2(fd, v, n, o, flags); }
NDK_EXPORT ssize_t bionic_copy_file_range(int in, off_t *in_off, int out, off_t *out_off, size_t n, unsigned flags) {
    (void)flags;
    char *b = malloc(65536);
    size_t done = 0;
    while (done < n) {
        size_t want = n - done < 65536 ? n - done : 65536;
        ssize_t r = in_off ? pread(in, b, want, *in_off) : read(in, b, want);
        if (r <= 0) { if (r < 0 && !done) { ndk_fix_errno(); free(b); return -1; } break; }
        ssize_t w = out_off ? pwrite(out, b, (size_t)r, *out_off) : write(out, b, (size_t)r);
        if (w < 0) { if (!done) { ndk_fix_errno(); free(b); return -1; } break; }
        if (in_off) *in_off += w; else if (w < r) lseek(in, w - r, SEEK_CUR);
        if (out_off) *out_off += w;
        done += (size_t)w;
        if (w < r) break;
    }
    free(b);
    return (ssize_t)done;
}
NDK_EXPORT int bionic_memfd_create(const char *name, unsigned flags) {
    (void)name;
    char p[1024];
    const char *tmp = getenv("TMPDIR");
    snprintf(p, sizeof p, "%s/memfd.XXXXXX", tmp ? tmp : "/tmp");
    int fd = mkstemp(p);
    if (fd < 0) RET(fd);
    unlink(p);
    if (flags & 1) fcntl(fd, F_SETFD, FD_CLOEXEC);
    return fd;
}
NDK_EXPORT int bionic_posix_fadvise(int fd, off_t o, off_t n, int a) { (void)fd; (void)o; (void)n; (void)a; return 0; }
NDK_EXPORT int bionic_posix_fadvise64(int fd, off_t o, off_t n, int a) { (void)fd; (void)o; (void)n; (void)a; return 0; }
NDK_EXPORT int bionic_posix_madvise(void *p, size_t n, int a) { (void)p; (void)n; (void)a; return 0; }
NDK_EXPORT ssize_t bionic_readahead(int fd, off_t o, size_t n) { (void)fd; (void)o; (void)n; return 0; }
NDK_EXPORT int bionic_sync_file_range(int fd, off_t o, off_t n, unsigned f) { (void)fd; (void)o; (void)n; (void)f; return 0; }
NDK_EXPORT int bionic_syncfs(int fd) { RET(fsync(fd)); }
NDK_EXPORT int bionic_lockf(int fd, int cmd, off_t n) { RET(lockf(fd, cmd, n)); }  // (F_ULOCK.. the same)
NDK_EXPORT int bionic_lockf64(int fd, int cmd, off_t n) { RET(lockf(fd, cmd, n)); }
NDK_EXPORT int bionic_close_range(unsigned from, unsigned to, int flags) {
    if (flags & ~4) return failing(L_EINVAL);
    int max = getdtablesize();
    for (unsigned fd = from; fd <= to && fd < (unsigned)max; fd++) {
        if (flags & 4) fcntl((int)fd, F_SETFD, FD_CLOEXEC);  // CLOSE_RANGE_CLOEXEC
        else if (fcntl((int)fd, F_GETFD) != -1) bionic_close((int)fd);
    }
    return 0;
}
NDK_EXPORT int bionic_renameat2(int a, const char *p, int b, const char *q, unsigned flags) {
    if (flags & ~1u) return failing(L_EINVAL);
    struct l_stat s;
    if (flags & 1 && bionic_fstatat(b, q, &s, 0x100) == 0) return failing(17);  // RENAME_NOREPLACE: EEXIST
    return bionic_renameat(a, p, b, q);
}
NDK_EXPORT int bionic_linkat(int a, const char *p, int b, const char *q, int flags) {
    PATH(p); PATH(q);
    RET(linkat(at(a), t_p, at(b), t_q, flags & 0x400 ? AT_SYMLINK_FOLLOW : 0));
}
NDK_EXPORT int bionic_symlinkat(const char *a, int d, const char *p) { PATH(p); RET(symlinkat(a, at(d), t_p)); }
NDK_EXPORT int bionic_fchownat(int d, const char *p, uid_t u, gid_t g, int flags) { (void)d; (void)p; (void)u; (void)g; (void)flags; return 0; }
NDK_EXPORT int bionic_mknod(const char *p, mode_t m, uint64_t dev) { (void)p; (void)m; (void)dev; return failing(L_EPERM); }
NDK_EXPORT int bionic_mknodat(int d, const char *p, mode_t m, uint64_t dev) { (void)d; (void)p; (void)m; (void)dev; return failing(L_EPERM); }
NDK_EXPORT int bionic_mkfifoat(int d, const char *p, mode_t m) { (void)d; PATH(p); RET(mkfifo(t_p, m)); }
NDK_EXPORT int bionic_futimes(int fd, const struct l_timeval t[2]) {
    struct timeval v[2];
    if (t) v[0] = to_tv(t[0]), v[1] = to_tv(t[1]);
    RET(futimes(fd, t ? v : NULL));
}
NDK_EXPORT int bionic_lutimes(const char *p, const struct l_timeval t[2]) {
    PATH(p);
    struct timeval v[2];
    if (t) v[0] = to_tv(t[0]), v[1] = to_tv(t[1]);
    RET(lutimes(t_p, t ? v : NULL));
}
NDK_EXPORT int bionic_futimesat(int d, const char *p, const struct l_timeval t[2]) {
    PATH(p);
    struct timespec v[2];
    if (t) for (int i = 0; i < 2; i++) v[i] = (struct timespec){t[i].tv_sec, t[i].tv_usec * 1000};
    RET(utimensat(at(d), t_p, t ? v : NULL, 0));
}
NDK_EXPORT int bionic_utime(const char *p, const int64_t t[2]) {  // (struct utimbuf)
    PATH(p);
    struct timespec v[2];
    if (t) v[0] = (struct timespec){t[0], 0}, v[1] = (struct timespec){t[1], 0};
    RET(utimensat(AT_FDCWD, t_p, t ? v : NULL, 0));
}
extern int bionic_truncate(const char *p, off_t n), bionic_creat(const char *p, int mode), bionic_mkstemps(char *t, int suffix);
NDK_EXPORT int bionic_truncate64(const char *p, off_t n) { return bionic_truncate(p, n); }
NDK_EXPORT int bionic_creat64(const char *p, int mode) { return bionic_creat(p, mode); }
static int cloexec(int fd, int flags) { if (fd >= 0 && flags & 02000000) fcntl(fd, F_SETFD, FD_CLOEXEC); return fd; }
NDK_EXPORT int bionic_mkostemps(char *t, int suffix, int flags) { return cloexec(bionic_mkstemps(t, suffix), flags); }
NDK_EXPORT int bionic_mkostemps64(char *t, int suffix, int flags) { return bionic_mkostemps(t, suffix, flags); }
NDK_EXPORT int bionic_mkostemp(char *t, int flags) { return bionic_mkostemps(t, 0, flags); }
NDK_EXPORT int bionic_mkostemp64(char *t, int flags) { return bionic_mkostemps(t, 0, flags); }
NDK_EXPORT int bionic_mkstemps64(char *t, int suffix) { return bionic_mkstemps(t, suffix); }
extern int bionic_readdir_r(void *d, struct l_dirent *out, struct l_dirent **res), bionic_alphasort(const void *a, const void *b);
extern int bionic_scandir(const char *p, struct l_dirent ***out, int (*f)(const struct l_dirent *),
                          int (*c)(const struct l_dirent **, const struct l_dirent **));
NDK_EXPORT int bionic_readdir64_r(void *d, struct l_dirent *out, struct l_dirent **res) { return bionic_readdir_r(d, out, res); }
NDK_EXPORT int bionic_alphasort64(const void *a, const void *b) { return bionic_alphasort(a, b); }
NDK_EXPORT int bionic_scandir64(const char *p, struct l_dirent ***out, int (*f)(const struct l_dirent *),
                                int (*c)(const struct l_dirent **, const struct l_dirent **)) { return bionic_scandir(p, out, f, c); }
extern ssize_t bionic_write(int, const void *, size_t), bionic_pwrite(int, const void *, size_t, off_t),
    bionic_readlinkat(int, const char *, char *, size_t);
static void overflow(const char *what) { ndk_log(NDK_LOG_ERROR, "FORTIFY: %s: prevented buffer overflow", what); abort(); }
NDK_EXPORT ssize_t bionic___write_chk(int fd, const void *b, size_t n, size_t len) { if (n > len) overflow("write"); return bionic_write(fd, b, n); }
NDK_EXPORT ssize_t bionic___pwrite_chk(int fd, const void *b, size_t n, off_t o, size_t len) { if (n > len) overflow("pwrite"); return bionic_pwrite(fd, b, n, o); }
NDK_EXPORT ssize_t bionic___pwrite64_chk(int fd, const void *b, size_t n, off_t o, size_t len) { return bionic___pwrite_chk(fd, b, n, o, len); }
NDK_EXPORT ssize_t bionic___readlinkat_chk(int d, const char *p, char *b, size_t n, size_t len) { if (n > len) overflow("readlinkat"); return bionic_readlinkat(d, p, b, n); }
extern int bionic_ppoll(struct pollfd *, nfds_t, const struct timespec *, const void *);
extern int bionic_pselect(int, fd_set *, fd_set *, fd_set *, const struct timespec *, const void *);
NDK_EXPORT int bionic_ppoll64(struct pollfd *f, nfds_t n, const struct timespec *t, const void *m) { return bionic_ppoll(f, n, t, m); }
NDK_EXPORT int bionic___ppoll_chk(struct pollfd *f, nfds_t n, const struct timespec *t, const void *m, size_t len) { if (n > len / sizeof *f) overflow("ppoll"); return bionic_ppoll(f, n, t, m); }
NDK_EXPORT int bionic___ppoll64_chk(struct pollfd *f, nfds_t n, const struct timespec *t, const void *m, size_t len) { return bionic___ppoll_chk(f, n, t, m, len); }
NDK_EXPORT int bionic_pselect64(int n, fd_set *r, fd_set *w, fd_set *e, const struct timespec *t, const void *m) { return bionic_pselect(n, r, w, e, t, m); }
NDK_EXPORT int bionic_ftok(const char *p, int id) { PATH(p); RET((int)ftok(t_p, id)); }

// zlib's files take a path, or a format.
static void *zlib(const char *name) {
    static void *h;
    if (!h) h = dlopen("/usr/lib/libz.1.dylib", RTLD_NOW);
    return h ? dlsym(h, name) : NULL;
}
NDK_EXPORT void *bionic_gzopen(const char *p, const char *mode) {
    PATH(p);
    void *(*f)(const char *, const char *) = zlib("gzopen");
    void *r = f ? f(t_p, mode) : NULL;
    if (!r) ndk_fix_errno();
    return r;
}
NDK_EXPORT void *bionic_gzopen64(const char *p, const char *mode) { return bionic_gzopen(p, mode); }
#define ZALIAS(name64, name, R, PARAMS, ARGS) NDK_EXPORT R bionic_##name64 PARAMS { R (*f) PARAMS = zlib(#name); return f ? f ARGS : (R)0; }
ZALIAS(gzseek64, gzseek, off_t, (void *g, off_t o, int w), (g, o, w))
ZALIAS(gztell64, gztell, off_t, (void *g), (g))
ZALIAS(gzoffset64, gzoffset, off_t, (void *g), (g))
ZALIAS(adler32_combine64, adler32_combine, unsigned long, (unsigned long a, unsigned long b, off_t n), (a, b, n))
ZALIAS(crc32_combine64, crc32_combine, unsigned long, (unsigned long a, unsigned long b, off_t n), (a, b, n))

// ---- memory ------------------------------------------------------------------------------------------------

NDK_EXPORT void *bionic_mremap(void *old, size_t from, size_t to, int flags, void *want) {
    size_t page = (size_t)getpagesize();
    from = (from + page - 1) & ~(page - 1);
    to = (to + page - 1) & ~(page - 1);
    if (!(flags & 2) && to <= from) {
        if (to < from) munmap((char *)old + to, from - to);
        return old;
    }
    if (!(flags & 1)) { failing(12); return MAP_FAILED; }  // not MREMAP_MAYMOVE
    void *p = mmap(flags & 2 ? want : NULL, to, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON | (flags & 2 ? MAP_FIXED : 0), -1, 0);
    if (p == MAP_FAILED) { failing(12); return MAP_FAILED; }
    memcpy(p, old, from < to ? from : to);
    munmap(old, from);
    return p;
}
NDK_EXPORT int bionic_mlock2(const void *p, size_t n, int flags) { (void)p; (void)n; (void)flags; return 0; }
NDK_EXPORT int bionic_brk(void *p) { (void)p; return failing(12); }
NDK_EXPORT void *bionic_sbrk(intptr_t n) { (void)n; failing(12); return (void *)-1; }
NDK_EXPORT int bionic_malloc_info(int options, FILE *f) { (void)options; fputs("<malloc version=\"andropkg-1\"></malloc>\n", f); return 0; }
NDK_EXPORT void *bionic___malloc_hook, *bionic___realloc_hook, *bionic___free_hook, *bionic___memalign_hook;
// Apps read their own memory so to find out whether an address is there.
static ssize_t own_memory(int pid, const struct iovec *l, unsigned long ln, const struct iovec *r, unsigned long rn, bool writing) {
    if (pid != bionic_getpid()) return failing(L_ESRCH);
    ssize_t done = 0;
    size_t lo = 0, ro = 0;
    for (unsigned long i = 0, j = 0; i < ln && j < rn;) {
        size_t n = l[i].iov_len - lo < r[j].iov_len - ro ? l[i].iov_len - lo : r[j].iov_len - ro;
        char *mine = (char *)l[i].iov_base + lo, *other = (char *)r[j].iov_base + ro;
        vm_size_t got = 0;
        if (n) {
            kern_return_t k = writing ? vm_write(mach_task_self(), (vm_address_t)other, (vm_offset_t)mine, (mach_msg_type_number_t)n)
                                      : vm_read_overwrite(mach_task_self(), (vm_address_t)other, n, (vm_address_t)mine, &got);
            if (k != KERN_SUCCESS) return done ? done : failing(L_EFAULT);
        }
        done += (ssize_t)n;
        if ((lo += n) == l[i].iov_len) i++, lo = 0;
        if ((ro += n) == r[j].iov_len) j++, ro = 0;
    }
    return done;
}
NDK_EXPORT ssize_t bionic_process_vm_readv(int pid, const struct iovec *l, unsigned long ln, const struct iovec *r, unsigned long rn, unsigned long f) {
    (void)f;
    return own_memory(pid, l, ln, r, rn, false);
}
NDK_EXPORT ssize_t bionic_process_vm_writev(int pid, const struct iovec *l, unsigned long ln, const struct iovec *r, unsigned long rn, unsigned long f) {
    (void)f;
    return own_memory(pid, l, ln, r, rn, true);
}
NDK_EXPORT void *bionic_mempcpy(void *d, const void *s, size_t n) { return (char *)memcpy(d, s, n) + n; }
NDK_EXPORT void *bionic___mempcpy_chk(void *d, const void *s, size_t n, size_t len) { if (n > len) overflow("mempcpy"); return bionic_mempcpy(d, s, n); }
NDK_EXPORT wchar_t *bionic_wmempcpy(wchar_t *d, const wchar_t *s, size_t n) { return wmemcpy(d, s, n) + n; }
NDK_EXPORT void *bionic_memset_explicit(void *p, int c, size_t n) { memset_s(p, n, c, n); return p; }
NDK_EXPORT char *bionic_strchrnul(const char *s, int c) { while (*s && *s != (char)c) s++; return (char *)s; }

// ---- the system ------------------------------------------------------------------------------------------------

struct l_sysinfo {
    int64_t uptime; uint64_t loads[3], totalram, freeram, sharedram, bufferram, totalswap, freeswap;
    uint16_t procs, pad; uint64_t totalhigh, freehigh; uint32_t mem_unit;
};
static uint64_t physical_memory(void) {
    uint64_t v = 0;
    size_t n = sizeof v;
    sysctlbyname("hw.memsize", &v, &n, NULL, 0);
    return v;
}
static uint64_t free_memory(void) {
    vm_statistics64_data_t s;
    mach_msg_type_number_t n = HOST_VM_INFO64_COUNT;
    if (host_statistics64(mach_host_self(), HOST_VM_INFO64, (host_info64_t)&s, &n) != KERN_SUCCESS) return physical_memory() / 4;
    return (uint64_t)(s.free_count + s.inactive_count) * (uint64_t)getpagesize();
}
NDK_EXPORT int bionic_sysinfo(struct l_sysinfo *o) {
    memset(o, 0, sizeof *o);
    struct timespec up;
    bionic_clock_gettime(7, &up);  // CLOCK_BOOTTIME
    o->uptime = up.tv_sec;
    double load[3] = {0};
    getloadavg(load, 3);
    for (int i = 0; i < 3; i++) o->loads[i] = (uint64_t)(load[i] * 65536);
    o->totalram = physical_memory();
    o->freeram = free_memory();
    o->procs = 1;
    o->mem_unit = 1;
    return 0;
}
NDK_EXPORT int bionic_get_nprocs(void) { return (int)sysconf(_SC_NPROCESSORS_ONLN); }
NDK_EXPORT int bionic_get_nprocs_conf(void) { return (int)sysconf(_SC_NPROCESSORS_CONF); }
NDK_EXPORT long bionic_get_phys_pages(void) { return (long)(physical_memory() / (uint64_t)getpagesize()); }
NDK_EXPORT long bionic_get_avphys_pages(void) { return (long)(free_memory() / (uint64_t)getpagesize()); }

struct l_rusage { struct l_timeval utime, stime; long maxrss, ixrss, idrss, isrss, minflt, majflt, nswap, inblock, oublock, msgsnd, msgrcv, nsignals, nvcsw, nivcsw; };
NDK_EXPORT int bionic_getrusage(int who, struct l_rusage *o) {
    struct rusage u;
    if (getrusage(who == -1 ? RUSAGE_CHILDREN : RUSAGE_SELF, &u) < 0) RET(-1);
    *o = (struct l_rusage){from_tv(u.ru_utime), from_tv(u.ru_stime), u.ru_maxrss / 1024 /* (kilobytes) */, u.ru_ixrss, u.ru_idrss, u.ru_isrss,
                           u.ru_minflt, u.ru_majflt, u.ru_nswap, u.ru_inblock, u.ru_oublock, u.ru_msgsnd, u.ru_msgrcv, u.ru_nsignals,
                           u.ru_nvcsw, u.ru_nivcsw};
    if (who == 1) {  // RUSAGE_THREAD
        thread_basic_info_data_t t;
        mach_msg_type_number_t n = THREAD_BASIC_INFO_COUNT;
        if (thread_info(pthread_mach_thread_np(pthread_self()), THREAD_BASIC_INFO, (thread_info_t)&t, &n) == KERN_SUCCESS) {
            o->utime = (struct l_timeval){t.user_time.seconds, t.user_time.microseconds};
            o->stime = (struct l_timeval){t.system_time.seconds, t.system_time.microseconds};
        }
    }
    return 0;
}
extern int bionic_prlimit(int pid, int r, const struct rlimit *n, struct rlimit *o);
NDK_EXPORT int bionic_prlimit64(int pid, int r, const struct rlimit *n, struct rlimit *o) { return bionic_prlimit(pid, r, n, o); }
NDK_EXPORT int bionic_getdomainname(char *b, size_t n) { strlcpy(b, "(none)", n); return 0; }
NDK_EXPORT int bionic_getlogin_r(char *b, size_t n) {
    extern char *bionic_getlogin(void);
    const char *l = bionic_getlogin();
    return l && strlcpy(b, l, n) < n ? 0 : 34;  // ERANGE
}
NDK_EXPORT int bionic_nice(int n) { errno = 0; return nice(n > 0 ? n : 0); }
NDK_EXPORT int bionic_sched_rr_get_interval(int pid, struct timespec *t) { (void)pid; *t = (struct timespec){0, 100000000}; return 0; }
NDK_EXPORT void *bionic___sched_cpualloc(size_t n) { return calloc((n + 63) / 64, 8); }
NDK_EXPORT void bionic___sched_cpufree(void *p) { free(p); }

NDK_EXPORT int bionic_android_get_device_api_level(void) {
    char v[92];
    int n = bionic___system_property_get("ro.build.version.sdk", v) > 0 ? atoi(v) : 0;
    return n > 0 ? n : -1;
}
NDK_EXPORT int bionic_android_get_application_target_sdk_version(void) {
    const char *v = getenv("ANDROPKG_TARGET_SDK");  // (AndroPkgSystem, once the app is chosen)
    return v && *v ? atoi(v) : bionic_android_get_device_api_level();
}
typedef struct prop_info prop_info;
extern const prop_info *bionic___system_property_find(const char *name);
NDK_EXPORT int bionic___system_property_set(const char *k, const char *v) { (void)k; (void)v; return -1; }  // (init says no to apps)
NDK_EXPORT uint32_t bionic___system_property_serial(const prop_info *p) { (void)p; return 0; }
NDK_EXPORT uint32_t bionic___system_property_area_serial(void) { return 1; }
NDK_EXPORT const prop_info *bionic___system_property_find_nth(unsigned n) { (void)n; return NULL; }
NDK_EXPORT int bionic___system_property_foreach(void (*fn)(const prop_info *, void *), void *cookie) {
    static const char *const kNames[] = {
        "ro.build.version.sdk", "ro.build.version.release", "ro.build.version.codename", "ro.build.version.security_patch",
        "ro.build.fingerprint", "ro.build.id", "ro.build.display.id", "ro.build.type", "ro.build.tags", "ro.build.characteristics",
        "ro.product.model", "ro.product.brand", "ro.product.name", "ro.product.device", "ro.product.manufacturer", "ro.product.board",
        "ro.product.cpu.abi", "ro.product.cpu.abilist", "ro.product.cpu.abilist64", "ro.product.first_api_level", "ro.hardware",
        "ro.board.platform", "ro.bootloader", "ro.debuggable", "ro.secure", "ro.zygote", "ro.sf.lcd_density", "persist.sys.timezone",
        "persist.sys.locale", "ro.opengles.version", "dalvik.vm.heapsize", "dalvik.vm.heapgrowthlimit", "dalvik.vm.isa.arm64.variant"};
    for (size_t i = 0; i < sizeof kNames / sizeof *kNames; i++) {
        const prop_info *p = bionic___system_property_find(kNames[i]);
        if (p) fn(p, cookie);
    }
    return 0;
}
NDK_EXPORT bool bionic___system_property_wait(const prop_info *p, uint32_t old, uint32_t *now, const struct timespec *t) {
    (void)p;
    (void)old;
    if (now) *now = 0;
    if (t) bionic_nanosleep(t, NULL);
    else for (;;) sleep(3600);  // (none ever changes)
    return false;
}
NDK_EXPORT uint32_t bionic___system_property_wait_any(uint32_t old) { for (;;) sleep(3600); return old; }

// fdsan: owners are not followed; its tags are plain arithmetic.
static int g_fdsan_level;
NDK_EXPORT uint64_t bionic_android_fdsan_create_owner_tag(int type, uint64_t tag) { return tag ? (uint64_t)type << 56 | (tag & 0xffffffffffffffULL) : 0; }
NDK_EXPORT void bionic_android_fdsan_exchange_owner_tag(int fd, uint64_t from, uint64_t to) { (void)fd; (void)from; (void)to; }
NDK_EXPORT int bionic_android_fdsan_close_with_tag(int fd, uint64_t tag) { (void)tag; return bionic_close(fd); }
NDK_EXPORT uint64_t bionic_android_fdsan_get_owner_tag(int fd) { (void)fd; return 0; }
NDK_EXPORT const char *bionic_android_fdsan_get_tag_type(uint64_t tag) {
    static const char *const kTypes[] = {"native object of unknown type", "FILE*", "DIR*", "unique_fd", "sqlite", "FileInputStream", "FileOutputStream",
        "RandomAccessFile", "ParcelFileDescriptor", "ART FdFile", "DatagramSocketImpl", "SocketImpl", "ZipArchive", "native_handle_t", "Parcel"};
    uint64_t t = tag >> 56;
    return t == 255 && tag >> 48 != 0xffff ? "native object of unknown type" : t < 15 ? kTypes[t] : "object of unknown type";
}
NDK_EXPORT uint64_t bionic_android_fdsan_get_tag_value(uint64_t tag) { return (uint64_t)((int64_t)(tag << 8) >> 8); }
NDK_EXPORT int bionic_android_fdsan_get_error_level(void) { return g_fdsan_level; }
NDK_EXPORT int bionic_android_fdsan_set_error_level(int l) { int was = g_fdsan_level; g_fdsan_level = l; return was; }
NDK_EXPORT int bionic_android_fdsan_set_error_level_from_property(int l) { return bionic_android_fdsan_set_error_level(l); }
NDK_EXPORT void bionic_android_reset_stack_guards(void) {}

// ---- processes: none but this one ---------------------------------------------------------------------------------

NDK_EXPORT int bionic_wait(int *status) { (void)status; return failing(L_ECHILD); }
NDK_EXPORT int bionic_wait4(int pid, int *status, int options, void *usage) {
    extern int bionic_waitpid(int pid, int *status, int options);
    if (usage) memset(usage, 0, sizeof(struct l_rusage));
    return bionic_waitpid(pid, status, options);
}
NDK_EXPORT int bionic_waitid(int type, int id, void *info, int options) { (void)type; (void)id; (void)info; (void)options; return failing(L_ECHILD); }
NDK_EXPORT int bionic_execl(const char *p, const char *a) { (void)p; (void)a; return failing(L_EACCES); }
NDK_EXPORT int bionic_execle(const char *p, const char *a) { (void)p; (void)a; return failing(L_EACCES); }
NDK_EXPORT int bionic_execlp(const char *p, const char *a) { (void)p; (void)a; return failing(L_EACCES); }
NDK_EXPORT int bionic_execvpe(const char *p, char *const *a, char *const *e) { (void)p; (void)a; (void)e; return failing(L_EACCES); }
NDK_EXPORT int bionic_fexecve(int fd, char *const *a, char *const *e) { (void)fd; (void)a; (void)e; return failing(L_EACCES); }
NDK_EXPORT int bionic_system(const char *c) { return c ? failing(L_ENOSYS) : 0; }  // (no shell)
NDK_EXPORT int bionic_clone(void) { return failing(L_EPERM); }
NDK_EXPORT int bionic_daemon(int a, int b) { (void)a; (void)b; return failing(L_ENOSYS); }
NDK_EXPORT long bionic_ptrace(int request) { return request == 0 ? 0 : failing(L_EPERM); }  // PTRACE_TRACEME: nobody else traces
NDK_EXPORT int bionic___register_atfork(void (*a)(void), void (*b)(void), void (*c)(void), void *dso) { (void)a; (void)b; (void)c; (void)dso; return 0; }
NDK_EXPORT int bionic_posix_spawn(void) { return L_ENOSYS; }
NDK_EXPORT int bionic_posix_spawnp(void) { return L_ENOSYS; }
#define NOTHING(name) NDK_EXPORT int bionic_##name(void) { return 0; }
NOTHING(posix_spawn_file_actions_init) NOTHING(posix_spawn_file_actions_destroy) NOTHING(posix_spawn_file_actions_addopen)
NOTHING(posix_spawn_file_actions_addclose) NOTHING(posix_spawn_file_actions_adddup2) NOTHING(posix_spawn_file_actions_addchdir_np)
NOTHING(posix_spawn_file_actions_addfchdir_np) NOTHING(posix_spawnattr_init) NOTHING(posix_spawnattr_destroy)
NOTHING(posix_spawnattr_setflags) NOTHING(posix_spawnattr_setpgroup) NOTHING(posix_spawnattr_setsigmask)
NOTHING(posix_spawnattr_setsigmask64) NOTHING(posix_spawnattr_setsigdefault) NOTHING(posix_spawnattr_setsigdefault64)
NOTHING(posix_spawnattr_setschedparam) NOTHING(posix_spawnattr_setschedpolicy)
NOTHING(personality) NOTHING(capset) NOTHING(setservent) NOTHING(endservent)
#undef NOTHING
NDK_EXPORT int bionic_capget(void *header, uint32_t *data) { (void)header; if (data) memset(data, 0, 24); return 0; }

static int only_self(bool same) { return same ? 0 : failing(L_EPERM); }
#define UID(u) ((u) == bionic_getuid() || (u) == (uid_t)-1)
#define GID(g) ((g) == bionic_getgid() || (g) == (gid_t)-1)
NDK_EXPORT int bionic_setuid(uid_t u) { return only_self(UID(u)); }
NDK_EXPORT int bionic_seteuid(uid_t u) { return only_self(UID(u)); }
NDK_EXPORT int bionic_setreuid(uid_t a, uid_t b) { return only_self(UID(a) && UID(b)); }
NDK_EXPORT int bionic_setresuid(uid_t a, uid_t b, uid_t c) { return only_self(UID(a) && UID(b) && UID(c)); }
NDK_EXPORT int bionic_setgid(gid_t g) { return only_self(GID(g)); }
NDK_EXPORT int bionic_setegid(gid_t g) { return only_self(GID(g)); }
NDK_EXPORT int bionic_setregid(gid_t a, gid_t b) { return only_self(GID(a) && GID(b)); }
NDK_EXPORT int bionic_setresgid(gid_t a, gid_t b, gid_t c) { return only_self(GID(a) && GID(b) && GID(c)); }
NDK_EXPORT int bionic_setfsuid(uid_t u) { (void)u; return (int)bionic_getuid(); }
NDK_EXPORT int bionic_setfsgid(gid_t g) { (void)g; return (int)bionic_getgid(); }
NDK_EXPORT int bionic_getresuid(uid_t *a, uid_t *b, uid_t *c) { *a = *b = *c = bionic_getuid(); return 0; }
NDK_EXPORT int bionic_getresgid(gid_t *a, gid_t *b, gid_t *c) { *a = *b = *c = bionic_getgid(); return 0; }
NDK_EXPORT int bionic_getgrouplist(const char *user, gid_t g, gid_t *list, int *n) {
    (void)user;
    int room = *n;
    *n = 1;
    if (room < 1) return -1;
    *list = g;
    return 1;
}
#define DENIED(name, e) NDK_EXPORT int bionic_##name(void) { return failing(e); }
DENIED(setgroups, L_EPERM) DENIED(initgroups, L_EPERM) DENIED(chroot, L_EPERM) DENIED(unshare, L_EPERM) DENIED(setns, L_EPERM)
DENIED(umount, L_EPERM) DENIED(umount2, L_EPERM) DENIED(swapon, L_EPERM) DENIED(swapoff, L_EPERM) DENIED(reboot, L_EPERM)
DENIED(acct, L_EPERM) DENIED(quotactl, L_EPERM) DENIED(klogctl, L_EPERM) DENIED(init_module, L_EPERM) DENIED(delete_module, L_EPERM)
DENIED(sethostname, L_EPERM) DENIED(setdomainname, L_EPERM) DENIED(setsid, L_EPERM) DENIED(setpgid, L_EPERM) DENIED(setpgrp, L_EPERM)
DENIED(shmget, L_ENOSYS) DENIED(shmctl, L_ENOSYS) DENIED(shmat, L_ENOSYS) DENIED(shmdt, L_ENOSYS) DENIED(semget, L_ENOSYS)
DENIED(semctl, L_ENOSYS) DENIED(semop, L_ENOSYS) DENIED(semtimedop, L_ENOSYS) DENIED(msgget, L_ENOSYS) DENIED(msgctl, L_ENOSYS)
DENIED(msgsnd, L_ENOSYS) DENIED(msgrcv, L_ENOSYS) DENIED(pidfd_open, L_ENOSYS) DENIED(pidfd_getfd, L_ENOSYS)
DENIED(pidfd_send_signal, L_ENOSYS) DENIED(process_madvise, L_ENOSYS) DENIED(signalfd, L_ENOSYS) DENIED(signalfd64, L_ENOSYS)
DENIED(splice, L_EINVAL) DENIED(tee, L_EINVAL) DENIED(vmsplice, L_EINVAL) DENIED(sem_close, L_ENOSYS) DENIED(sem_unlink, L_ENOSYS)
// Terminals: an app has none.
DENIED(tcgetattr, L_ENOTTY) DENIED(tcsetattr, L_ENOTTY) DENIED(tcdrain, L_ENOTTY) DENIED(tcflow, L_ENOTTY) DENIED(tcflush, L_ENOTTY)
DENIED(tcsendbreak, L_ENOTTY) DENIED(tcgetsid, L_ENOTTY) DENIED(tcgetpgrp, L_ENOTTY) DENIED(tcsetpgrp, L_ENOTTY)
DENIED(openpty, L_EACCES) DENIED(forkpty, L_EACCES) DENIED(login_tty, L_ENOTTY) DENIED(posix_openpt, L_EACCES) DENIED(getpt, L_EACCES)
DENIED(grantpt, L_ENOTTY) DENIED(unlockpt, L_ENOTTY)
#undef DENIED
NDK_EXPORT void *bionic_sem_open(const char *n, int f) { (void)n; (void)f; failing(L_ENOSYS); return NULL; }
NDK_EXPORT char *bionic_ptsname(int fd) { (void)fd; failing(L_ENOTTY); return NULL; }
NDK_EXPORT int bionic_ptsname_r(int fd, char *b, size_t n) { (void)fd; (void)b; (void)n; errno = L_ENOTTY; return L_ENOTTY; }
NDK_EXPORT char *bionic_ttyname(int fd) { (void)fd; failing(L_ENOTTY); return NULL; }
NDK_EXPORT int bionic_ttyname_r(int fd, char *b, size_t n) { (void)fd; (void)b; (void)n; return L_ENOTTY; }
NDK_EXPORT char *bionic_ctermid(char *s) { static char b[10]; return strcpy(s ? s : b, "/dev/tty"); }
struct l_termios { uint32_t iflag, oflag, cflag, lflag; uint8_t line, cc[19]; };
NDK_EXPORT uint32_t bionic_cfgetispeed(const struct l_termios *t) { return t->cflag & 0100017; }
NDK_EXPORT uint32_t bionic_cfgetospeed(const struct l_termios *t) { return t->cflag & 0100017; }
NDK_EXPORT int bionic_cfsetspeed(struct l_termios *t, uint32_t s) { t->cflag = (t->cflag & ~0100017u) | (s & 0100017); return 0; }
NDK_EXPORT int bionic_cfsetispeed(struct l_termios *t, uint32_t s) { return bionic_cfsetspeed(t, s); }
NDK_EXPORT int bionic_cfsetospeed(struct l_termios *t, uint32_t s) { return bionic_cfsetspeed(t, s); }
NDK_EXPORT void bionic_cfmakeraw(struct l_termios *t) {
    t->iflag &= ~02753u;
    t->oflag &= ~1u;
    t->lflag &= ~0100113u;
    t->cflag = (t->cflag & ~0460u) | 060;
}
// No databases of users, hosts, logins to walk through.
#define NONE(name) NDK_EXPORT void *bionic_##name(void) { return NULL; }
#define VOID(name) NDK_EXPORT void bionic_##name(void) {}
NONE(getpwent) VOID(setpwent) VOID(endpwent) NONE(getgrent) VOID(setgrent) VOID(endgrent) NONE(gethostent) VOID(sethostent) VOID(endhostent)
NONE(getnetent) VOID(setnetent) VOID(endnetent) NONE(getnetbyname) NONE(getnetbyaddr) NONE(getutent) NONE(pututline) VOID(setutent) VOID(endutent)
#undef NONE
#undef VOID
NDK_EXPORT int bionic_utmpname(const char *p) { (void)p; return -1; }

static void (*g_at_quick_exit[32])(void);
static int g_quick_exits;
NDK_EXPORT int bionic_at_quick_exit(void (*fn)(void)) { return g_quick_exits < 32 ? (g_at_quick_exit[g_quick_exits++] = fn, 0) : -1; }
NDK_EXPORT void bionic__Exit(int status) { bionic__exit(status); }
NDK_EXPORT void bionic_quick_exit(int status) {
    while (g_quick_exits > 0) g_at_quick_exit[--g_quick_exits]();
    bionic__exit(status);
}

// ---- signals ------------------------------------------------------------------------------------------------------------

#define SIGNALS(X) X(1, HUP, "Hangup") X(2, INT, "Interrupt") X(3, QUIT, "Quit") X(4, ILL, "Illegal instruction") X(5, TRAP, "Trap") \
    X(6, ABRT, "Aborted") X(7, BUS, "Bus error") X(8, FPE, "Floating point exception") X(9, KILL, "Killed") X(10, USR1, "User signal 1") \
    X(11, SEGV, "Segmentation fault") X(12, USR2, "User signal 2") X(13, PIPE, "Broken pipe") X(14, ALRM, "Alarm clock") X(15, TERM, "Terminated") \
    X(16, STKFLT, "Stack fault") X(17, CHLD, "Child exited") X(18, CONT, "Continue") X(19, STOP, "Stopped (signal)") X(20, TSTP, "Stopped") \
    X(21, TTIN, "Stopped (tty input)") X(22, TTOU, "Stopped (tty output)") X(23, URG, "Urgent I/O condition") X(24, XCPU, "CPU time limit exceeded") \
    X(25, XFSZ, "File size limit exceeded") X(26, VTALRM, "Virtual timer expired") X(27, PROF, "Profiling timer expired") X(28, WINCH, "Window size changed") \
    X(29, IO, "I/O possible") X(30, PWR, "Power failure") X(31, SYS, "Bad system call")
#define X(n, name, text) [n] = text,
NDK_EXPORT const char *const bionic_sys_siglist[65] = {SIGNALS(X)};
#undef X
#define X(n, name, text) [n] = #name,
NDK_EXPORT const char *const bionic_sys_signame[65] = {SIGNALS(X)};
#undef X
NDK_EXPORT char *bionic_strsignal(int s) {
    static __thread char b[40];
    if (s > 0 && s < 65 && bionic_sys_siglist[s]) return (char *)bionic_sys_siglist[s];
    snprintf(b, sizeof b, s >= 32 && s < 65 ? "Real-time signal %d" : "Unknown signal %d", s >= 32 && s < 65 ? s - 32 : s);
    return b;
}
NDK_EXPORT void bionic_psignal(int s, const char *what) { ndk_log(NDK_LOG_WARN, "%s%s%s", what ? what : "", what && *what ? ": " : "", bionic_strsignal(s)); }
NDK_EXPORT void bionic_psiginfo(const int *info, const char *what) { bionic_psignal(info[0], what); }
NDK_EXPORT int bionic_tgkill(int pid, int tid, int s) {
    if (pid != bionic_getpid()) return failing(L_ESRCH);
    return tid == bionic_gettid() ? bionic_raise(s) : bionic_kill(pid, s);
}
NDK_EXPORT int bionic_sigqueue(int pid, int s, uint64_t value) { (void)value; return bionic_kill(pid, s); }
NDK_EXPORT int bionic_pthread_sigqueue(pthread_t t, int s, uint64_t value) {
    extern int bionic_pthread_kill(pthread_t t, int s);
    (void)value;
    return bionic_pthread_kill(t, s);
}
NDK_EXPORT int bionic_killpg(int group, int s) { return group == 0 || group == bionic_getpid() ? bionic_kill(bionic_getpid(), s) : failing(L_ESRCH); }
NDK_EXPORT int bionic___libc_current_sigrtmin(void) { return 42; }
NDK_EXPORT int bionic___libc_current_sigrtmax(void) { return 64; }

// ---- wide characters, ctype ------------------------------------------------------------------------------------------------

extern size_t bionic_mbrtowc(wchar_t *pwc, const char *s, size_t n, void *ps), bionic_wcrtomb(char *s, wchar_t wc, void *ps);
NDK_EXPORT size_t bionic_mbrtoc32(uint32_t *c, const char *s, size_t n, void *ps) { return bionic_mbrtowc((wchar_t *)c, s, n, ps); }
NDK_EXPORT size_t bionic_c32rtomb(char *s, uint32_t c, void *ps) { return bionic_wcrtomb(s, (wchar_t)c, ps); }
static __thread uint8_t t_c16_state[2][8];  // where the caller gives no mbstate_t
NDK_EXPORT size_t bionic_mbrtoc16(uint16_t *o, const char *s, size_t n, uint8_t *ps) {
    if (!ps) ps = t_c16_state[0];
    if (ps[3] == 0xff) {  // the second half of a pair is still to come
        uint16_t low;
        memcpy(&low, ps, 2);
        memset(ps, 0, 4);
        if (o) *o = low;
        return (size_t)-3;
    }
    wchar_t c = 0;
    size_t r = bionic_mbrtowc(&c, s, n, ps);
    if (!s || r == (size_t)-1 || r == (size_t)-2) return r;
    if (c < 0x10000) { if (o) *o = (uint16_t)c; return r; }
    c -= 0x10000;
    if (o) *o = (uint16_t)(0xd800 | c >> 10);
    uint16_t low = (uint16_t)(0xdc00 | (c & 0x3ff));
    memcpy(ps, &low, 2);
    ps[3] = 0xff;
    return r;
}
NDK_EXPORT size_t bionic_c16rtomb(char *s, uint16_t c, uint8_t *ps) {
    if (!ps) ps = t_c16_state[1];
    if (ps[3] == 0xfe) {
        uint16_t high;
        memcpy(&high, ps, 2);
        memset(ps, 0, 4);
        if ((c & 0xfc00) != 0xdc00) { errno = L_EILSEQ; return (size_t)-1; }
        return bionic_wcrtomb(s, 0x10000 + ((high & 0x3ff) << 10 | (c & 0x3ff)), ps);
    }
    if (s && (c & 0xfc00) == 0xd800) { memcpy(ps, &c, 2); ps[3] = 0xfe; return 0; }
    return bionic_wcrtomb(s, c, ps);
}
#define WITH_LOCALE(R, name, PARAMS, ARGS) NDK_EXPORT R bionic_##name##_l PARAMS { (void)l; return name ARGS; }
WITH_LOCALE(int, wcscasecmp, (const wchar_t *a, const wchar_t *b, void *l), (a, b))
WITH_LOCALE(int, wcsncasecmp, (const wchar_t *a, const wchar_t *b, size_t n, void *l), (a, b, n))
WITH_LOCALE(double, wcstod, (const wchar_t *s, wchar_t **e, void *l), (s, e))
WITH_LOCALE(float, wcstof, (const wchar_t *s, wchar_t **e, void *l), (s, e))
WITH_LOCALE(long, wcstol, (const wchar_t *s, wchar_t **e, int b, void *l), (s, e, b))
WITH_LOCALE(long long, wcstoll, (const wchar_t *s, wchar_t **e, int b, void *l), (s, e, b))
WITH_LOCALE(unsigned long, wcstoul, (const wchar_t *s, wchar_t **e, int b, void *l), (s, e, b))
WITH_LOCALE(unsigned long long, wcstoull, (const wchar_t *s, wchar_t **e, int b, void *l), (s, e, b))
WITH_LOCALE(size_t, wcsftime, (wchar_t *o, size_t n, const wchar_t *f, const struct tm *t, void *l), (o, n, f, t))
WITH_LOCALE(char *, strptime, (const char *s, const char *f, struct tm *t, void *l), (s, f, t))
WITH_LOCALE(wctrans_t, wctrans, (const char *n, void *l), (n))
WITH_LOCALE(wint_t, towctrans, (wint_t c, wctrans_t t, void *l), (c, t))
NDK_EXPORT char *bionic_strerror_l(int e, void *l) { (void)l; return bionic_strerror(e); }
NDK_EXPORT int bionic__tolower(int c) { return c | 0x20; }
NDK_EXPORT int bionic__toupper(int c) { return c & 0x5f; }
static char g_ctype[257];  // [0]: EOF
NDK_EXPORT const char *bionic__ctype_ = g_ctype;
__attribute__((constructor)) static void init_more(void) {
    for (int c = 0; c < 128; c++) {
        int f = 0;
        if (c >= 'A' && c <= 'Z') f |= 1;
        if (c >= 'a' && c <= 'z') f |= 2;
        if (c >= '0' && c <= '9') f |= 4;
        if (c == ' ' || (c >= 9 && c <= 13)) f |= 8;
        if (c > 32 && c < 127 && !(f & 7)) f |= 16;
        if (c < 32 || c == 127) f |= 32;
        if ((c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f')) f |= 64;
        if (c == ' ') f |= 128;
        g_ctype[c + 1] = (char)f;
    }
    bionic_tzset();
}
NDK_EXPORT void *bionic_catopen(const char *n, int f) { (void)n; (void)f; return (void *)-1; }
NDK_EXPORT char *bionic_catgets(void *c, int set, int n, const char *s) { (void)c; (void)set; (void)n; return (char *)s; }
NDK_EXPORT int bionic_catclose(void *c) { (void)c; return -1; }

static void *iconv_function(const char *name) {
    static void *h;
    if (!h) h = dlopen("/usr/lib/libiconv.2.dylib", RTLD_NOW);
    return h ? dlsym(h, name) : NULL;
}
NDK_EXPORT void *bionic_iconv_open(const char *to, const char *from) {
    void *(*f)(const char *, const char *) = iconv_function("iconv_open");
    void *r = f ? f(to, from) : (void *)-1;
    if (r == (void *)-1) errno = L_EINVAL;
    return r;
}
NDK_EXPORT size_t bionic_iconv(void *c, char **in, size_t *inleft, char **out, size_t *outleft) {
    size_t (*f)(void *, char **, size_t *, char **, size_t *) = iconv_function("iconv");
    size_t r = f ? f(c, in, inleft, out, outleft) : (size_t)-1;
    if (r == (size_t)-1) ndk_fix_errno();
    return r;
}
NDK_EXPORT int bionic_iconv_close(void *c) { int (*f)(void *) = iconv_function("iconv_close"); return f ? f(c) : -1; }

// ---- hash tables and trees Darwin has no version of ------------------------------------------------------------------------------

struct l_entry { char *key; void *data; };
struct table { size_t size; struct l_entry e[]; };
NDK_EXPORT int bionic_hcreate_r(size_t n, void **h) {
    size_t size = n * 2 + 3;
    struct table *t = calloc(1, sizeof *t + size * sizeof *t->e);
    if (!t) return failing(12), 0;
    t->size = size;
    h[0] = t;
    return 1;
}
NDK_EXPORT void bionic_hdestroy_r(void **h) { free(h[0]); h[0] = NULL; }
NDK_EXPORT int bionic_hsearch_r(struct l_entry e, int enter, struct l_entry **result, void **h) {
    struct table *t = h[0];
    uint64_t k = 14695981039346656037ULL;
    for (const char *s = e.key; *s; s++) k = (k ^ (uint8_t)*s) * 1099511628211ULL;
    for (size_t i = 0; i < t->size; i++) {
        struct l_entry *at = &t->e[(k + i) % t->size];
        if (at->key && strcmp(at->key, e.key) != 0) continue;
        if (!at->key) {
            if (!enter) { *result = NULL; errno = L_ESRCH; return 0; }
            *at = e;
        }
        *result = at;
        return 1;
    }
    *result = NULL;
    errno = enter ? 12 : L_ESRCH;
    return 0;
}
struct tree { void *key; struct tree *left, *right; };
NDK_EXPORT void bionic_tdestroy(struct tree *t, void (*fn)(void *)) {
    if (!t) return;
    bionic_tdestroy(t->left, fn);
    bionic_tdestroy(t->right, fn);
    fn(t->key);
    free(t);
}

// ---- liblog's loggers ------------------------------------------------------------------------------------------------------------

struct l_log_message { size_t struct_size; int32_t buffer, priority; const char *tag, *file; uint32_t line; const char *message; };
static void (*_Atomic g_logger)(const struct l_log_message *);
static void (*_Atomic g_aborter)(const char *);
static _Atomic int g_min_priority;  // 0: ANDROID_LOG_UNKNOWN + "none was set"
extern int __android_log_write(int prio, const char *tag, const char *msg);
extern void bionic_android_set_abort_message(const char *);

NDK_EXPORT void bionic___android_log_logd_logger(const struct l_log_message *m) {
    __android_log_write(m->priority, m->tag ? m->tag : "native", m->message ? m->message : "");
}
NDK_EXPORT void bionic___android_log_stderr_logger(const struct l_log_message *m) {
    fprintf(stderr, "%c %s: %s\n", "??VDIWEF"[m->priority & 7], m->tag ? m->tag : "", m->message ? m->message : "");
}
NDK_EXPORT void bionic___android_log_set_logger(void (*f)(const struct l_log_message *)) { g_logger = f; }
NDK_EXPORT void bionic___android_log_write_log_message(struct l_log_message *m) {
    void (*f)(const struct l_log_message *) = g_logger;
    if (f) f(m);
    else bionic___android_log_logd_logger(m);
}
/// (libc_stdio.c) True if the app has a logger of its own, which got the message.
bool ndk_app_logger(int buffer, int prio, const char *tag, const char *msg) {
    void (*f)(const struct l_log_message *) = g_logger;
    if (!f || f == bionic___android_log_logd_logger) return false;
    struct l_log_message m = {sizeof m, buffer, prio, tag, NULL, 0, msg};
    f(&m);
    return true;
}
NDK_EXPORT int bionic___android_log_set_minimum_priority(int p) { int was = atomic_exchange_explicit(&g_min_priority, p, memory_order_relaxed); return was ? was : 1; }
NDK_EXPORT int bionic___android_log_get_minimum_priority(void) { int p = g_min_priority; return p ? p : 1; }
NDK_EXPORT int bionic___android_log_is_loggable(int prio, const char *tag, int def) {
    (void)tag;
    int min = g_min_priority;
    return prio >= (min ? min : def > 1 ? def : 3);
}
NDK_EXPORT void bionic___android_log_default_aborter(const char *msg) { bionic_android_set_abort_message(msg ? msg : ""); abort(); }
NDK_EXPORT void bionic___android_log_set_aborter(void (*f)(const char *)) { g_aborter = f; }
NDK_EXPORT void bionic___android_log_call_aborter(const char *msg) {
    void (*f)(const char *) = g_aborter;
    if (f) f(msg);
    else bionic___android_log_default_aborter(msg);
}

// libsync: this platform's fences are all signalled (-1).
NDK_EXPORT int bionic_sync_merge(const char *name, int a, int b) { (void)name; return bionic_dup(a >= 0 ? a : b); }
NDK_EXPORT void *bionic_sync_file_info(int fd) { (void)fd; return NULL; }
NDK_EXPORT void bionic_sync_file_info_free(void *i) { (void)i; }

// Control flow integrity across libraries (-fsanitize-cfi-cross-dso): nothing is checked.
NDK_EXPORT void bionic___cfi_slowpath(uint64_t type, void *p) { (void)type; (void)p; }
NDK_EXPORT void bionic___cfi_slowpath_diag(uint64_t type, void *p, void *data) { (void)type; (void)p; (void)data; }
NDK_EXPORT size_t bionic___cfi_shadow_size(void) { return 0; }
NDK_EXPORT int bionic_clearenv(void) { extern char **environ; while (environ && environ[0]) { char n[256]; snprintf(n, sizeof n, "%.*s", (int)strcspn(environ[0], "="), environ[0]); if (unsetenv(n)) break; } return 0; }
NDK_EXPORT void bionic_setprogname(const char *n) { extern const char *bionic___progname; const char *s = strrchr(n, '/'); bionic___progname = s ? s + 1 : n; }
extern int bionic_epoll_pwait(int, void *, int, int, const void *);
NDK_EXPORT int bionic_epoll_pwait64(int e, void *ev, int max, int timeout, const void *mask) { return bionic_epoll_pwait(e, ev, max, timeout, mask); }
