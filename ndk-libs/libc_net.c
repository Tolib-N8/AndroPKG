// andropkg NDK layer — sockets, name resolution, epoll and eventfd for Android code.
//
// Linux and Darwin share the BSD socket API but not its binary details: sockaddr has a length
// byte on Darwin and AF_INET6 is 10 on Linux, 30 on Darwin; socket options, levels, MSG_* and
// SOCK_* flags have different values; msghdr's sizes differ. Everything crossing the boundary
// is translated here. epoll runs on kqueue (an epoll fd is a kqueue fd plus a registry of the
// interest list); an eventfd is a pipe whose read end is the fd (readable iff the counter is
// non-zero) plus the counter.
#include <arpa/inet.h>
#include <arpa/nameser.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <stdio.h>
#include <pthread.h>
#include <resolv.h>
#include <stdlib.h>
#include <string.h>
#include <sys/event.h>
#include <sys/socket.h>
#include <sys/ucred.h>
#include <sys/un.h>
#include <unistd.h>

#include "andropkg_sockopt.h"
#include "ndk_internal.h"

#define RET(expr) do { __typeof__(expr) _r = (expr); if (_r == -1) ndk_fix_errno(); return _r; } while (0)
static int fail(int linux_errno) { errno = ndk_errno_to_darwin(linux_errno); ndk_fix_errno(); return -1; }

// Names of Unix sockets (runtime/compat/include/andropkg/unix_socket.h): Linux's abstract ones, and paths
// longer than Darwin takes.
extern int andropkg_unix_bind(int fd, const char *name, size_t len) __attribute__((weak));
extern int andropkg_unix_connect(int fd, const char *name, size_t len) __attribute__((weak));
extern int andropkg_unix_address(const char *name, size_t len, struct sockaddr_un *out) __attribute__((weak));
extern size_t andropkg_unix_name(const struct sockaddr_un *address, char *out, size_t size) __attribute__((weak));

// ---- address families and sockaddrs ----------------------------------------------------------
enum { L_AF_UNSPEC = 0, L_AF_UNIX = 1, L_AF_INET = 2, L_AF_INET6 = 10, L_AF_NETLINK = 16, L_AF_PACKET = 17 };

static int family_to_darwin(int f) {
    switch (f) {
    case L_AF_UNSPEC: return AF_UNSPEC;
    case L_AF_UNIX: return AF_UNIX;
    case L_AF_INET: return AF_INET;
    case L_AF_INET6: return AF_INET6;
    }
    return -1;
}
static int family_to_linux(int f) {
    switch (f) {
    case AF_UNSPEC: return L_AF_UNSPEC;
    case AF_UNIX: return L_AF_UNIX;
    case AF_INET: return L_AF_INET;
    case AF_INET6: return L_AF_INET6;
    }
    return f;
}

static int is_unix_name(const void *addr, socklen_t len) {
    return addr && len > 2 && *(const uint16_t *)addr == L_AF_UNIX && andropkg_unix_bind;
}

/// A Linux sockaddr into Darwin's. Returns the Darwin length, or -1 (errno set).
static int addr_to_darwin(const void *in, socklen_t len, struct sockaddr_storage *out) {
    memset(out, 0, sizeof *out);
    if (!in || len < 2) return fail(22);
    uint16_t fam = *(const uint16_t *)in;
    switch (fam) {
    case L_AF_INET: {
        struct sockaddr_in *s = (struct sockaddr_in *)out;
        if (len < 8) return fail(22);
        s->sin_len = sizeof *s;
        s->sin_family = AF_INET;
        memcpy(&s->sin_port, (const char *)in + 2, 2);
        memcpy(&s->sin_addr, (const char *)in + 4, 4);
        return sizeof *s;
    }
    case L_AF_INET6: {
        struct sockaddr_in6 *s = (struct sockaddr_in6 *)out;
        if (len < 24) return fail(22);
        s->sin6_len = sizeof *s;
        s->sin6_family = AF_INET6;
        memcpy(&s->sin6_port, (const char *)in + 2, 2);
        memcpy(&s->sin6_flowinfo, (const char *)in + 4, 4);
        memcpy(&s->sin6_addr, (const char *)in + 8, 16);
        if (len >= 28) memcpy(&s->sin6_scope_id, (const char *)in + 24, 4);
        return sizeof *s;
    }
    case L_AF_UNIX: {
        struct sockaddr_un *s = (struct sockaddr_un *)out;
        if (!andropkg_unix_address) return fail(97);
        if (andropkg_unix_address((const char *)in + 2, len - 2, s) != 0) return fail(ndk_errno_to_linux(errno));
        return s->sun_len;
    }
    case L_AF_UNSPEC: {  // (connect(AF_UNSPEC) dissolves a UDP association)
        out->ss_len = 16;
        out->ss_family = AF_UNSPEC;
        return 16;
    }
    }
    return fail(97);
}

/// A Darwin sockaddr into the app's Linux buffer (truncated as the kernel does; *len updated).
static void addr_to_linux(const struct sockaddr *in, void *out, socklen_t *len) {
    if (!out || !len) return;
    uint8_t buf[128] = {0};
    socklen_t n = 0;
    switch (in->sa_family) {
    case AF_INET: {
        const struct sockaddr_in *s = (const struct sockaddr_in *)in;
        *(uint16_t *)buf = L_AF_INET;
        memcpy(buf + 2, &s->sin_port, 2);
        memcpy(buf + 4, &s->sin_addr, 4);
        n = 16;
        break;
    }
    case AF_INET6: {
        const struct sockaddr_in6 *s = (const struct sockaddr_in6 *)in;
        *(uint16_t *)buf = L_AF_INET6;
        memcpy(buf + 2, &s->sin6_port, 2);
        memcpy(buf + 4, &s->sin6_flowinfo, 4);
        memcpy(buf + 8, &s->sin6_addr, 16);
        memcpy(buf + 24, &s->sin6_scope_id, 4);
        n = 28;
        break;
    }
    case AF_UNIX: {
        *(uint16_t *)buf = L_AF_UNIX;
        size_t p = andropkg_unix_name ? andropkg_unix_name((const struct sockaddr_un *)in, (char *)buf + 2, 108) : 0;
        n = (socklen_t)(2 + p + (p > 0 && buf[2] ? 1 : 0));  // (a path is told with its 0)
        break;
    }
    default:
        *(uint16_t *)buf = (uint16_t)family_to_linux(in->sa_family);
        n = 16;
    }
    memcpy(out, buf, n < *len ? n : *len);
    *len = n;
}

// ---- sockets -----------------------------------------------------------------------------------
enum { L_SOCK_NONBLOCK = 0x800, L_SOCK_CLOEXEC = 0x80000 };

static int apply_fd_flags(int fd, int nonblock, int cloexec) {
    if (nonblock) fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    if (cloexec) fcntl(fd, F_SETFD, FD_CLOEXEC);
    return fd;
}

static void no_sigpipe(int fd) {  // Linux apps pass MSG_NOSIGNAL; Darwin has a socket option
    int one = 1;
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof one);
}

// ANDROPKG_LOG_NDKNET=1: log native name lookups, connects and socket errors.
static int net_trace(void) {
    static int on = -1;
    if (on < 0) on = getenv("ANDROPKG_LOG_NDKNET") != NULL;
    return on;
}
static const char *fmt_addr(const struct sockaddr *sa, char *buf, size_t n) {
    char ip[64] = "?";
    int port = 0;
    if (sa->sa_family == AF_INET) {
        const struct sockaddr_in *in = (const struct sockaddr_in *)sa;
        inet_ntop(AF_INET, &in->sin_addr, ip, sizeof ip);
        port = ntohs(in->sin_port);
    } else if (sa->sa_family == AF_INET6) {
        const struct sockaddr_in6 *in = (const struct sockaddr_in6 *)sa;
        inet_ntop(AF_INET6, &in->sin6_addr, ip, sizeof ip);
        port = ntohs(in->sin6_port);
    } else {
        snprintf(buf, n, "family %d", sa->sa_family);
        return buf;
    }
    snprintf(buf, n, "%s:%d", ip, port);
    return buf;
}

