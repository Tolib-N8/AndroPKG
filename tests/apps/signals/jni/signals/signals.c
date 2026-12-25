// Signals as Linux has them. Every function returns a line for the log (scripts/test-mac.sh has what it must say).
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <semaphore.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/system_properties.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>
#include <android/log.h>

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
static int all_zero(const char *p, size_t n) { for (size_t i = 0; i < n; i++) if (p[i]) return 0; return 1; }
static void ms(int n) { struct timespec t = {n / 1000, n % 1000 * 1000000L}; nanosleep(&t, NULL); }

// ---- sigaction: every number, and what was set comes back

static void nothing(int s) { (void)s; }
JNI(jstring, actions)(JNIEnv *env, jclass c) {
    int set = 0, same = 0, refused = 0;
    for (int s = 1; s <= 64; s++) {
        struct sigaction a = {.sa_handler = nothing, .sa_flags = SA_RESTART | SA_ONSTACK}, old, now;
        sigaddset(&a.sa_mask, SIGUSR2);
        sigaddset(&a.sa_mask, 40);
        if (sigaction(s, &a, &old)) { refused += errno == EINVAL ? s : 1000; continue; }
        set++;
        if (sigaction(s, NULL, &now) == 0 && now.sa_handler == nothing && now.sa_flags == (SA_RESTART | SA_ONSTACK) &&
            sigismember(&now.sa_mask, 40) == 1 && sigismember(&now.sa_mask, SIGUSR2) == 1 && sigismember(&now.sa_mask, 41) == 0) same++;
        sigaction(s, &old, NULL);
    }
    struct sigaction a;
    add("set=%d same=%d refused=%d", set, same, refused);
    add(" out of range=%d,%d", sigaction(0, NULL, &a) == -1 && errno == EINVAL, sigaction(65, NULL, &a) == -1 && errno == EINVAL);
    sigaction(SIGSEGV, NULL, &a);  // debuggerd's, on Android: crash reporters call it after their own
    add(" crash handler=%d flags=%d", a.sa_handler != SIG_DFL, (a.sa_flags & SA_SIGINFO) != 0);
    add(" signal=%d,%d,%d", signal(SIGUSR2, nothing) == SIG_DFL, signal(SIGUSR2, SIG_IGN) == nothing, signal(SIGUSR2, SIG_DFL) == SIG_IGN);
    return said(env);
}

// ---- raise() on this thread: number, code and sender

static volatile int got, got_code, got_value, got_pid, count;
static void note(int s, siginfo_t *i, void *u) {
    got = s == i->si_signo ? s : -s;
    got_code = i->si_code;
    got_pid = i->si_pid;
    got_value = i->si_value.sival_int;
    count++;
}
static void with(int s, void (*f)(int, siginfo_t *, void *), int flags) {
    struct sigaction a = {.sa_sigaction = f, .sa_flags = SA_SIGINFO | flags};
    sigaction(s, &a, NULL);
}
static void without(int s) { signal(s, SIG_DFL); }

