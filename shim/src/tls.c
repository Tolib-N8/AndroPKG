#include "andropkg/tls.h"

#include <limits.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

typedef struct {
    void *caller_sp;      // TP-48: a system call is under way: the stack it came from (svc_entry.S)
    void *syscall_stack;  // TP-40: the top of the stack it runs on
    void *unused;
    void *neg[3];    // slots -3..-1
    void *slots[8];  // slots 0..7; the thread pointer is &slots[0]
    int rounds;      // of destructors, when the thread ends
} bionic_tcb;
_Static_assert(offsetof(bionic_tcb, slots) == 48, "svc_entry.S");

static pthread_key_t g_key;
static pthread_once_t g_once = PTHREAD_ONCE_INIT;
static uintptr_t g_guard;
uint64_t andropkg_tsd_offset;  // of the TP in Darwin's TSD array (svc_entry.S)

enum { SYSCALL_STACK = 256 * 1024 };  // (memory only where it is touched)

static bionic_tcb *tcb_of(void **tp) { return tp ? (bionic_tcb *)((char *)tp - offsetof(bionic_tcb, slots)) : NULL; }
static void blocks_free(void *blocks);
static void tcb_free(void *tp) {
    bionic_tcb *tcb = tcb_of(tp);
    if (++tcb->rounds < PTHREAD_DESTRUCTOR_ITERATIONS) {  // last, as in bionic: other destructors use it
        pthread_setspecific(g_key, tp);
        return;
    }
    blocks_free(tcb->slots[BIONIC_TLS_SLOT_DTV]);
    size_t guard = (size_t)getpagesize();
    if (tcb->syscall_stack) munmap((char *)tcb->syscall_stack - SYSCALL_STACK - guard, SYSCALL_STACK + guard);
    free(tcb);
}

static void tls_init(void) {
    if (pthread_key_create(&g_key, tcb_free) != 0) abort();
    andropkg_tsd_offset = (uint64_t)g_key * sizeof(void *);
    arc4random_buf(&g_guard, sizeof g_guard);
}

uint64_t andropkg_tls_tsd_offset(void) {
    pthread_once(&g_once, tls_init);
    return (uint64_t)g_key * sizeof(void *);
}

uintptr_t andropkg_tls_stack_guard(void) {
    pthread_once(&g_once, tls_init);
    return g_guard;
}

void **andropkg_tls_current(void) {
    pthread_once(&g_once, tls_init);
    return pthread_getspecific(g_key);
}

void **andropkg_tls_attach_thread(void) {
    void **tp = andropkg_tls_current();
    if (tp) return tp;
    bionic_tcb *tcb = calloc(1, sizeof *tcb);
    if (!tcb) abort();
    uint64_t tid = 0;
    pthread_threadid_np(NULL, &tid);
    tcb->slots[BIONIC_TLS_SLOT_THREAD_ID] = (void *)(uintptr_t)(tid & 0x7fffffff);
    tcb->slots[BIONIC_TLS_SLOT_STACK_GUARD] = (void *)g_guard;
    const size_t guard = (size_t)getpagesize();
    char *stack = mmap(NULL, guard + SYSCALL_STACK, PROT_READ | PROT_WRITE, MAP_ANON | MAP_PRIVATE, -1, 0);
    if (stack != MAP_FAILED) {
        mprotect(stack, guard, PROT_NONE);
        tcb->syscall_stack = stack + guard + SYSCALL_STACK;
    }
    tp = tcb->slots;
    pthread_setspecific(g_key, tp);
    return tp;
}

void andropkg_tls_syscall_left(void) {
    bionic_tcb *tcb = tcb_of(andropkg_tls_current());
    if (tcb) tcb->caller_sp = NULL;
}

// ---- thread-local variables of ELF images -------------------------------------------------------------
//
// Libraries built for Android 10 (API 29) and later ask for them through descriptors, which lead to
// andropkg_tlsdesc in svc_entry.S. (Older ones keep theirs under a pthread key: "emulated TLS".) A thread gets
// an image's block when it first uses one of its variables.

typedef struct { const void *start; size_t filled, size, align; } tls_image;
enum { MAX_IMAGES = 1024 };
static tls_image g_images[MAX_IMAGES];  // from 1
static atomic_uint_least64_t g_nimages;
typedef struct { uint64_t n; void *block[]; } tls_blocks;  // block[0]: of image 1

uint64_t andropkg_tls_add_image(const void *start, size_t filled, size_t size, size_t align) {
    uint64_t i = atomic_fetch_add(&g_nimages, 1) + 1;
    if (i >= MAX_IMAGES) return 0;
    g_images[i] = (tls_image){start, filled, size, align < 16 ? 16 : align};
    return i;
}

static void blocks_free(void *p) {
    tls_blocks *b = p;
    for (uint64_t i = 0; b && i < b->n; i++) free(b->block[i]);
    free(b);
}

void *andropkg_tls_address(uint64_t image, uint64_t offset) {
    if (image == 0 || image >= MAX_IMAGES) return (void *)offset;  // a weak variable that is nowhere: NULL
    void **tp = andropkg_tls_attach_thread();
    tls_blocks *b = tp[BIONIC_TLS_SLOT_DTV];
    if (!b || image > b->n || !b->block[image - 1]) {
        sigset_t all, old;
        sigfillset(&all);
        pthread_sigmask(SIG_SETMASK, &all, &old);  // (a handler may look for the same one)
        b = tp[BIONIC_TLS_SLOT_DTV];
        if (!b || image > b->n) {
            uint64_t n = atomic_load(&g_nimages);
            tls_blocks *more = calloc(1, sizeof *more + n * sizeof(void *));
            if (!more) abort();
            if (b) memcpy(more->block, b->block, b->n * sizeof(void *));
            more->n = n;
            tp[BIONIC_TLS_SLOT_DTV] = more;
            free(b);
            b = more;
        }
        if (!b->block[image - 1]) {
            const tls_image *i = &g_images[image];
            void *p = NULL;
            if (posix_memalign(&p, i->align, i->size ? i->size : 1)) abort();
            memcpy(p, i->start, i->filled);
            memset((char *)p + i->filled, 0, i->size - i->filled);
            b->block[image - 1] = p;
        }
        pthread_sigmask(SIG_SETMASK, &old, NULL);
    }
    return (char *)b->block[image - 1] + offset;
}
/// For andropkg_tlsdesc.
uint64_t andropkg_tls_offset(uint64_t variable) {
    void *at = andropkg_tls_address(variable >> 48, variable & ((1ULL << 48) - 1));
    return (uint64_t)at - (uint64_t)andropkg_tls_attach_thread();
}

bool andropkg_tls_selfcheck(char *detail, size_t len) {
    void **tp = andropkg_tls_attach_thread();
    uintptr_t tsd;
    __asm__ volatile("mrs %0, tpidrro_el0" : "=r"(tsd));
    void **via_tsd = ((void ***)(tsd & ~(uintptr_t)7))[andropkg_tls_tsd_offset() / sizeof(void *)];
    snprintf(detail, len, "key=%lu tsd_base=%#lx tp=%p tsd[key]=%p", (unsigned long)g_key,
             (unsigned long)tsd, (void *)tp, (void *)via_tsd);
    return via_tsd == tp;
}
