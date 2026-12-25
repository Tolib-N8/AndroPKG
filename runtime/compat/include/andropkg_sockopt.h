// andropkg: Linux's socket options on Darwin's sockets, for libcore (java.net, NIO, Os) and the NDK layer.
//
// Java's sockets are IPv6 ones that carry IPv4, too. Linux gives such a socket the options of both; Darwin refuses
// IPv4's (EINVAL), but IPv6's count for both there, and an IPv4 group is joined as ::ffff:a.b.c.d.
#pragma once
#include <errno.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <string.h>
#include <sys/socket.h>

#ifndef IPV6_TCLASS
#define IPV6_TCLASS 36  // (in6.h has it only for those who ask for RFC 3542)
#endif

/// Darwin's level and number of an option of Linux's: those that NIO's SocketOptionRegistry was generated with.
static inline void andropkg_option_from_linux(int* level, int* opt) {
  if (*level == 1) {
    static const struct { int from, to; } k[] = {{2, SO_REUSEADDR}, {6, SO_BROADCAST}, {7, SO_SNDBUF}, {8, SO_RCVBUF},
                                                 {9, SO_KEEPALIVE}, {10, SO_OOBINLINE}, {13, SO_LINGER}};
    *level = SOL_SOCKET;
    for (unsigned i = 0; i < sizeof k / sizeof *k; i++) {
      if (k[i].from != *opt) continue;
      *opt = k[i].to;
      break;
    }
  } else if (*level == IPPROTO_IP) {
    *opt = *opt == 1 ? IP_TOS : *opt == 32 ? IP_MULTICAST_IF : *opt == 33 ? IP_MULTICAST_TTL : *opt == 34 ? IP_MULTICAST_LOOP : *opt;
  } else if (*level == IPPROTO_IPV6) {
    *opt = *opt == 67 ? IPV6_TCLASS : *opt == 17 ? IPV6_MULTICAST_IF : *opt == 18 ? IPV6_MULTICAST_HOPS
           : *opt == 19 ? IPV6_MULTICAST_LOOP : *opt;
  }
}

static inline int andropkg_socket_is(int fd, int family) {
  struct sockaddr_storage a;
  socklen_t n = sizeof a;
  const int e = errno;
  const int is = getsockname(fd, (struct sockaddr*)&a, &n) == 0 && a.ss_family == family;
  errno = e;
  return is;
}

/// The interface that has an IPv4 address (0: none).
static inline unsigned andropkg_interface_of(struct in_addr a) {
  unsigned index = 0;
  struct ifaddrs *all = NULL, *i;
  if (a.s_addr == 0 || getifaddrs(&all) != 0) return 0;
  for (i = all; i && !index; i = i->ifa_next) {
    if (i->ifa_addr && i->ifa_addr->sa_family == AF_INET && ((struct sockaddr_in*)(void*)i->ifa_addr)->sin_addr.s_addr == a.s_addr) {
      index = if_nametoindex(i->ifa_name);
    }
  }
  freeifaddrs(all);
  return index;
}

/// Where a group of IPv6 is joined if nobody says it (Linux: where a route leads; Darwin wants to be told).
static inline unsigned andropkg_group_interface(int fd) {
  unsigned index = 0;
  socklen_t n = sizeof index;
  if (getsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_IF, &index, &n) == 0 && index) return index;
  struct ifaddrs *all = NULL, *i;
  if (getifaddrs(&all) != 0) return 0;
  index = 0;
  for (i = all; i && !index; i = i->ifa_next) {
    const unsigned want = IFF_UP | IFF_RUNNING | IFF_MULTICAST;
    if (i->ifa_addr && i->ifa_addr->sa_family == AF_INET6 && (i->ifa_flags & want) == want &&
        !(i->ifa_flags & (IFF_LOOPBACK | IFF_POINTOPOINT)) && !strncmp(i->ifa_name, "en", 2)) {
      index = if_nametoindex(i->ifa_name);
    }
  }
  freeifaddrs(all);
  return index;
}

/// Linux's connect() to an address of no family: the socket of UDP is nobody's again.
static inline int andropkg_disconnect(int fd) {
  return disconnectx(fd, SAE_ASSOCID_ANY, SAE_CONNID_ANY) == 0 || errno == ENOTCONN ? 0 : -1;
}

/// The IPv6 option that does what one of IPv4 does (0: none).
static inline int andropkg_six_option(int opt) {
  switch (opt) {
    case IP_TTL: return IPV6_UNICAST_HOPS;
    case IP_TOS: return IPV6_TCLASS;
    case IP_MULTICAST_TTL: return IPV6_MULTICAST_HOPS;
    case IP_MULTICAST_LOOP: return IPV6_MULTICAST_LOOP;
  }
  return 0;
}

