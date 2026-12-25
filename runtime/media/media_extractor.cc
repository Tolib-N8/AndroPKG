// andropkg: android.media.MediaExtractor.
//
// Files, an app's MediaDataSource and the network are read piece by piece, when a sample is asked for (demuxer.h).
// What isn't compressed for a codec here (WAV, FLAC, AIFF, CAF...) is an audio/raw track that is decoded on the way,
// as Android's extractors for WAV and FLAC do it.
#include "media_extractor.h"

#include <errno.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cmath>
#include <mutex>

#include "andropkg/paths.h"
#include "decoder.h"
#include "demuxer.h"
#include "jni_defaults.h"
#include "media_util.h"

namespace andropkg_media {
namespace {

// ---- where the bytes come from

class FileSource : public Source {
 public:
  FileSource(int fd, int64_t offset, int64_t length) : fd_(fd), offset_(offset), length_(length) {}
  ~FileSource() override { close(fd_); }
  ssize_t ReadAt(int64_t at, void* to, size_t n, size_t /*least*/) override {
    if (at >= length_) return 0;
    n = size_t(std::min<int64_t>(int64_t(n), length_ - at));
    size_t done = 0;
    while (done < n) {
      const ssize_t r = pread(fd_, static_cast<uint8_t*>(to) + done, n - done, offset_ + at + int64_t(done));
      if (r < 0 && errno == EINTR) continue;
      if (r <= 0) break;
      done += size_t(r);
    }
    return ssize_t(done);
  }
  int64_t size() const override { return length_; }
  bool local() const override { return true; }

 private:
  const int fd_;
  const int64_t offset_, length_;
};

/// A Java object with a method that reads into a byte[].
class JavaSource : public Source {
 public:
  ssize_t ReadAt(int64_t at, void* to, size_t n, size_t least) override {
    JNIEnv* env = Env();
    if (!env || failed_ || env->PushLocalFrame(16) != 0) return -1;
    size_t done = 0;
    while (done < least) {
      const jint want = jint(std::min<size_t>(n - done, kChunk));
      const jint got = Call(env, at + int64_t(done), want);
      if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        failed_ = true;
        break;
      }
      if (got < 0 && errors_) failed_ = true;
      if (got <= 0) break;
      env->GetByteArrayRegion(chunk_, 0, std::min(got, want), static_cast<jbyte*>(to) + done);
      done += size_t(std::min(got, want));
    }
    env->PopLocalFrame(nullptr);
    return failed_ && !done ? -1 : ssize_t(done);
  }
  int64_t size() const override { return size_; }
  bool failed() const override { return failed_; }

 protected:
  static constexpr jint kChunk = 65536;
  JavaSource(JNIEnv* env, jobject source) {
    env->GetJavaVM(&vm_);
    source_ = env->NewGlobalRef(source);
    jbyteArray chunk = env->NewByteArray(kChunk);
    chunk_ = static_cast<jbyteArray>(env->NewGlobalRef(chunk));
    env->DeleteLocalRef(chunk);
  }
  ~JavaSource() override {
    JNIEnv* env = Env();
    if (!env) return;
    jthrowable pending = env->ExceptionOccurred();  // (of what the app is about to hear)
    env->ExceptionClear();
    // MediaDataSource.close(), MediaHTTPConnection.disconnect()
    env->CallVoidMethod(source_, close_);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (pending) env->Throw(pending);
    env->DeleteGlobalRef(source_);
    env->DeleteGlobalRef(chunk_);
  }
  virtual jint Call(JNIEnv* env, int64_t at, jint n) = 0;
  JNIEnv* Env() const {
    JNIEnv* env = nullptr;
    return vm_ && vm_->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK ? env : nullptr;
  }

  JavaVM* vm_ = nullptr;
  jobject source_ = nullptr;
  jbyteArray chunk_ = nullptr;
  jmethodID read_ = nullptr, close_ = nullptr;
  int64_t size_ = -1;
  bool errors_ = false;  // less than 0 is one (an app says -1 at the end)
  bool failed_ = false;
};

class AppSource : public JavaSource {
 public:
  AppSource(JNIEnv* env, jobject source) : JavaSource(env, source) {
    jclass c = env->FindClass("android/media/MediaDataSource");
    read_ = env->GetMethodID(c, "readAt", "(J[BII)I");
    close_ = env->GetMethodID(c, "close", "()V");
    size_ = env->CallLongMethod(source, env->GetMethodID(c, "getSize", "()J"));
    if (env->ExceptionCheck()) env->ExceptionClear(), size_ = -1;
    env->DeleteLocalRef(c);
  }

