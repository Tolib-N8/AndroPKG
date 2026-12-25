// andropkg NDK layer — Linux signals for Android code, on Darwin's.
//
// - Most signals have a Darwin counterpart under another number and travel as that. SIGSTKFLT, SIGPWR
//   and the real-time signals have none. A thread gets them as SIGEMT or SIGINFO, which Linux does not
//   know, and finds in its entry here which ones were meant. Garbage collectors stop threads with
//   them (Boehm's, in Unity: SIGPWR and SIGXCPU; Mono).
// - A handler gets Linux's siginfo_t and ucontext_t with the thread's registers, and the thread goes on
//   with what the handler leaves there: Go turns a bad address into a panic and makes a busy
//   goroutine yield that way.
// - A fault belongs to ART first (null checks, stack overflow), then to the app's handler, then to the
//   crash report, as on Android.
#include <errno.h>
#include <mach/mach.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/ucontext.h>
#include <unistd.h>

#include "andropkg/tls.h"
#include "ndk_internal.h"

enum { L_EPERM = 1, L_ESRCH = 3, L_EINTR = 4, L_EAGAIN = 11, L_ENOMEM = 12, L_EINVAL = 22 };
static int failing(int e) { errno = e; return -1; }

// ---- numbers ---------------------------------------------------------------------------------------

static const int kDarwin[65] = {
    [1] = SIGHUP, [2] = SIGINT, [3] = SIGQUIT, [4] = SIGILL, [5] = SIGTRAP, [6] = SIGABRT, [7] = SIGBUS,
    [8] = SIGFPE, [9] = SIGKILL, [10] = SIGUSR1, [11] = SIGSEGV, [12] = SIGUSR2, [13] = SIGPIPE,
    [14] = SIGALRM, [15] = SIGTERM, [17] = SIGCHLD, [18] = SIGCONT, [19] = SIGSTOP, [20] = SIGTSTP,
    [21] = SIGTTIN, [22] = SIGTTOU, [23] = SIGURG, [24] = SIGXCPU, [25] = SIGXFSZ, [26] = SIGVTALRM,
    [27] = SIGPROF, [28] = SIGWINCH, [29] = SIGIO, [31] = SIGSYS,
};
#define BIT(s) (1ULL << ((s) - 1))
#define CARRIED (BIT(16) | BIT(30) | ~0ULL << 31)                                             // no Darwin counterpart
#define CRASHES (BIT(4) | BIT(5) | BIT(6) | BIT(7) | BIT(8) | BIT(11) | BIT(31))           // ILL TRAP ABRT BUS FPE SEGV SYS
#define RUNTIMES (BIT(3) | BIT(4) | BIT(5) | BIT(7) | BIT(10) | BIT(11))                   // ART's: its signal catcher, faults
static bool valid(int s) { return s >= 1 && s <= 64; }
static bool in(uint64_t set, int s) { return (set & BIT(s)) != 0; }

int ndk_signal_to_darwin(int s) { return valid(s) ? kDarwin[s] : 0; }
static int to_linux(int ds) {
    for (int s = 1; s < 32; s++)
        if (kDarwin[s] == ds) return s;
    return 0;
}
static sigset_t to_darwin_set(uint64_t set) {
    sigset_t d;
    sigemptyset(&d);
    // Native code must not block the runtime's own signals.
    for (int s = 1; s < 32; s++)
        if (kDarwin[s] && in(set & ~RUNTIMES, s)) sigaddset(&d, kDarwin[s]);
    return d;
}
static uint64_t from_darwin_set(const sigset_t *d) {
    uint64_t set = 0;
    for (int s = 1; s < 32; s++)
        if (kDarwin[s] && sigismember(d, kDarwin[s])) set |= BIT(s);
    return set;
}

// ---- what the app asked for --------------------------------------------------------------------------

// bionic (LP64): { int sa_flags; handler; sigset_t sa_mask (64 bits); void (*sa_restorer)(void); }.
typedef struct { int flags; void *handler; uint64_t mask; void *restorer; } l_sigaction;
enum { L_SA_NOCLDSTOP = 1, L_SA_NOCLDWAIT = 2, L_SA_SIGINFO = 4, L_SA_ONSTACK = 0x08000000, L_SA_RESTART = 0x10000000,
       L_SA_NODEFER = 0x40000000, L_SA_RESETHAND = (int)0x80000000 };
#define L_IGNORE ((void *)1)
enum { L_SI_USER = 0, L_SI_QUEUE = -1, L_SI_TIMER = -2, L_SI_TKILL = -6 };

static l_sigaction g_actions[65];
static uint64_t g_set;                        // signals the app has set an action for
static struct sigaction g_platform[NSIG];     // crash signals: the runtime's own (the crash report)
static _Atomic uint64_t g_pending;            // sent to the process; every thread blocks them

// bionic stack_t: { void *ss_sp; int ss_flags; size_t ss_size; }.
typedef struct { void *sp; int flags; size_t size; } l_stack;
enum { L_SS_ONSTACK = 1, L_SS_DISABLE = 2 };

// ---- threads -------------------------------------------------------------------------------------------

typedef struct {
    _Atomic uint64_t id;                      // Darwin's thread id; 0: a free entry
    pthread_t thread;
    _Atomic uint64_t pending;                 // carried signals sent to it and not yet taken
    _Atomic uint64_t sent;                    // other signals on their way to it from here: `info` is theirs
    _Atomic uint64_t blocked, waiting;        // carried signals it blocks; those a sigwait() is waiting for
    _Atomic uint32_t handled;                 // handlers of the app that ran on it
    struct { int32_t code; uint64_t value; } info[65];
    void *stack;                              // the alternate signal stack made here
    l_stack app_stack;                        // the one the app set, where Darwin has another
    bool app_stack_set;
} sig_thread;

