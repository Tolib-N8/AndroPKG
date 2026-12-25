// andropkg: what an app gives MediaPlayer and MediaMetadataRetriever to read (media_input.h).
#include "media_input.h"

#import <AVFoundation/AVFoundation.h>
#include <fcntl.h>
#include <sys/param.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>

#include "andropkg/paths.h"
#include "attached_env.h"
#include "media_extractor.h"
#include "media_util.h"

namespace andropkg_media {

std::string MimeOf(const uint8_t* b, size_t n) {
  const auto at = [&](size_t i, const char* text) { return n >= i + strlen(text) && !memcmp(b + i, text, strlen(text)); };
  if (at(0, "OggS")) return "audio/ogg";
  if (at(0, "fLaC")) return "audio/flac";
  if (at(0, "RIFF") && at(8, "WAVE")) return "audio/wav";
  if (at(0, "ID3")) return "audio/mpeg";
  if (at(4, "ftypM4A") || at(4, "ftypM4B") || at(4, "ftypM4P")) return "audio/mp4";
  if (at(4, "ftyphei") || at(4, "ftypmif1") || at(4, "ftypmsf1")) return "image/heif";
  if (at(4, "ftypavif") || at(4, "ftypavis")) return "image/avif";
  if (at(4, "ftyp") || at(4, "moov") || at(4, "mdat") || at(4, "wide") || at(4, "free") || at(4, "skip")) return "video/mp4";
  if (at(0, "#!AMR")) return "audio/amr";
  if (at(0, "FORM") && (at(8, "AIFF") || at(8, "AIFC"))) return "audio/aiff";
  if (at(0, "caff")) return "audio/x-caf";
  if (at(0, "\x1a\x45\xdf\xa3")) return "video/x-matroska";
  if (n >= 2 && b[0] == 0xFF && (b[1] & 0xF6) == 0xF0) return "audio/aac";   // ADTS
  if (n >= 2 && b[0] == 0xFF && (b[1] & 0xE0) == 0xE0) return "audio/mpeg";  // a frame
  return "";
}

Input::~Input() {
  if (fd >= 0) close(fd);
  if (!copy_.empty()) unlink(copy_.c_str());
  if (!object) return;
  AttachedEnv env(vm);
  if (env) env->DeleteGlobalRef(object);
}

std::unique_ptr<Source> Input::Open(JNIEnv* env) const {
  switch (kind) {
    case kFile: {
      const int own = fcntl(fd, F_DUPFD_CLOEXEC, 0);
      return own < 0 ? nullptr : OpenFileSource(own, offset, length);
    }
    case kApp: return OpenAppSource(env, object);
    case kNetwork: break;
  }
  std::string lines;
  for (const auto& [name, value] : headers) lines += name + ": " + value + "\r\n";
  return OpenNetworkSource(env, object, url, lines);
}

/// An empty file for ourselves; its path goes to `path`.
static int TemporaryFile(std::string* path) {
  char name[1024];
  snprintf(name, sizeof name, "%s/andropkg-media-XXXXXX", getenv("TMPDIR") ?: "/tmp");
  const int fd = mkstemp(name);
  if (fd >= 0) *path = name;
  return fd;
}

InputRef Input::Copy(JNIEnv* env, Reader* from, int64_t most) {
  if (from->size() > most) return nullptr;
  std::string path;
  const int fd = TemporaryFile(&path);
  if (fd < 0) return nullptr;
  int64_t at = 0;
  for (Bytes b; at <= most && !(b = from->Get(at, 1 << 18)).empty(); at += int64_t(b.size())) {
    if (write(fd, b.data(), b.size()) != ssize_t(b.size())) at = most;
  }
  InputRef in = at <= most ? InputFile(env, fd, 0, -1) : nullptr;
  close(fd);
  if (in) in->copy_ = path;
  else unlink(path.c_str());
  return in;
}

std::string Input::Url() {
  if (kind == kNetwork) return url;
  if (kind == kApp) return "";
  std::lock_guard<std::mutex> l(lock_);
  char path[MAXPATHLEN];
  struct stat own, there;
  const bool whole = offset == 0 && fstat(fd, &own) == 0 && length == own.st_size && fcntl(fd, F_GETPATH, path) == 0 &&
                     stat(path, &there) == 0 && there.st_ino == own.st_ino;
  if (!whole && copy_.empty()) {  // (a raw resource in the APK; a file that is deleted already)
    const int to = TemporaryFile(&copy_);
    if (to < 0) return "";
    Bytes b(1 << 18);
    for (int64_t done = 0; done < length;) {
      const ssize_t r = pread(fd, b.data(), size_t(std::min<int64_t>(int64_t(b.size()), length - done)), offset + done);
      if (r <= 0 || write(to, b.data(), size_t(r)) != r) break;
      done += r;
    }
    close(to);
  }
  return [NSURL fileURLWithPath:@(whole ? path : copy_.c_str())].absoluteString.UTF8String;
}

InputRef InputFile(JNIEnv* env, int fd, int64_t offset, int64_t length) {
  struct stat st;
  if (fd < 0 || fstat(fd, &st) != 0 || offset < 0 || offset >= st.st_size) return nullptr;
  auto in = std::make_shared<Input>();
  env->GetJavaVM(&in->vm);
  in->fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
  if (in->fd < 0) return nullptr;
  in->offset = offset;
  in->length = length < 0 ? st.st_size - offset : std::min<int64_t>(length, st.st_size - offset);
  uint8_t head[64];
  const ssize_t n = pread(fd, head, size_t(std::min<int64_t>(sizeof head, in->length)), offset);
  in->mime = MimeOf(head, size_t(std::max<ssize_t>(0, n)));
  return in;
}

InputRef InputFile(JNIEnv* env, jobject descriptor, int64_t offset, int64_t length) {
  jclass c = env->FindClass("java/io/FileDescriptor");
  const int fd = env->GetIntField(descriptor, env->GetFieldID(c, "descriptor", "I"));
  env->DeleteLocalRef(c);
  return InputFile(env, fd, offset, length);
}

InputRef InputUrl(JNIEnv* env, jobject service, const std::string& url, jobjectArray names, jobjectArray values) {
  if (!service) {
    std::string path = url;
    if (path.rfind("file:", 0) == 0) path = [NSURL URLWithString:@(url.c_str())].path.UTF8String ?: "";
    if (path.empty() || path[0] != '/') return nullptr;
    char host[1024];
    const int fd = open(andropkg_translate_path(path.c_str(), host, sizeof host), O_RDONLY | O_CLOEXEC);
    auto in = InputFile(env, fd, 0, -1);
    if (fd >= 0) close(fd);
    return in;
  }
  auto in = std::make_shared<Input>();
  env->GetJavaVM(&in->vm);
  in->kind = Input::kNetwork;
  in->url = url;
  in->object = env->NewGlobalRef(service);
  for (jsize i = 0, n = names && values ? env->GetArrayLength(names) : 0; i < n; i++) {
    jstring k = static_cast<jstring>(env->GetObjectArrayElement(names, i)), v = static_cast<jstring>(env->GetObjectArrayElement(values, i));
    in->headers.emplace_back(Str(env, k), Str(env, v));
    env->DeleteLocalRef(k);
    env->DeleteLocalRef(v);
  }
  return in;
}

InputRef InputApp(JNIEnv* env, jobject source) {
  auto in = std::make_shared<Input>();
  env->GetJavaVM(&in->vm);
  in->kind = Input::kApp;
  in->object = env->NewGlobalRef(source);
  return in;
}

}  // namespace andropkg_media

AVURLAsset* AndropkgAssetOf(andropkg_media::Input* in) {
  NSURL* url = [NSURL URLWithString:@(in->Url().c_str())];
  if (!url.scheme) return nil;
  NSMutableDictionary* options = [NSMutableDictionary dictionary];
  if (!in->mime.empty()) {
    if (@available(iOS 17.0, macOS 14.0, *)) options[AVURLAssetOverrideMIMETypeKey] = @(in->mime.c_str());
  }
  if (!in->headers.empty()) {
    NSMutableDictionary* headers = [NSMutableDictionary dictionary];
    for (const auto& [name, value] : in->headers) headers[@(name.c_str())] = @(value.c_str());
    options[@"AVURLAssetHTTPHeaderFieldsKey"] = headers;  // (not in the headers, but what everybody uses)
  }
  return [AVURLAsset URLAssetWithURL:url options:options];
}