 private:
  jint Call(JNIEnv* env, int64_t at, jint n) override { return env->CallIntMethod(source_, read_, jlong(at), chunk_, 0, n); }
};

/// The network through the framework's own connection, which goes the app's ways (proxies, cookies, certificates).
class NetworkSource : public JavaSource {
 public:
  NetworkSource(JNIEnv* env, jobject connection, const std::string& url, const std::string& headers) : JavaSource(env, connection) {
    errors_ = true;
    jclass c = env->GetObjectClass(connection);
    read_ = env->GetMethodID(c, "readAt", "(J[BI)I");
    close_ = env->GetMethodID(c, "disconnect", "()V");
    connect_ = env->GetMethodID(c, "connect", "(Ljava/lang/String;Ljava/lang/String;)Landroid/os/IBinder;");
    get_size_ = env->GetMethodID(c, "getSize", "()J");
    env->DeleteLocalRef(c);
    jstring u = env->NewStringUTF(url.c_str()), h = env->NewStringUTF(headers.c_str());
    url_ = static_cast<jstring>(env->NewGlobalRef(u));
    headers_ = static_cast<jstring>(env->NewGlobalRef(h));
    env->DeleteLocalRef(u);
    env->DeleteLocalRef(h);
  }
  ~NetworkSource() override {
    if (JNIEnv* env = Env()) {
      env->DeleteGlobalRef(url_);
      env->DeleteGlobalRef(headers_);
    }
  }
  bool Open(JNIEnv* env) {
    Connect(env);
    if (!env->ExceptionCheck()) size_ = env->CallLongMethod(source_, get_size_);
    return !env->ExceptionCheck();
  }

 private:
  void Connect(JNIEnv* env) {
    jobject binder = env->CallObjectMethod(source_, connect_, url_, headers_);
    if (binder) env->DeleteLocalRef(binder);
  }
  jint Call(JNIEnv* env, int64_t at, jint n) override {
    jint got = env->CallIntMethod(source_, read_, jlong(at), chunk_, n);
    for (const int wait_ms : {100, 400, 1000, 2000}) {  // (a connection that broke off is made anew)
      if (got != -1 || !answered_ || env->ExceptionCheck()) break;
      usleep(useconds_t(wait_ms) * 1000);
      Connect(env);
      if (!env->ExceptionCheck()) got = env->CallIntMethod(source_, read_, jlong(at), chunk_, n);
    }
    if (got <= 0 || env->ExceptionCheck()) return got;
    answered_ = true;
    // (Two gigabytes and more it knows only once it has asked for a part.)
    if (size_ < 0) size_ = env->CallLongMethod(source_, get_size_);
    return got;
  }
  jstring url_, headers_;
  jmethodID connect_, get_size_;
  bool answered_ = false;
};

// ---- sound that is decoded here

class PcmDemuxer : public Demuxer {
 public:
  PcmDemuxer(std::unique_ptr<PcmDecoder> decoder, const char* container) : decoder_(std::move(decoder)), container_(container) {
    TrackFormat t;
    t.mime = "audio/raw";
    t.rate = std::max(1, decoder_->rate());
    t.channels = decoder_->channels();
    if (decoder_->frames() > 0) t.duration_us = Scale(decoder_->frames(), 1000000, t.rate);
    t.bits = decoder_->bits();
    t.pcm_encoding = decoder_->bits() > 16 ? 4 : 2;  // ENCODING_PCM_FLOAT, _16BIT
    t.max_size = size_t(kFrames * t.channels) * (t.pcm_encoding == 4 ? 4 : 2);
    tracks = {t};
  }
  const char* container() const override { return container_; }
  bool At(int, Sample* s) override {
    if (!Fill()) return false;
    s->time_us = Scale(frame_, 1000000, tracks[0].rate);
    return true;
  }
  bool Read(int, Bytes* data) override {
    if (!Fill()) return false;
    const size_t n = size_t(have_ * tracks[0].channels);
    if (tracks[0].pcm_encoding == 4) {
      data->assign(reinterpret_cast<uint8_t*>(chunk_.data()), reinterpret_cast<uint8_t*>(chunk_.data() + n));
      return true;
    }
    data->resize(n * 2);
    for (size_t i = 0; i < n; i++) {
      const auto s = int16_t(std::clamp(lrintf(chunk_[i] * 32768.f), -32768L, 32767L));
      memcpy(data->data() + i * 2, &s, 2);
    }
    return true;
  }
  void Next(int) override {
    if (!Fill()) return;
    frame_ += have_;
    have_ = 0;
  }
  void Seek(int, int64_t us, SeekMode) override {
    frame_ = Scale(std::max<int64_t>(0, us), tracks[0].rate, 1000000);
    decoder_->Seek(frame_);
    have_ = 0;
    ended_ = false;
  }