#define MAX_THREADS 2048
static sig_thread g_threads[MAX_THREADS];     // (untouched entries take no memory)
static _Atomic int g_used;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_key_t g_key, g_now_key;
static void thread_ends(void *entry);
__attribute__((constructor)) static void make_keys(void) {
    pthread_key_create(&g_key, thread_ends);
    pthread_key_create(&g_now_key, NULL);
}

// The lock is held with every signal blocked: a handler never finds it held by the thread it interrupts.
static sigset_t lock(void) {
    sigset_t all, old;
    sigfillset(&all);
    pthread_sigmask(SIG_SETMASK, &all, &old);
    pthread_mutex_lock(&g_lock);
    return old;
}
static void unlock(sigset_t old) {
    pthread_mutex_unlock(&g_lock);
    pthread_sigmask(SIG_SETMASK, &old, NULL);
}

static uint64_t id_of(pthread_t t) {
    uint64_t id = 0;
    pthread_threadid_np(t, &id);
    return id;
}
static sig_thread *find(uint64_t id) {        // (also in handlers)
    for (int i = 0, n = atomic_load(&g_used); i < n; i++)
        if (atomic_load(&g_threads[i].id) == id) return &g_threads[i];
    return NULL;
}
static sig_thread *entry_of(pthread_t t) {    // (locked) made if need be; NULL: too many threads
    uint64_t id = id_of(t);
    sig_thread *e = id ? find(id) : NULL;
    for (int i = 0; !e && id && i < MAX_THREADS; i++) {
        if (atomic_load(&g_threads[i].id) != 0) continue;
        e = &g_threads[i];
        memset(e, 0, sizeof *e);
        e->thread = t;
        atomic_store(&e->id, id);
        if (i >= atomic_load(&g_used)) atomic_store(&g_used, i + 1);
    }
    return e;
}
static sig_thread *known_self(void) {         // (also in handlers) NULL: nothing is known of this thread
    sig_thread *e = pthread_getspecific(g_key);
    if (!e && (e = find(id_of(NULL)))) pthread_setspecific(g_key, e);  // (made by the first that sent it one)
    return e;
}
static sig_thread *self(void) {
    sig_thread *e = pthread_getspecific(g_key);
    if (e) return e;
    sigset_t m = lock();
    e = entry_of(pthread_self());
    unlock(m);
    if (e) pthread_setspecific(g_key, e);
    return e;
}
static void drop_stack(sig_thread *e);
static void thread_ends(void *entry) {
    sigset_t m = lock();
    drop_stack(entry);
    atomic_store(&((sig_thread *)entry)->id, 0);
    unlock(m);
}

NDK_EXPORT int bionic_gettid(void) {          // (known from here on: tgkill() finds the thread)
    sig_thread *e = self();
    return (int)((e ? atomic_load(&e->id) : id_of(NULL)) & 0x7fffffff);
}
static pthread_t thread_with(int tid) {       // (locked) 0: the main thread, a task's first; NULL: there is none
    for (int i = 0, n = atomic_load(&g_used); tid && i < n; i++) {
        uint64_t id = atomic_load(&g_threads[i].id);
        if (id != 0 && (int)(id & 0x7fffffff) == tid) return g_threads[i].thread;
    }
    thread_act_array_t all;
    mach_msg_type_number_t n;
    pthread_t found = NULL;
    if (task_threads(mach_task_self(), &all, &n) != KERN_SUCCESS) return NULL;
    for (mach_msg_type_number_t i = 0; i < n; i++) {
        thread_identifier_info_data_t info;
        mach_msg_type_number_t size = THREAD_IDENTIFIER_INFO_COUNT;
        if (!found && (!tid || (thread_info(all[i], THREAD_IDENTIFIER_INFO, (thread_info_t)&info, &size) == KERN_SUCCESS &&
                                (int)(info.thread_id & 0x7fffffff) == tid))) found = pthread_from_mach_thread_np(all[i]);
        mach_port_deallocate(mach_task_self(), all[i]);
    }
    vm_deallocate(mach_task_self(), (vm_address_t)all, n * sizeof *all);
    return found;
}

// ---- alternate signal stacks ---------------------------------------------------------------------------
// bionic gives one to every thread; Darwin gives none, and takes none below 32 KB.

