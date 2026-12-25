// andropkg: what an app gives MediaPlayer and MediaMetadataRetriever to read: a part of a file, an address, or an object
// of its own (media_input.mm).
#pragma once
#include <jni.h>
#include <stdint.h>

#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "demuxer.h"

namespace andropkg_media {

struct Input {
  enum Kind { kFile, kNetwork, kApp } kind = kFile;
  JavaVM* vm = nullptr;
  // A part of a file.
  int fd = -1;
  int64_t offset = 0, length = 0;
  std::string mime;  // as its first bytes say; empty: nothing that is known
  // The network.
  std::string url;
  std::vector<std::pair<std::string, std::string>> headers;
  // The app's android.media.MediaDataSource; or, for the network, its MediaHTTPService.
  jobject object = nullptr;

  Input() = default;
  Input(const Input&) = delete;
  Input& operator=(const Input&) = delete;
  ~Input();

  /// For our own readers, on a thread that the VM knows. Null: it can't be reached (there may be an exception).
  std::unique_ptr<Source> Open(JNIEnv* env) const;
  /// For AVFoundation, which takes whole files: a part of one is copied out first. Empty: there is none.
  std::string Url();
  /// All of what somebody else reads, as a file. Null: it is larger than `most`, or can't be read.
  static std::shared_ptr<Input> Copy(JNIEnv* env, Reader* from, int64_t most);

 private:
  std::mutex lock_;
  std::string copy_;  // its path
};
using InputRef = std::shared_ptr<Input>;

/// The MIME type that a file's first bytes say. (Android's files rarely have a name that does.) Empty: nothing known.
std::string MimeOf(const uint8_t* head, size_t n);

/// Null: it can't be read.
InputRef InputFile(JNIEnv* env, int fd, int64_t offset, int64_t length);
/// The same, of a java.io.FileDescriptor.
InputRef InputFile(JNIEnv* env, jobject descriptor, int64_t offset, int64_t length);
/// `service`: the MediaHTTPService for the address; null: it is that of a file.
InputRef InputUrl(JNIEnv* env, jobject service, const std::string& url, jobjectArray names, jobjectArray values);
InputRef InputApp(JNIEnv* env, jobject source);

}  // namespace andropkg_media

#ifdef __OBJC__
@class AVURLAsset;
/// For AVFoundation. Nil: it can't have it.
AVURLAsset* AndropkgAssetOf(andropkg_media::Input* in);
#endif