JNI(jstring, delivery)(JNIEnv *env, jclass c) {
    int right = 0, wrong = 0;
    uint64_t skipped = 1ULL << 8 | 1ULL << 18 | 1ULL << 2 | 1ULL << 9 | 1ULL << 12;  // KILL STOP; Android's ART has QUIT USR1 PIPE blocked
    for (int s = 1; s <= 64; s++) {
        if (skipped >> (s - 1) & 1) continue;
        struct sigaction old;
        sigaction(s, NULL, &old);
        with(s, note, s % 2 ? SA_ONSTACK : 0);
        got = 0;
        int r = raise(s);
        if (r == 0 && got == s && got_code == SI_TKILL && got_pid == getpid()) right++;
        else wrong = wrong * 100 + s;
        sigaction(s, &old, NULL);
    }
    add("right=%d wrong=%d", right, wrong);
    with(SIGRTMIN + 4, note, 0);
    union sigval v = {.sival_int = 77};
    pthread_sigqueue(pthread_self(), SIGRTMIN + 4, v);
    add(" queued=%d,%d,%d", got == SIGRTMIN + 4, got_code == SI_QUEUE, got_value);
    with(SIGUSR2, note, 0);
    v.sival_int = 78;
    pthread_sigqueue(pthread_self(), SIGUSR2, v);
    add(" %d,%d,%d", got == SIGUSR2, got_code == SI_QUEUE, got_value);
    // Blocked: it waits, once, until it is let through.
    for (int i = 0; i < 2; i++) {
        int s = i ? SIGUSR2 : SIGRTMIN + 4;
        sigset_t set, old, pending;
        sigemptyset(&set);
        sigaddset(&set, s);
        pthread_sigmask(SIG_BLOCK, &set, &old);
        count = 0;
        raise(s);
        raise(s);
        sigpending(&pending);
        int before = count;
        pthread_sigmask(SIG_SETMASK, &old, &set);
        add(" blocked=%d,%d,%d,%d", before, sigismember(&pending, s), sigismember(&set, s), count >= 1);
    }
    signal(SIGRTMIN + 4, SIG_IGN);
    add(" ignored=%d", raise(SIGRTMIN + 4));
    // One time only.
    with(SIGRTMIN + 4, note, SA_RESETHAND);
    raise(SIGRTMIN + 4);
    struct sigaction a;
    sigaction(SIGRTMIN + 4, NULL, &a);
    add(" once=%d", a.sa_handler == SIG_DFL);
    add(" nobody=%d,%d", kill(getpid(), 0), tgkill(getpid(), 99999999, 0) == -1 && errno == ESRCH);
    without(SIGUSR2);
    return said(env);
}

// ---- stopping the world: SIGPWR stops a thread on its own stack, SIGXCPU lets it go on (Boehm's collector, Mono)

enum { THREADS = 6 };
static sem_t stopped;
static _Atomic int world_runs, let_go, on_own_stack, progress;
static __thread char *stack_low, *stack_high;
static void stop(int s, siginfo_t *i, void *u) {
    char here;
    int e = errno;
    if (&here > stack_low && &here < stack_high) on_own_stack++;
    sem_post(&stopped);
    sigset_t set;
    sigfillset(&set);
    sigdelset(&set, SIGXCPU);
    do sigsuspend(&set); while (!atomic_load(&world_runs));
    sem_post(&stopped);
    errno = e;
}
static void go_on(int s) { let_go++; }
static _Atomic pid_t tids[THREADS];
static _Atomic bool finish;
static void *busy(void *arg) {
    pthread_attr_t a;
    pthread_getattr_np(pthread_self(), &a);
    size_t n;
    pthread_attr_getstack(&a, (void **)&stack_low, &n);
    stack_high = stack_low + n;
    int me = (int)(intptr_t)arg;
    tids[me] = gettid();
    while (!finish) {
        if (me % 2) progress++;              // busy
        else ms(1);                          // or in a system call
    }
    return NULL;
}
JNI(jstring, world)(JNIEnv *env, jclass c) {
    struct sigaction a = {.sa_sigaction = stop, .sa_flags = SA_SIGINFO | SA_RESTART}, b = {.sa_handler = go_on, .sa_flags = SA_RESTART};
    sigfillset(&a.sa_mask);                  // (SIGXCPU too: it is let through by sigsuspend() alone)
    sigfillset(&b.sa_mask);
    sigaction(SIGPWR, &a, NULL);
    sigaction(SIGXCPU, &b, NULL);
    sem_init(&stopped, 0, 0);
    pthread_t t[THREADS];
    for (int i = 0; i < THREADS; i++) pthread_create(&t[i], NULL, busy, (void *)(intptr_t)i);
    for (int i = 0; i < THREADS; i++) while (!tids[i]) ms(1);
    int still = 0, rounds = 200;
    for (int r = 0; r < rounds; r++) {
        atomic_store(&world_runs, 0);
        for (int i = 0; i < THREADS; i++) tgkill(getpid(), tids[i], SIGPWR);
        for (int i = 0; i < THREADS; i++) while (sem_wait(&stopped)) {}
        int before = progress;
        for (volatile int k = 0; k < 2000; k++) {}
        still += before == progress;
        atomic_store(&world_runs, 1);
        for (int i = 0; i < THREADS; i++) tgkill(getpid(), tids[i], SIGXCPU);
        for (int i = 0; i < THREADS; i++) while (sem_wait(&stopped)) {}
    }
    finish = true;
    for (int i = 0; i < THREADS; i++) pthread_join(t[i], NULL);
    add("rounds=%d stood still=%d own stack=%d let go=%d", rounds, still, on_own_stack, let_go);
    without(SIGPWR);
    without(SIGXCPU);
    return said(env);
}

