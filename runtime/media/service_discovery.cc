// andropkg: Bonjour behind NsdManager (Java: dev.andropkg.system.NsdManagerImpl). iOS's own
// daemon looks for services in the local network and announces the app's: no multicast sockets,
// which iOS allows only with an entitlement. The first use makes iOS ask the user whether the app
// may look at the local network; it looks only for the types in Info.plist's NSBonjourServices.
//
// ANDROPKG_TEST_NSD=local: only within this computer (tests: nothing goes out).
#include <arpa/inet.h>
#include <dispatch/dispatch.h>
#include <dns_sd.h>
#include <jni.h>
#include <net/if.h>
#include <netinet/in.h>
#include <stdlib.h>
#include <string.h>

#include <algorithm>
#include <functional>
#include <map>
#include <memory>
#include <set>
#include <string>
#include <vector>

#define LOG_TAG "andropkg"
extern "C" int __android_log_print(int prio, const char* tag, const char* fmt, ...);
#define ALOGI(...) __android_log_print(4, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(5, LOG_TAG, __VA_ARGS__)

namespace {

JavaVM* gVm;
jclass gClass;  // dev.andropkg.system.NsdManagerImpl (global)
struct {
  jmethodID started;     // static void onStarted(int id)
  jmethodID service;     // static void onService(int id, boolean there, String name, String type)
  jmethodID resolved;    // static void onResolved(int id, int port, byte[] txt, byte[][] addresses, int[] scopes)
  jmethodID registered;  // static void onRegistered(int id, String name)
} gCall;

template <typename F>
void WithEnv(F f) {
  JNIEnv* env = nullptr;
  bool attached = false;
  if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    if (gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
    attached = true;
  }
  env->PushLocalFrame(32);
  f(env);
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
  env->PopLocalFrame(nullptr);
  if (attached) gVm->DetachCurrentThread();
}

// A service's name is UTF-8 with anything in it; NewStringUTF wants Java's own kind.
jstring JavaString(JNIEnv* env, const std::string& s) {
  std::u16string r;
  for (size_t i = 0; i < s.size();) {
    auto c = static_cast<unsigned char>(s[i]);
    int n = c < 0x80 ? 1 : c < 0xC0 ? 0 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : c < 0xF8 ? 4 : 0;
    if (n == 0 || i + size_t(n) > s.size()) {
      r += u'\uFFFD';
      i++;
      continue;
    }
    char32_t u = n == 1 ? c : c & (0xFF >> (n + 1));
    for (int k = 1; k < n; k++) u = u << 6 | (static_cast<unsigned char>(s[i + size_t(k)]) & 0x3F);
    i += size_t(n);
    if (u >= 0x10000) {
      r += char16_t(0xD7C0 + (u >> 10));
      r += char16_t(0xDC00 + (u & 0x3FF));
    } else {
      r += char16_t(u);
    }
  }
  return env->NewString(reinterpret_cast<const jchar*>(r.data()), jsize(r.size()));
}
std::string Utf8(JNIEnv* env, jstring s) {
  std::string r;
  jsize n = env->GetStringLength(s);
  const jchar* c = env->GetStringChars(s, nullptr);
  for (jsize i = 0; i < n; i++) {
    char32_t u = c[i];
    if ((u & 0xFC00) == 0xD800 && i + 1 < n && (c[i + 1] & 0xFC00) == 0xDC00) u = 0x10000 + ((u & 0x3FF) << 10) + (c[++i] & 0x3FF);
    if (u < 0x80) {
      r += char(u);
    } else {
      int more = u < 0x800 ? 1 : u < 0x10000 ? 2 : 3;
      r += char((0xFF00 >> (more + 1)) | (u >> (6 * more)));
      while (more-- > 0) r += char(0x80 | ((u >> (6 * more)) & 0x3F));
    }
  }
  env->ReleaseStringChars(s, c);
  return r;
}

uint32_t Interface() {
  static const bool local = [] {
    const char* e = getenv("ANDROPKG_TEST_NSD");
    return e && !strcmp(e, "local");
  }();
  return local ? kDNSServiceInterfaceIndexLocalOnly : kDNSServiceInterfaceIndexAny;
}

// Everything below runs on this queue: the operations, and what the daemon answers.
dispatch_queue_t Queue() {
  static dispatch_queue_t q = dispatch_queue_create("andropkg.nsd", DISPATCH_QUEUE_SERIAL);
  return q;
}

struct Address {
  std::vector<uint8_t> bytes;  // 4 or 16
  uint32_t scope = 0;
  bool operator==(const Address& o) const { return bytes == o.bytes && scope == o.scope; }
  // The ones that work everywhere first; this device's own loopback last.
  int Rank() const {
    if (bytes.size() == 4) return bytes[0] == 127 ? 5 : bytes[0] == 169 && bytes[1] == 254 ? 3 : 0;
    static const uint8_t kLoop[16] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
    if (!memcmp(bytes.data(), kLoop, 16)) return 6;
    return bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80 ? 4 : 1;
  }
};

// What an app has asked for: a search, one service's address (once, or followed), an announcement.
struct Op : std::enable_shared_from_this<Op> {
  enum Kind { kBrowse, kResolve, kFollow, kRegister } kind;
  int id;
  std::string name, type;
  int port = 0;
  std::vector<uint8_t> txt;

