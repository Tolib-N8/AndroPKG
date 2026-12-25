// andropkg: android.net.LocalSocketImpl (AOSP's is made of libcutils' sockets, Linux's): Unix sockets
// with names in all three of Android's namespaces, and files sent along with the bytes. The names are
// andropkg/unix_socket.h's.
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <nativehelper/JNIHelp.h>
#include <nativehelper/JNIPlatformHelp.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <iterator>
#include <memory>
#include <string>

#include "andropkg/paths.h"
#include "andropkg/unix_socket.h"
#include "jni_util.h"

namespace {

constexpr int kAbstract = 0, kReserved = 1, kFilesystem = 2;  // LocalSocketAddress.Namespace
constexpr int kMaxFds = 64;

jfieldID gInbound, gOutbound;

int Fd(JNIEnv* env, jobject descriptor) {
  if (descriptor == nullptr) {
    jniThrowNullPointerException(env, nullptr);
    return -1;
  }
  return jniGetFDFromFileDescriptor(env, descriptor);
}

// What follows the family in a sockaddr_un.
bool Name(JNIEnv* env, jstring jname, jint space, std::string* out) {
  if (jname == nullptr) {
    jniThrowNullPointerException(env, nullptr);
    return false;
  }
  const char* n = env->GetStringUTFChars(jname, nullptr);
  *out = n;
  env->ReleaseStringUTFChars(jname, n);
  if (space == kAbstract) out->insert(0, 1, '\0');
  if (space == kReserved) out->insert(0, "/dev/socket/");
  return true;
}

void connectLocal(JNIEnv* env, jobject, jobject descriptor, jstring jname, jint space) {
  std::string name;
  if (!Name(env, jname, space, &name)) return;
  const int fd = Fd(env, descriptor);
  if (env->ExceptionCheck()) return;
  if (andropkg_unix_connect(fd, name.data(), name.size()) != 0) jniThrowIOException(env, errno);
}

void bindLocal(JNIEnv* env, jobject, jobject descriptor, jstring jname, jint space) {
  std::string name;
  if (!Name(env, jname, space, &name)) return;
  const int fd = Fd(env, descriptor);
  if (env->ExceptionCheck()) return;
  if (space == kFilesystem) {  // (a file left by an earlier socket doesn't stand in the way)
    unlink(andropkg::TranslateAndroidPath(name.c_str()).c_str());
  }
  if (andropkg_unix_bind(fd, name.data(), name.size()) != 0) jniThrowIOException(env, errno);
}

// Reads what there is; files that came with it go to `inboundFileDescriptors`. 0 at the end, -1 after
// throwing.
ssize_t Receive(JNIEnv* env, jobject self, int fd, void* buffer, size_t len) {
  alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int) * kMaxFds)];
  iovec iov = {buffer, len};
  msghdr msg = {};
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;
  msg.msg_control = control;
  msg.msg_controllen = sizeof control;
  ssize_t n;
  do n = recvmsg(fd, &msg, 0);
  while (n < 0 && errno == EINTR);
  if (n < 0) {
    if (errno == EPIPE) return 0;
    jniThrowIOException(env, errno);
    return -1;
  }
  int fds[kMaxFds], count = 0;
  for (cmsghdr* c = CMSG_FIRSTHDR(&msg); c != nullptr; c = CMSG_NXTHDR(&msg, c)) {
    if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
    const int here = static_cast<int>((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
    for (int i = 0; i < here && count < kMaxFds; i++) {
      memcpy(&fds[count], CMSG_DATA(c) + i * sizeof(int), sizeof(int));
      fcntl(fds[count++], F_SETFD, FD_CLOEXEC);
    }
  }
  if (count > 0) {
    jobjectArray array = env->NewObjectArray(count, env->FindClass("java/io/FileDescriptor"), nullptr);
    if (array == nullptr) return -1;
    for (int i = 0; i < count; i++) {
      jobject d = jniCreateFileDescriptor(env, fds[i]);
      if (d == nullptr) return -1;
      env->SetObjectArrayElement(array, i, d);
      env->DeleteLocalRef(d);
    }
    env->SetObjectField(self, gInbound, array);
  }
  return n;
}

// Writes it all, the files of `outboundFileDescriptors` with the first bytes. False after throwing.
bool Send(JNIEnv* env, jobject self, int fd, const char* buffer, size_t len) {
  int fds[kMaxFds], count = 0;
  if (auto out = static_cast<jobjectArray>(env->GetObjectField(self, gOutbound))) {
    const jsize n = env->GetArrayLength(out);
    if (n > kMaxFds) {
      jniThrowIOException(env, EMSGSIZE);
      return false;
    }
    for (jsize i = 0; i < n; i++) {
      jobject d = env->GetObjectArrayElement(out, i);
      fds[count++] = Fd(env, d);
      if (env->ExceptionCheck()) return false;
      env->DeleteLocalRef(d);
    }
    env->DeleteLocalRef(out);
  }
  while (len > 0) {
    alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int) * kMaxFds)];
    iovec iov = {const_cast<char*>(buffer), len};
    msghdr msg = {};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    if (count > 0) {
      msg.msg_control = control;
      msg.msg_controllen = static_cast<socklen_t>(CMSG_SPACE(sizeof(int) * count));
      memset(control, 0, msg.msg_controllen);
      cmsghdr* c = CMSG_FIRSTHDR(&msg);
      c->cmsg_level = SOL_SOCKET;
      c->cmsg_type = SCM_RIGHTS;
      c->cmsg_len = static_cast<socklen_t>(CMSG_LEN(sizeof(int) * count));
      memcpy(CMSG_DATA(c), fds, sizeof(int) * count);
    }
    const ssize_t n = sendmsg(fd, &msg, 0);
    if (n < 0) {
      if (errno == EINTR) continue;
      jniThrowIOException(env, errno);
      return false;
    }
    count = 0;
    buffer += n;
    len -= static_cast<size_t>(n);
  }
  return true;
}