// ---- sigwait and its relatives

static void *send_later(void *arg) {
    pthread_t to = *(pthread_t *)arg;
    ms(60);
    pthread_kill(to, SIGRTMIN + 6);
    ms(60);
    pthread_kill(to, SIGUSR2);
    ms(60);
    pthread_kill(to, SIGRTMIN + 7);
    return NULL;
}
static int64_t now_ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000LL + t.tv_nsec / 1000000; }
static void *inherits(void *arg) {
    sigset_t s;
    pthread_sigmask(SIG_BLOCK, NULL, &s);
    *(int *)arg = sigismember(&s, SIGRTMIN + 6) + 10 * sigismember(&s, SIGUSR2) + 100 * sigismember(&s, SIGRTMIN + 8);
    return NULL;
}
JNI(jstring, waiting)(JNIEnv *env, jclass c) {
    sigset_t set, old;
    sigemptyset(&set);
    sigaddset(&set, SIGRTMIN + 6);
    sigaddset(&set, SIGUSR2);
    pthread_sigmask(SIG_BLOCK, &set, &old);
    struct timespec t = {0, 50 * 1000000};
    int64_t from = now_ms();
    int r = sigtimedwait(&set, NULL, &t);
    int64_t took = now_ms() - from;
    add("timeout=%d,%d,%d", r, errno == EAGAIN, took >= 49 && took < 400);
    union sigval v = {.sival_int = 4321};
    siginfo_t i;
    memset(&i, 0, sizeof i);
    r = pthread_sigqueue(pthread_self(), SIGRTMIN + 6, v);
    add(" queue=%d wait=%d", r, sigwaitinfo(&set, &i) == SIGRTMIN + 6);
    add(" code=%d value=%d", i.si_code == SI_QUEUE, i.si_value.sival_int);
    pthread_t me = pthread_self(), other;
    int in = -1, s = 0;
    pthread_create(&other, NULL, inherits, &in);
    pthread_join(other, NULL);
    add(" inherited=%d", in);
    with(SIGRTMIN + 7, note, 0);
    pthread_create(&other, NULL, send_later, &me);
    r = sigwait(&set, &s);
    add(" sigwait=%d,%d", r, s == SIGRTMIN + 6);
    r = sigwait(&set, &s);
    add(" %d,%d", r, s == SIGUSR2);
    got = 0;
    sigset_t none;
    sigemptyset(&none);
    sigaddset(&none, SIGUSR2);
    r = sigsuspend(&none);
    add(" suspend=%d,%d,%d", r, errno == EINTR, got == SIGRTMIN + 7);
    pthread_join(other, NULL);
    pthread_sigmask(SIG_SETMASK, &old, NULL);
    without(SIGRTMIN + 7);
    return said(env);
}

// ---- faults: address and kind, and getting out of the handler