enum { STACK_SIZE = 64 * 1024 };
static void drop_stack(sig_thread *e) {
    if (!e->stack) return;
    stack_t now, none = {.ss_flags = SS_DISABLE, .ss_size = MINSIGSTKSZ};
    char *base = (char *)e->stack + getpagesize();
    if (sigaltstack(NULL, &now) == 0 && now.ss_sp == base) sigaltstack(&none, NULL);
    munmap(e->stack, STACK_SIZE + (size_t)getpagesize());
    e->stack = NULL;
}
static void use_own_stack(sig_thread *e) {
    size_t guard = (size_t)getpagesize();
    if (!e->stack) {
        char *p = mmap(NULL, guard + STACK_SIZE, PROT_READ | PROT_WRITE, MAP_ANON | MAP_PRIVATE, -1, 0);
        if (p == MAP_FAILED) return;
        mprotect(p, guard, PROT_NONE);
        e->stack = p;
    }
    stack_t s = {.ss_sp = (char *)e->stack + guard, .ss_size = STACK_SIZE};
    sigaltstack(&s, NULL);
}
/// The calling thread gets an alternate signal stack if it has none.
void ndk_signal_stack(void) {
    stack_t now;
    if (sigaltstack(NULL, &now) == 0 && !(now.ss_flags & SS_DISABLE)) return;
    sig_thread *e = self();
    if (e) use_own_stack(e);
}
NDK_EXPORT int bionic_sigaltstack(const l_stack *ss, l_stack *old) {
    ndk_signal_stack();
    sig_thread *e = self();
    if (!e) return failing(L_ENOMEM);
    stack_t now;
    sigaltstack(NULL, &now);
    l_stack is = e->app_stack_set ? e->app_stack : (l_stack){now.ss_sp, 0, now.ss_size};
    char here, *at = &here;
    bool on = at >= (char *)now.ss_sp && at < (char *)now.ss_sp + now.ss_size;
    if (on && !(is.flags & L_SS_DISABLE)) is.flags |= L_SS_ONSTACK;
    if (old) *old = is;
    if (!ss) return 0;
    if (on) return failing(L_EPERM);
    if (ss->flags & L_SS_DISABLE) {           // (the crash report still needs one)
        use_own_stack(e);
        e->app_stack = (l_stack){NULL, L_SS_DISABLE, 0};
        e->app_stack_set = true;
        return 0;
    }
    if (ss->size < 5120) return failing(L_ENOMEM);  // MINSIGSTKSZ
    stack_t s = {.ss_sp = ss->sp, .ss_size = ss->size};
    e->app_stack = (l_stack){ss->sp, 0, ss->size};
    e->app_stack_set = ss->size < MINSIGSTKSZ;  // too small for Darwin: handlers run on ours
    if (e->app_stack_set) use_own_stack(e);
    else if (sigaltstack(&s, NULL)) { ndk_fix_errno(); return -1; }
    return 0;
}

// ---- calling the app's handlers --------------------------------------------------------------------------

// Linux's ucontext_t (arm64): the registers, then records: FP/SIMD registers, the fault's syndrome.
typedef struct __attribute__((aligned(16))) {
    uint64_t flags;
    void *link;
    l_stack stack;
    uint64_t mask;
    uint8_t unused[128];
    uint64_t fault_address, regs[31], sp, pc, pstate, pad;
    struct { uint32_t magic, size, fpsr, fpcr; __uint128_t v[32]; } simd;
    struct { uint32_t magic, size; uint64_t esr; } syndrome;
    uint8_t rest[4096 - 528 - 16];
} l_ucontext;
_Static_assert(offsetof(l_ucontext, mask) == 40 && offsetof(l_ucontext, fault_address) == 176, "ucontext_t");
_Static_assert(offsetof(l_ucontext, simd) == 464 && sizeof(l_ucontext) == 4560, "ucontext_t");

// The handler that is running, for crash_report() and longjmp().
typedef struct now_handling { int ds; siginfo_t *info; ucontext_t *uc; uint64_t blocked; struct now_handling *before; } now_handling;

static void call_handler(int s, const l_sigaction *a, int code, uint64_t value, uint64_t addr, int ds, siginfo_t *info,
                         ucontext_t *uc, sig_thread *e) {
    union { int32_t w[32]; uint64_t l[16]; } li = {.w = {s, 0, code}};
    if (code > 0) {                           // a fault: si_addr
        li.l[2] = addr;
    } else if (code == L_SI_TIMER) {          // si_tid, si_overrun, si_value
        li.l[3] = value;
    } else {                                  // si_pid, si_uid; si_value
        li.w[4] = getpid();
        li.w[5] = (int32_t)getuid();
        li.l[3] = value;
    }
    _STRUCT_MCONTEXT *m = uc->uc_mcontext;
    uint64_t blocked = e ? atomic_load(&e->blocked) : 0;
    l_ucontext lu;
    memset(&lu, 0, offsetof(l_ucontext, rest) + 16);
    stack_t alt;
    if (sigaltstack(NULL, &alt) == 0) lu.stack = (l_stack){alt.ss_sp, alt.ss_flags & SS_DISABLE ? L_SS_DISABLE : 0, alt.ss_size};
    lu.mask = from_darwin_set(&uc->uc_sigmask) | blocked;
    lu.fault_address = addr;
    memcpy(lu.regs, m->__ss.__x, 29 * 8);
    lu.regs[29] = m->__ss.__fp;
    lu.regs[30] = m->__ss.__lr;
    lu.sp = m->__ss.__sp;
    lu.pc = m->__ss.__pc;
    lu.pstate = m->__ss.__cpsr;
    lu.simd.magic = 0x46508001;
    lu.simd.size = 528;
    lu.simd.fpsr = m->__ns.__fpsr;
    lu.simd.fpcr = m->__ns.__fpcr;
    memcpy(lu.simd.v, m->__ns.__v, sizeof lu.simd.v);
    lu.syndrome.magic = 0x45535201;
    lu.syndrome.size = 16;
    lu.syndrome.esr = m->__es.__esr;
    const uint64_t mask = lu.mask;

    if (e) atomic_store(&e->blocked, blocked | ((a->mask | (a->flags & L_SA_NODEFER ? 0 : BIT(s))) & CARRIED));
    now_handling now = {ds, info, uc, blocked, pthread_getspecific(g_now_key)};
    pthread_setspecific(g_now_key, &now);
    ((void (*)(int, void *, void *))a->handler)(s, &li, &lu);
    pthread_setspecific(g_now_key, now.before);
    if (e) atomic_fetch_add(&e->handled, 1);

    memcpy(m->__ss.__x, lu.regs, 29 * 8);
    m->__ss.__fp = lu.regs[29];
    m->__ss.__lr = lu.regs[30];
    m->__ss.__sp = lu.sp;
    m->__ss.__pc = lu.pc;
    m->__ss.__cpsr = (m->__ss.__cpsr & 0x0fffffff) | (lu.pstate & 0xf0000000);
    m->__ns.__fpsr = lu.simd.fpsr;
    m->__ns.__fpcr = lu.simd.fpcr;
    memcpy(m->__ns.__v, lu.simd.v, sizeof lu.simd.v);
    if (lu.mask != mask) uc->uc_sigmask = to_darwin_set(lu.mask);
    if (e) atomic_store(&e->blocked, lu.mask & CARRIED);
}