// Darwin's Unix sockets have no SOCK_SEQPACKET. Between two ends that are connected a datagram
// socket does the same but for its end (packets_end), once its messages may be of any size.
static int packets_type(int domain, int type) {
    type &= 0xf;
    return domain == AF_UNIX && type == SOCK_SEQPACKET ? SOCK_DGRAM : type;
}
static void packets_size(int fd, int domain, int type) {
    int size = 256 * 1024;
    if (domain != AF_UNIX || (type & 0xf) != SOCK_SEQPACKET) return;
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &size, sizeof size);
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &size, sizeof size);
}
// The other end was closed: an error for Darwin's datagram pairs, no more data for Linux's packets.
static ssize_t packets_end(int fd, ssize_t r) {
    if (r >= 0 || errno != ECONNRESET) return r;
    int type = 0;
    socklen_t l = sizeof type, sl = sizeof(struct sockaddr_storage);
    struct sockaddr_storage ss;
    if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &l) == 0 && type == SOCK_DGRAM &&
        getsockname(fd, (struct sockaddr *)&ss, &sl) == 0 && ss.ss_family == AF_UNIX) return 0;
    errno = ECONNRESET;
    return r;
}
ssize_t ndk_packets_end(int fd, ssize_t r) { return packets_end(fd, r); }  // (read, readv)

NDK_EXPORT int bionic_socket(int family, int type, int protocol) {
    int df = family_to_darwin(family);
    if (df < 0) return fail(97);  // EAFNOSUPPORT (netlink, packet)
    int fd = socket(df, packets_type(df, type), protocol);
    if (fd < 0) RET(fd);
    no_sigpipe(fd);
    packets_size(fd, df, type);
    return apply_fd_flags(fd, type & L_SOCK_NONBLOCK, type & L_SOCK_CLOEXEC);
}

NDK_EXPORT int bionic_socketpair(int family, int type, int protocol, int sv[2]) {
    int df = family_to_darwin(family);
    if (df < 0) return fail(97);
    int r = socketpair(df, packets_type(df, type), protocol, sv);
    if (r < 0) RET(r);
    for (int i = 0; i < 2; i++) {
        no_sigpipe(sv[i]);
        packets_size(sv[i], df, type);
        apply_fd_flags(sv[i], type & L_SOCK_NONBLOCK, type & L_SOCK_CLOEXEC);
    }
    return 0;
}

NDK_EXPORT int bionic_bind(int fd, const void *addr, socklen_t len) {
    if (is_unix_name(addr, len)) RET(andropkg_unix_bind(fd, (const char *)addr + 2, len - 2));
    if (addr && len == 2 && *(const uint16_t *)addr == L_AF_UNIX && andropkg_unix_bind) {
        // Without a name Linux finds a free one: 0 and five digits.
        for (;;) {
            char name[7] = {0};
            snprintf(name + 1, sizeof name - 1, "%05x", arc4random_uniform(1 << 20));
            int r = andropkg_unix_bind(fd, name, 6);
            if (r == 0 || errno != EADDRINUSE) RET(r);
        }
    }
    struct sockaddr_storage ss;
    int n = addr_to_darwin(addr, len, &ss);
    if (n < 0) return -1;
    RET(bind(fd, (struct sockaddr *)&ss, (socklen_t)n));
}
// Linux "connects" a UDP socket to port 0, too: whether that works tells if there is a route to the
// address (resolvers order their answers by it). Darwin wants a port: any will do, nothing is sent.
static int connect_to_no_port(int fd, struct sockaddr_storage *ss, socklen_t len) {
    int type = 0;
    socklen_t tl = sizeof type;
    in_port_t *port = ss->ss_family == AF_INET ? &((struct sockaddr_in *)ss)->sin_port
                    : ss->ss_family == AF_INET6 ? &((struct sockaddr_in6 *)ss)->sin6_port : NULL;
    if (port && *port == 0 && getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &tl) == 0 && type == SOCK_DGRAM) {
        *port = htons(9);
        return connect(fd, (struct sockaddr *)ss, len);
    }
    errno = EADDRNOTAVAIL;
    return -1;
}

NDK_EXPORT int bionic_connect(int fd, const void *addr, socklen_t len) {
    if (is_unix_name(addr, len)) RET(andropkg_unix_connect(fd, (const char *)addr + 2, len - 2));
    struct sockaddr_storage ss;
    int n = addr_to_darwin(addr, len, &ss);
    if (n < 0) return -1;
    int r = ss.ss_family == AF_UNSPEC ? andropkg_disconnect(fd) : connect(fd, (struct sockaddr *)&ss, (socklen_t)n);
    if (r != 0 && errno == EADDRNOTAVAIL) r = connect_to_no_port(fd, &ss, (socklen_t)n);
    if (net_trace()) {
        int e = errno;
        char b[96];
        ndk_log(4, "net connect fd %d %s -> %d%s%s", fd, fmt_addr((struct sockaddr *)&ss, b, sizeof b), r,
                r < 0 ? " " : "", r < 0 ? strerror(e) : "");
        errno = e;
    }
    RET(r);
}
NDK_EXPORT int bionic_listen(int fd, int backlog) { RET(listen(fd, backlog)); }
NDK_EXPORT int bionic_shutdown(int fd, int how) { RET(shutdown(fd, how)); }

NDK_EXPORT int bionic_accept4(int fd, void *addr, socklen_t *len, int flags) {
    struct sockaddr_storage ss;
    socklen_t sl = sizeof ss;
    int c = accept(fd, (struct sockaddr *)&ss, &sl);
    if (c < 0) RET(c);
    if (addr) addr_to_linux((struct sockaddr *)&ss, addr, len);
    no_sigpipe(c);
    return apply_fd_flags(c, flags & L_SOCK_NONBLOCK, flags & L_SOCK_CLOEXEC);
}
NDK_EXPORT int bionic_accept(int fd, void *addr, socklen_t *len) { return bionic_accept4(fd, addr, len, 0); }

NDK_EXPORT int bionic_getsockname(int fd, void *addr, socklen_t *len) {
    struct sockaddr_storage ss;
    socklen_t sl = sizeof ss;
    int r = getsockname(fd, (struct sockaddr *)&ss, &sl);
    if (r < 0) RET(r);
    addr_to_linux((struct sockaddr *)&ss, addr, len);
    return 0;
}
NDK_EXPORT int bionic_getpeername(int fd, void *addr, socklen_t *len) {
    struct sockaddr_storage ss;
    socklen_t sl = sizeof ss;
    int r = getpeername(fd, (struct sockaddr *)&ss, &sl);
    if (r < 0) RET(r);
    addr_to_linux((struct sockaddr *)&ss, addr, len);
    return 0;
}

// ---- socket options ------------------------------------------------------------------------
enum { OPT_IGNORE = -2, OPT_UNSUPPORTED = -1 };

static int map_option(int level, int opt, int *dlevel) {
    switch (level) {
    case 1:  // SOL_SOCKET
        *dlevel = SOL_SOCKET;
        switch (opt) {
        case 1: return SO_DEBUG;
        case 2: return SO_REUSEADDR;
        case 3: return SO_TYPE;
        case 4: return SO_ERROR;
        case 5: return SO_DONTROUTE;
        case 6: return SO_BROADCAST;
        case 7: return SO_SNDBUF;
        case 8: return SO_RCVBUF;
        case 9: return SO_KEEPALIVE;
        case 10: return SO_OOBINLINE;
        case 13: return SO_LINGER_SEC;  // (Linux's linger is in seconds)
        case 15: return SO_REUSEPORT;
        case 18: return SO_RCVLOWAT;
        case 19: return SO_SNDLOWAT;
        case 20: return SO_RCVTIMEO;
        case 21: return SO_SNDTIMEO;
        case 29: return SO_TIMESTAMP;
        case 30: return SO_ACCEPTCONN;
        case 12: case 16: case 25: case 32: case 33: case 36: case 46: return OPT_IGNORE;  // PRIORITY,
            // PASSCRED, BINDTODEVICE, SNDBUFFORCE, RCVBUFFORCE, MARK, BUSY_POLL
        }
        return OPT_UNSUPPORTED;
    case IPPROTO_TCP:
        *dlevel = IPPROTO_TCP;
        switch (opt) {
        case 1: return TCP_NODELAY;
        case 2: return TCP_MAXSEG;
        case 4: return TCP_KEEPALIVE;  // TCP_KEEPIDLE
        case 5: return TCP_KEEPINTVL;
        case 6: return TCP_KEEPCNT;
        case 25: return TCP_NOTSENT_LOWAT;
        case 3: case 9: case 12: case 13: case 18: case 23: case 30: return OPT_IGNORE;  // CORK,
            // DEFER_ACCEPT, QUICKACK, CONGESTION, USER_TIMEOUT, FASTOPEN, FASTOPEN_CONNECT
        }
        return OPT_UNSUPPORTED;
    case IPPROTO_IP:
        *dlevel = IPPROTO_IP;
        switch (opt) {
        case 1: return IP_TOS;
        case 2: return IP_TTL;
        case 32: return IP_MULTICAST_IF;
        case 33: return IP_MULTICAST_TTL;
        case 34: return IP_MULTICAST_LOOP;
        case 35: return IP_ADD_MEMBERSHIP;
        case 36: return IP_DROP_MEMBERSHIP;
        case 42: return MCAST_JOIN_GROUP;
        case 45: return MCAST_LEAVE_GROUP;
        case 49: return IP_MULTICAST_ALL;
        case 8: case 10: case 11: case 15: return OPT_IGNORE;  // PKTINFO, MTU_DISCOVER, RECVERR, FREEBIND
        }
        return OPT_UNSUPPORTED;
    case IPPROTO_IPV6:
        *dlevel = IPPROTO_IPV6;
        switch (opt) {
        case 16: return IPV6_UNICAST_HOPS;
        case 17: return IPV6_MULTICAST_IF;
        case 18: return IPV6_MULTICAST_HOPS;
        case 19: return IPV6_MULTICAST_LOOP;
        case 20: return IPV6_JOIN_GROUP;
        case 21: return IPV6_LEAVE_GROUP;
        case 26: return IPV6_V6ONLY;
        case 29: return OPT_IGNORE;  // MULTICAST_ALL
        case 42: return MCAST_JOIN_GROUP;
        case 45: return MCAST_LEAVE_GROUP;
        case 67: return IPV6_TCLASS;
        case 23: case 25: case 49: return OPT_IGNORE;  // MTU_DISCOVER, RECVERR, RECVPKTINFO
        }
        return OPT_UNSUPPORTED;
    }
    return OPT_UNSUPPORTED;
}

