// andropkg host — the network iOS uses at the moment, for dev.andropkg.system
// ConnectivityManagerImpl (which has the format): "net=wifi,if=en0,ip=192.168.1.5/24,gw=...".
#import <CoreTelephony/CTTelephonyNetworkInfo.h>
#import <Foundation/Foundation.h>
#import <Network/Network.h>
#include <arpa/inet.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <resolv.h>
#include <sys/sysctl.h>

#include <vector>

#import "PhoneNetwork.h"

static int PrefixLength(const sockaddr* mask, const uint8_t* bytes, int size) {
  if (mask == nullptr) return size * 8;
  int bits = 0;
  for (int i = 0; i < size; i++) bits += __builtin_popcount(bytes[i]);
  return bits;
}

// ",ip=<address>/<prefix length>" for each address of the interface.
static NSString* Addresses(const char* interface) {
  NSMutableString* s = [NSMutableString string];
  ifaddrs* all = nullptr;
  if (getifaddrs(&all) != 0) return s;
  for (ifaddrs* a = all; a != nullptr; a = a->ifa_next) {
    if (a->ifa_addr == nullptr || strcmp(a->ifa_name, interface) != 0) continue;
    char text[INET6_ADDRSTRLEN] = "";
    if (a->ifa_addr->sa_family == AF_INET) {
      auto* mask = reinterpret_cast<sockaddr_in*>(a->ifa_netmask);
      inet_ntop(AF_INET, &reinterpret_cast<sockaddr_in*>(a->ifa_addr)->sin_addr, text, sizeof text);
      [s appendFormat:@",ip=%s/%d", text,
                      PrefixLength(a->ifa_netmask, mask ? reinterpret_cast<uint8_t*>(&mask->sin_addr) : nullptr, 4)];
    } else if (a->ifa_addr->sa_family == AF_INET6) {
      in6_addr address = reinterpret_cast<sockaddr_in6*>(a->ifa_addr)->sin6_addr;
      if (IN6_IS_ADDR_LINKLOCAL(&address)) address.s6_addr[2] = address.s6_addr[3] = 0;  // (KAME keeps the scope there)
      auto* mask = reinterpret_cast<sockaddr_in6*>(a->ifa_netmask);
      inet_ntop(AF_INET6, &address, text, sizeof text);
      [s appendFormat:@",ip=%s/%d", text, PrefixLength(a->ifa_netmask, mask ? mask->sin6_addr.s6_addr : nullptr, 16)];
    }
  }
  freeifaddrs(all);
  return s;
}

// <net/route.h> is not in iOS's SDK.
struct RouteMessage {
  uint16_t length;
  uint8_t version, type;
  uint16_t interface;
  int32_t flags, addresses, pid, seq, error, use;
  uint32_t inits, metrics[14];
};
static constexpr int kRouteGateway = 2 /* RTF_GATEWAY */, kHasDestination = 1 /* RTA_DST */, kHasGateway = 2 /* RTA_GATEWAY */;

// ",gw=<address>": the interface's default IPv4 route. (nw_path_enumerate_gateways has none.)
static NSString* Gateway(const char* interface) {
  int name[] = {CTL_NET, PF_ROUTE, 0, AF_INET, NET_RT_FLAGS, kRouteGateway};
  size_t size = 0;
  if (sysctl(name, 6, nullptr, &size, nullptr, 0) != 0 || size == 0) return @"";
  std::vector<uint8_t> table(size += 1024);
  if (sysctl(name, 6, table.data(), &size, nullptr, 0) != 0) return @"";
  unsigned index = if_nametoindex(interface);
  for (size_t at = 0; at + sizeof(RouteMessage) <= size;) {
    auto* m = reinterpret_cast<const RouteMessage*>(&table[at]);
    if (m->length == 0) break;
    at += m->length;
    if (m->interface != index || (m->addresses & (kHasDestination | kHasGateway)) != (kHasDestination | kHasGateway)) continue;
    auto* to = reinterpret_cast<const sockaddr_in*>(m + 1);
    size_t step = to->sin_len == 0 ? 4 : (to->sin_len + 3) & ~3;
    auto* by = reinterpret_cast<const sockaddr_in*>(reinterpret_cast<const uint8_t*>(to) + step);
    if (by->sin_family != AF_INET || (to->sin_len > 4 && to->sin_addr.s_addr != 0)) continue;
    char text[INET_ADDRSTRLEN] = "";
    inet_ntop(AF_INET, &by->sin_addr, text, sizeof text);
    return [NSString stringWithFormat:@",gw=%s", text];
  }
  return @"";
}