// A handler may leave by longjmp(): what it was called with, and the system call it interrupted, are over then.
static void leave_handlers(void) {
    now_handling *n = pthread_getspecific(g_now_key);
    if (!n) return;
    while (n->before) n = n->before;
    sig_thread *e = known_self();
    if (e) atomic_store(&e->blocked, n->blocked);
    pthread_setspecific(g_now_key, NULL);
    andropkg_tls_syscall_left();
}
NDK_EXPORT void bionic_longjmp(jmp_buf b, int v) { leave_handlers(); longjmp(b, v); }
NDK_EXPORT void bionic__longjmp(jmp_buf b, int v) { leave_handlers(); _longjmp(b, v); }
NDK_EXPORT void bionic_siglongjmp(sigjmp_buf b, int v) { leave_handlers(); siglongjmp(b, v); }

/// How a signal sent from here was sent; false: it came from elsewhere.
static bool was_sent(sig_thread *e, int s, int *code, uint64_t *value) {
    if (!e || !(atomic_fetch_and(&e->sent, ~BIT(s)) & BIT(s))) return false;
    *code = e->info[s].code;
    *value = e->info[s].value;
    return true;
}

static void ordinary_signal(int ds, siginfo_t *info, void *uc) {
    int s = to_linux(ds), code = L_SI_USER, e = errno;
    l_sigaction a = g_actions[s];
    sig_thread *t = known_self();
    uint64_t value = 0;
    was_sent(t, s, &code, &value);
    if (a.handler == NULL || a.handler == L_IGNORE) return;
    if (a.flags & L_SA_RESETHAND) g_actions[s].handler = NULL;  // (Darwin's is reset too)
    call_handler(s, &a, code, value, 0, ds, info, uc, t);
    errno = e;
}

// ---- carried signals ---------------------------------------------------------------------------------------
// Two carriers, since Linux runs a handler on the alternate stack only if it was set with SA_ONSTACK (a garbage
// collector's must run on the thread's own stack, which it is about to scan).

static int carrier_of(int s) { return g_actions[s].flags & L_SA_ONSTACK ? SIGINFO : SIGEMT; }

static void take_carried(sig_thread *e) {     // has the calling thread's own signals delivered to it
    uint64_t can = atomic_load(&e->pending) & ~atomic_load(&e->blocked);
    bool emt = false, info = false;
    for (int s = 1; s <= 64; s++)
        if (in(can, s)) *(carrier_of(s) == SIGEMT ? &emt : &info) = true;
    if (emt) pthread_kill(pthread_self(), SIGEMT);
    if (info) pthread_kill(pthread_self(), SIGINFO);
}

static void carried_signal(int ds, siginfo_t *info, void *context) {
    sig_thread *t = known_self();
    if (!t) return;
    int e = errno;
    for (bool some = true; some;) {
        some = false;
        for (int s = 16; s <= 64; s = s == 16 ? 30 : s == 30 ? 32 : s + 1) {
            if (!in(atomic_load(&t->pending) & ~atomic_load(&t->blocked), s) || carrier_of(s) != ds) continue;
            l_sigaction a = g_actions[s];
            int code = t->info[s].code;
            uint64_t value = t->info[s].value;
            if (!(atomic_fetch_and(&t->pending, ~BIT(s)) & BIT(s)) || a.handler == L_IGNORE) continue;
            if (a.handler == NULL) {
                ndk_log(NDK_LOG_ERROR, "signal %d ends the process: it has no handler", s);
                _exit(128 + s);
            }
            if (a.flags & L_SA_RESETHAND) g_actions[s].handler = NULL;
            sigset_t mask = to_darwin_set(a.mask), before;
            pthread_sigmask(SIG_BLOCK, &mask, &before);
            call_handler(s, &a, code, value, 0, ds, info, context, t);
            pthread_sigmask(SIG_SETMASK, &before, NULL);
            some = true;
        }
    }
    errno = e;
}

static void set_carriers(void) {              // (locked)
    bool restart[2] = {true, true};
    for (int s = 16; s <= 64; s++)
        if (in(CARRIED, s) && (uintptr_t)g_actions[s].handler > 1 && !(g_actions[s].flags & L_SA_RESTART))
            restart[carrier_of(s) == SIGINFO] = false;
    for (int i = 0; i < 2; i++) {
        struct sigaction d = {.sa_sigaction = carried_signal, .sa_flags = SA_SIGINFO | SA_NODEFER};
        if (restart[i]) d.sa_flags |= SA_RESTART;
        if (i == 1) d.sa_flags |= SA_ONSTACK;
        sigaction(i ? SIGINFO : SIGEMT, &d, NULL);
    }
}
__attribute__((constructor)) static void install_carriers(void) { set_carriers(); }

// ---- faults ---------------------------------------------------------------------------------------------------

/// In libart: sets what ART's signal chain calls when a fault is none of ART's own.
extern int andropkg_chain_sigaction(int ds, const struct sigaction *act, struct sigaction *old) __attribute__((weak));