NDK_EXPORT int bionic_setsockopt(int fd, int level, int opt, const void *val, socklen_t len) {
    int dlevel;
    int dopt = map_option(level, opt, &dlevel);
    if (dopt == OPT_IGNORE) return 0;
    if (dopt == OPT_UNSUPPORTED) {
        if (net_trace()) ndk_log(4, "net setsockopt fd %d level %d opt %d: unsupported", fd, level, opt);
        return fail(92);  // ENOPROTOOPT
    }
    struct group_req group;
    if ((level == IPPROTO_IP || level == IPPROTO_IPV6) && (opt == 42 || opt == 45) && len >= 8 + 16) {
        // (its address is one of Linux's, after a number and four bytes of nothing)
        memset(&group, 0, sizeof group);
        memcpy(&group.gr_interface, val, 4);
        addr_to_darwin((const char *)val + 8, len - 8, &group.gr_group);
        val = &group;
        len = sizeof group;
    }
    int r = andropkg_setsockopt(fd, dlevel, dopt, val, len);
    if (r < 0 && net_trace()) {
        int e = errno;
        ndk_log(4, "net setsockopt fd %d level %d opt %d -> %s", fd, level, opt, strerror(e));
        errno = e;
    }
    RET(r);
}

NDK_EXPORT int bionic_getsockopt(int fd, int level, int opt, void *val, socklen_t *len) {
    if (level == 1 && (opt == 38 || opt == 39) && val && len && *len >= 4) {  // SO_PROTOCOL, SO_DOMAIN
        int v = 0;
        socklen_t l = sizeof v;
        if (opt == 39) {
            struct sockaddr_storage ss;
            socklen_t sl = sizeof ss;
            if (getsockname(fd, (struct sockaddr *)&ss, &sl) < 0) RET(-1);
            v = family_to_linux(ss.ss_family);
        } else {
            int type = 0;
            getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &l);
            v = type == SOCK_STREAM ? IPPROTO_TCP : type == SOCK_DGRAM ? IPPROTO_UDP : 0;
        }
        *(int *)val = v;
        *len = 4;
        return 0;
    }
    if (level == 1 && opt == 17 && val && len && *len >= 12) {  // SO_PEERCRED
        struct xucred who;
        pid_t pid = 0;
        socklen_t l = sizeof who;
        if (getsockopt(fd, SOL_LOCAL, LOCAL_PEERCRED, &who, &l) < 0) RET(-1);
        l = sizeof pid;
        getsockopt(fd, SOL_LOCAL, LOCAL_PEERPID, &pid, &l);
        const uint32_t cred[3] = {(uint32_t)pid, who.cr_uid, who.cr_ngroups > 0 ? who.cr_groups[0] : 0};
        memcpy(val, cred, *len = sizeof cred);
        return 0;
    }
    int dlevel;
    int dopt = map_option(level, opt, &dlevel);
    if (dopt == OPT_IGNORE) {
        if (val && len && *len >= 4) {
            *(int *)val = 0;
            *len = 4;
        }
        return 0;
    }
    if (dopt == OPT_UNSUPPORTED) return fail(92);
    int r = andropkg_getsockopt(fd, dlevel, dopt, val, len);
    if (r < 0) RET(r);
    if (level == 1 && opt == 4 && val) *(int *)val = ndk_errno_to_linux(*(int *)val);  // SO_ERROR
    return 0;
}

// ---- send/recv -------------------------------------------------------------------------------
static int msg_to_darwin(int f) {
    int d = f & (MSG_OOB | MSG_PEEK | MSG_DONTROUTE);
    if (f & 0x40) d |= MSG_DONTWAIT;
    if (f & 0x80) d |= MSG_EOR;
    if (f & 0x100) d |= MSG_WAITALL;
    return d;  // (MSG_NOSIGNAL: SO_NOSIGPIPE on every socket; MSG_MORE, MSG_FASTOPEN: dropped)
}
static int msg_to_linux(int d) {
    int f = d & (MSG_OOB | MSG_PEEK | MSG_DONTROUTE);
    if (d & MSG_CTRUNC) f |= 0x8;
    if (d & MSG_TRUNC) f |= 0x20;
    if (d & MSG_EOR) f |= 0x80;
    return f;
}

static ssize_t net_io(const char *op, int fd, ssize_t r) {
    if (r < 0 && net_trace() && errno != EAGAIN) {
        int e = errno;
        ndk_log(4, "net %s fd %d -> %s", op, fd, strerror(e));
        errno = e;
    }
    return r;
}
NDK_EXPORT ssize_t bionic_send(int fd, const void *b, size_t n, int flags) { RET(net_io("send", fd, send(fd, b, n, msg_to_darwin(flags)))); }
NDK_EXPORT ssize_t bionic_recv(int fd, void *b, size_t n, int flags) { RET(net_io("recv", fd, packets_end(fd, recv(fd, b, n, msg_to_darwin(flags))))); }
NDK_EXPORT ssize_t bionic___recvfrom_chk(int fd, void *b, size_t n, size_t blen, int flags, void *addr, socklen_t *len);
NDK_EXPORT ssize_t bionic___sendto_chk(int fd, const void *b, size_t n, size_t blen, int flags, const void *addr, socklen_t len);

NDK_EXPORT ssize_t bionic_sendto(int fd, const void *b, size_t n, int flags, const void *addr, socklen_t len) {
    if (!addr) RET(sendto(fd, b, n, msg_to_darwin(flags), NULL, 0));
    struct sockaddr_storage ss;
    int sl = addr_to_darwin(addr, len, &ss);
    if (sl < 0) return -1;
    RET(sendto(fd, b, n, msg_to_darwin(flags), (struct sockaddr *)&ss, (socklen_t)sl));
}
NDK_EXPORT ssize_t bionic_recvfrom(int fd, void *b, size_t n, int flags, void *addr, socklen_t *len) {
    struct sockaddr_storage ss;
    socklen_t sl = sizeof ss;
    ssize_t r = packets_end(fd, recvfrom(fd, b, n, msg_to_darwin(flags), addr ? (struct sockaddr *)&ss : NULL, addr ? &sl : NULL));
    if (r < 0) RET(r);
    if (addr && len) {
        if (sl > 0) addr_to_linux((struct sockaddr *)&ss, addr, len);
        else *len = 0;
    }
    return r;
}
NDK_EXPORT ssize_t bionic___sendto_chk(int fd, const void *b, size_t n, size_t blen, int flags, const void *addr, socklen_t len) {
    return bionic_sendto(fd, b, n, flags, addr, len);
}
NDK_EXPORT ssize_t bionic___recvfrom_chk(int fd, void *b, size_t n, size_t blen, int flags, void *addr, socklen_t *len) {
    return bionic_recvfrom(fd, b, n, flags, addr, len);
}

