// The corners of libc, liblog and zlib that few libraries need (ndk-libs/libc_more.c and others).
#define _GNU_SOURCE 1
#include <android/api-level.h>
#include <android/fdsan.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <arpa/nameser.h>
#include <errno.h>
#include <fcntl.h>
#include <fenv.h>
#include <fnmatch.h>
#include <ftw.h>
#include <getopt.h>
#include <glob.h>
#include <iconv.h>
#include <ifaddrs.h>
#include <jni.h>
#include <math.h>
#include <net/if.h>
#include <netdb.h>
#include <poll.h>
#include <regex.h>
#include <resolv.h>
#include <search.h>
#include <setjmp.h>
#include <signal.h>
#include <spawn.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysinfo.h>
#include <sys/system_properties.h>
#include <sys/timerfd.h>
#include <sys/epoll.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <threads.h>
#include <termios.h>
#include <time.h>
#include <uchar.h>
#include <unistd.h>
#include <wchar.h>

int android_get_application_target_sdk_version();

static char g_out[4096];
#define SAY(...) snprintf(g_out + strlen(g_out), sizeof g_out - strlen(g_out), __VA_ARGS__)
#define BEGIN g_out[0] = 0
#define END return (*env)->NewStringUTF(env, g_out)
#define NATIVE(name, ...) JNIEXPORT jstring JNICALL Java_dev_andropkg_test_natives_MainActivity_##name(JNIEnv* env, jclass c, ##__VA_ARGS__)

static double ms_now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1e3 + t.tv_nsec / 1e6; }

static _Atomic int g_ticks, g_value;
static void on_tick(union sigval v) { g_ticks++; g_value = v.sival_int; }
static _Atomic int g_alarms;
static void on_alarm(int s) { g_alarms++; }
NATIVE(timers) {
    BEGIN;
    struct sigevent e = {.sigev_notify = SIGEV_THREAD, .sigev_notify_function = on_tick, .sigev_value.sival_int = 7};
    timer_t t;
    int made = timer_create(CLOCK_MONOTONIC, &e, &t);
    struct itimerspec s = {{0, 20000000}, {0, 50000000}}, now;
    timer_settime(t, 0, &s, NULL);
    timer_gettime(t, &now);
    usleep(300000);
    int ticks = g_ticks;
    int gone = timer_delete(t);
    usleep(60000);
    int after = g_ticks;
    usleep(60000);
    SAY("posix=%d,%d ticks ok=%d value=%d left ok=%d stopped=%d", made, gone, ticks >= 9 && ticks <= 14, g_value,
        now.it_value.tv_nsec > 30000000 && now.it_interval.tv_nsec == 20000000, g_ticks == after);

    int fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC), ep = epoll_create1(0);
    uint64_t n = 0;
    ssize_t none = read(fd, &n, 8);
    int why = errno;
    struct epoll_event ev = {.events = EPOLLIN, .data.fd = fd}, got = {0};
    epoll_ctl(ep, EPOLL_CTL_ADD, fd, &ev);
    s = (struct itimerspec){{0, 0}, {0, 40000000}};
    double t0 = ms_now();
    timerfd_settime(fd, 0, &s, NULL);
    int woken = epoll_wait(ep, &got, 1, 2000);
    double took = ms_now() - t0;
    ssize_t r = read(fd, &n, 8);
    SAY(" | timerfd none=%zd,%d woken=%d after ok=%d read=%zd,%llu", none, why == EAGAIN, woken, took > 35 && took < 200, r, (unsigned long long)n);
    s = (struct itimerspec){{0, 10000000}, {0, 10000000}};
    timerfd_settime(fd, 0, &s, NULL);
    usleep(105000);
    read(fd, &n, 8);
    SAY(" several=%d", n >= 8 && n <= 13);
    close(fd);
    close(ep);

    struct sigaction sa = {.sa_handler = on_alarm}, was;
    sigaction(SIGALRM, &sa, &was);
    struct itimerval iv = {{0, 0}, {0, 30000}}, left;
    int set = setitimer(ITIMER_REAL, &iv, NULL);
    getitimer(ITIMER_REAL, &left);
    for (int i = 0; i < 50 && !g_alarms; i++) usleep(10000);
    sigaction(SIGALRM, &was, NULL);
    SAY(" | itimer=%d alarms=%d left=%d %s", set, g_alarms, left.it_value.tv_usec > 0 && left.it_value.tv_usec <= 30000, strsignal(SIGALRM));
    END;
}