  DNSServiceRef main = nullptr;     // the search, or the announcement
  DNSServiceRef resolve = nullptr;  // the service's host, port and text
  DNSServiceRef address = nullptr;  // the host's addresses
  bool over = false;
  bool warned = false;
  int again = 0;                    // how often the daemon has been asked anew
  std::map<std::pair<std::string, std::string>, std::set<uint32_t>> found;  // (name, type) -> where
  std::set<std::pair<std::string, std::string>> stale;  // found before the daemon was asked anew
  std::string host;
  std::vector<Address> addresses;
  bool resolved = false;   // there is something to tell
  bool told = false;
  int round = 0;           // of waiting for more addresses

  ~Op() { Close(); }
  void Close() {
    for (DNSServiceRef* r : {&address, &resolve, &main}) {
      if (*r) DNSServiceRefDeallocate(*r);
      *r = nullptr;
    }
  }
};
std::map<int, std::shared_ptr<Op>> gOps;

void After(double seconds, std::function<void()> f) {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, int64_t(seconds * NSEC_PER_SEC)), Queue(), ^{ f(); });
}

int Start(const std::shared_ptr<Op>& op);

// The daemon is gone (iOS ends the connections of a suspended app), or the user has not allowed it
// (yet): ask again. (An app that has heard "started" does not expect "failed" any more.)
void Failed(Op* o, DNSServiceErrorType e) {
  auto op = o->shared_from_this();
  if (!op->warned) {
    op->warned = true;
    ALOGW("local network: %s%s", op->type.c_str(),
          e == kDNSServiceErr_NoAuth         ? " is not in Info.plist's NSBonjourServices: iOS does not look for it"
          : e == kDNSServiceErr_PolicyDenied ? ": not allowed (iOS Settings, Privacy, Local Network)"
                                             : (": error " + std::to_string(e)).c_str());
  }
  if (e == kDNSServiceErr_NoAuth) return;
  for (auto& f : op->found) op->stale.insert(f.first);
  op->found.clear();
  int round = ++op->again;
  // (Not from within the daemon's answer, which still uses the reference.)
  After(std::min(1 << std::min(round, 4), 15), [op, round] {
    if (op->over || op->again != round) return;
    op->Close();
    if (int error = Start(op)) Failed(op.get(), error);
  });
}