// Linux arm64 struct msghdr: size_t iovlen and controllen.
typedef struct {
    void *name;
    socklen_t namelen;
    struct iovec *iov;
    size_t iovlen;
    void *control;
    size_t controllen;
    int flags;
} l_msghdr;

// Control messages: descriptors sent to the other end (SCM_RIGHTS), the only ones both know.
// Linux's header has a size_t length and is aligned to 8, Darwin's has a 32-bit one and 4.
typedef struct { size_t len; int level, type; } l_cmsghdr;
#define L_CMSG_ALIGN(n) (((n) + 7) & ~(size_t)7)
enum { MAX_RIGHTS = 253 };  // (SCM_MAX_FD)

static socklen_t rights_to_darwin(const l_msghdr *m, char *out, size_t cap) {
    socklen_t used = 0;
    const char *p = m->control, *end = p ? p + m->controllen : NULL;
    while (p && (size_t)(end - p) >= sizeof(l_cmsghdr)) {
        const l_cmsghdr *c = (const l_cmsghdr *)p;
        if (c->len < sizeof *c || c->len > (size_t)(end - p)) break;
        size_t n = c->len - sizeof *c;
        if (c->level == 1 && c->type == 1 && used + CMSG_SPACE(n) <= cap) {
            struct cmsghdr *d = (struct cmsghdr *)(out + used);
            d->cmsg_len = (socklen_t)CMSG_LEN(n);
            d->cmsg_level = SOL_SOCKET;
            d->cmsg_type = SCM_RIGHTS;
            memcpy(CMSG_DATA(d), c + 1, n);
            used += CMSG_SPACE(n);
        }
        if (L_CMSG_ALIGN(c->len) >= (size_t)(end - p)) break;
        p += L_CMSG_ALIGN(c->len);
    }
    return used;
}
static void rights_to_linux(struct msghdr *d, l_msghdr *m, bool cloexec) {
    size_t used = 0;
    for (struct cmsghdr *c = d->msg_controllen ? CMSG_FIRSTHDR(d) : NULL; c; c = CMSG_NXTHDR(d, c)) {
        if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
        int *fds = (int *)CMSG_DATA(c);
        size_t n = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
        size_t room = m->control && m->controllen >= used + sizeof(l_cmsghdr)
                          ? (m->controllen - used - sizeof(l_cmsghdr)) / sizeof(int) : 0;
        for (size_t i = room; i < n; i++) close(fds[i]);  // no room for them, as Linux does
        if (n > room) {
            n = room;
            d->msg_flags |= MSG_CTRUNC;
        }
        if (!n) continue;
        l_cmsghdr *l = (l_cmsghdr *)((char *)m->control + used);
        *l = (l_cmsghdr){sizeof *l + n * sizeof(int), 1, 1};
        memcpy(l + 1, fds, n * sizeof(int));
        if (cloexec) for (size_t i = 0; i < n; i++) fcntl(fds[i], F_SETFD, FD_CLOEXEC);
        used += L_CMSG_ALIGN(l->len);
    }
    m->controllen = used < m->controllen ? used : m->controllen;
}

NDK_EXPORT ssize_t bionic_sendmsg(int fd, const l_msghdr *m, int flags) {
    struct sockaddr_storage ss;
    struct msghdr d = {0};
    if (m->name) {
        int sl = addr_to_darwin(m->name, m->namelen, &ss);
        if (sl < 0) return -1;
        d.msg_name = &ss;
        d.msg_namelen = (socklen_t)sl;
    }
    d.msg_iov = m->iov;
    d.msg_iovlen = (int)m->iovlen;
    _Alignas(8) char control[CMSG_SPACE(MAX_RIGHTS * sizeof(int))];
    d.msg_controllen = rights_to_darwin(m, control, sizeof control);
    if (d.msg_controllen) d.msg_control = control;
    RET(sendmsg(fd, &d, msg_to_darwin(flags)));
}
NDK_EXPORT ssize_t bionic_recvmsg(int fd, l_msghdr *m, int flags) {
    struct sockaddr_storage ss;
    struct msghdr d = {0};
    d.msg_name = m->name ? &ss : NULL;
    d.msg_namelen = m->name ? sizeof ss : 0;
    d.msg_iov = m->iov;
    d.msg_iovlen = (int)m->iovlen;
    _Alignas(8) char control[CMSG_SPACE(MAX_RIGHTS * sizeof(int))];
    d.msg_control = control;
    d.msg_controllen = sizeof control;
    ssize_t r = packets_end(fd, recvmsg(fd, &d, msg_to_darwin(flags)));
    if (r < 0) RET(r);
    rights_to_linux(&d, m, flags & 0x40000000);  // MSG_CMSG_CLOEXEC
    if (m->name) {
        if (d.msg_namelen > 0) addr_to_linux((struct sockaddr *)&ss, m->name, &m->namelen);
        else m->namelen = 0;
    }
    m->flags = msg_to_linux(d.msg_flags);
    return r;
}

// ---- names -------------------------------------------------------------------------------------
// bionic's struct addrinfo is BSD's (same as Darwin's); the sockaddrs and families inside differ,
// and AI_NUMERICSERV is 8 in bionic, 0x1000 on Darwin.
NDK_EXPORT int bionic_getaddrinfo(const char *node, const char *service, const struct addrinfo *hints,
                                  struct addrinfo **res) {
    struct addrinfo h, *dres = NULL;
    if (hints) {
        h = *hints;
        int fam = family_to_darwin(hints->ai_family);
        if (fam < 0) return EAI_FAMILY;
        h.ai_family = fam;
        h.ai_flags = (hints->ai_flags & ~8) | ((hints->ai_flags & 8) ? AI_NUMERICSERV : 0);
        h.ai_addr = NULL;
        h.ai_canonname = NULL;
        h.ai_next = NULL;
    }
    int r = getaddrinfo(node, service, hints ? &h : NULL, &dres);
    if (net_trace()) {
        char b[96] = "";
        if (r == 0 && dres) fmt_addr(dres->ai_addr, b, sizeof b);
        ndk_log(4, "net getaddrinfo %s:%s -> %d %s", node ? node : "(null)", service ? service : "", r,
                r == 0 ? b : gai_strerror(r));
    }
    if (r != 0) {
        if (r == EAI_SYSTEM) ndk_fix_errno();
        return r;  // (EAI_* values: the same BSD numbering in bionic)
    }
    struct addrinfo *head = NULL, **tail = &head;
    for (struct addrinfo *p = dres; p; p = p->ai_next) {
        struct addrinfo *a = calloc(1, sizeof *a + 128);
        if (!a) break;
        *a = *p;
        a->ai_family = family_to_linux(p->ai_family);
        a->ai_addr = (struct sockaddr *)(a + 1);
        socklen_t len = 128;
        addr_to_linux(p->ai_addr, a->ai_addr, &len);
        a->ai_addrlen = len;
        a->ai_canonname = p->ai_canonname ? strdup(p->ai_canonname) : NULL;
        a->ai_next = NULL;
        *tail = a;
        tail = &a->ai_next;
    }
    freeaddrinfo(dres);
    *res = head;
    return head ? 0 : EAI_MEMORY;
}

NDK_EXPORT void bionic_freeaddrinfo(struct addrinfo *a) {
    while (a) {
        struct addrinfo *n = a->ai_next;
        free(a->ai_canonname);
        free(a);  // (ai_addr lives in the same allocation)
        a = n;
    }
}

NDK_EXPORT const char *bionic_gai_strerror(int e) { return gai_strerror(e); }

NDK_EXPORT int bionic_getnameinfo(const void *addr, socklen_t len, char *host, socklen_t hostlen, char *serv,
                                  socklen_t servlen, int flags) {
    struct sockaddr_storage ss;
    int sl = addr_to_darwin(addr, len, &ss);
    if (sl < 0) return EAI_FAMILY;
    return getnameinfo((struct sockaddr *)&ss, (socklen_t)sl, host, hostlen, serv, servlen, flags);
}