 private:
  static constexpr int kFrames = 4096;
  bool Fill() {
    if (have_ > 0) return true;
    if (ended_) return false;
    chunk_.resize(size_t(kFrames * tracks[0].channels));
    have_ = std::max(0, decoder_->Read(chunk_.data(), kFrames));
    ended_ = have_ == 0;
    return !ended_;
  }
  std::unique_ptr<PcmDecoder> decoder_;
  const char* container_;
  std::vector<float> chunk_;
  int have_ = 0;
  int64_t frame_ = 0;
  bool ended_ = false;
};

// ---- the extractor

struct Extractor {
  std::mutex lock;
  std::unique_ptr<Demuxer> demuxer;
  struct Selection {
    bool on = false, ended = false;
  };
  std::vector<Selection> tracks;
  int current = -1;      // the track whose sample comes next, once looked for
  bool looked = false, loaded = false;
  int64_t time_us = 0;   // that sample's
  bool sync = true;
  Bytes data;

  void Moved() { looked = loaded = false; }

  /// Of the selected tracks the one whose sample comes first. -1: at the end.
  int Current() {
    if (looked) return current;
    current = -1;
    for (size_t i = 0; i < tracks.size(); i++) {
      Demuxer::Sample s;
      if (!tracks[i].on || tracks[i].ended || !demuxer->At(int(i), &s)) continue;
      if (current >= 0 && s.time_us >= time_us) continue;
      current = int(i);
      time_us = s.time_us;
      sync = s.sync;
    }
    looked = true;
    return current;
  }
  /// The same, with its bytes in `data`.
  int Load() {
    while (Current() >= 0 && !loaded) {
      loaded = demuxer->Read(current, &data);
      if (!loaded) {  // (the file was cut off)
        tracks[size_t(current)].ended = true;
        Moved();
      }
    }
    return current;
  }
};

jfieldID gContext;
std::mutex gContexts;

jfieldID ContextField(JNIEnv* env) {
  if (!gContext) {
    jclass c = env->FindClass("android/media/MediaExtractor");  // initialized by now (an instance exists)
    gContext = env->GetFieldID(c, "mNativeContext", "J");
    env->DeleteLocalRef(c);
  }
  return gContext;
}

using ExtractorRef = std::shared_ptr<Extractor>;

/// Null, with an exception, after release().
ExtractorRef Get(JNIEnv* env, jobject thiz) {
  const jfieldID field = ContextField(env);
  std::lock_guard<std::mutex> g(gContexts);
  auto* ref = reinterpret_cast<ExtractorRef*>(env->GetLongField(thiz, field));
  if (ref) return *ref;
  Throw(env, "java/lang/IllegalStateException", "released");
  return nullptr;
}

void Failed(JNIEnv* env) { Throw(env, "java/io/IOException", "Failed to instantiate extractor."); }

/// WAV, FLAC and others: decoded here. `fd` stays the caller's.
std::unique_ptr<Demuxer> OpenDecoded(int fd, int64_t offset, int64_t length) {
  char h[4] = {};
  pread(fd, h, 4, offset);
  auto decoder = OpenDecoder(fd, offset, length);
  if (!decoder) return nullptr;
  return std::make_unique<PcmDemuxer>(std::move(decoder), !memcmp(h, "RIFF", 4) ? "audio/x-wav" : !memcmp(h, "fLaC", 4) ? "audio/flac" : "audio/raw");
}

void Use(JNIEnv* env, Extractor* x, std::unique_ptr<Demuxer> demuxer) {
  if (env->ExceptionCheck()) return;
  if (!demuxer || demuxer->tracks.empty()) {
    Failed(env);
    return;
  }
  std::lock_guard<std::mutex> g(x->lock);
  x->tracks.assign(demuxer->tracks.size(), {});
  x->demuxer = std::move(demuxer);
  x->Moved();
  MLOG("extractor: %s, %zu tracks", x->demuxer->container(), x->tracks.size());
}

void OpenFile(JNIEnv* env, Extractor* x, int fd, int64_t offset, int64_t length) {
  struct stat st;
  if (fstat(fd, &st) != 0) {
    Throw(env, "java/io/IOException", "bad file descriptor");
    return;
  }
  offset = std::clamp<int64_t>(offset, 0, st.st_size);
  if (length < 0 || length > st.st_size - offset) length = st.st_size - offset;
  Use(env, x, OpenAny(fd, offset, length));
}

// ---- android.media.MediaExtractor

void ex_init(JNIEnv*, jclass) {}
void ex_setup(JNIEnv* env, jobject thiz) {
  env->SetLongField(thiz, ContextField(env), reinterpret_cast<jlong>(new ExtractorRef(std::make_shared<Extractor>())));
}
void ex_release(JNIEnv* env, jobject thiz) {
  const jfieldID field = ContextField(env);
  ExtractorRef* ref;
  {
    std::lock_guard<std::mutex> g(gContexts);
    ref = reinterpret_cast<ExtractorRef*>(env->GetLongField(thiz, field));
    env->SetLongField(thiz, field, 0);
  }
  delete ref;
}

void ex_setDataSourceFd(JNIEnv* env, jobject thiz, jobject fdObj, jlong offset, jlong length) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return;
  if (!fdObj) {
    Throw(env, "java/lang/IllegalArgumentException", "no file descriptor");
    return;
  }
  jclass c = env->FindClass("java/io/FileDescriptor");
  const int fd = env->GetIntField(fdObj, env->GetFieldID(c, "descriptor", "I"));
  env->DeleteLocalRef(c);
  MLOG("extractor setDataSource fd=%d offset=%lld length=%lld", fd, (long long)offset, (long long)length);
  OpenFile(env, x.get(), fd, offset, length);
}