static void platform_action(int ds, siginfo_t *info, void *uc) {
    struct sigaction p = g_platform[ds];
    if (p.sa_flags & SA_SIGINFO) { p.sa_sigaction(ds, info, uc); return; }
    if (p.sa_handler != SIG_DFL && p.sa_handler != SIG_IGN) { p.sa_handler(ds); return; }
    signal(ds, SIG_DFL);
    raise(ds);
}
/// What sigaction() tells was there before (debuggerd's, on Android): handlers pass on what they don't handle.
static void crash_report(int s, void *linfo, void *luc) {
    (void)linfo; (void)luc;
    now_handling *n = pthread_getspecific(g_now_key);
    if (n) platform_action(n->ds, n->info, n->uc);
    else ndk_log(NDK_LOG_ERROR, "signal %d", s);
    _exit(128 + s);
}

/// Darwin says SIGBUS where Linux says SIGSEGV: when the memory is there and the access is not allowed.
static bool is_bus_error(const _STRUCT_MCONTEXT *m) {
    uint32_t class = m->__es.__esr >> 26, status = m->__es.__esr & 0x3f;
    if (class == 0x22 || class == 0x26 || status == 0x21) return true;  // the pc, sp, or the address is not aligned
    vm_address_t at = m->__es.__far;
    vm_size_t size;
    vm_region_basic_info_data_64_t info;
    mach_msg_type_number_t n = VM_REGION_BASIC_INFO_COUNT_64;
    mach_port_t object = MACH_PORT_NULL;
    if (vm_region_64(mach_task_self(), &at, &size, VM_REGION_BASIC_INFO_64, (vm_region_info_t)&info, &n, &object) ||
        at > m->__es.__far) return false;
    bool write = class != 0x20 && class != 0x21 && (m->__es.__esr & 0x40);
    vm_prot_t need = class == 0x20 || class == 0x21 ? VM_PROT_EXECUTE : write ? VM_PROT_WRITE : VM_PROT_READ;
    return (info.protection & need) != 0;     // allowed and failed: behind the end of a mapped file
}

static void fault(int ds, siginfo_t *info, void *context) {
    ucontext_t *uc = context;
    int s = to_linux(ds), code = 1, e = errno;
    uint64_t value = 0, addr = uc->uc_mcontext->__ss.__pc;
    sig_thread *t = known_self();
    bool sent = was_sent(t, s, &code, &value);
    if (ds == SIGABRT && !sent) {             // (abort())
        sent = true;
        code = L_SI_TKILL;
    } else if (!sent && ds == SIGFPE) {       // FLTDIV OVF UND RES INV SUB, INTDIV OVF
        static const int kCode[] = {0, 3, 4, 5, 6, 7, 8, 1, 2};
        code = info->si_code > 0 && info->si_code < 9 ? kCode[info->si_code] : 1;
    } else if (!sent && (ds == SIGSEGV || ds == SIGBUS)) {
        addr = uc->uc_mcontext->__es.__far;
        if (ds == SIGBUS && is_bus_error(uc->uc_mcontext)) code = (uc->uc_mcontext->__es.__esr & 0x3f) == 0x21 ? 1 : 2;
        else if (ds == SIGBUS) s = 11, code = 2;  // SEGV_ACCERR; otherwise SEGV_MAPERR
    }
    l_sigaction a = g_actions[s];
    if (a.handler == L_IGNORE && sent) return;
    if (a.handler == NULL || a.handler == L_IGNORE || a.handler == (void *)crash_report) {
        platform_action(ds, info, uc);
        return;
    }
    if (a.flags & L_SA_RESETHAND) g_actions[s].handler = NULL;
    call_handler(s, &a, code, value, addr, ds, info, uc, t);
    errno = e;
}

static void set_fault_handler(int s) {        // (locked)
    int (*set)(int, const struct sigaction *, struct sigaction *) = andropkg_chain_sigaction ? andropkg_chain_sigaction : sigaction;
    const int ds[2] = {kDarwin[s], s == 11 ? SIGBUS : 0};
    for (int i = 0; i < 2 && ds[i]; i++) {
        struct sigaction d = {.sa_sigaction = fault, .sa_flags = SA_SIGINFO | SA_ONSTACK}, was;
        d.sa_mask = to_darwin_set(g_actions[s].mask);
        if (g_actions[s].flags & L_SA_NODEFER) d.sa_flags |= SA_NODEFER;
        if (g_actions[s].flags & L_SA_RESTART) d.sa_flags |= SA_RESTART;
        if (set(ds[i], &d, &was) == 0 && was.sa_sigaction != fault) g_platform[ds[i]] = was;
    }
}

// ---- sigaction -------------------------------------------------------------------------------------------------