static mtx_t g_mtx;
static cnd_t g_cnd;
static tss_t g_tss;
static once_flag g_once = ONCE_FLAG_INIT;
static int g_count, g_onces;
static _Atomic int g_dtors;
static void dtor(void* p) { g_dtors += p != NULL; }
static void once(void) { g_onces++; }
static int worker(void* arg) {
    call_once(&g_once, once);
    tss_set(g_tss, arg);
    for (int i = 0; i < 1000; i++) { mtx_lock(&g_mtx); g_count++; mtx_unlock(&g_mtx); }
    mtx_lock(&g_mtx);
    cnd_signal(&g_cnd);
    mtx_unlock(&g_mtx);
    if (tss_get(g_tss) != arg) return -1;
    thrd_exit((int)(long)arg);
}
NATIVE(threads) {
    BEGIN;
    mtx_init(&g_mtx, mtx_plain | mtx_recursive);
    cnd_init(&g_cnd);
    tss_create(&g_tss, dtor);
    thrd_t t[4];
    int sum = 0, r;
    mtx_lock(&g_mtx);
    for (long i = 0; i < 4; i++) thrd_create(&t[i], worker, (void*)(i + 1));
    while (g_count < 4000) cnd_wait(&g_cnd, &g_mtx);
    int again = mtx_trylock(&g_mtx);
    mtx_unlock(&g_mtx);
    mtx_unlock(&g_mtx);
    for (int i = 0; i < 4; i++) { thrd_join(t[i], &r); sum += r; }
    struct timespec until;
    timespec_get(&until, TIME_UTC);
    until.tv_nsec += 20000000;
    if (until.tv_nsec > 999999999) until.tv_nsec -= 1000000000, until.tv_sec++;
    mtx_lock(&g_mtx);
    int late = cnd_timedwait(&g_cnd, &g_mtx, &until);
    mtx_unlock(&g_mtx);
    SAY("count=%d results=%d once=%d dtors=%d recursive=%d timed out=%d", g_count, sum, g_onces, g_dtors, again == thrd_success, late == thrd_timedout);
    END;
}