// struct hostent is the same layout; h_addrtype is a family.
static struct hostent *fix_hostent(struct hostent *h) {
    if (h) h->h_addrtype = family_to_linux(h->h_addrtype);
    return h;
}
NDK_EXPORT struct hostent *bionic_gethostbyname(const char *name) { return fix_hostent(gethostbyname(name)); }
NDK_EXPORT struct hostent *bionic_gethostbyname2(const char *name, int af) {
    return fix_hostent(gethostbyname2(name, family_to_darwin(af)));
}
NDK_EXPORT struct hostent *bionic_gethostbyaddr(const void *addr, socklen_t len, int type) {
    return fix_hostent(gethostbyaddr(addr, len, family_to_darwin(type)));
}

NDK_EXPORT int bionic_inet_pton(int af, const char *src, void *dst) {
    int d = family_to_darwin(af);
    if (d < 0) return fail(97);
    RET(inet_pton(d, src, dst));
}
NDK_EXPORT const char *bionic_inet_ntop(int af, const void *src, char *dst, socklen_t size) {
    int d = family_to_darwin(af);
    if (d < 0) {
        fail(97);
        return NULL;
    }
    const char *r = inet_ntop(d, src, dst, size);
    if (!r) ndk_fix_errno();
    return r;
}

// ---- eventfd -------------------------------------------------------------------------------------
enum { L_EFD_SEMAPHORE = 1, L_EFD_NONBLOCK = 0x800, L_EFD_CLOEXEC = 0x80000 };
typedef struct {
    int writeFd;
    uint64_t counter;
    int flags;
} EventFd;
#define MAX_EVENTFD 4096
static EventFd *g_eventfds[MAX_EVENTFD];
static pthread_mutex_t g_eventfd_lock = PTHREAD_MUTEX_INITIALIZER;

static EventFd *eventfd_of(int fd) { return fd >= 0 && fd < MAX_EVENTFD ? g_eventfds[fd] : NULL; }

NDK_EXPORT int bionic_eventfd(unsigned initval, int flags) {
    int p[2];
    if (pipe(p) < 0) RET(-1);
    if (p[0] >= MAX_EVENTFD) {
        close(p[0]);
        close(p[1]);
        return fail(24);  // EMFILE
    }
    fcntl(p[0], F_SETFL, O_NONBLOCK);  // (we wait ourselves when the app's fd is blocking)
    fcntl(p[1], F_SETFL, O_NONBLOCK);
    fcntl(p[1], F_SETFD, FD_CLOEXEC);
    if (flags & L_EFD_CLOEXEC) fcntl(p[0], F_SETFD, FD_CLOEXEC);
    EventFd *e = calloc(1, sizeof *e);
    e->writeFd = p[1];
    e->counter = initval;
    e->flags = flags;
    if (initval) (void)!write(p[1], "x", 1);
    pthread_mutex_lock(&g_eventfd_lock);
    g_eventfds[p[0]] = e;
    pthread_mutex_unlock(&g_eventfd_lock);
    return p[0];
}

/// read() on an eventfd: true if `fd` is one (the result in *ret).
bool ndk_eventfd_read(int fd, void *buf, size_t n, ssize_t *ret) {
    EventFd *e = eventfd_of(fd);
    if (!e) return false;
    if (n < 8) {
        *ret = fail(22);
        return true;
    }
    for (;;) {
        pthread_mutex_lock(&g_eventfd_lock);
        if (e->counter > 0) {
            uint64_t v = (e->flags & L_EFD_SEMAPHORE) ? 1 : e->counter;
            e->counter -= v;
            if (e->counter == 0) {
                char drain[16];
                while (read(fd, drain, sizeof drain) > 0) {}
            }
            pthread_mutex_unlock(&g_eventfd_lock);
            memcpy(buf, &v, 8);
            *ret = 8;
            return true;
        }
        pthread_mutex_unlock(&g_eventfd_lock);
        if (e->flags & L_EFD_NONBLOCK) {
            *ret = fail(11);  // EAGAIN
            return true;
        }
        struct pollfd p = {fd, POLLIN, 0};
        poll(&p, 1, -1);  // until a write makes the pipe readable
    }
}

/// write() on an eventfd: true if `fd` is one.
bool ndk_eventfd_write(int fd, const void *buf, size_t n, ssize_t *ret) {
    EventFd *e = eventfd_of(fd);
    if (!e) return false;
    uint64_t v;
    if (n < 8) {
        *ret = fail(22);
        return true;
    }
    memcpy(&v, buf, 8);
    if (v == UINT64_MAX) {
        *ret = fail(22);
        return true;
    }
    pthread_mutex_lock(&g_eventfd_lock);
    bool wasZero = e->counter == 0;
    e->counter += v;
    if (wasZero && v) (void)!write(e->writeFd, "x", 1);
    pthread_mutex_unlock(&g_eventfd_lock);
    *ret = 8;
    return true;
}

/// fcntl(F_SETFL/F_GETFL) on an eventfd: its blocking mode is ours to keep (the pipe never blocks).
bool ndk_eventfd_nonblock(int fd, int set, int *flags) {
    EventFd *e = eventfd_of(fd);
    if (!e) return false;
    if (set >= 0) e->flags = set ? (e->flags | L_EFD_NONBLOCK) : (e->flags & ~L_EFD_NONBLOCK);
    if (flags) *flags = (e->flags & L_EFD_NONBLOCK) ? 0x800 : 0;
    return true;
}

void ndk_eventfd_close(int fd) {
    EventFd *e = eventfd_of(fd);
    if (!e) return;
    ndk_timerfd_close(fd);
    pthread_mutex_lock(&g_eventfd_lock);
    g_eventfds[fd] = NULL;
    pthread_mutex_unlock(&g_eventfd_lock);
    close(e->writeFd);
    free(e);
}

NDK_EXPORT int bionic_eventfd_read(int fd, uint64_t *v) {
    ssize_t r;
    if (!ndk_eventfd_read(fd, v, 8, &r)) return fail(22);
    return r == 8 ? 0 : -1;
}
NDK_EXPORT int bionic_eventfd_write(int fd, uint64_t v) {
    ssize_t r;
    if (!ndk_eventfd_write(fd, &v, 8, &r)) return fail(22);
    return r == 8 ? 0 : -1;
}

// ---- epoll on kqueue ----------------------------------------------------------------------------
enum {
    EPOLLIN = 1, EPOLLPRI = 2, EPOLLOUT = 4, EPOLLERR = 8, EPOLLHUP = 0x10, EPOLLRDHUP = 0x2000,
    EPOLLONESHOT = 1u << 30, EPOLLET = 1u << 31,
};
typedef struct { uint32_t events; uint64_t data; } l_epoll_event;  // arm64: not packed, 16 bytes
_Static_assert(sizeof(l_epoll_event) == 16, "epoll_event");

typedef struct { int fd; uint32_t events; uint64_t data; } Interest;
typedef struct {
    pthread_mutex_t lock;
    Interest *items;
    int count, cap;
} Epoll;
#define MAX_EPOLL 4096
static Epoll *g_epolls[MAX_EPOLL];

static Epoll *epoll_of(int fd) { return fd >= 0 && fd < MAX_EPOLL ? g_epolls[fd] : NULL; }

NDK_EXPORT int bionic_epoll_create1(int flags) {
    int kq = kqueue();
    if (kq < 0) RET(kq);
    if (kq >= MAX_EPOLL) {
        close(kq);
        return fail(24);
    }
    if (flags & 0x80000) fcntl(kq, F_SETFD, FD_CLOEXEC);
    Epoll *e = calloc(1, sizeof *e);
    pthread_mutex_init(&e->lock, NULL);
    g_epolls[kq] = e;
    return kq;
}
NDK_EXPORT int bionic_epoll_create(int size) { return size <= 0 ? fail(22) : bionic_epoll_create1(0); }

void ndk_epoll_close(int fd) {
    Epoll *e = epoll_of(fd);
    if (!e) return;
    g_epolls[fd] = NULL;
    pthread_mutex_destroy(&e->lock);
    free(e->items);
    free(e);
}

static Interest *find_interest(Epoll *e, int fd) {
    for (int i = 0; i < e->count; i++)
        if (e->items[i].fd == fd) return &e->items[i];
    return NULL;
}