NDK_EXPORT int bionic_sigaction(int s, const l_sigaction *act, l_sigaction *old) {
    if (!valid(s) || (act && (s == 9 || s == 19))) return failing(L_EINVAL);
    static int trace = -1;
    if (trace < 0) trace = getenv("ANDROPKG_LOG_SIGNALS") != NULL;
    if (trace && act) ndk_log(NDK_LOG_INFO, "signal %d: handler %p, flags %#x, mask %#llx", s, act->handler, act->flags, (unsigned long long)act->mask);
    sigset_t m = lock();
    l_sigaction was = g_actions[s];
    if (in(CRASHES & ~g_set, s)) was = (l_sigaction){L_SA_SIGINFO | L_SA_ONSTACK | L_SA_RESTART, (void *)crash_report, 0, NULL};
    if (act) {
        g_actions[s] = *act;
        g_set |= BIT(s);
        if (in(CARRIED, s)) {
            set_carriers();
        } else if (in(CRASHES, s)) {
            set_fault_handler(s);
        } else if (s != 13) {                 // SIGPIPE is blocked in apps on Android, and ignored in iOS's
            struct sigaction d = {0};
            if (act->handler == NULL || act->handler == L_IGNORE) {
                d.sa_handler = act->handler == NULL ? SIG_DFL : SIG_IGN;
            } else {
                d.sa_sigaction = ordinary_signal;
                d.sa_flags = SA_SIGINFO;
            }
            if (act->flags & L_SA_ONSTACK) d.sa_flags |= SA_ONSTACK;
            if (act->flags & L_SA_RESTART) d.sa_flags |= SA_RESTART;
            if (act->flags & L_SA_NODEFER) d.sa_flags |= SA_NODEFER;
            if (act->flags & L_SA_RESETHAND) d.sa_flags |= SA_RESETHAND;
            if (act->flags & L_SA_NOCLDSTOP) d.sa_flags |= SA_NOCLDSTOP;
            if (act->flags & L_SA_NOCLDWAIT) d.sa_flags |= SA_NOCLDWAIT;
            d.sa_mask = to_darwin_set(act->mask);
            sigaction(kDarwin[s], &d, NULL);
        }
    }
    unlock(m);
    if (old) *old = was;
    return 0;
}
NDK_EXPORT int bionic_sigaction64(int s, const l_sigaction *act, l_sigaction *old) { return bionic_sigaction(s, act, old); }

/// The system call: the kernel's struct sigaction has another order than bionic's.
typedef struct { void *handler; uint64_t flags; void *restorer; uint64_t mask; } k_sigaction;
long ndk_rt_sigaction(int s, const k_sigaction *act, k_sigaction *old) {
    l_sigaction a, o;
    if (act) a = (l_sigaction){(int)act->flags, act->handler, act->mask, act->restorer};
    if (bionic_sigaction(s, act ? &a : NULL, old ? &o : NULL)) return -1;
    if (old) *old = (k_sigaction){o.handler, (uint32_t)o.flags, o.restorer, o.mask};
    return 0;
}

NDK_EXPORT void *bionic_signal(int s, void *handler) {
    l_sigaction a = {L_SA_RESTART, handler, 0, NULL}, old;
    return bionic_sigaction(s, &a, &old) == 0 ? old.handler : (void *)-1;  // SIG_ERR
}
NDK_EXPORT void *bionic_bsd_signal(int s, void *handler) { return bionic_signal(s, handler); }
NDK_EXPORT int bionic_sigignore(int s) { return bionic_signal(s, L_IGNORE) == (void *)-1 ? -1 : 0; }
NDK_EXPORT int bionic_siginterrupt(int s, int flag) {
    l_sigaction a;
    if (bionic_sigaction(s, NULL, &a)) return -1;
    a.flags = flag ? a.flags & ~L_SA_RESTART : a.flags | L_SA_RESTART;
    return bionic_sigaction(s, &a, NULL);
}

// ---- signal sets (sigset64_t is sigset_t on LP64) --------------------------------------------------------------

NDK_EXPORT int bionic_sigemptyset(uint64_t *set) { *set = 0; return 0; }
NDK_EXPORT int bionic_sigfillset(uint64_t *set) { *set = ~0ULL; return 0; }
NDK_EXPORT int bionic_sigaddset(uint64_t *set, int s) { if (!valid(s)) return failing(L_EINVAL); *set |= BIT(s); return 0; }
NDK_EXPORT int bionic_sigdelset(uint64_t *set, int s) { if (!valid(s)) return failing(L_EINVAL); *set &= ~BIT(s); return 0; }
NDK_EXPORT int bionic_sigismember(const uint64_t *set, int s) { return valid(s) ? in(*set, s) : failing(L_EINVAL); }
NDK_EXPORT int bionic_sigemptyset64(uint64_t *set) { *set = 0; return 0; }
NDK_EXPORT int bionic_sigfillset64(uint64_t *set) { *set = ~0ULL; return 0; }
NDK_EXPORT int bionic_sigaddset64(uint64_t *set, int s) { return bionic_sigaddset(set, s); }
NDK_EXPORT int bionic_sigdelset64(uint64_t *set, int s) { return bionic_sigdelset(set, s); }
NDK_EXPORT int bionic_sigismember64(const uint64_t *set, int s) { return bionic_sigismember(set, s); }

// ---- blocking ----------------------------------------------------------------------------------------------------