void TellResolved(Op* op) {
  if (op->kind == Op::kResolve && op->told) return;
  op->told = true;
  std::vector<Address> all = op->addresses;
  std::stable_sort(all.begin(), all.end(), [](const Address& a, const Address& b) { return a.Rank() < b.Rank(); });
  if (!all.empty() && all[0].Rank() < 5) {  // the loopback only of a service that is there only
    all.erase(std::remove_if(all.begin(), all.end(), [](const Address& a) { return a.Rank() >= 5; }), all.end());
  }
  WithEnv([&](JNIEnv* env) {
    auto bytes = [&](const std::vector<uint8_t>& b) {
      jbyteArray a = env->NewByteArray(jsize(b.size()));
      env->SetByteArrayRegion(a, 0, jsize(b.size()), reinterpret_cast<const jbyte*>(b.data()));
      return a;
    };
    jclass byteArray = env->FindClass("[B");
    jobjectArray list = env->NewObjectArray(jsize(all.size()), byteArray, nullptr);
    std::vector<jint> scopes;
    for (size_t i = 0; i < all.size(); i++) {
      jbyteArray a = bytes(all[i].bytes);
      env->SetObjectArrayElement(list, jsize(i), a);
      env->DeleteLocalRef(a);
      scopes.push_back(jint(all[i].scope));
    }
    jintArray where = env->NewIntArray(jsize(scopes.size()));
    env->SetIntArrayRegion(where, 0, jsize(scopes.size()), scopes.data());
    env->CallStaticVoidMethod(gClass, gCall.resolved, op->id, op->port, bytes(op->txt), list, where);
  });
}

// Its addresses come one after another, IPv4 and IPv6 apart: wait a little for the rest.
void TellSoon(Op* o) {
  auto op = o->shared_from_this();
  int round = ++op->round;
  After(0.25, [op, round] {
    if (!op->over && op->resolved && !op->addresses.empty() && op->round == round) TellResolved(op.get());
  });
}

void OnAddress(DNSServiceRef, DNSServiceFlags flags, uint32_t, DNSServiceErrorType e, const char*, const sockaddr* a, uint32_t, void* c) {
  Op* op = static_cast<Op*>(c);
  if (e == kDNSServiceErr_NoSuchRecord) return;  // no IPv6, or no IPv4
  if (e) return Failed(op, e);
  Address is;
  if (a->sa_family == AF_INET) {
    auto* p = reinterpret_cast<const uint8_t*>(&reinterpret_cast<const sockaddr_in*>(a)->sin_addr);
    is.bytes.assign(p, p + 4);
  } else if (a->sa_family == AF_INET6) {
    auto* s6 = reinterpret_cast<const sockaddr_in6*>(a);
    is.bytes.assign(s6->sin6_addr.s6_addr, s6->sin6_addr.s6_addr + 16);
    is.scope = s6->sin6_scope_id;
    if (is.scope == kDNSServiceInterfaceIndexLocalOnly) is.scope = 0;
  } else {
    return;
  }
  auto it = std::find(op->addresses.begin(), op->addresses.end(), is);
  bool add = flags & kDNSServiceFlagsAdd;
  if (add == (it != op->addresses.end())) return;
  if (add) op->addresses.push_back(is);
  else op->addresses.erase(it);
  TellSoon(op);
}

void OnResolve(DNSServiceRef, DNSServiceFlags, uint32_t iface, DNSServiceErrorType e, const char*, const char* host, uint16_t port,
               uint16_t length, const unsigned char* txt, void* c) {
  Op* op = static_cast<Op*>(c);
  if (e) return Failed(op, e);
  std::vector<uint8_t> text(txt, txt + length);
  if (length == 1 && txt[0] == 0) text.clear();
  bool same = op->resolved && op->port == ntohs(port) && op->txt == text && op->host == host;
  op->resolved = true;
  op->port = ntohs(port);
  op->txt = text;
  if (op->host != host) {
    op->host = host;
    op->addresses.clear();
    if (op->address) DNSServiceRefDeallocate(op->address);
    op->address = nullptr;
    DNSServiceErrorType bad = DNSServiceGetAddrInfo(&op->address, 0, iface == kDNSServiceInterfaceIndexLocalOnly ? iface : 0,
                                                    kDNSServiceProtocol_IPv4 | kDNSServiceProtocol_IPv6, host, OnAddress, op);
    if (bad) return Failed(op, bad);
    DNSServiceSetDispatchQueue(op->address, Queue());
  } else if (!same) {
    TellSoon(op);
  }
}