static int register_filters(int kq, int fd, uint32_t ev, bool add) {
    struct kevent k[2];
    int n = 0;
    uint16_t flags = add ? EV_ADD | EV_ENABLE : EV_DELETE;
    if (add) {
        if (ev & EPOLLET) flags |= EV_CLEAR;
        if (ev & EPOLLONESHOT) flags |= EV_DISPATCH;
    }
    if (!add || (ev & (EPOLLIN | EPOLLPRI | EPOLLRDHUP))) EV_SET(&k[n++], fd, EVFILT_READ, flags, 0, 0, NULL);
    if (!add || (ev & EPOLLOUT)) EV_SET(&k[n++], fd, EVFILT_WRITE, flags, 0, 0, NULL);
    if (n == 0) return 0;
    // EV_RECEIPT: per-filter results (a delete of an absent filter isn't an error here)
    for (int i = 0; i < n; i++) k[i].flags |= EV_RECEIPT;
    struct kevent out[2];
    int r = kevent(kq, k, n, out, n, NULL);
    if (r < 0) return -1;
    for (int i = 0; i < r; i++)
        if ((out[i].flags & EV_ERROR) && out[i].data != 0 && add) {
            errno = (int)out[i].data;
            return -1;
        }
    return 0;
}

NDK_EXPORT int bionic_epoll_ctl(int epfd, int op, int fd, l_epoll_event *ev) {
    Epoll *e = epoll_of(epfd);
    if (!e) return fail(9);  // EBADF
    pthread_mutex_lock(&e->lock);
    Interest *it = find_interest(e, fd);
    int r = 0;
    switch (op) {
    case 1:  // EPOLL_CTL_ADD
        if (it) {
            r = fail(17);  // EEXIST
            break;
        }
        if (register_filters(epfd, fd, ev->events, true) < 0) {
            ndk_fix_errno();
            r = -1;
            break;
        }
        if (e->count == e->cap) {
            e->cap = e->cap ? e->cap * 2 : 16;
            e->items = realloc(e->items, (size_t)e->cap * sizeof *e->items);
        }
        e->items[e->count++] = (Interest){fd, ev->events, ev->data};
        break;
    case 3:  // EPOLL_CTL_MOD
        if (!it) {
            r = fail(2);  // ENOENT
            break;
        }
        register_filters(epfd, fd, 0, false);
        if (register_filters(epfd, fd, ev->events, true) < 0) {
            ndk_fix_errno();
            r = -1;
            break;
        }
        it->events = ev->events;
        it->data = ev->data;
        break;
    case 2:  // EPOLL_CTL_DEL
        if (!it) {
            r = fail(2);
            break;
        }
        register_filters(epfd, fd, 0, false);
        *it = e->items[--e->count];
        break;
    default:
        r = fail(22);
    }
    pthread_mutex_unlock(&e->lock);
    return r;
}

NDK_EXPORT int bionic_epoll_wait(int epfd, l_epoll_event *events, int max, int timeout) {
    Epoll *e = epoll_of(epfd);
    if (!e) return fail(9);
    if (max <= 0) return fail(22);
    struct kevent k[128];
    int want = max * 2 < 128 ? max * 2 : 128;
    struct timespec ts, *tp = NULL;
    if (timeout >= 0) {
        ts.tv_sec = timeout / 1000;
        ts.tv_nsec = (long)(timeout % 1000) * 1000000L;
        tp = &ts;
    }
    int n = kevent(epfd, NULL, 0, k, want, tp);
    if (n < 0) RET(n);
    int out = 0, outFds[128];
    pthread_mutex_lock(&e->lock);
    for (int i = 0; i < n; i++) {
        int fd = (int)k[i].ident;
        Interest *it = find_interest(e, fd);
        if (!it) continue;  // removed meanwhile
        uint32_t ev = 0;
        if (k[i].filter == EVFILT_READ) {
            ev |= EPOLLIN & it->events;
            if (k[i].flags & EV_EOF) ev |= EPOLLRDHUP | ((it->events & EPOLLOUT) ? 0 : EPOLLHUP) | (EPOLLIN & it->events);
        } else if (k[i].filter == EVFILT_WRITE) {
            ev |= EPOLLOUT;
            if (k[i].flags & EV_EOF) ev |= EPOLLHUP;
        }
        if ((k[i].flags & EV_ERROR) || ((k[i].flags & EV_EOF) && k[i].fflags)) ev |= EPOLLERR;
        int j;  // one event per fd (its read and write filters fire separately)
        for (j = 0; j < out; j++)
            if (outFds[j] == fd) break;
        if (j < out) {
            events[j].events |= ev;
        } else if (out < max) {
            events[out].events = ev;
            events[out].data = it->data;
            outFds[out++] = fd;
        }
    }
    pthread_mutex_unlock(&e->lock);
    return out;
}
NDK_EXPORT int bionic_epoll_pwait(int epfd, l_epoll_event *events, int max, int timeout, const void *sigmask) {
    return bionic_epoll_wait(epfd, events, max, timeout);
}

// ---- libandroid's networks (android/multinetwork.h) ----------------------------------------------
// iOS routes by itself and there is one network to choose: choosing it is all that can be done.
static _Atomic uint64_t g_proc_network, g_proc_dns;
NDK_EXPORT int bionic_android_setsocknetwork(uint64_t network, int fd) { return 0; }
NDK_EXPORT int bionic_android_setprocnetwork(uint64_t network) { g_proc_network = network; return 0; }
NDK_EXPORT int bionic_android_getprocnetwork(uint64_t *network) { *network = g_proc_network; return 0; }
NDK_EXPORT int bionic_android_setprocdns(uint64_t network) { g_proc_dns = network; return 0; }
NDK_EXPORT int bionic_android_getprocdns(uint64_t *network) { *network = g_proc_dns; return 0; }
NDK_EXPORT int bionic_android_getaddrinfofornetwork(uint64_t network, const char *node, const char *service,
                                                    const struct addrinfo *hints, struct addrinfo **res) {
    return bionic_getaddrinfo(node, service, hints, res);
}
// Traffic counting per tag: nothing counts here.
NDK_EXPORT int bionic_android_tag_socket(int fd, uint32_t tag) { return 0; }
NDK_EXPORT int bionic_android_tag_socket_with_uid(int fd, uint32_t tag, uint32_t uid) { return 0; }
NDK_EXPORT int bionic_android_untag_socket(int fd) { return 0; }

// DNS questions of one's own: asked on a thread (libresolv), the answer waits in a socket.
struct dns_question {
    int fd;
    int type, class;
    bool once;         // ANDROID_RESOLV_NO_RETRY
    size_t length;     // of a ready-made question
    uint8_t *question;
    char name[1025];
};
static void *ask_dns(void *arg) {
    struct dns_question *q = arg;
    struct { int32_t rcode; uint8_t answer[8192]; } *a = calloc(1, sizeof *a);
    struct __res_state state = {0};  // (res_query() and the like share one: not for two threads)
    int n = -1;
    if (res_ninit(&state) == 0) {
        uint8_t made[1280];
        const uint8_t *question = q->question ? q->question : made;
        int length = q->question ? (int)q->length
                                 : res_nmkquery(&state, 0 /* QUERY */, q->name, q->class, q->type, NULL, 0, NULL, made, sizeof made);
        if (q->once) state.retry = 1;
        if (length > 0) n = res_nsend(&state, question, length, a->answer, sizeof a->answer);
        res_ndestroy(&state);
    }
    a->rcode = n < 12 ? -110 /* ETIMEDOUT */ : a->answer[3] & 15;
    if (n < 12) n = 0;
    size_t size = sizeof a->rcode + (size_t)(n > (int)sizeof a->answer ? (int)sizeof a->answer : n);
    for (size_t at = 0; at < size;) {
        ssize_t w = write(q->fd, (char *)a + at, size - at);
        if (w <= 0) break;
        at += (size_t)w;
    }
    close(q->fd);
    free(a);
    free(q->question);
    free(q);
    return NULL;
}
static int start_dns(struct dns_question *q) {
    int fds[2];
    pthread_t t;
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, fds) != 0) {
        free(q->question);
        free(q);
        return -24;  // EMFILE
    }
    int on = 1;
    setsockopt(fds[1], SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
    q->fd = fds[1];
    if (pthread_create(&t, NULL, ask_dns, q) != 0) {
        close(fds[0]);
        close(fds[1]);
        free(q->question);
        free(q);
        return -11;  // EAGAIN
    }
    pthread_detach(t);
    return fds[0];
}
NDK_EXPORT int bionic_android_res_nquery(uint64_t network, const char *name, int class, int type, uint32_t flags) {
    if (!name || strlen(name) >= sizeof((struct dns_question *)0)->name) return -22;
    struct dns_question *q = calloc(1, sizeof *q);
    q->class = class;
    q->type = type;
    q->once = flags & 1;
    strcpy(q->name, name);
    return start_dns(q);
}
NDK_EXPORT int bionic_android_res_nsend(uint64_t network, const uint8_t *msg, size_t length, uint32_t flags) {
    if (!msg || length < 12 || length > 8192) return -22;
    struct dns_question *q = calloc(1, sizeof *q);
    q->question = malloc(length);
    memcpy(q->question, msg, length);
    q->length = length;
    q->once = flags & 1;
    return start_dns(q);
}
NDK_EXPORT int bionic_android_res_nresult(int fd, int *rcode, uint8_t *answer, size_t size) {
    int32_t code = 0;
    uint8_t rest[8192];
    size_t got = 0, n = 0;
    ssize_t r;
    while (got < sizeof code && (r = read(fd, (char *)&code + got, sizeof code - got)) > 0) got += (size_t)r;
    while (got == sizeof code && n < sizeof rest && (r = read(fd, rest + n, sizeof rest - n)) > 0) n += (size_t)r;
    close(fd);
    if (got < sizeof code) return -5;  // EIO
    if (code < 0) return code;
    if (rcode) *rcode = code;
    if (n > size) return -90;  // EMSGSIZE
    memcpy(answer, rest, n);
    return (int)n;
}
NDK_EXPORT void bionic_android_res_cancel(int fd) { close(fd); }