/// The carried signals the calling thread blocks; a thread starts with those of the one that made it.
uint64_t ndk_blocked_signals(void) { sig_thread *e = known_self(); return e ? atomic_load(&e->blocked) : 0; }
void ndk_block_signals(uint64_t set) {
    sig_thread *e = set || known_self() ? self() : NULL;
    if (!e) return;
    atomic_store(&e->blocked, set);
    uint64_t now = atomic_load(&g_pending) & ~set;
    for (int s = 16; now && s <= 64; s++)     // those that waited for a thread to unblock them
        if (in(now, s) && in(atomic_fetch_and(&g_pending, ~BIT(s)), s)) {
            e->info[s].code = L_SI_USER;
            atomic_fetch_or(&e->pending, BIT(s));
        }
    take_carried(e);
}
NDK_EXPORT int bionic_pthread_sigmask(int how, const uint64_t *set, uint64_t *old) {
    if (set && (how < 0 || how > 2)) return L_EINVAL;
    sigset_t d, o;
    uint64_t carried = ndk_blocked_signals();
    if (set) d = to_darwin_set(*set);
    int r = pthread_sigmask(how == 0 ? SIG_BLOCK : how == 1 ? SIG_UNBLOCK : SIG_SETMASK, set ? &d : NULL, &o);
    if (r) return ndk_errno_to_linux(r);
    if (set) {
        uint64_t c = *set & CARRIED, now = how == 0 ? carried | c : how == 1 ? carried & ~c : c;
        if (now != carried) ndk_block_signals(now);
    }
    if (old) *old = from_darwin_set(&o) | carried;
    return 0;
}
NDK_EXPORT int bionic_sigprocmask(int how, const uint64_t *set, uint64_t *old) {
    int r = bionic_pthread_sigmask(how, set, old);
    return r ? failing(r) : 0;
}
NDK_EXPORT int bionic_sigpending(uint64_t *set) {
    sigset_t d;
    sig_thread *e = known_self();
    sigpending(&d);
    *set = from_darwin_set(&d) | atomic_load(&g_pending) | (e ? atomic_load(&e->pending) : 0);
    return 0;
}
NDK_EXPORT int bionic_sigprocmask64(int how, const uint64_t *set, uint64_t *old) { return bionic_sigprocmask(how, set, old); }
NDK_EXPORT int bionic_pthread_sigmask64(int how, const uint64_t *set, uint64_t *old) { return bionic_pthread_sigmask(how, set, old); }
NDK_EXPORT int bionic_sigpending64(uint64_t *set) { return bionic_sigpending(set); }
NDK_EXPORT int bionic_sigblock(int mask) { uint64_t s = (unsigned)mask, o; bionic_sigprocmask(0, &s, &o); return (int)o; }
NDK_EXPORT int bionic_sigsetmask(int mask) { uint64_t s = (unsigned)mask, o; bionic_sigprocmask(2, &s, &o); return (int)o; }
static int hold(int how, int s) { uint64_t set = 0; return bionic_sigaddset(&set, s) ? -1 : bionic_sigprocmask(how, &set, NULL); }
NDK_EXPORT int bionic_sighold(int s) { return hold(0, s); }
NDK_EXPORT int bionic_sigrelse(int s) { return hold(1, s); }

// ---- waiting -----------------------------------------------------------------------------------------------------

NDK_EXPORT int bionic_sigsuspend(const uint64_t *set) {
    sig_thread *e = self();
    if (!e) return failing(L_ENOMEM);
    sigset_t d = to_darwin_set(*set), all, old;
    sigfillset(&all);
    pthread_sigmask(SIG_SETMASK, &all, &old);  // nothing gets in between here and the wait
    const uint64_t blocked = atomic_load(&e->blocked);
    const uint32_t handled = atomic_load(&e->handled);
    ndk_block_signals(*set & CARRIED);
    do sigsuspend(&d); while (atomic_load(&e->handled) == handled);  // (only the app's handlers end the wait)
    atomic_store(&e->blocked, blocked);
    pthread_sigmask(SIG_SETMASK, &old, NULL);
    return failing(L_EINTR);
}
NDK_EXPORT int bionic_sigsuspend64(const uint64_t *set) { return bionic_sigsuspend(set); }
NDK_EXPORT int bionic_pause(void) { uint64_t set; bionic_sigprocmask(2, NULL, &set); return bionic_sigsuspend(&set); }
NDK_EXPORT int bionic_sigpause(int s) { uint64_t set; bionic_sigprocmask(2, NULL, &set); bionic_sigdelset(&set, s); return bionic_sigsuspend(&set); }

/// Waits for one of `set`, at most `ns` (below 0: as long as it takes): the signal, or -1 (errno).
static int wait_for(uint64_t set, int64_t ns, int32_t *info) {
    sigset_t d = to_darwin_set(set), carriers, old;
    const uint64_t carried = set & CARRIED;
    sig_thread *e = self();
    sigemptyset(&carriers);
    if (carried && e) {
        sigaddset(&carriers, SIGEMT);         // held back: they are to end this wait, not to run a handler
        sigaddset(&carriers, SIGINFO);
        sigaddset(&d, SIGEMT);
        sigaddset(&d, SIGINFO);
        atomic_store(&e->waiting, carried);
    }
    pthread_sigmask(SIG_BLOCK, &carriers, &old);
    int s = 0, code = L_SI_USER, error = 0;
    uint64_t value = 0;
    while (s == 0 && error == 0) {
        for (int c = 16; e && s == 0 && c <= 64; c++) {
            if (!in(carried, c)) continue;
            if (in(atomic_fetch_and(&e->pending, ~BIT(c)), c)) s = c, code = e->info[c].code, value = e->info[c].value;
            else if (in(atomic_fetch_and(&g_pending, ~BIT(c)), c)) s = c;
        }
        if (s) break;
        bool some = ns < 0;
        if (ns >= 0) {                        // (Darwin's sigwait() has no timeout)
            sigset_t have;
            sigpending(&have);
            for (int i = 1; i < NSIG && !some; i++) some = sigismember(&d, i) && sigismember(&have, i);
        }
        if (some) {
            int ds;
            error = ndk_errno_to_linux(sigwait(&d, &ds));
            if (!error && ds != SIGEMT && ds != SIGINFO) {
                s = to_linux(ds);
                was_sent(e, s, &code, &value);
            }
        } else if (ns == 0) {
            error = L_EAGAIN;
        } else {
            useconds_t us = ns < 5000000 ? (useconds_t)(ns / 1000) + 1 : 5000;
            usleep(us);
            ns = ns > us * 1000LL ? ns - us * 1000LL : 0;
        }
    }
    if (e) atomic_store(&e->waiting, 0);
    pthread_sigmask(SIG_SETMASK, &old, NULL);
    if (!s) return failing(error);
    if (info) {
        memset(info, 0, 128);
        info[0] = s;
        info[2] = code;
        info[4] = getpid();
        info[5] = (int32_t)getuid();
        memcpy(info + 6, &value, 8);
    }
    return s;
}
NDK_EXPORT int bionic_sigwait(const uint64_t *set, int *s) {
    int e = errno, r = wait_for(*set, -1, NULL);
    if (r < 0) { r = errno; errno = e; return r; }
    *s = r;
    return 0;
}
NDK_EXPORT int bionic_sigwait64(const uint64_t *set, int *s) { return bionic_sigwait(set, s); }
NDK_EXPORT int bionic_sigtimedwait(const uint64_t *set, int *info, const struct timespec *t) {
    return wait_for(*set, t ? t->tv_sec * 1000000000LL + t->tv_nsec : -1, info);
}
NDK_EXPORT int bionic_sigtimedwait64(const uint64_t *set, int *info, const struct timespec *t) { return bionic_sigtimedwait(set, info, t); }
NDK_EXPORT int bionic_sigwaitinfo(const uint64_t *set, int *info) { return wait_for(*set, -1, info); }
NDK_EXPORT int bionic_sigwaitinfo64(const uint64_t *set, int *info) { return wait_for(*set, -1, info); }