void TellService(Op* op, bool there, const std::pair<std::string, std::string>& s) {
  WithEnv([&](JNIEnv* env) {
    env->CallStaticVoidMethod(gClass, gCall.service, op->id, jboolean(there), JavaString(env, s.first), JavaString(env, s.second));
  });
}

DNSServiceErrorType Resolve(Op* op) {
  if (op->resolve) return 0;
  DNSServiceErrorType e = DNSServiceResolve(&op->resolve, 0, Interface(), op->name.c_str(), op->type.c_str(), "local.", OnResolve, op);
  if (e) return e;
  return DNSServiceSetDispatchQueue(op->resolve, Queue());
}

void OnBrowse(DNSServiceRef, DNSServiceFlags flags, uint32_t iface, DNSServiceErrorType e, const char* name, const char* type,
              const char* domain, void* c) {
  Op* op = static_cast<Op*>(c);
  if (e) return Failed(op, e);
  bool add = flags & kDNSServiceFlagsAdd;
  if (op->kind == Op::kFollow) {
    if (strcasecmp(name, op->name.c_str())) return;
    if (add) {
      if (DNSServiceErrorType bad = Resolve(op)) Failed(op, bad);
      return;
    }
    auto& where = op->found[{name, type}];
    where.erase(iface);
    // Gone: the followed service may come back.
    for (DNSServiceRef* r : {&op->address, &op->resolve}) {
      if (*r) DNSServiceRefDeallocate(*r);
      *r = nullptr;
    }
    op->host.clear();
    op->addresses.clear();
    op->resolved = false;
    if (op->told) TellService(op, false, {name, type});
    op->told = false;
    return;
  }
  std::pair<std::string, std::string> s(name, type);
  if (!strncmp(op->type.c_str(), "_services.", 10)) s.second = std::string(type) + (strcmp(domain, ".") ? domain : "");  // a type
  auto& where = op->found[s];
  if (add) {
    bool is_new = where.empty();
    where.insert(iface);
    if (is_new && !op->stale.erase(s)) TellService(op, true, s);
  } else {
    where.erase(iface);
    if (!where.empty()) return;
    op->found.erase(s);
    TellService(op, false, s);
  }
}

void OnRegister(DNSServiceRef, DNSServiceFlags, DNSServiceErrorType e, const char* name, const char*, const char*, void* c) {
  Op* op = static_cast<Op*>(c);
  if (e) return Failed(op, e);
  if (op->told) return;
  op->told = true;
  WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.registered, op->id, JavaString(env, name)); });
}

// At most `n` bytes of a name, in whole characters (a DNS label has 63).
std::string Label(const std::string& s, size_t n) {
  if (s.size() <= n) return s;
  while (n > 0 && (static_cast<unsigned char>(s[n]) & 0xC0) == 0x80) n--;
  return s.substr(0, n);
}