static char g_seen[256];
static int on_file(const char* path, const struct stat* st, int type, struct FTW* f) {
    snprintf(g_seen + strlen(g_seen), sizeof g_seen - strlen(g_seen), " %s:%d@%d", path + f->base, type, f->level);
    return 0;
}
static void options(int argc, char** argv, const char* opts, const struct option* lo) {
    optind = 1;
    optreset = 1;
    opterr = 0;
    int o, index = -1;
    while ((o = getopt_long(argc, argv, opts, lo, &index)) != -1) {
        if (o == 0) SAY(" flag");
        else if (o > 255) SAY(" long%d", o);
        else SAY(" %c", o);
        if (optarg) SAY("=%s", optarg);
    }
    SAY(" rest");
    for (int i = optind; i < argc; i++) SAY(",%s", argv[i]);
}
NATIVE(texts, jstring jdir) {
    BEGIN;
    static int verbose;
    static const struct option lo[] = {{"verbose", no_argument, &verbose, 1}, {"output", required_argument, NULL, 'o'},
                                       {"level", optional_argument, NULL, 300}, {0}};
    char* a[] = {"x", "file1", "-ab", "--output", "out.txt", "file2", "-ovalue", "--verb", "--level=3", "-z", "--", "-n", NULL};
    options(12, a, "abo:", lo);
    SAY(" verbose=%d", verbose);
    char* b[] = {"x", "-a", "stop", "-b", NULL};
    optind = 1; optreset = 1;
    int first = getopt(4, b, "ab"), second = getopt(4, b, "ab");
    SAY(" | getopt %c %d at %d", first, second, optind);

    const char* dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    char p[512], pattern[600];
    static const char* const names[] = {"g/a1.txt", "g/a2.txt", "g/b.txt", "g/.hidden.txt", "g/sub/c.txt"};
    snprintf(p, sizeof p, "%s/g", dir); mkdir(p, 0700);
    snprintf(p, sizeof p, "%s/g/sub", dir); mkdir(p, 0700);
    for (int i = 0; i < 5; i++) { snprintf(p, sizeof p, "%s/%s", dir, names[i]); close(open(p, O_CREAT | O_WRONLY, 0600)); }
    static const char* const patterns[] = {"g/a?.txt", "g/{b,a[2]}.txt", "*/sub/*", "g/s*", "none*"};
    SAY(" | glob");
    for (int i = 0; i < 5; i++) {
        glob_t g;
        snprintf(pattern, sizeof pattern, "%s/%s", dir, patterns[i]);
        int r = glob(pattern, GLOB_BRACE | GLOB_MARK, NULL, &g);
        SAY(" [%d", r);
        for (size_t k = 0; r == 0 && k < g.gl_pathc; k++) SAY(" %s", g.gl_pathv[k] + strlen(dir) + 1);
        SAY("]");
        if (r == 0) globfree(&g);
    }
    snprintf(p, sizeof p, "%s/g/sub", dir);
    int walked = nftw(p, on_file, 8, FTW_DEPTH | FTW_PHYS);
    SAY(" | nftw %d%s", walked, g_seen);
    struct statx sx;
    int st = statx(AT_FDCWD, p, 0, STATX_BASIC_STATS, &sx);
    SAY(" | statx %d dir=%d time=%d", st, S_ISDIR(sx.stx_mode), sx.stx_mtime.tv_sec > 1700000000);
    (*env)->ReleaseStringUTFChars(env, jdir, dir);

    regex_t re;
    regmatch_t m[2];
    regcomp(&re, "v([0-9]+)", REG_EXTENDED | REG_ICASE);
    int hit = regexec(&re, "name V42!", 2, m, 0);
    SAY(" | regex %d %d-%d fnmatch=%d", hit, (int)m[1].rm_so, (int)m[1].rm_eo, fnmatch("*.so", "liba.so", 0));
    regfree(&re);
    iconv_t ic = iconv_open("UTF-16LE", "UTF-8");
    char in[] = "Ж1", out[8], *ip = in, *op = out;
    size_t il = 3, ol = 8, conv = iconv(ic, &ip, &il, &op, &ol);
    iconv_close(ic);
    SAY(" | iconv %zu %02x%02x%02x", conv, out[0] & 255, out[1] & 255, out[2] & 255);
    char16_t c16[2] = {0};
    mbstate_t ms = {0};
    size_t n1 = mbrtoc16(&c16[0], "\xF0\x9F\x98\x80", 4, &ms), n2 = mbrtoc16(&c16[1], "", 0, &ms);
    char back[8] = {0};
    mbstate_t mt = {0};
    size_t k1 = c16rtomb(back, c16[0], &mt), k2 = c16rtomb(back, c16[1], &mt);
    SAY(" c16 %zu,%zd %04x%04x back %zu,%zu %d", n1, (ssize_t)n2, c16[0], c16[1], k1, k2, memcmp(back, "\xF0\x9F\x98\x80", 4) == 0);
    END;
}