// libc's own (resolv.h): the same BIND functions, under their Darwin names. bionic has a state for
// each thread, Darwin one for all: each question gets its own here.
NDK_EXPORT int bionic_res_init(void) { return 0; }
typedef int ask_fn(res_state, const char *, int, int, uint8_t *, int);
static int ask_now(ask_fn *ask, const char *name, int class, int type, uint8_t *answer, int size) {
    struct __res_state state = {0};
    if (res_ninit(&state) != 0) return -1;
    int n = ask(&state, name, class, type, answer, size);
    int why = state.res_h_errno;
    res_ndestroy(&state);
    if (n < 0) h_errno = why;
    return n;
}
NDK_EXPORT int bionic_res_query(const char *name, int class, int type, uint8_t *answer, int size) {
    return ask_now(res_nquery, name, class, type, answer, size);
}
NDK_EXPORT int bionic_res_search(const char *name, int class, int type, uint8_t *answer, int size) {
    return ask_now(res_nsearch, name, class, type, answer, size);
}
NDK_EXPORT int bionic_res_mkquery(int op, const char *name, int class, int type, const uint8_t *data, int length,
                                  const uint8_t *rr, uint8_t *out, int size) {
    return res_mkquery(op, name, class, type, data, length, rr, out, size);
}
NDK_EXPORT int bionic_dn_expand(const uint8_t *msg, const uint8_t *end, const uint8_t *in, char *out, int size) {
    return dn_expand(msg, end, in, out, size);
}
NDK_EXPORT int bionic_dn_comp(const char *in, uint8_t *out, int size, uint8_t **ptrs, uint8_t **last) {
    return dn_comp(in, out, size, ptrs, last);
}
NDK_EXPORT int bionic_dn_skipname(const uint8_t *at, const uint8_t *end) { return dn_skipname(at, end); }

// ---- interfaces: getifaddrs, names ----------------------------------------------------------------

struct l_ifaddrs {
    struct l_ifaddrs *next;
    char *name;
    unsigned flags;
    void *addr, *netmask, *other;  // (sockaddrs in Linux's layout; `other`: broadcast or peer)
    void *data;
};
struct ifaddrs_block {  // one allocation each
    struct l_ifaddrs i;
    uint8_t addr[28], netmask[28], other[28];
    char name[IFNAMSIZ];
};
NDK_EXPORT int bionic_getifaddrs(struct l_ifaddrs **out) {
    struct ifaddrs *all;
    if (getifaddrs(&all) != 0) RET(-1);
    struct l_ifaddrs *first = NULL, **last = &first;
    for (struct ifaddrs *a = all; a; a = a->ifa_next) {
        // (Addresses of the hardware, AF_LINK here, AF_PACKET there, are not for Android's apps either.)
        if (!a->ifa_addr || (a->ifa_addr->sa_family != AF_INET && a->ifa_addr->sa_family != AF_INET6)) continue;
        struct ifaddrs_block *b = calloc(1, sizeof *b);
        socklen_t n = sizeof b->addr;
        addr_to_linux(a->ifa_addr, b->addr, &n);
        b->i.addr = b->addr;
        if (a->ifa_netmask) {
            struct sockaddr_storage m = {0};
            memcpy(&m, a->ifa_netmask, a->ifa_netmask->sa_len < sizeof m ? a->ifa_netmask->sa_len : sizeof m);
            m.ss_family = a->ifa_addr->sa_family;
            n = sizeof b->netmask;
            addr_to_linux((struct sockaddr *)&m, b->netmask, &n);
            b->i.netmask = b->netmask;
        }
        if (a->ifa_dstaddr && a->ifa_flags & (IFF_BROADCAST | IFF_POINTOPOINT)) {
            n = sizeof b->other;
            addr_to_linux(a->ifa_dstaddr, b->other, &n);
            b->i.other = b->other;
        }
        strlcpy(b->name, a->ifa_name, sizeof b->name);
        b->i.name = b->name;
        b->i.flags = (a->ifa_flags & 0x3ff) | (a->ifa_flags & IFF_MULTICAST ? 0x1000 : 0);  // (the lower ones are the same)
        *last = &b->i;
        last = &b->i.next;
    }
    freeifaddrs(all);
    *out = first;
    return 0;
}
NDK_EXPORT void bionic_freeifaddrs(struct l_ifaddrs *a) {
    while (a) {
        struct l_ifaddrs *next = a->next;
        free(a);
        a = next;
    }
}
NDK_EXPORT unsigned bionic_if_nametoindex(const char *name) { unsigned r = if_nametoindex(name); if (!r) errno = 19; return r; }  // ENODEV
NDK_EXPORT char *bionic_if_indextoname(unsigned i, char *name) { char *r = if_indextoname(i, name); if (!r) errno = 6; return r; }  // ENXIO
NDK_EXPORT struct if_nameindex *bionic_if_nameindex(void) { return if_nameindex(); }
NDK_EXPORT void bionic_if_freenameindex(struct if_nameindex *i) { if_freenameindex(i); }
NDK_EXPORT const struct in6_addr bionic_in6addr_any = IN6ADDR_ANY_INIT, bionic_in6addr_loopback = IN6ADDR_LOOPBACK_INIT;

// ---- several messages at once ----------------------------------------------------------------------

typedef struct { l_msghdr hdr; unsigned len; } l_mmsghdr;
NDK_EXPORT int bionic_sendmmsg(int fd, l_mmsghdr *m, unsigned n, int flags) {
    for (unsigned i = 0; i < n; i++) {
        ssize_t r = bionic_sendmsg(fd, &m[i].hdr, flags);
        if (r < 0) return i ? (int)i : -1;
        m[i].len = (unsigned)r;
    }
    return (int)n;
}
NDK_EXPORT int bionic_recvmmsg(int fd, l_mmsghdr *m, unsigned n, int flags, const struct timespec *timeout) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    int64_t end = timeout ? (now.tv_sec + timeout->tv_sec) * 1000000000LL + now.tv_nsec + timeout->tv_nsec : 0;
    bool one = flags & 0x10000;  // MSG_WAITFORONE
    flags &= ~0x10000;
    for (unsigned i = 0; i < n; i++) {
        ssize_t r = bionic_recvmsg(fd, &m[i].hdr, one && i ? flags | 0x40 : flags);  // MSG_DONTWAIT
        if (r < 0) return i ? (int)i : -1;
        m[i].len = (unsigned)r;
        clock_gettime(CLOCK_MONOTONIC, &now);
        if (timeout && now.tv_sec * 1000000000LL + now.tv_nsec >= end) return (int)i + 1;
    }
    return (int)n;
}

// ---- names, addresses, byte order ----------------------------------------------------------------------