int Start(const std::shared_ptr<Op>& op) {
  DNSServiceErrorType e;
  switch (op->kind) {
    case Op::kResolve:
      op->host.clear();
      return Resolve(op.get());
    case Op::kRegister:
      // Bonjour renames what another device has taken; of this one's own it says so.
      for (int n = 1;; n++) {
        std::string name = n == 1 ? Label(op->name, 63) : Label(op->name, 58) + " (" + std::to_string(n) + ")";
        e = DNSServiceRegister(&op->main, 0, Interface(), name.c_str(), op->type.c_str(), nullptr, nullptr, htons(uint16_t(op->port)),
                               uint16_t(op->txt.size()), op->txt.data(), OnRegister, op.get());
        if (e != kDNSServiceErr_NameConflict || n == 30) break;
      }
      break;
    default:
      op->host.clear();
      e = DNSServiceBrowse(&op->main, 0, Interface(), op->type.c_str(), "local.", OnBrowse, op.get());
  }
  if (e) return e;
  e = DNSServiceSetDispatchQueue(op->main, Queue());
  if (!op->stale.empty()) {  // what has not come back is gone
    int round = op->again;
    After(5, [op, round] {
      if (op->over || op->again != round) return;
      auto gone = std::move(op->stale);
      op->stale.clear();
      for (auto& s : gone) TellService(op.get(), false, s);
    });
  }
  return e;
}

// ---- NsdManagerImpl's natives

int Begin(std::shared_ptr<Op> op) {
  __block int e = 0;
  dispatch_sync(Queue(), ^{
    e = Start(op);
    if (e) return;
    gOps[op->id] = op;
    // (From here, before anything that is found: that comes on this queue, too.)
    if (op->kind == Op::kBrowse) WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.started, op->id); });
  });
  if (e) ALOGW("local network: %s: error %d", op->type.c_str(), e);
  return e;
}
std::shared_ptr<Op> Make(JNIEnv* env, Op::Kind kind, jint id, jstring name, jstring type) {
  auto op = std::make_shared<Op>();
  op->kind = kind;
  op->id = id;
  if (name) op->name = Utf8(env, name);
  op->type = Utf8(env, type);
  return op;
}

jint n_browse(JNIEnv* env, jclass, jint id, jstring type) { return Begin(Make(env, Op::kBrowse, id, nullptr, type)); }
jint n_resolve(JNIEnv* env, jclass, jint id, jstring name, jstring type, jboolean follow) {
  return Begin(Make(env, follow ? Op::kFollow : Op::kResolve, id, name, type));
}
jint n_register(JNIEnv* env, jclass, jint id, jstring name, jstring type, jint port, jbyteArray txt) {
  auto op = Make(env, Op::kRegister, id, name, type);
  op->port = port;
  if (txt) {
    op->txt.resize(size_t(env->GetArrayLength(txt)));
    env->GetByteArrayRegion(txt, 0, jsize(op->txt.size()), reinterpret_cast<jbyte*>(op->txt.data()));
  }
  return Begin(op);
}
void n_stop(JNIEnv*, jclass, jint id) {
  dispatch_async(Queue(), ^{
    auto it = gOps.find(id);
    if (it == gOps.end()) return;
    it->second->over = true;
    it->second->Close();
    gOps.erase(it);
  });
}

}  // namespace

void andropkg_bind_nsd(JNIEnv* env, jclass c) {
  static const JNINativeMethod kMethods[] = {
      {"browse", "(ILjava/lang/String;)I", reinterpret_cast<void*>(n_browse)},
      {"resolve", "(ILjava/lang/String;Ljava/lang/String;Z)I", reinterpret_cast<void*>(n_resolve)},
      {"register", "(ILjava/lang/String;Ljava/lang/String;I[B)I", reinterpret_cast<void*>(n_register)},
      {"stop", "(I)V", reinterpret_cast<void*>(n_stop)},
  };
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  gCall.started = env->GetStaticMethodID(c, "onStarted", "(I)V");
  gCall.service = env->GetStaticMethodID(c, "onService", "(IZLjava/lang/String;Ljava/lang/String;)V");
  gCall.resolved = env->GetStaticMethodID(c, "onResolved", "(II[B[[B[I)V");
  gCall.registered = env->GetStaticMethodID(c, "onRegistered", "(ILjava/lang/String;)V");
  env->GetJavaVM(&gVm);
  gClass = static_cast<jclass>(env->NewGlobalRef(c));
}
