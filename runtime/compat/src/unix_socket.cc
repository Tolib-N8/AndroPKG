// andropkg: see andropkg/unix_socket.h.
#include "andropkg/unix_socket.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include <map>
#include <mutex>
#include <string>

#include "andropkg/paths.h"

namespace {

constexpr size_t kMaxPath = sizeof(sockaddr_un::sun_path) - 1;

struct Bound {
  std::string name;  // as the app gave it
  int fd;
};
std::mutex gLock;
std::map<std::string, Bound> gBound;  // by the short file

// $TMPDIR as it was at first: ActivityThread points it to the app's cache, whose path is longer.
const std::string& gTemp = *new std::string(getenv("TMPDIR") && *getenv("TMPDIR") ? getenv("TMPDIR") : "/tmp");

// The short file of a name. (The temporary folder of an iOS app takes 89 of the 103 bytes.)
std::string ShortFile(const std::string& name) {
  uint64_t h = 1469598103934665603ull;
  for (unsigned char c : name) h = (h ^ c) * 1099511628211ull;
  std::string file = gTemp;
  if (file.back() != '/') file += '/';
  file += ".s";
  for (int i = 0; i < 9; i++, h /= 62) {
    file += "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"[h % 62];
  }
  return file;
}

bool Fill(const std::string& path, sockaddr_un* a) {
  if (path.size() > kMaxPath) {
    errno = ENAMETOOLONG;
    return false;
  }
  memset(a, 0, sizeof *a);
  a->sun_family = AF_UNIX;
  memcpy(a->sun_path, path.data(), path.size());
  a->sun_len = static_cast<uint8_t>(offsetof(sockaddr_un, sun_path) + path.size());
  return true;
}

bool IsAbstract(const char* name, size_t len) { return len > 0 && name[0] == 0; }

std::string Path(const char* name, size_t len) {
  const std::string raw(name, strnlen(name, len));
  char buf[1024];
  return andropkg_translate_path(raw.c_str(), buf, sizeof buf);
}

int Call(int (*call)(int, const sockaddr*, socklen_t), int fd, const std::string& path) {
  sockaddr_un a;
  if (!Fill(path, &a)) return -1;
  return call(fd, reinterpret_cast<sockaddr*>(&a), a.sun_len);
}

// Whether a socket still has this file as its name.
bool Alive(const std::string& file) {
  auto it = gBound.find(file);
  if (it != gBound.end()) {
    sockaddr_un a = {};
    socklen_t n = sizeof a;
    if (getsockname(it->second.fd, reinterpret_cast<sockaddr*>(&a), &n) == 0 && a.sun_family == AF_UNIX &&
        file == a.sun_path) {
      return true;
    }
    gBound.erase(it);
  }
  // (Another process's: one that listens takes the call.)
  int probe = socket(AF_UNIX, SOCK_STREAM, 0);
  if (probe < 0) return false;
  const bool there = Call(connect, probe, file) == 0 || errno == EPROTOTYPE;
  close(probe);
  return there;
}

}  // namespace

extern "C" int andropkg_unix_bind(int fd, const char* name, size_t len) {
  std::lock_guard<std::mutex> l(gLock);
  if (IsAbstract(name, len)) {
    const std::string full(name, len), file = ShortFile(full);
    if (Call(bind, fd, file) != 0) {
      if (errno != EADDRINUSE) return -1;
      if (Alive(file)) {
        errno = EADDRINUSE;
        return -1;
      }
      unlink(file.c_str());  // its socket is gone
      if (Call(bind, fd, file) != 0) return -1;
    }
    gBound[file] = {full, fd};
    return 0;
  }
  const std::string path = Path(name, len);
  if (path.size() <= kMaxPath) return Call(bind, fd, path);
  // Bound under a short name, then moved: the file is the socket wherever it is.
  struct stat st;
  if (lstat(path.c_str(), &st) == 0) {
    errno = EADDRINUSE;
    return -1;
  }
  const std::string file = ShortFile(path);
  unlink(file.c_str());
  if (Call(bind, fd, file) != 0) return -1;
  if (rename(file.c_str(), path.c_str()) != 0) {
    const int e = errno;
    unlink(file.c_str());
    errno = e;
    return -1;
  }
  gBound[file] = {std::string(name, strnlen(name, len)), fd};
  return 0;
}

extern "C" int andropkg_unix_connect(int fd, const char* name, size_t len) {
  if (IsAbstract(name, len)) {
    int r = Call(connect, fd, ShortFile(std::string(name, len)));
    if (r != 0 && errno == ENOENT) errno = ECONNREFUSED;  // what Linux says of an unused name
    return r;
  }
  const std::string path = Path(name, len);
  if (path.size() <= kMaxPath) return Call(connect, fd, path);
  // Through a short link to it.
  std::string link = ShortFile(path + '@' + std::to_string(fd));
  unlink(link.c_str());
  if (symlink(path.c_str(), link.c_str()) != 0) return -1;
  const int r = Call(connect, fd, link), e = errno;
  unlink(link.c_str());
  errno = e;
  return r;
}

extern "C" int andropkg_unix_address(const char* name, size_t len, sockaddr_un* out) {
  return Fill(IsAbstract(name, len) ? ShortFile(std::string(name, len)) : Path(name, len), out) ? 0 : -1;
}

extern "C" size_t andropkg_unix_name(const sockaddr_un* address, char* out, size_t size) {
  const size_t overhead = offsetof(sockaddr_un, sun_path);
  if (address->sun_len <= overhead) return 0;
  std::string name(address->sun_path, strnlen(address->sun_path, address->sun_len - overhead));
  {
    std::lock_guard<std::mutex> l(gLock);
    auto it = gBound.find(name);
    if (it != gBound.end()) name = it->second.name;
  }
  const size_t n = name.size() < size ? name.size() : size;
  memcpy(out, name.data(), n);
  return n;
}