static sigjmp_buf back;
static siginfo_t fault;
static volatile int faults_seen;
static void recover(int s, siginfo_t *i, void *u) {
    fault = *i;
    faults_seen++;
    siglongjmp(back, s);
}
static int try(void (*f)(void *), void *arg) {
    int s = sigsetjmp(back, 1);
    if (s == 0) f(arg);
    return s;
}
static void reads(void *p) { *(volatile int *)p; }
static void writes(void *p) { *(volatile int *)p = 1; }
static void runs(void *p) { ((void (*)(void))p)(); }
static void traps(void *p) { __asm__ volatile("udf #0"); }
static void aborts(void *p) { abort(); }
static void breaks(void *p) { __asm__ volatile("brk #1"); }
JNI(jstring, faults)(JNIEnv *env, jclass c) {
    struct sigaction olds[32];
    const int kinds[] = {SIGSEGV, SIGBUS, SIGILL, SIGABRT, SIGTRAP};
    for (int i = 0; i < 5; i++) { sigaction(kinds[i], NULL, &olds[kinds[i]]); with(kinds[i], recover, SA_ONSTACK); }
    int page = getpagesize();
    char *none = mmap(NULL, (size_t)page, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    char *ro = mmap(NULL, (size_t)page, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    int s = try(reads, (void *)0x18);
    add("null=%d,%d,%d", s, fault.si_code, fault.si_addr == (void *)0x18);
    s = try(reads, none + 12);
    add(" none=%d,%d,%d", s, fault.si_code, fault.si_addr == none + 12);
    s = try(writes, ro + 40);
    add(" read only=%d,%d,%d", s, fault.si_code, fault.si_addr == ro + 40);
    char model[PROP_VALUE_MAX] = "";
    __system_property_get("ro.product.model", model);
    if (!strncmp(model, "iPhone", 6) || !strncmp(model, "iPad", 4)) {
        add(" not code=never here");  // (iOS kills who runs a page that isn't signed: no signal, no handler)
    } else {
        s = try(runs, ro);
        add(" not code=%d,%d,%d", s, fault.si_code, fault.si_addr == ro);
    }
    s = try(traps, NULL);
    add(" ill=%d,%d", s, fault.si_code > 0);
    s = try(breaks, NULL);
    add(" trap=%d,%d", s, fault.si_code);
    s = try(aborts, NULL);
    add(" abort=%d,%d", s, fault.si_code == SI_TKILL);
    int right = 0;
    for (int i = 0; i < 1000; i++) right += try(reads, none + i) == SIGSEGV;
    add(" again=%d", right);
    for (int i = 0; i < 5; i++) sigaction(kinds[i], &olds[kinds[i]], NULL);
    munmap(none, (size_t)page);
    munmap(ro, (size_t)page);
    return said(env);
}

// ---- the registers of the interrupted code, seen and changed

extern int load_or(int *p, double *d);       // the load faults; the handler steps over it with 42 in w0 and 2.5 in d1
extern long spin(void);                      // never ends by itself
extern char spin_end[];
__asm__(".text\n.p2align 2\n.globl load_or\nload_or:\n fmov d1, #1.0\n mov x9, #7\n ldr w0, [x0]\n add w0, w0, w9\n str d1, [x1]\n ret\n"
        ".globl spin\nspin:\n mov x0, #0\n mov x10, #0x77\n1: add x0, x0, #1\n b 1b\n.globl spin_end\nspin_end:\n mov x0, x10\n ret\n");
static volatile uint64_t seen_x9;
static volatile double seen_d1;
static void step_over(int s, siginfo_t *i, void *u) {
    ucontext_t *uc = u;
    struct fpsimd_context *f = (struct fpsimd_context *)uc->uc_mcontext.__reserved;
    seen_x9 = uc->uc_mcontext.regs[9];
    if (f->head.magic == FPSIMD_MAGIC && f->head.size == sizeof *f) {
        memcpy((void *)&seen_d1, &f->vregs[1], 8);
        double d = 2.5;
        memcpy(&f->vregs[1], &d, 8);
    }
    uc->uc_mcontext.regs[0] = 42;
    uc->uc_mcontext.pc += 4;
}
static void end_spin(int s, siginfo_t *i, void *u) {
    ucontext_t *uc = u;
    if (uc->uc_mcontext.pc >= (uintptr_t)spin && uc->uc_mcontext.pc < (uintptr_t)spin_end) uc->uc_mcontext.pc = (uintptr_t)spin_end;
}
static _Atomic pid_t spinner;
static _Atomic bool spun;
static void *spins(void *arg) { spinner = gettid(); long r = spin(); spun = true; return (void *)r; }
static void blocks_more(int s, siginfo_t *i, void *u) {
    ucontext_t *uc = u;
    sigaddset64(&uc->uc_sigmask64, SIGRTMIN + 9);
    sigaddset64(&uc->uc_sigmask64, SIGUSR2);
}
JNI(jstring, context)(JNIEnv *env, jclass c) {
    struct sigaction old;
    sigaction(SIGSEGV, NULL, &old);
    with(SIGSEGV, step_over, SA_ONSTACK);
    double d = 0;
    int r = load_or((int *)0x20, &d);
    add("fault: x9=%d d1=%.1f result=%d %.1f", (int)seen_x9, seen_d1, r, d);
    sigaction(SIGSEGV, &old, NULL);
    with(SIGURG, end_spin, SA_ONSTACK | SA_RESTART);  // (Go's way to have a busy goroutine yield)
    pthread_t t;
    pthread_create(&t, NULL, spins, NULL);
    while (!spinner) ms(1);
    void *x = NULL;
    while (!spun) { tgkill(getpid(), spinner, SIGURG); ms(1); }
    pthread_join(t, &x);
    add(" | spin: %#lx", (long)x);
    with(SIGWINCH, blocks_more, 0);
    raise(SIGWINCH);
    sigset64_t now, more;
    sigprocmask64(SIG_BLOCK, NULL, &now);
    sigemptyset64(&more);
    sigaddset64(&more, SIGRTMIN + 9);
    sigaddset64(&more, SIGUSR2);
    sigprocmask64(SIG_UNBLOCK, &more, NULL);
    add(" | mask left: %d %d", sigismember64(&now, SIGRTMIN + 9), sigismember64(&now, SIGUSR2));
    without(SIGWINCH);
    without(SIGURG);
    return said(env);
}

// ---- alternate stacks

static char *volatile handler_at;
static volatile int handler_flags;
static void where(int s, siginfo_t *i, void *u) {
    char here;
    stack_t now;
    sigaltstack(NULL, &now);
    handler_flags = now.ss_flags;
    handler_at = &here;
}
static int inside(const stack_t *s) { return handler_at >= (char *)s->ss_sp && handler_at < (char *)s->ss_sp + s->ss_size; }
static void *on_stacks(void *arg) {
    stack_t first, big = {.ss_sp = malloc(65536), .ss_size = 65536}, small = {.ss_sp = malloc(8192), .ss_size = 8192}, now, off = {.ss_flags = SS_DISABLE};
    sigaltstack(NULL, &first);               // bionic gives every thread one
    add("own=%d,%d", first.ss_flags, first.ss_size >= 16384);
    for (int i = 0; i < 2; i++) {
        int s = i ? SIGRTMIN + 10 : SIGUSR2;
        with(s, where, SA_ONSTACK);
        raise(s);
        add(" on it=%d,%d", inside(&first), handler_flags == SS_ONSTACK);
        sigaltstack(&big, NULL);
        raise(s);
        int in = inside(&big);
        with(s, where, 0);
        raise(s);
        add(" own big=%d,%d", in, !inside(&big) && handler_flags == 0);
        sigaltstack(&first, NULL);
    }
    int r = sigaltstack(&small, NULL);
    sigaltstack(NULL, &now);
    with(SIGUSR2, where, SA_ONSTACK);
    raise(SIGUSR2);
    add(" small=%d,%d,%d", r, now.ss_sp == small.ss_sp && now.ss_size == 8192, handler_flags);
    r = sigaltstack(&off, &now);
    sigaltstack(NULL, &now);
    add(" off=%d,%d", r, now.ss_flags);
    sigaltstack(&first, NULL);
    without(SIGUSR2);
    without(SIGRTMIN + 10);
    free(big.ss_sp);
    free(small.ss_sp);
    return NULL;
}
JNI(jstring, stacks)(JNIEnv *env, jclass c) {
    pthread_t t;
    pthread_create(&t, NULL, on_stacks, NULL);
    pthread_join(t, NULL);
    return said(env);
}

// ---- thread-local variables (this library is built for API 34: they come through TLS descriptors)

static __thread int counter = 5;
static __thread char zeros[5000];
static __thread const char *text = "text";     // (a pointer in the initial image: relocated)
__thread double shared __attribute__((aligned(128), visibility("default"))) = 1.25;
static pthread_key_t last;
static _Atomic int at_the_end;
static void ends(void *x) { at_the_end = counter; }
static void *locals_of(void *arg) {
    int fresh = counter == 5 && all_zero(zeros, sizeof zeros) && !strcmp(text, "text") && shared == 1.25 && (uintptr_t)&shared % 128 == 0;
    pthread_setspecific(last, arg);
    counter = (int)(intptr_t)arg;
    zeros[4999] = 1;
    shared = counter;
    sched_yield();
    return (void *)(intptr_t)(fresh && counter == (int)(intptr_t)arg && shared == counter && dlsym(dlopen("libsignals.so", RTLD_NOW), "shared") == &shared);
}
JNI(jstring, locals)(JNIEnv *env, jclass c) {
    pthread_key_create(&last, ends);
    pthread_t t[20];
    int right = 0;
    for (int i = 0; i < 20; i++) pthread_create(&t[i], NULL, locals_of, (void *)(intptr_t)(i + 100));
    for (int i = 0; i < 20; i++) { void *r; pthread_join(t[i], &r); right += (int)(intptr_t)r; }
    pthread_t one;
    pthread_create(&one, NULL, locals_of, (void *)777);
    pthread_join(one, NULL);
    add("threads=%d here=%d,%.2f at the end=%d", right, counter, shared, at_the_end);
    return said(env);
}

// ---- timers that signal a thread

static _Atomic int timer_tid, timer_value;
static void ticked(int s, siginfo_t *i, void *u) { timer_tid = gettid(); timer_value = i->si_code == SI_TIMER ? i->si_value.sival_int : -1; }
static _Atomic pid_t sleeper;
static void *sleeps(void *arg) { sleeper = gettid(); while (!timer_tid) ms(5); return NULL; }
JNI(jstring, timers)(JNIEnv *env, jclass c) {
    with(SIGRTMIN + 11, ticked, SA_RESTART);
    pthread_t t;
    pthread_create(&t, NULL, sleeps, NULL);
    while (!sleeper) ms(1);
    struct sigevent e = {.sigev_notify = SIGEV_THREAD_ID, .sigev_signo = SIGRTMIN + 11, .sigev_value.sival_int = 99};
    e.sigev_notify_thread_id = sleeper;
    timer_t timer;
    int r = timer_create(CLOCK_MONOTONIC, &e, &timer);
    struct itimerspec in = {.it_value = {0, 20000000}};
    int r2 = timer_settime(timer, 0, &in, NULL);
    pthread_join(t, NULL);
    add("create=%d set=%d to thread=%d value=%d", r, r2, timer_tid == sleeper, timer_value);
    timer_delete(timer);
    without(SIGRTMIN + 11);
    return said(env);
}

// ---- a crash reporter: notes the crash, then the handler that was there before gets it

static struct sigaction before;
static void report(int s, siginfo_t *i, void *u) {
    __android_log_print(ANDROID_LOG_INFO, "SignalsTest", "[signals] reporter: signal %d code %d at %p", s, i->si_code, i->si_addr);
    before.sa_sigaction(s, i, u);
}
JNI(void, reporter)(JNIEnv *env, jclass c) {
    struct sigaction a = {.sa_sigaction = report, .sa_flags = SA_SIGINFO | SA_ONSTACK};
    sigaction(SIGSEGV, &a, &before);
}
JNI(void, crash)(JNIEnv *env, jclass c) { ms(300); *(volatile int *)0x123450 = 1; }