static _Atomic int g_logged;
static void my_logger(const struct __android_log_message* m) { if (m->tag && strcmp(m->tag, "mine") == 0) g_logged += strcmp(m->message, "x=5") == 0; }
static int int_compare(const void* a, const void* b) { return *(const int*)a - *(const int*)b; }
static int g_props;
static void on_prop(const prop_info* p, void* cookie) { g_props++; }
// Unix sockets with names: Linux's abstract ones (a 0, then the name), a path as long as Linux allows.
static socklen_t un(struct sockaddr_un* a, const char* name, size_t n) {
    memset(a, 0, sizeof *a);
    a->sun_family = AF_UNIX;
    memcpy(a->sun_path, name, n);
    return (socklen_t)(offsetof(struct sockaddr_un, sun_path) + n);
}
static const char* told(int r, const struct sockaddr_un* a, socklen_t n) {
    static char s[160];
    size_t len = n - offsetof(struct sockaddr_un, sun_path);
    if (r != 0 || a->sun_family != AF_UNIX) return "?";
    if (len == 0) return "none";
    snprintf(s, sizeof s, "%s%.*s", a->sun_path[0] ? "" : "@", (int)len - 1, a->sun_path + (a->sun_path[0] ? 0 : 1));
    return s;
}
NATIVE(sockets, jstring jdir) {
    BEGIN;
    struct sockaddr_un a, b;
    int server = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0), other = socket(AF_UNIX, SOCK_STREAM, 0), client = socket(AF_UNIX, SOCK_STREAM, 0);
    socklen_t n = un(&a, "\0andropkg.name", 14), m = sizeof b;
    SAY(" bind=%d", bind(server, (void*)&a, n));
    SAY(" again=%d,%d", bind(other, (void*)&a, n), errno == EADDRINUSE);
    SAY(" listen=%d name=%s", listen(server, 4), told(getsockname(server, (void*)&b, &m), &b, m));
    SAY(" connect=%d", connect(client, (void*)&a, n));
    m = sizeof b;
    int peer = accept(server, (void*)&b, &m);
    SAY(" from=%s", told(peer < 0, &b, m));
    m = sizeof b;
    SAY(" to=%s", told(getpeername(client, (void*)&b, &m), &b, m));
    struct ucred cred = {0};
    m = sizeof cred;
    SAY(" cred=%d,%d", getsockopt(client, SOL_SOCKET, SO_PEERCRED, &cred, &m), cred.pid == getpid() && cred.uid == getuid());

    // A file handed over.
    int fd = memfd_create("m", 0);
    write(fd, "inside", 6);
    char one = '!', control[CMSG_SPACE(sizeof(int))] = {0};
    struct iovec io = {&one, 1};
    struct msghdr msg = {.msg_iov = &io, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof control};
    struct cmsghdr* note = CMSG_FIRSTHDR(&msg);
    note->cmsg_level = SOL_SOCKET, note->cmsg_type = SCM_RIGHTS, note->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(note), &fd, sizeof fd);
    int sent = (int)sendmsg(client, &msg, 0);
    close(fd);
    memset(control, 0, sizeof control);
    one = 0, msg.msg_controllen = sizeof control;
    int got = (int)recvmsg(peer, &msg, MSG_CMSG_CLOEXEC), passed = -1;
    note = CMSG_FIRSTHDR(&msg);
    if (note && note->cmsg_type == SCM_RIGHTS) memcpy(&passed, CMSG_DATA(note), sizeof passed);
    char text[8] = {0};
    pread(passed, text, 6, 0);
    SAY(" fd=%d,%d%c %s", sent, got, one, text);
    close(passed); close(peer); close(client); close(server);
    client = socket(AF_UNIX, SOCK_STREAM, 0);
    SAY(" gone=%d,%d", connect(client, (void*)&a, n), errno == ECONNREFUSED);
    SAY(" free=%d", bind(other, (void*)&a, n));
    close(other); close(client);

    // Datagrams: who sent one, and a name of Linux's own choice.
    int x = socket(AF_UNIX, SOCK_DGRAM, 0), y = socket(AF_UNIX, SOCK_DGRAM, 0);
    struct sockaddr_un any = {.sun_family = AF_UNIX}, box;
    socklen_t boxlen = un(&box, "\0andropkg.box", 13);
    SAY(" | box=%d any=%d", bind(x, (void*)&box, boxlen), bind(y, (void*)&any, sizeof(sa_family_t)));
    m = sizeof a;
    getsockname(y, (void*)&a, &m);
    SAY(" of %u", m);
    sendto(y, "hi", 2, 0, (void*)&box, boxlen);
    struct sockaddr_un who;
    socklen_t wholen = sizeof who;
    memset(text, 0, sizeof text);
    recvfrom(x, text, sizeof text, 0, (void*)&who, &wholen);
    SAY(" %s same=%d", text, wholen == m && memcmp(who.sun_path, a.sun_path, 6) == 0);
    close(x); close(y);

    const char* dir = (*env)->GetStringUTFChars(env, jdir, NULL);
    char path[109] = {0};
    snprintf(path, sizeof path, "%s/", dir);
    (*env)->ReleaseStringUTFChars(env, jdir, dir);
    memset(path + strlen(path), 'p', 107 - strlen(path));
    unlink(path);
    server = socket(AF_UNIX, SOCK_STREAM, 0), client = socket(AF_UNIX, SOCK_STREAM, 0);
    n = un(&a, path, 108);
    SAY(" | long bind=%d", bind(server, (void*)&a, n));
    listen(server, 1);
    struct stat st;
    SAY(" file=%d connect=%d", stat(path, &st) == 0 && S_ISSOCK(st.st_mode), connect(client, (void*)&a, n));
    m = sizeof b;
    SAY(" name=%d", strcmp(told(getsockname(server, (void*)&b, &m), &b, m), path) == 0);
    close(client); close(server);
    client = socket(AF_UNIX, SOCK_STREAM, 0);
    SAY(" closed=%d,%d", connect(client, (void*)&a, n), errno == ECONNREFUSED);
    unlink(path);
    SAY(" unlinked=%d,%d", connect(client, (void*)&a, n), errno == ENOENT);
    close(client);
    END;
}