void ex_setDataSourcePath(JNIEnv* env, jobject thiz, jobject service, jstring jpath, jobjectArray keys, jobjectArray values) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return;
  if (!jpath) {
    Throw(env, "java/lang/IllegalArgumentException", "no path");
    return;
  }
  std::string path = Str(env, jpath);
  MLOG("extractor setDataSource path %s", path.c_str());
  if (service) {
    std::string headers;
    for (jsize i = 0, n = keys && values ? env->GetArrayLength(keys) : 0; i < n; i++) {
      jstring k = static_cast<jstring>(env->GetObjectArrayElement(keys, i)), v = static_cast<jstring>(env->GetObjectArrayElement(values, i));
      headers += Str(env, k) + ": " + Str(env, v) + "\r\n";
      env->DeleteLocalRef(k);
      env->DeleteLocalRef(v);
    }
    auto source = OpenNetworkSource(env, service, path, headers);
    if (source) Use(env, x.get(), OpenAny(std::make_shared<Reader>(std::move(source))));
    else if (!env->ExceptionCheck()) Failed(env);
    return;
  }
  if (path.rfind("file://", 0) == 0) path = path.substr(7);
  char buf[1024];
  const int fd = open(andropkg_translate_path(path.c_str(), buf, sizeof buf), O_RDONLY | O_CLOEXEC);
  if (fd < 0) {
    Throw(env, "java/io/IOException", "Failed to open " + path);
    return;
  }
  OpenFile(env, x.get(), fd, 0, -1);
  close(fd);
}

void ex_setDataSourceMedia(JNIEnv* env, jobject thiz, jobject source) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return;
  if (!source) {
    Throw(env, "java/lang/IllegalArgumentException", "no data source");
    return;
  }
  MLOG("extractor setDataSource MediaDataSource");
  Use(env, x.get(), OpenAny(std::make_shared<Reader>(OpenAppSource(env, source))));
}

jint ex_trackCount(JNIEnv* env, jobject thiz) {
  const ExtractorRef x = Get(env, thiz);
  return x ? jint(x->tracks.size()) : 0;
}