static int hostent_into(struct hostent *h, struct hostent *o, char *buf, size_t n, struct hostent **result, int *herr) {
    *result = NULL;
    if (!h) {
        if (herr) *herr = h_errno;
        return h_errno == TRY_AGAIN ? 11 : 2;  // EAGAIN, ENOENT
    }
    int names = 0, addrs = 0;
    size_t text = strlen(h->h_name) + 1;
    while (h->h_aliases && h->h_aliases[names]) text += strlen(h->h_aliases[names++]) + 1;
    while (h->h_addr_list && h->h_addr_list[addrs]) addrs++;
    size_t pad = -(uintptr_t)buf & 7;
    if (pad + (size_t)(names + addrs + 2) * 8 + (size_t)(addrs * h->h_length) + text > n) return 34;  // ERANGE
    char **p = (char **)(buf + pad), *at = (char *)(p + names + addrs + 2);
    *o = *h;
    o->h_aliases = p;
    o->h_addr_list = p + names + 1;
    for (int i = 0; i < addrs; i++, at += h->h_length) o->h_addr_list[i] = memcpy(at, h->h_addr_list[i], (size_t)h->h_length);
    o->h_addr_list[addrs] = NULL;
    for (int i = 0; i < names; i++) { o->h_aliases[i] = strcpy(at, h->h_aliases[i]); at += strlen(at) + 1; }
    o->h_aliases[names] = NULL;
    o->h_name = strcpy(at, h->h_name);
    *result = o;
    return 0;
}
static pthread_mutex_t g_hostent_lock = PTHREAD_MUTEX_INITIALIZER;
NDK_EXPORT int bionic_gethostbyname2_r(const char *name, int af, struct hostent *o, char *buf, size_t n, struct hostent **result, int *herr) {
    pthread_mutex_lock(&g_hostent_lock);
    int r = hostent_into(bionic_gethostbyname2(name, af), o, buf, n, result, herr);
    pthread_mutex_unlock(&g_hostent_lock);
    return r;
}
NDK_EXPORT int bionic_gethostbyname_r(const char *name, struct hostent *o, char *buf, size_t n, struct hostent **result, int *herr) {
    return bionic_gethostbyname2_r(name, L_AF_INET, o, buf, n, result, herr);
}
NDK_EXPORT int bionic_gethostbyaddr_r(const void *addr, socklen_t len, int type, struct hostent *o, char *buf, size_t n, struct hostent **result, int *herr) {
    pthread_mutex_lock(&g_hostent_lock);
    int r = hostent_into(bionic_gethostbyaddr(addr, len, type), o, buf, n, result, herr);
    pthread_mutex_unlock(&g_hostent_lock);
    return r;
}
NDK_EXPORT int *bionic___get_h_errno(void) { return &h_errno; }
NDK_EXPORT uint32_t bionic_htonl(uint32_t v) { return __builtin_bswap32(v); }
NDK_EXPORT uint32_t bionic_ntohl(uint32_t v) { return __builtin_bswap32(v); }
NDK_EXPORT uint16_t bionic_htons(uint16_t v) { return __builtin_bswap16(v); }
NDK_EXPORT uint16_t bionic_ntohs(uint16_t v) { return __builtin_bswap16(v); }
NDK_EXPORT char *bionic_ether_ntoa_r(const uint8_t *a, char *b) {
    snprintf(b, 18, "%02x:%02x:%02x:%02x:%02x:%02x", a[0], a[1], a[2], a[3], a[4], a[5]);
    return b;
}
NDK_EXPORT char *bionic_ether_ntoa(const uint8_t *a) { static char b[18]; return bionic_ether_ntoa_r(a, b); }
NDK_EXPORT uint8_t *bionic_ether_aton_r(const char *s, uint8_t *a) {
    unsigned v[6];
    if (sscanf(s, "%x:%x:%x:%x:%x:%x", v, v + 1, v + 2, v + 3, v + 4, v + 5) != 6) return NULL;
    for (int i = 0; i < 6; i++) a[i] = (uint8_t)v[i];
    return a;
}
NDK_EXPORT uint8_t *bionic_ether_aton(const char *s) { static uint8_t a[6]; return bionic_ether_aton_r(s, a); }

// <arpa/nameser.h>: Darwin's resolver is the same BIND code, under names of its own.
NDK_EXPORT unsigned bionic_ns_get16(const uint8_t *p) { return ns_get16(p); }
NDK_EXPORT unsigned long bionic_ns_get32(const uint8_t *p) { return ns_get32(p); }
NDK_EXPORT void bionic_ns_put16(unsigned v, uint8_t *p) { ns_put16((uint16_t)v, p); }
NDK_EXPORT void bionic_ns_put32(unsigned long v, uint8_t *p) { ns_put32(v, p); }
NDK_EXPORT uint16_t bionic__getshort(const uint8_t *p) { return (uint16_t)ns_get16(p); }
NDK_EXPORT uint32_t bionic__getlong(const uint8_t *p) { return (uint32_t)ns_get32(p); }
NDK_EXPORT void bionic___putshort(uint16_t v, uint8_t *p) { ns_put16(v, p); }
NDK_EXPORT void bionic___putlong(uint32_t v, uint8_t *p) { ns_put32(v, p); }
NDK_EXPORT int bionic_ns_initparse(const uint8_t *msg, int n, ns_msg *h) { RET(ns_initparse(msg, n, h)); }
NDK_EXPORT int bionic_ns_skiprr(const uint8_t *p, const uint8_t *end, ns_sect s, int n) { RET(ns_skiprr(p, end, s, n)); }
NDK_EXPORT int bionic_ns_parserr(ns_msg *h, ns_sect s, int n, ns_rr *rr) { RET(ns_parserr(h, s, n, rr)); }
NDK_EXPORT int bionic_ns_msg_getflag(ns_msg h, int flag) { return ns_msg_getflag(h, flag); }
NDK_EXPORT int bionic_ns_sprintrr(const ns_msg *h, const ns_rr *rr, const char *ctx, const char *origin, char *b, size_t n) { RET(ns_sprintrr(h, rr, ctx, origin, b, n)); }
NDK_EXPORT int bionic_ns_format_ttl(unsigned long t, char *b, size_t n) { RET(ns_format_ttl(t, b, n)); }
NDK_EXPORT int bionic_ns_name_ntop(const uint8_t *s, char *d, size_t n) { RET(ns_name_ntop(s, d, n)); }
NDK_EXPORT int bionic_ns_name_pton(const char *s, uint8_t *d, size_t n) { RET(ns_name_pton(s, d, n)); }
NDK_EXPORT int bionic_ns_name_unpack(const uint8_t *m, const uint8_t *e, const uint8_t *s, uint8_t *d, size_t n) { RET(ns_name_unpack(m, e, s, d, n)); }
NDK_EXPORT int bionic_ns_name_pack(const uint8_t *s, uint8_t *d, int n, const uint8_t **p, const uint8_t **l) { RET(ns_name_pack(s, d, n, p, l)); }
NDK_EXPORT int bionic_ns_name_uncompress(const uint8_t *m, const uint8_t *e, const uint8_t *s, char *d, size_t n) { RET(ns_name_uncompress(m, e, s, d, n)); }
NDK_EXPORT int bionic_ns_name_compress(const char *s, uint8_t *d, size_t n, const uint8_t **p, const uint8_t **l) { RET(ns_name_compress(s, d, n, p, l)); }
NDK_EXPORT int bionic_ns_name_skip(const uint8_t **p, const uint8_t *e) { RET(ns_name_skip(p, e)); }
NDK_EXPORT int bionic_ns_samename(const char *a, const char *b) { RET(ns_samename(a, b)); }
NDK_EXPORT int bionic_ns_makecanon(const char *s, char *d, size_t n) { RET(ns_makecanon(s, d, n)); }
NDK_EXPORT int bionic___b64_ntop(const uint8_t *s, size_t n, char *d, size_t m) { return b64_ntop(s, n, d, m); }
NDK_EXPORT int bionic___b64_pton(const char *s, uint8_t *d, size_t m) { return b64_pton(s, d, m); }
NDK_EXPORT int bionic___dn_comp(const char *in, uint8_t *out, int size, uint8_t **ptrs, uint8_t **last) { return bionic_dn_comp(in, out, size, ptrs, last); }
NDK_EXPORT int bionic___dn_skipname(const uint8_t *at, const uint8_t *end) { return bionic_dn_skipname(at, end); }
NDK_EXPORT void *bionic___cmsg_nxthdr(void *msg, void *cmsg) {
    l_msghdr *m = msg;
    size_t *c = cmsg;  // {size_t len; int level, type;}
    uint8_t *next = (uint8_t *)cmsg + ((*c + 7) & ~(size_t)7);
    size_t used = (size_t)(next - (uint8_t *)m->control) + 16;
    return used > m->controllen ? NULL : next;
}