static NSString* DnsServers() {
  NSMutableString* s = [NSMutableString string];
  struct __res_state state = {};
  if (res_ninit(&state) != 0) return s;
  union res_sockaddr_union servers[MAXNS];
  int n = res_getservers(&state, servers, MAXNS);
  for (int i = 0; i < n; i++) {
    char text[INET6_ADDRSTRLEN] = "";
    if (servers[i].sin.sin_family == AF_INET) inet_ntop(AF_INET, &servers[i].sin.sin_addr, text, sizeof text);
    else if (servers[i].sin.sin_family == AF_INET6) inet_ntop(AF_INET6, &servers[i].sin6.sin6_addr, text, sizeof text);
    if (text[0]) [s appendFormat:@",dns=%s", text];
  }
  res_ndestroy(&state);
  return s;
}

static NSString* RadioTechnology() {
  static CTTelephonyNetworkInfo* info = [CTTelephonyNetworkInfo new];
  NSString* t = info.serviceCurrentRadioAccessTechnology[info.dataServiceIdentifier ?: @""];
  if (t == nil) return @"";
  if ([t isEqualToString:CTRadioAccessTechnologyNR] || [t isEqualToString:CTRadioAccessTechnologyNRNSA]) return @",tech=nr";
  if ([t isEqualToString:CTRadioAccessTechnologyLTE]) return @",tech=lte";
  if ([t isEqualToString:CTRadioAccessTechnologyGPRS] || [t isEqualToString:CTRadioAccessTechnologyEdge]) return @",tech=2g";
  return @",tech=3g";
}

static NSString* Describe(nw_path_t path) {
  if (nw_path_get_status(path) != nw_path_status_satisfied) return @"net=none";
  bool cell = nw_path_uses_interface_type(path, nw_interface_type_cellular);
  bool wired = nw_path_uses_interface_type(path, nw_interface_type_wired);
  // (A VPN's own interface comes first; what is under it is what apps mean by "on Wi-Fi".)
  nw_interface_type_t type = cell ? nw_interface_type_cellular : wired ? nw_interface_type_wired : nw_interface_type_wifi;
  __block NSString* interface = nil;
  nw_path_enumerate_interfaces(path, ^bool(nw_interface_t i) {
    if (nw_interface_get_type(i) != type) return true;
    interface = @(nw_interface_get_name(i));
    return false;
  });
  NSMutableString* s = [NSMutableString stringWithFormat:@"net=%s", cell ? "cell" : wired ? "wired" : "wifi"];
  if (nw_path_is_expensive(path)) [s appendString:@",metered"];
  if (nw_path_is_constrained(path)) [s appendString:@",low"];
  if (interface) [s appendFormat:@",if=%@%@", interface, Addresses(interface.UTF8String)];
  if (interface) [s appendString:Gateway(interface.UTF8String)];
  [s appendString:DnsServers()];
  if (cell) [s appendString:RadioTechnology()];
  return s;
}

void AndropkgWatchNetwork(void (^changed)(NSString* net)) {
  static nw_path_monitor_t monitor;
  if (monitor) return;
  monitor = nw_path_monitor_create();
  dispatch_queue_t queue = dispatch_queue_create("andropkg.network", DISPATCH_QUEUE_SERIAL);
  nw_path_monitor_set_queue(monitor, queue);
  nw_path_monitor_set_update_handler(monitor, ^(nw_path_t path) {
    static NSString* last;  // (`queue` only)
    NSString* now = Describe(path);
    if ([now isEqualToString:last]) return;
    last = now;
    changed(now);
  });
  nw_path_monitor_start(monitor);
}