/// Null, with an exception, if there is no such track.
const TrackFormat* TrackAt(JNIEnv* env, Extractor* x, jint i) {
  if (i >= 0 && size_t(i) < x->tracks.size()) return &x->demuxer->tracks[size_t(i)];
  Throw(env, "java/lang/IllegalArgumentException", "bad track index");
  return nullptr;
}

jobject ex_trackFormat(JNIEnv* env, jobject thiz, jint i) {
  const ExtractorRef x = Get(env, thiz);
  const TrackFormat* t = x ? TrackAt(env, x.get(), i) : nullptr;
  if (!t) return nullptr;
  JMap m(env);
  auto put = [&](const char* key, int v) {
    if (v > 0) m.PutInt(key, v);
  };
  m.PutString("mime", t->mime);
  put("track-id", t->id);
  if (!t->language.empty()) m.PutString("language", t->language);
  if (t->duration_us >= 0) m.PutLong("durationUs", t->duration_us);
  m.PutInt("max-input-size", int(std::max<size_t>(t->max_size, 8192)));
  put("bitrate", t->bitrate);
  put("max-bitrate", t->max_bitrate);
  put("profile", t->profile);
  put("level", t->level);
  if (t->mime == "audio/mp4a-latm") put("aac-profile", t->profile);
  if (t->width > 0) {
    m.PutInt("width", t->width);
    m.PutInt("height", t->height);
    put("display-width", t->display_width);
    put("display-height", t->display_height);
    put("sar-width", t->sar_width);
    put("sar-height", t->sar_height);
    put("frame-rate", int(lrintf(t->frame_rate)));
    put("rotation-degrees", t->rotation);
    put("color-standard", t->color_standard);
    put("color-transfer", t->color_transfer);
    put("color-range", t->color_range);
    if (!t->hdr.empty()) m.PutBuffer("hdr-static-info", t->hdr);
  }
  if (t->channels > 0) {
    m.PutInt("sample-rate", t->rate);
    m.PutInt("channel-count", t->channels);
    put("pcm-encoding", t->pcm_encoding);
    if (t->delay >= 0) {
      m.PutInt("encoder-delay", t->delay);
      m.PutInt("encoder-padding", std::max(0, t->padding));
    }
  }
  for (size_t k = 0; k < t->csd.size(); k++) m.PutBuffer(("csd-" + std::to_string(k)).c_str(), t->csd[k]);
  return m.get();
}

jobject ex_fileFormat(JNIEnv* env, jobject thiz) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return nullptr;
  JMap m(env);
  if (x->demuxer) m.PutString("mime", x->demuxer->container());
  return m.get();
}

jobject ex_metrics(JNIEnv* env, jobject thiz) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return nullptr;
  Metrics m(env);
  if (!x->demuxer) return m.get();
  const std::string mime = x->demuxer->container();
  static const char* const kNames[][2] = {{"/mp4", "MPEG4Extractor"}, {"/webm", "MatroskaExtractor"}, {"/x-matroska", "MatroskaExtractor"},
                                          {"/ogg", "OggExtractor"}, {"/mpeg", "MP3Extractor"}, {"/aac-adts", "AACExtractor"},
                                          {"/amr", "AMRExtractor"}, {"/x-wav", "WAVExtractor"}, {"/flac", "FLACExtractor"}};
  for (const auto& n : kNames) if (mime.find(n[0]) != std::string::npos) m.Put("android.media.mediaextractor.fmt", n[1]);
  m.Put("android.media.mediaextractor.mime", mime);
  m.Put("android.media.mediaextractor.ntrk", int(x->tracks.size()));
  return m.get();
}

void Select(JNIEnv* env, jobject thiz, jint i, bool on) {
  const ExtractorRef x = Get(env, thiz);
  if (!x || !TrackAt(env, x.get(), i)) return;
  std::lock_guard<std::mutex> g(x->lock);
  Extractor::Selection& s = x->tracks[size_t(i)];
  if (s.on == on) return;
  // (A track that is taken back begins anew.)
  if (on) x->demuxer->Seek(i, INT64_MIN / 4, SeekMode::kPrevious);
  s = {on, false};
  x->Moved();
}
void ex_select(JNIEnv* env, jobject thiz, jint i) { Select(env, thiz, i, true); }
void ex_unselect(JNIEnv* env, jobject thiz, jint i) { Select(env, thiz, i, false); }