bool InBounds(JNIEnv* env, jbyteArray buffer, jint off, jint len) {
  if (buffer == nullptr) {
    jniThrowNullPointerException(env, nullptr);
    return false;
  }
  if (off < 0 || len < 0 || len > env->GetArrayLength(buffer) - off) {
    jniThrowException(env, "java/lang/ArrayIndexOutOfBoundsException", nullptr);
    return false;
  }
  return true;
}

jint read(JNIEnv* env, jobject self, jobject descriptor) {
  const int fd = Fd(env, descriptor);
  if (env->ExceptionCheck()) return -1;
  unsigned char b;
  const ssize_t n = Receive(env, self, fd, &b, 1);
  return n <= 0 ? -1 : b;
}

jint readBytes(JNIEnv* env, jobject self, jbyteArray buffer, jint off, jint len, jobject descriptor) {
  if (!InBounds(env, buffer, off, len)) return -1;
  const int fd = Fd(env, descriptor);
  if (env->ExceptionCheck()) return -1;
  if (len == 0) return 0;
  // (Not into the array itself: the call may wait for long, and the collector for it.)
  char small[4096];
  std::unique_ptr<char[]> large;
  const size_t want = std::min<size_t>(static_cast<size_t>(len), 65536);
  char* into = small;
  if (want > sizeof small) {
    large.reset(new char[want]);
    into = large.get();
  }
  const ssize_t n = Receive(env, self, fd, into, want);
  if (n > 0 && !env->ExceptionCheck()) {
    env->SetByteArrayRegion(buffer, off, static_cast<jsize>(n), reinterpret_cast<jbyte*>(into));
  }
  return n <= 0 ? -1 : static_cast<jint>(n);
}

void write(JNIEnv* env, jobject self, jint b, jobject descriptor) {
  const int fd = Fd(env, descriptor);
  if (env->ExceptionCheck()) return;
  const char c = static_cast<char>(b);
  Send(env, self, fd, &c, 1);
}

void writeBytes(JNIEnv* env, jobject self, jbyteArray buffer, jint off, jint len, jobject descriptor) {
  if (!InBounds(env, buffer, off, len)) return;
  const int fd = Fd(env, descriptor);
  if (env->ExceptionCheck() || len == 0) return;
  std::string bytes(static_cast<size_t>(len), '\0');
  env->GetByteArrayRegion(buffer, off, len, reinterpret_cast<jbyte*>(bytes.data()));
  Send(env, self, fd, bytes.data(), bytes.size());
}

jobject peerCredentials(JNIEnv* env, jobject, jobject descriptor) {
  const int fd = Fd(env, descriptor);
  if (env->ExceptionCheck()) return nullptr;
  uid_t uid;
  gid_t gid;
  if (getpeereid(fd, &uid, &gid) != 0) {
    jniThrowIOException(env, errno);
    return nullptr;
  }
  pid_t pid = 0;
  socklen_t n = sizeof pid;
  getsockopt(fd, SOL_LOCAL, LOCAL_PEERPID, &pid, &n);
  jclass c = env->FindClass("android/net/Credentials");
  return env->NewObject(c, env->GetMethodID(c, "<init>", "(III)V"), pid, static_cast<jint>(uid),
                        static_cast<jint>(gid));
}

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
const JNINativeMethod kLocalSocket[] = {
    M("connectLocal", "(Ljava/io/FileDescriptor;Ljava/lang/String;I)V", connectLocal),
    M("bindLocal", "(Ljava/io/FileDescriptor;Ljava/lang/String;I)V", bindLocal),
    M("read_native", "(Ljava/io/FileDescriptor;)I", read),
    M("readba_native", "([BIILjava/io/FileDescriptor;)I", readBytes),
    M("write_native", "(ILjava/io/FileDescriptor;)V", write),
    M("writeba_native", "([BIILjava/io/FileDescriptor;)V", writeBytes),
    M("getPeerCredentials_native", "(Ljava/io/FileDescriptor;)Landroid/net/Credentials;", peerCredentials),
};

}  // namespace

namespace android {
int register_andropkg_local_sockets(JNIEnv* env) {
  jclass c = env->FindClass("android/net/LocalSocketImpl");
  if (c == nullptr) {
    env->ExceptionClear();
    return 0;
  }
  gInbound = env->GetFieldID(c, "inboundFileDescriptors", "[Ljava/io/FileDescriptor;");
  gOutbound = env->GetFieldID(c, "outboundFileDescriptors", "[Ljava/io/FileDescriptor;");
  if (gInbound == nullptr || gOutbound == nullptr) {
    env->ExceptionClear();
    return 0;
  }
  andropkg::RegisterIfDeclared(env, "android/net/LocalSocketImpl", kLocalSocket, std::size(kLocalSocket));
  return 0;
}
}  // namespace android