NATIVE(system) {
    BEGIN;
    struct ifaddrs *all, *i;
    int r = getifaddrs(&all), lo = 0, v6 = 0;
    for (i = all; i; i = i->ifa_next) {
        if (i->ifa_addr->sa_family == AF_INET6) v6++;
        if (i->ifa_flags & IFF_LOOPBACK && i->ifa_addr->sa_family == AF_INET) {
            struct sockaddr_in *s = (void*)i->ifa_addr, *n = (void*)i->ifa_netmask;
            char name[IF_NAMESIZE];
            lo = s->sin_addr.s_addr == htonl(INADDR_LOOPBACK) && n->sin_addr.s_addr == htonl(0xff000000) &&
                 strcmp(if_indextoname(if_nametoindex(i->ifa_name), name), i->ifa_name) == 0;
        }
    }
    freeifaddrs(all);
    SAY("ifaddrs=%d loopback=%d v6=%d any=%d", r, lo, v6 > 0, in6addr_any.s6_addr[15] == 0 && in6addr_loopback.s6_addr[15] == 1);
    struct hostent h, *hr;
    char buf[512];
    int he;
    r = gethostbyname_r("127.0.0.1", &h, buf, sizeof buf, &hr, &he);
    SAY(" host_r=%d %s small=%d", r, hr ? inet_ntoa(*(struct in_addr*)hr->h_addr_list[0]) : "?", gethostbyname_r("127.0.0.1", &h, buf, 8, &hr, &he) == ERANGE);

    int sv[2];
    socketpair(AF_UNIX, SOCK_DGRAM, 0, sv);
    struct iovec o[2] = {{"one", 3}, {"four", 4}};
    struct mmsghdr mm[2] = {{.msg_hdr = {.msg_iov = &o[0], .msg_iovlen = 1}}, {.msg_hdr = {.msg_iov = &o[1], .msg_iovlen = 1}}};
    int sent = sendmmsg(sv[0], mm, 2, 0);
    char b1[8] = {0}, b2[8] = {0};
    struct iovec in[2] = {{b1, 8}, {b2, 8}};
    struct mmsghdr rm[3] = {{.msg_hdr = {.msg_iov = &in[0], .msg_iovlen = 1}}, {.msg_hdr = {.msg_iov = &in[1], .msg_iovlen = 1}},
                            {.msg_hdr = {.msg_iov = &in[1], .msg_iovlen = 1}}};
    int got = recvmmsg(sv[1], rm, 3, MSG_WAITFORONE, NULL);
    SAY(" mmsg=%d,%d %s %s %u", sent, got, b1, b2, rm[1].msg_len);
    close(sv[0]); close(sv[1]);

    struct sysinfo si;
    sysinfo(&si);
    struct rusage ru;
    getrusage(RUSAGE_SELF, &ru);
    SAY(" | ram ok=%d free ok=%d up=%d rss ok=%d cpu ok=%d cpus=%d", si.totalram * si.mem_unit > 1ull << 30, si.freeram > 0 && si.freeram < si.totalram,
        si.uptime > 0, ru.ru_maxrss > 10000 && ru.ru_maxrss < 64000000, ru.ru_utime.tv_usec >= 0 && ru.ru_utime.tv_usec < 1000000, get_nprocs() > 1);
    __system_property_foreach(on_prop, NULL);
    SAY(" api=%d target=%d props>5=%d", android_get_device_api_level(), android_get_application_target_sdk_version(), g_props > 5);
    uint64_t tag = android_fdsan_create_owner_tag(ANDROID_FDSAN_OWNER_TYPE_SQLITE, 0x1234);
    SAY(" fdsan=%s,%llx", android_fdsan_get_tag_type(tag), (unsigned long long)android_fdsan_get_tag_value(tag));

    int secret = 4242, copy = 0;
    struct iovec me = {&copy, 4}, other = {&secret, 4}, bad = {(void*)16, 4};
    ssize_t vm = process_vm_readv(getpid(), &me, 1, &other, 1, 0);
    ssize_t vmbad = process_vm_readv(getpid(), &me, 1, &bad, 1, 0);
    SAY(" | vm=%zd %d bad=%zd,%d", vm, copy, vmbad, errno == EFAULT);
    void* map = mmap(NULL, 16384, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    strcpy(map, "kept");
    map = mremap(map, 16384, 65536, MREMAP_MAYMOVE);
    ((char*)map)[65535] = 1;
    SAY(" mremap=%s", (char*)map);
    munmap(map, 65536);
    int fd = memfd_create("m", MFD_CLOEXEC);
    ftruncate(fd, 100);
    struct iovec wv[2] = {{"ab", 2}, {"cd", 2}};
    ssize_t w = pwritev(fd, wv, 2, 10);
    char rd[5] = {0};
    pread(fd, rd, 4, 10);
    SAY(" memfd=%zd %s", w, rd);
    close(fd);

    int status;
    errno = 0;
    int waited = wait4(-1, &status, 0, NULL);
    int child = errno == ECHILD;
    pid_t pid;
    int spawned = posix_spawn(&pid, "/system/bin/ls", NULL, NULL, NULL, NULL);
    struct termios tio;
    errno = 0;
    int tty = tcgetattr(0, &tio);
    SAY(" | wait=%d,%d spawn=%d trace=%ld tty=%d,%d setuid=%d,%d", waited, child, spawned == ENOSYS, ptrace(PTRACE_TRACEME, 0, 0, 0), tty, errno == ENOTTY,
        setuid(getuid()), setuid(0));

    __android_log_set_logger(my_logger);
    __android_log_print(ANDROID_LOG_INFO, "mine", "x=%d", 5);
    struct __android_log_message lm = {sizeof lm, LOG_ID_MAIN, ANDROID_LOG_INFO, "mine", NULL, 0, "x=5"};
    __android_log_write_log_message(&lm);
    __android_log_set_logger(__android_log_logd_logger);
    __android_log_write(ANDROID_LOG_INFO, "mine", "x=5");
    int was = __android_log_set_minimum_priority(ANDROID_LOG_ERROR);
    SAY(" | logged=%d min=%d info=%d error=%d", g_logged, was, __android_log_is_loggable(ANDROID_LOG_INFO, "t", ANDROID_LOG_INFO),
        __android_log_is_loggable(ANDROID_LOG_ERROR, "t", ANDROID_LOG_INFO));
    __android_log_set_minimum_priority(ANDROID_LOG_DEFAULT);

    int v[] = {5, 1, 3};
    void* root = NULL;
    for (int k = 0; k < 3; k++) tsearch(&v[k], &root, int_compare);
    int three = 3;
    int found = **(int**)tfind(&three, &root, int_compare);
    fenv_t fe;
    fegetenv(&fe);
    feclearexcept(FE_ALL_EXCEPT);
    volatile double zero = 0, inf = 1 / zero;
    int div = fetestexcept(FE_DIVBYZERO) != 0;
    fesetenv(&fe);
    const unsigned char dns[] = {0x12, 0x34, 0x81, 0x80, 0, 1, 0, 0, 0, 0, 0, 0, 1, 'a', 2, 'b', 'c', 0, 0, 1, 0, 1};
    ns_msg msg;
    ns_rr rr;
    ns_initparse(dns, sizeof dns, &msg);
    ns_parserr(&msg, ns_s_qd, 0, &rr);
    char b64[16];
    b64_ntop((const unsigned char*)"abc", 3, b64, sizeof b64);
    SAY(" | tree=%d fenv=%d,%d ns=%s,%d b64=%s long=%.2f ntohs=%x wide=", found, div, isinf(inf), ns_rr_name(rr), ns_rr_type(rr), b64,
        (double)remquol(7.0L, 4.0L, &three), (ntohs)(0x1234));
    wchar_t wide[32];
    swprintf(wide, 32, L"%ls-%d", L"\u0416", 9);
    SAY("%ls", wide);
    END;
}