jint ex_readSampleData(JNIEnv* env, jobject thiz, jobject buf, jint offset) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return -1;
  if (!buf || offset < 0) {
    Throw(env, "java/lang/IllegalArgumentException", "bad buffer");
    return -1;
  }
  std::lock_guard<std::mutex> g(x->lock);
  if (x->Load() < 0) return -1;
  const Bytes& data = x->data;
  jclass bc = env->FindClass("java/nio/ByteBuffer"), base = env->FindClass("java/nio/Buffer");
  if (auto* to = static_cast<uint8_t*>(env->GetDirectBufferAddress(buf))) {
    if (offset + jlong(data.size()) > env->GetDirectBufferCapacity(buf)) {
      Throw(env, "java/lang/IllegalArgumentException", "buffer too small");
      return -1;
    }
    if (!data.empty()) memcpy(to + offset, data.data(), data.size());
  } else {  // a heap buffer
    auto a = static_cast<jbyteArray>(env->CallObjectMethod(buf, env->GetMethodID(bc, "array", "()[B")));
    if (env->ExceptionCheck()) return -1;
    const jint from = env->CallIntMethod(buf, env->GetMethodID(bc, "arrayOffset", "()I"));
    if (offset + jlong(data.size()) > env->GetArrayLength(a) - from) {
      Throw(env, "java/lang/IllegalArgumentException", "buffer too small");
      return -1;
    }
    env->SetByteArrayRegion(a, from + offset, jsize(data.size()), reinterpret_cast<const jbyte*>(data.data()));
    env->DeleteLocalRef(a);
  }
  jobject r1 = env->CallObjectMethod(buf, env->GetMethodID(base, "limit", "(I)Ljava/nio/Buffer;"), jint(offset + jint(data.size())));
  jobject r2 = env->CallObjectMethod(buf, env->GetMethodID(base, "position", "(I)Ljava/nio/Buffer;"), offset);
  for (jobject r : {r1, r2, static_cast<jobject>(bc), static_cast<jobject>(base)}) env->DeleteLocalRef(r);
  return jint(data.size());
}

jboolean ex_advance(JNIEnv* env, jobject thiz) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return JNI_FALSE;
  std::lock_guard<std::mutex> g(x->lock);
  if (x->Current() < 0) return JNI_FALSE;
  x->demuxer->Next(x->current);
  x->Moved();
  return x->Current() >= 0;
}

/// Runs `f` on the extractor if it is at a sample; -1 otherwise.
template <typename F>
jlong AtSample(JNIEnv* env, jobject thiz, F f) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return -1;
  std::lock_guard<std::mutex> g(x->lock);
  return x->Current() < 0 ? -1 : f(*x);
}
jint ex_sampleTrack(JNIEnv* env, jobject thiz) {
  return jint(AtSample(env, thiz, [](Extractor& x) { return jlong(x.current); }));
}
jlong ex_sampleTime(JNIEnv* env, jobject thiz) {
  return AtSample(env, thiz, [](Extractor& x) { return jlong(x.time_us); });
}
jlong ex_sampleSize(JNIEnv* env, jobject thiz) {
  return AtSample(env, thiz, [](Extractor& x) { return x.Load() < 0 ? jlong(-1) : jlong(x.data.size()); });
}
jint ex_sampleFlags(JNIEnv* env, jobject thiz) {  // SAMPLE_FLAG_SYNC
  return jint(AtSample(env, thiz, [](Extractor& x) { return jlong(x.sync ? 1 : 0); }));
}

void ex_seekTo(JNIEnv* env, jobject thiz, jlong us, jint mode) {
  const ExtractorRef x = Get(env, thiz);
  if (!x) return;
  std::lock_guard<std::mutex> g(x->lock);
  for (size_t i = 0; i < x->tracks.size(); i++) {
    if (!x->tracks[i].on) continue;
    x->demuxer->Seek(int(i), us, SeekMode(std::clamp(mode, 0, 2)));
    x->tracks[i].ended = false;
  }
  x->Moved();
}

jlong ex_cachedDuration(JNIEnv*, jobject) { return -1; }
jboolean ex_cacheEos(JNIEnv*, jobject) { return JNI_TRUE; }
jboolean ex_cryptoInfo(JNIEnv*, jobject, jobject) { return JNI_FALSE; }

}  // namespace

std::unique_ptr<Source> OpenFileSource(int fd, int64_t offset, int64_t length) { return std::make_unique<FileSource>(fd, offset, length); }