// ---- sending -----------------------------------------------------------------------------------------------------

static int send_to(pthread_t t, int s, int code, uint64_t value) {  // (locked) 0 or a Linux error number
    if (s == 0) return ndk_errno_to_linux(pthread_kill(t, 0));
    sig_thread *e = entry_of(t);
    if (!e) return pthread_kill(t, 0) ? L_ESRCH : L_EAGAIN;
    e->info[s].code = code;
    e->info[s].value = value;
    if (!in(CARRIED, s)) {
        atomic_fetch_or(&e->sent, BIT(s));
        int r = pthread_kill(t, kDarwin[s]);
        if (r) atomic_fetch_and(&e->sent, ~BIT(s));
        return ndk_errno_to_linux(r);
    }
    const bool blocked = in(atomic_load(&e->blocked), s), waits = in(atomic_load(&e->waiting), s);
    if (g_actions[s].handler == L_IGNORE && !blocked && !waits) return 0;
    atomic_fetch_or(&e->pending, BIT(s));
    int r = blocked && !waits ? pthread_kill(t, 0) : pthread_kill(t, carrier_of(s));
    if (r) atomic_fetch_and(&e->pending, ~BIT(s));
    return ndk_errno_to_linux(r);
}
static int send_to_process(int s, int code, uint64_t value) {  // (locked)
    if (in(CRASHES, s)) return send_to(pthread_self(), s, code, value);
    if (!in(CARRIED, s)) return kill(getpid(), kDarwin[s]) ? ndk_errno_to_linux(errno) : 0;
    // A thread that waits for it, the main thread, or any that lets it through.
    const int n = atomic_load(&g_used);
    for (int i = 0; i < n; i++)
        if (atomic_load(&g_threads[i].id) && in(atomic_load(&g_threads[i].waiting), s)) return send_to(g_threads[i].thread, s, code, value);
    pthread_t main = thread_with(0);
    sig_thread *e = main ? find(id_of(main)) : NULL;
    if (main && (!e || !in(atomic_load(&e->blocked), s))) return send_to(main, s, code, value);
    for (int i = 0; i < n; i++)
        if (atomic_load(&g_threads[i].id) && !in(atomic_load(&g_threads[i].blocked), s)) return send_to(g_threads[i].thread, s, code, value);
    atomic_fetch_or(&g_pending, BIT(s));
    return 0;
}

/// Sends a signal to thread `tid` (0: to the process) with si_code and si_value: 0 or a Linux error number.
int ndk_send_signal(int tid, int s, int code, uint64_t value) {
    if (s < 0 || s > 64) return L_EINVAL;
    sigset_t m = lock();
    pthread_t t = tid ? thread_with(tid) : NULL;
    int r = tid ? (t ? send_to(t, s, code, value) : L_ESRCH) : s ? send_to_process(s, code, value) : 0;
    unlock(m);
    return r;
}
static int result(int e) { return e ? failing(e) : 0; }

NDK_EXPORT int bionic_kill(int pid, int s) {
    if (pid != getpid() && pid != 0) return failing(pid > 0 ? L_ESRCH : L_EPERM);  // there are no other processes
    return result(ndk_send_signal(0, s, L_SI_USER, 0));
}
NDK_EXPORT int bionic_killpg(int group, int s) { return bionic_kill(group == getpid() ? 0 : group, s); }
NDK_EXPORT int bionic_tgkill(int pid, int tid, int s) {
    if (pid <= 0 || tid <= 0) return failing(L_EINVAL);
    return pid == getpid() ? result(ndk_send_signal(tid, s, L_SI_TKILL, 0)) : failing(L_ESRCH);
}
long ndk_tkill(int tid, int s) { return bionic_tgkill(getpid(), tid, s); }
NDK_EXPORT int bionic_raise(int s) { return result(ndk_send_signal(bionic_gettid(), s, L_SI_TKILL, 0)); }
NDK_EXPORT int bionic_sigqueue(int pid, int s, uint64_t value) {
    return pid == getpid() ? result(ndk_send_signal(0, s, L_SI_QUEUE, value)) : failing(L_ESRCH);
}
static int send_thread(pthread_t t, int s, int code, uint64_t value) {
    if (s < 0 || s > 64) return L_EINVAL;
    sigset_t m = lock();
    int r = send_to(t, s, code, value);
    unlock(m);
    return r;
}
NDK_EXPORT int bionic_pthread_kill(pthread_t t, int s) { return send_thread(t, s, L_SI_TKILL, 0); }
NDK_EXPORT int bionic_pthread_sigqueue(pthread_t t, int s, uint64_t value) { return send_thread(t, s, L_SI_QUEUE, value); }