static inline int andropkg_setsockopt(int fd, int level, int opt, const void* val, socklen_t len) {
  if (level == SOL_SOCKET) {
    // (Seconds, as on Linux: Darwin's SO_LINGER counts in ticks.)
    if (opt == SO_LINGER) return setsockopt(fd, level, SO_LINGER_SEC, val, len);
    int r = setsockopt(fd, level, opt, val, len);
    int v = 0;
    if (len >= sizeof v) memcpy(&v, val, sizeof v);
    if ((opt == SO_SNDBUF || opt == SO_RCVBUF) && r != 0 && errno == ENOBUFS) {  // (Linux gives what it can)
      for (; r != 0 && errno == ENOBUFS && v > 4096;) {
        v /= 2;
        r = setsockopt(fd, level, opt, &v, sizeof v);
      }
    } else if (opt == SO_REUSEADDR && r == 0) {  // Linux's lets several have a port of UDP, Darwin's only a group's.
      int type = 0;
      socklen_t n = sizeof type;
      if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &n) == 0 && type == SOCK_DGRAM) {
        setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, val, len);
      }
    }
    return r;
  }
  if (level == IPPROTO_IPV6) {
    struct group_req g;
    const int request = (opt == MCAST_JOIN_GROUP || opt == MCAST_LEAVE_GROUP) && len >= sizeof g;
    if (request) {
      memcpy(&g, val, sizeof g);
      if (g.gr_group.ss_family == AF_INET6) g.gr_group.ss_len = sizeof(struct sockaddr_in6);  // (Linux has no such field)
      val = &g;
      len = sizeof g;
    }
    const int r = setsockopt(fd, level, opt, val, len);
    if (r == 0 || (errno != EINVAL && errno != EADDRNOTAVAIL)) return r;
    if (request) {
      if (g.gr_interface == 0 && (g.gr_interface = andropkg_group_interface(fd)) != 0) return setsockopt(fd, level, opt, &g, sizeof g);
    } else if ((opt == IPV6_JOIN_GROUP || opt == IPV6_LEAVE_GROUP) && len >= sizeof(struct ipv6_mreq)) {
      struct ipv6_mreq m;
      memcpy(&m, val, sizeof m);
      if (m.ipv6mr_interface == 0 && (m.ipv6mr_interface = andropkg_group_interface(fd)) != 0) return setsockopt(fd, level, opt, &m, sizeof m);
    }
    errno = EINVAL;
    return r;
  }
  if (level != IPPROTO_IP) return setsockopt(fd, level, opt, val, len);
  if (opt == IP_MULTICAST_ALL) return 0;  // (a socket gets what is sent to its own groups)
  if (!andropkg_socket_is(fd, AF_INET6)) return setsockopt(fd, level, opt, val, len);
  const int six = andropkg_six_option(opt);
  if (six) {
    int v = 0;
    if (len >= sizeof v) memcpy(&v, val, sizeof v);
    else if (len > 0) v = *(const unsigned char*)val;
    return setsockopt(fd, IPPROTO_IPV6, six, &v, sizeof v);
  }
  struct ip_mreqn q;  // (its beginning is an ip_mreq)
  struct in_addr group;
  unsigned index;
  int join;
  memset(&q, 0, sizeof q);
  if (opt == IP_MULTICAST_IF) {
    if (len < sizeof(struct in_addr)) return setsockopt(fd, level, opt, val, len);
    if (len < sizeof(struct ip_mreq)) memcpy(&q.imr_address, val, sizeof q.imr_address);
    else memcpy(&q, val, len < sizeof q ? len : sizeof q);
    index = q.imr_ifindex ? (unsigned)q.imr_ifindex : andropkg_interface_of(q.imr_address);
    return setsockopt(fd, IPPROTO_IPV6, IPV6_MULTICAST_IF, &index, sizeof index);
  }
  if ((opt == IP_ADD_MEMBERSHIP || opt == IP_DROP_MEMBERSHIP) && len >= sizeof(struct ip_mreq)) {
    memcpy(&q, val, len < sizeof q ? len : sizeof q);
    group = q.imr_multiaddr;
    index = q.imr_ifindex ? (unsigned)q.imr_ifindex : andropkg_interface_of(q.imr_address);
    join = opt == IP_ADD_MEMBERSHIP;
  } else if ((opt == MCAST_JOIN_GROUP || opt == MCAST_LEAVE_GROUP) && len >= sizeof(struct group_req)) {
    struct group_req g;
    struct sockaddr_in a;
    memcpy(&g, val, sizeof g);
    memcpy(&a, &g.gr_group, sizeof a);
    group = a.sin_addr;
    index = g.gr_interface;
    join = opt == MCAST_JOIN_GROUP;
  } else {
    return setsockopt(fd, level, opt, val, len);
  }
  struct ipv6_mreq m;
  memset(&m, 0, sizeof m);
  m.ipv6mr_multiaddr.s6_addr[10] = m.ipv6mr_multiaddr.s6_addr[11] = 0xff;
  memcpy(&m.ipv6mr_multiaddr.s6_addr[12], &group, sizeof group);
  m.ipv6mr_interface = index;
  return setsockopt(fd, IPPROTO_IPV6, join ? IPV6_JOIN_GROUP : IPV6_LEAVE_GROUP, &m, sizeof m);
}

static inline int andropkg_getsockopt(int fd, int level, int opt, void* val, socklen_t* len) {
  if (level == SOL_SOCKET && opt == SO_LINGER) return getsockopt(fd, level, SO_LINGER_SEC, val, len);
  if (level != IPPROTO_IP || !val || !len || *len == 0) return getsockopt(fd, level, opt, val, len);
  int v = 0;
  if (opt != IP_MULTICAST_ALL) {
    const int six = andropkg_six_option(opt);
    if ((!six && opt != IP_MULTICAST_IF) || !andropkg_socket_is(fd, AF_INET6)) return getsockopt(fd, level, opt, val, len);
    socklen_t n = sizeof v;
    // (IP_MULTICAST_IF: Linux says 0.0.0.0, too, if it was chosen by its number.)
    if (six && getsockopt(fd, IPPROTO_IPV6, six, &v, &n) != 0) return -1;
  }
  if (*len < sizeof v) {
    *(unsigned char*)val = (unsigned char)v;
    *len = 1;
  } else {
    memcpy(val, &v, sizeof v);
    *len = sizeof v;
  }
  return 0;
}