std::unique_ptr<Source> OpenAppSource(JNIEnv* env, jobject source) { return std::make_unique<AppSource>(env, source); }

std::unique_ptr<Source> OpenNetworkSource(JNIEnv* env, jobject service, const std::string& url, const std::string& headers) {
  jclass c = env->FindClass("android/media/MediaHTTPService");
  jobject connection = env->CallObjectMethod(service, env->GetMethodID(c, "makeHTTPConnection", "()Landroid/media/IMediaHTTPConnection;"));
  env->DeleteLocalRef(c);
  if (env->ExceptionCheck() || !connection) return nullptr;
  auto s = std::make_unique<NetworkSource>(env, connection, url, headers);
  env->DeleteLocalRef(connection);
  return s->Open(env) ? std::move(s) : nullptr;
}

std::unique_ptr<Demuxer> OpenAny(int fd, int64_t offset, int64_t length) {
  const int own = fcntl(fd, F_DUPFD_CLOEXEC, 0);
  if (own < 0) return nullptr;
  auto demuxer = OpenDemuxer(std::make_shared<Reader>(OpenFileSource(own, offset, length)));
  return demuxer ? std::move(demuxer) : OpenDecoded(fd, offset, length);
}

std::unique_ptr<Demuxer> OpenAny(std::shared_ptr<Reader> in) {
  auto demuxer = OpenDemuxer(in);
  uint8_t h[4];
  if (demuxer || in->failed() || !in->Read(0, h, 4) ||
      (memcmp(h, "RIFF", 4) && memcmp(h, "fLaC", 4) && memcmp(h, "FORM", 4) && memcmp(h, "caff", 4))) {
    return demuxer;
  }
  // (Its decoder needs a file.)
  char path[1024];
  snprintf(path, sizeof path, "%s/andropkg-extractor-XXXXXX", getenv("TMPDIR") ?: "/tmp");
  const int fd = mkstemp(path);
  if (fd < 0) return nullptr;
  Bytes b;
  for (int64_t at = 0; !(b = in->Get(at, 1 << 18)).empty(); at += int64_t(b.size())) {
    if (pwrite(fd, b.data(), b.size(), at) != ssize_t(b.size())) break;
  }
  demuxer = OpenDecoded(fd, 0, -1);
  unlink(path);
  close(fd);
  return demuxer;
}

void RegisterExtractor(JNIEnv* env) {
#define M(n, s, f) {n, s, reinterpret_cast<void*>(f)}
  static const JNINativeMethod kExtractor[] = {
      M("native_init", "()V", ex_init),
      M("native_setup", "()V", ex_setup),
      M("native_finalize", "()V", ex_release),
      M("release", "()V", ex_release),
      M("setDataSource", "(Ljava/io/FileDescriptor;JJ)V", ex_setDataSourceFd),
      M("nativeSetDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", ex_setDataSourcePath),
      M("setDataSource", "(Landroid/media/MediaDataSource;)V", ex_setDataSourceMedia),
      M("getTrackCount", "()I", ex_trackCount),
      M("getTrackFormatNative", "(I)Ljava/util/Map;", ex_trackFormat),
      M("getFileFormatNative", "()Ljava/util/Map;", ex_fileFormat),
      M("selectTrack", "(I)V", ex_select),
      M("unselectTrack", "(I)V", ex_unselect),
      M("seekTo", "(JI)V", ex_seekTo),
      M("advance", "()Z", ex_advance),
      M("readSampleData", "(Ljava/nio/ByteBuffer;I)I", ex_readSampleData),
      M("getSampleTrackIndex", "()I", ex_sampleTrack),
      M("getSampleTime", "()J", ex_sampleTime),
      M("getSampleSize", "()J", ex_sampleSize),
      M("getSampleFlags", "()I", ex_sampleFlags),
      M("getCachedDuration", "()J", ex_cachedDuration),
      M("hasCacheReachedEndOfStream", "()Z", ex_cacheEos),
      M("native_getMetrics", "()Landroid/os/PersistableBundle;", ex_metrics),
      M("getSampleCryptoInfo", "(Landroid/media/MediaCodec$CryptoInfo;)Z", ex_cryptoInfo),
  };
#undef M
  RegisterDeclared(env, "android/media/MediaExtractor", kExtractor, sizeof kExtractor / sizeof *kExtractor);
}

}  // namespace andropkg_media
