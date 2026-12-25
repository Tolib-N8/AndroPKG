// andropkg: libmedia_jni — android.media.MediaPlayer on AVPlayer.
//
// Video: an AVPlayerItemVideoOutput (BGRA, Metal-compatible) is polled at 60 Hz and new frames
// are shown on the Surface given to setDisplay/setSurface (window_jni.cc, as MediaCodec does).
//
// Data sources: a FileDescriptor (MediaPlayer opens paths, assets and content: URIs itself
// and hands us the fd) is resolved to its host file with F_GETPATH; a sub-range of a file
// (e.g. a raw resource inside the APK) is copied out first. http(s) URLs go to AVPlayer as is.
// The content type is sniffed from the first bytes, since Android files rarely carry a usable
// extension. Events go back through MediaPlayer.postEventFromNative, like the real player's.
#import <AVFoundation/AVFoundation.h>
#import <AudioToolbox/AudioToolbox.h>
#import <CoreVideo/CoreVideo.h>
#import <MediaToolbox/MediaToolbox.h>
#import <QuartzCore/QuartzCore.h>
#import <Foundation/Foundation.h>
#include <TargetConditionals.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/param.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <vector>

#include "audio_effects.h"
#include "audio_session.h"
#include "channels.h"
#include "volume_shaper.h"
#include "decoder.h"
#include "jni_defaults.h"
#include "tags.h"

#include "andropkg/paths.h"

// file:// URLs name Android paths (/data/user/0/<pkg>/..., /sdcard/...): map them to the sandbox.
static NSURL* AndropkgHostURL(NSURL* url) {
  if (!url.isFileURL || !url.path) return url;
  char buf[1024];
  const char* t = andropkg_translate_path(url.path.fileSystemRepresentation, buf, sizeof buf);
  return [NSURL fileURLWithPath:@(t)];
}


namespace {
JavaVM* gVm;
jclass gMediaPlayerClass;
jfieldID gNativeContext;  // MediaPlayer.mNativeContext
jmethodID gPostEvent;     // static postEventFromNative(Object, int, int, int, Object)

enum {
  MEDIA_PREPARED = 1, MEDIA_PLAYBACK_COMPLETE = 2, MEDIA_SEEK_COMPLETE = 4, MEDIA_STARTED = 6,
  MEDIA_PAUSED = 7, MEDIA_STOPPED = 8, MEDIA_ERROR = 100, MEDIA_SET_VIDEO_SIZE = 5, MEDIA_AUDIO_ROUTING_CHANGED = 10000,
};
constexpr int kErrorUnknown = 1, kErrorIo = -1004, kErrorUnsupported = -1010;

/// A JNIEnv for the current thread; threads the VM does not know (GCD workers, Core Audio)
/// are attached for the scope only, since they may exit without telling ART.
class ScopedEnv {
 public:
  ScopedEnv() {
    if (gVm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6) != JNI_OK) {
      gVm->AttachCurrentThread(&env_, nullptr);
      attached_ = true;
    }
  }
  ~ScopedEnv() {
    if (attached_) gVm->DetachCurrentThread();
  }
  JNIEnv* operator->() const { return env_; }
  JNIEnv* get() const { return env_; }

 private:
  JNIEnv* env_ = nullptr;
  bool attached_ = false;
};

/// MIME type from the first bytes, or nil if AVFoundation cannot play it.
NSString* SniffMime(const uint8_t* b, size_t n, bool* unsupported) {
  *unsupported = false;
  if (n >= 4 && !memcmp(b, "OggS", 4)) return @"audio/ogg";  // Vorbis/Opus: PcmBackend, not AVPlayer
  if (n >= 4 && !memcmp(b, "fLaC", 4)) return @"audio/flac";
  if (n >= 12 && !memcmp(b, "RIFF", 4) && !memcmp(b + 8, "WAVE", 4)) return @"audio/wav";
  if (n >= 3 && !memcmp(b, "ID3", 3)) return @"audio/mpeg";
  if (n >= 12 && !memcmp(b + 4, "ftyp", 4)) {
    bool video = !memcmp(b + 8, "isom", 4) || !memcmp(b + 8, "mp41", 4) || !memcmp(b + 8, "mp42", 4) ||
                 !memcmp(b + 8, "avc1", 4) || !memcmp(b + 8, "qt  ", 4);
    return video ? @"video/mp4" : @"audio/mp4";
  }
  if (n >= 6 && !memcmp(b, "#!AMR\n", 6)) return @"audio/amr";
  if (n >= 4 && !memcmp(b, "FORM", 4)) return @"audio/aiff";
  if (n >= 4 && !memcmp(b, "caff", 4)) return @"audio/x-caf";
  if (n >= 4 && !memcmp(b, "\x1a\x45\xdf\xa3", 4)) { *unsupported = true; return nil; }  // Matroska/WebM
  if (n >= 2 && b[0] == 0xFF && (b[1] & 0xF6) == 0xF0) return @"audio/aac";  // ADTS
  if (n >= 2 && b[0] == 0xFF && (b[1] & 0xE0) == 0xE0) return @"audio/mpeg";  // MPEG audio frame
  return nil;
}
}  // namespace


/// The player's sound on its way through the audio effects. (Of the player and of the tap below.)
using Effects = std::shared_ptr<void>;

/// Playback of sound files: a decoder feeding an AudioQueue. (AVPlayer can't play Ogg, and has a gap
/// of 0.3 s wherever a file starts over.)
class PcmBackend {
 public:
  using Ended = std::function<void()>;
  explicit PcmBackend(Effects effects) : effects_(std::move(effects)) {
    andropkg_effects::api().source_delay(effects_.get(), 300);  // (its three buffers)
  }
  ~PcmBackend() {
    if (queue_) AudioQueueDispose(queue_, true);
  }

  /// `alone`: nothing else plays it (AVPlayer does more with more than two channels: they are heard from around).
  bool Open(const char* path, bool alone) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    dec_ = andropkg_media::OpenDecoder(fd, 0, -1);
    close(fd);
    if (!dec_ || (dec_->channels() > 2 && !alone)) return false;
    channels_ = std::min(dec_->channels(), 2);
    mix_ = andropkg_media::StereoMix(dec_->channels());
    AudioStreamBasicDescription f = {};
    f.mSampleRate = dec_->rate();
    f.mFormatID = kAudioFormatLinearPCM;
    f.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    f.mChannelsPerFrame = UInt32(channels_);
    f.mBitsPerChannel = 32;
    f.mBytesPerFrame = f.mBytesPerPacket = UInt32(4 * channels_);
    f.mFramesPerPacket = 1;
    if (AudioQueueNewOutput(&f, &PcmBackend::Callback, this, nullptr, nullptr, 0, &queue_) != noErr) return false;
    buffer_frames_ = dec_->rate() / 10;  // 100 ms
    scratch_.resize(size_t(buffer_frames_) * dec_->channels());
    for (int i = 0; i < 3; i++) {
      AudioQueueBufferRef b;
      if (AudioQueueAllocateBuffer(queue_, UInt32(buffer_frames_ * 4 * channels_), &b) != noErr) return false;
      all_.push_back(b);
      free_.insert(b);
    }
    return true;
  }

  int64_t DurationMs() const { return dec_->frames() > 0 ? dec_->frames() * 1000 / dec_->rate() : -1; }
  int64_t PositionMs() {
    std::lock_guard<std::recursive_mutex> l(lock_);
    return NowLocked() * 1000 / dec_->rate();
  }
  void SetVolume(float v) { AudioQueueSetParameter(queue_, kAudioQueueParam_Volume, v); }
  void SetLooping(bool on) { looping_ = on; }
  void OnEnded(Ended e) { ended_ = std::move(e); }

  void SetSpeed(float speed, float pitch) {
    speed = std::clamp(speed, 0.5f, 2.f);  // (AudioQueue's range)
    bool was_playing = playing_;
    if (!stretch_ && (speed != 1 || pitch != 1)) {  // what does it goes only into a queue that is stopped
      int64_t at;
      {
        std::lock_guard<std::recursive_mutex> l(lock_);
        at = NowLocked();
        playing_ = false;
      }
      Flush();
      UInt32 on = 1, how = kAudioQueueTimePitchAlgorithm_Spectral;
      stretch_ = AudioQueueSetProperty(queue_, kAudioQueueProperty_EnableTimePitch, &on, sizeof on) == noErr;
      AudioQueueSetProperty(queue_, kAudioQueueProperty_TimePitchAlgorithm, &how, sizeof how);
      GoTo(at);
    }
    {
      std::lock_guard<std::recursive_mutex> l(lock_);
      since_ = NowLocked() - heard_;
      since_ns_ = playing_ && !held_ ? Clock() : 0;
      speed_ = speed;
    }
    AudioQueueSetParameter(queue_, kAudioQueueParam_PlayRate, speed);
    AudioQueueSetParameter(queue_, kAudioQueueParam_Pitch, std::clamp(1200 * log2f(std::max(pitch, 0.1f)), -2400.f, 2400.f));
    if (was_playing) Start();
  }

  void Start() {
    {
      std::lock_guard<std::recursive_mutex> l(lock_);
      if (playing_) return;
      if (finished_) RewindLocked();
      playing_ = true;
      PrimeLocked();
      if (held_) return;
      since_ns_ = Clock();
    }
    AudioQueueStart(queue_, nullptr);
  }

  /// iOS does not let it sound: it stands still.
  void Hold(bool on) {
    {
      std::lock_guard<std::recursive_mutex> l(lock_);
      if (held_ == on) return;
      if (on) since_ = NowLocked() - heard_;
      held_ = on;
      if (!playing_) return;
      since_ns_ = on ? 0 : Clock();
    }
    if (on) AudioQueuePause(queue_);
    else AudioQueueStart(queue_, nullptr);
  }

  void Pause() {
    {
      std::lock_guard<std::recursive_mutex> l(lock_);
      if (!playing_) return;
      since_ = NowLocked() - heard_;
      since_ns_ = 0;
      playing_ = false;
    }
    AudioQueuePause(queue_);
  }

  void Stop() {
    {
      std::lock_guard<std::recursive_mutex> l(lock_);
      playing_ = false;
    }
    Flush();
    std::lock_guard<std::recursive_mutex> l(lock_);
    RewindLocked();
  }

  void SeekMs(int64_t ms) {
    bool was_playing;
    {
      std::lock_guard<std::recursive_mutex> l(lock_);
      was_playing = playing_;
      playing_ = false;
    }
    Flush();
    GoTo(ms * dec_->rate() / 1000);
    if (was_playing) Start();
  }

  bool playing() const { return playing_; }

 private:
  static int64_t Clock() { return int64_t(clock_gettime_nsec_np(CLOCK_UPTIME_RAW)); }

  /// What is heard now, in frames: the end of the last buffer that was, and from there by the clock.
  int64_t NowLocked() const {
    int64_t since = since_;
    if (since_ns_) since += int64_t(double(Clock() - since_ns_) * 1e-9 * dec_->rate() * double(speed_));
    int64_t at = heard_ + std::min<int64_t>(since, buffer_frames_);
    if (dec_->frames() <= 0 || at < dec_->frames()) return at;
    return looping_ ? at - dec_->frames() : dec_->frames();
  }

  void GoTo(int64_t frame) {  // (flushed)
    std::lock_guard<std::recursive_mutex> l(lock_);
    frame = std::max<int64_t>(0, frame);
    if (dec_->frames() > 0) frame = std::min(frame, dec_->frames());
    dec_->Seek(frame);
    at_ = heard_ = frame;
    since_ = since_ns_ = 0;
    eos_ = finished_ = false;
  }

  /// Stops the queue at once; every buffer is ours again and stale callbacks are ignored.
  void Flush() {
    AudioQueueStop(queue_, true);
    std::lock_guard<std::recursive_mutex> l(lock_);
    gen_++;
    free_.insert(all_.begin(), all_.end());
    meta_.clear();
  }

  void RewindLocked() {
    GoTo(0);
  }

  void PrimeLocked() {
    std::vector<AudioQueueBufferRef> bufs(free_.begin(), free_.end());
    for (auto b : bufs) FillLocked(b);
  }

  /// Decodes into `b` and enqueues it; false (buffer stays free) at the end of the stream.
  bool FillLocked(AudioQueueBufferRef b) {
    float* out = static_cast<float*>(b->mAudioData);
    const size_t src = size_t(dec_->channels());
    int n = 0;
    while (!eos_ && n < buffer_frames_) {
      int got = dec_->Read(scratch_.data(), buffer_frames_ - n);
      for (int i = 0; i < got; i++) {
        const float* f = &scratch_[size_t(i) * src];
        if (src > 2) mix_.Frame(f, out + (n + i) * channels_);
        else std::copy(f, f + src, out + (n + i) * channels_);
      }
      if (got > 0) {
        n += got;
        at_ += got;
      } else if (looping_ && at_ > 0) {  // on from the start, without a gap
        dec_->Seek(0);
        at_ = 0;
      } else {
        eos_ = true;
      }
    }
    if (n == 0) return false;
    float* channels[] = {out, out + 1};
    andropkg_effects::api().process(effects_.get(), channels, channels_, channels_, n, dec_->rate());
    b->mAudioDataByteSize = UInt32(n * 4 * channels_);
    meta_[b] = {gen_, at_};
    free_.erase(b);
    AudioQueueEnqueueBuffer(queue_, b, 0, nullptr);
    return true;
  }

  static void Callback(void* self, AudioQueueRef, AudioQueueBufferRef b) {
    static_cast<PcmBackend*>(self)->Played(b);
  }

  void Played(AudioQueueBufferRef b) {
    Ended notify;
    {
      std::lock_guard<std::recursive_mutex> l(lock_);
      auto it = meta_.find(b);
      if (it == meta_.end() || it->second.first != gen_) return;  // flushed
      heard_ = it->second.second;
      since_ = 0;
      since_ns_ = playing_ ? Clock() : 0;
      meta_.erase(it);
      free_.insert(b);
      if (!playing_) return;
      FillLocked(b);
      if (eos_ && meta_.empty()) {  // everything decoded has been heard
        if (looping_) {
          RewindLocked();
          PrimeLocked();
          return;
        }
        playing_ = false;
        finished_ = true;
        notify = ended_;
      }
    }
    if (notify) {
      AudioQueueStop(queue_, false);
      notify();
    }
  }

  const Effects effects_;
  std::unique_ptr<andropkg_media::PcmDecoder> dec_;
  andropkg_media::StereoMix mix_{2};
  AudioQueueRef queue_ = nullptr;
  std::vector<AudioQueueBufferRef> all_;
  std::set<AudioQueueBufferRef> free_;
  std::map<AudioQueueBufferRef, std::pair<int, int64_t>> meta_;  // generation, the stream's position at its end
  std::vector<float> scratch_;
  std::recursive_mutex lock_;
  int channels_ = 0, buffer_frames_ = 0, gen_ = 0;
  int64_t at_ = 0, heard_ = 0;  // positions in frames: of the decoder, of what has been played
  int64_t since_ = 0, since_ns_ = 0;  // how much of the next buffer had been, and when; 0: it is not played
  float speed_ = 1;
  bool stretch_ = false, held_ = false;
  std::atomic<bool> playing_{false}, looping_{false};
  bool eos_ = false, finished_ = false;
  Ended ended_;
};

// ---- the audio effects of what AVPlayer plays: a tap in its item's audio mix ---------------------
namespace {
struct TapContext {
  Effects effects;
  CMTimebaseRef timebase;  // the item's: what is heard now
  int rate = 48000;
  bool interleaved = false, floats = true;
};

void TapInit(MTAudioProcessingTapRef, void* context, void** storage) { *storage = context; }

void TapFinalize(MTAudioProcessingTapRef tap) {
  auto* t = static_cast<TapContext*>(MTAudioProcessingTapGetStorage(tap));
  if (t->timebase) CFRelease(t->timebase);
  delete t;
}

void TapPrepare(MTAudioProcessingTapRef tap, CMItemCount, const AudioStreamBasicDescription* f) {
  auto* t = static_cast<TapContext*>(MTAudioProcessingTapGetStorage(tap));
  t->rate = int(f->mSampleRate);
  t->interleaved = !(f->mFormatFlags & kAudioFormatFlagIsNonInterleaved);
  t->floats = (f->mFormatFlags & kAudioFormatFlagIsFloat) && f->mBitsPerChannel == 32;
}

void TapProcess(MTAudioProcessingTapRef tap, CMItemCount frames, MTAudioProcessingTapFlags, AudioBufferList* data,
                CMItemCount* frames_out, MTAudioProcessingTapFlags* flags_out) {
  CMTimeRange range = kCMTimeRangeInvalid;
  if (MTAudioProcessingTapGetSourceAudio(tap, frames, data, flags_out, &range, frames_out) != noErr) return;
  auto* t = static_cast<TapContext*>(MTAudioProcessingTapGetStorage(tap));
  if (!t->floats || data->mNumberBuffers < 1 || !data->mBuffers[0].mData) return;
  if (t->timebase && CMTIME_IS_NUMERIC(range.start)) {
    double ahead = CMTimeGetSeconds(CMTimeSubtract(range.start, CMTimebaseGetTime(t->timebase)));
    andropkg_effects::api().source_delay(t->effects.get(), int(ahead * 1000));
  }
  float* channels[8];
  int count = t->interleaved ? int(data->mBuffers[0].mNumberChannels) : int(data->mNumberBuffers);
  count = std::min(count, 8);
  for (int c = 0; c < count; c++) {
    channels[c] = static_cast<float*>(data->mBuffers[t->interleaved ? 0 : c].mData) + (t->interleaved ? c : 0);
  }
  int stride = t->interleaved ? int(data->mBuffers[0].mNumberChannels) : 1;
  andropkg_effects::api().process(t->effects.get(), channels, count, stride, int(*frames_out), t->rate);
}
}  // namespace

// window_jni.cc (libandroid_runtime): shows a decoded frame on a Surface (its mNativeObject).
static void PostToSurface(int64_t surface, CVPixelBufferRef frame) {
  using Post = void (*)(int64_t, void*, int64_t);
  static Post post = reinterpret_cast<Post>(dlsym(RTLD_DEFAULT, "andropkg_surface_post_pixel_buffer"));
  if (post) post(surface, frame, -1);
}

@interface AndropkgPlayer : NSObject {
 @public
  std::shared_ptr<PcmBackend> pcm_;  // set instead of `player` for Ogg
  jobject weak_;  // global ref to the WeakReference<MediaPlayer>
  std::atomic<int64_t> surface_;  // Surface.mNativeObject frames go to (0: none)
  dispatch_source_t videoTimer_;
  Effects effects_;
  int session_;
  int sendTo_;  // an auxiliary effect
  float sendLevel_;
  void* watch_;  // of the effects that the app makes
  void* member_;  // of the audio session
  std::atomic<bool> held_;  // by it
  std::mutex pcmLock_;  // pcm_, for other threads than the app's
  std::unique_ptr<andropkg_media::VolumeShapers> shapers_;
  std::atomic<float> shaped_;
  std::atomic<bool> watchesRoute_;
}
@property(nonatomic, strong) AVPlayerItemVideoOutput* videoOutput;
@property(nonatomic) int videoWidth;
@property(nonatomic) int videoHeight;
@property(nonatomic, strong) NSURL* url;
@property(nonatomic, strong) NSString* mime;
@property(nonatomic, strong) NSString* tempPath;
@property(nonatomic, strong) AVPlayer* player;
@property(nonatomic, strong) AVPlayerItem* item;
@property(nonatomic, strong) id endObserver;
@property(nonatomic, strong) id timeObserver;
@property(nonatomic) BOOL ended;
@property(nonatomic) BOOL looping;
@property(nonatomic) BOOL playing;
@property(nonatomic) BOOL unsupported;
@property(nonatomic) float volume;
@property(nonatomic) float speed, pitch;
@property(nonatomic) int64_t durationMs;
@end

@implementation AndropkgPlayer
- (instancetype)init {
  if ((self = [super init])) {
    _volume = 1.f;
    _speed = _pitch = 1.f;
    _durationMs = -1;
    shaped_ = 1;
    __weak AndropkgPlayer* weakSelf = self;
    shapers_ = std::make_unique<andropkg_media::VolumeShapers>([weakSelf](float v) {
      AndropkgPlayer* me = weakSelf;
      if (!me) return;
      me->shaped_ = v;
      [me applyVolume];
    });
  }
  return self;
}

- (std::shared_ptr<PcmBackend>)pcm {
  std::lock_guard<std::mutex> l(pcmLock_);
  return pcm_;
}

- (void)setPcm:(std::shared_ptr<PcmBackend>)pcm {
  std::lock_guard<std::mutex> l(pcmLock_);
  pcm_.swap(pcm);
}

- (void)applyVolume {
  float v = _volume * shaped_;
  _player.volume = v;
  if (auto pcm = [self pcm]) pcm->SetVolume(v);
}

- (void)post:(int)what arg1:(int)a1 arg2:(int)a2 {
  if (!weak_) return;
  ScopedEnv env;
  env->CallStaticVoidMethod(gMediaPlayerClass, gPostEvent, weak_, what, a1, a2, nullptr);
  if (env->ExceptionCheck()) env->ExceptionClear();
}

+ (dispatch_queue_t)queue {
  static dispatch_queue_t q;
  static dispatch_once_t once;
  dispatch_once(&once, ^{ q = dispatch_queue_create("andropkg.mediaplayer", DISPATCH_QUEUE_SERIAL); });
  return q;
}

- (void)teardown {
  if (videoTimer_) dispatch_source_cancel(videoTimer_);
  videoTimer_ = nil;
  _videoOutput = nil;
  if (pcm_) pcm_->Stop();
  [self setPcm:nullptr];
  if (_endObserver) [[NSNotificationCenter defaultCenter] removeObserver:_endObserver];
  _endObserver = nil;
  if (_timeObserver) [_player removeTimeObserver:_timeObserver];
  _timeObserver = nil;
  [_player pause];
  _player = nil;
  _item = nil;
  [self stopped];
  if (_tempPath) unlink(_tempPath.fileSystemRepresentation);
  _tempPath = nil;
}

/// Loads the asset; on success creates the player. Returns 0 or a MEDIA_ERROR extra.
- (int)prepare {
  if (_unsupported) return kErrorUnsupported;
  if (!_url) return kErrorIo;
  const bool ogg = [_mime isEqualToString:@"audio/ogg"];
  auto pcm = ogg || (_url.isFileURL && [_mime hasPrefix:@"audio/"]) ? std::make_shared<PcmBackend>(effects_) : nullptr;
  if (pcm && !pcm->Open(_url.fileSystemRepresentation, ogg)) {
    if (ogg) return kErrorUnsupported;
    pcm = nullptr;
  }
  if (pcm) {
    pcm->SetVolume(_volume * shaped_);
    if (_speed != 1 || _pitch != 1) pcm->SetSpeed(_speed, _pitch);
    pcm->SetLooping(_looping);
    pcm->Hold(held_);
    __weak AndropkgPlayer* weakSelf = self;
    pcm->OnEnded([weakSelf] {
      AndropkgPlayer* me = weakSelf;
      if (!me) return;
      [me stopped];
      me.ended = YES;
      [me post:MEDIA_PLAYBACK_COMPLETE arg1:0 arg2:0];
    });
    _durationMs = pcm->DurationMs();
    [self setPcm:pcm];
    return 0;
  }
  NSMutableDictionary* opts = [NSMutableDictionary dictionary];
  if (_mime) {
    if (@available(iOS 17.0, macOS 14.0, *)) opts[AVURLAssetOverrideMIMETypeKey] = _mime;
  }
  AVURLAsset* asset = [AVURLAsset URLAssetWithURL:_url options:opts];
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  [asset loadValuesAsynchronouslyForKeys:@[ @"playable", @"duration" ] completionHandler:^{
    dispatch_semaphore_signal(done);
  }];
  dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 30 * NSEC_PER_SEC));
  NSError* err = nil;
  if ([asset statusOfValueForKey:@"playable" error:&err] != AVKeyValueStatusLoaded || !asset.playable) {
    NSLog(@"andropkg: MediaPlayer cannot play %@: %@", _url, err);
    return err ? kErrorIo : kErrorUnsupported;
  }
  CMTime d = asset.duration;
  _durationMs = CMTIME_IS_NUMERIC(d) ? int64_t(CMTimeGetSeconds(d) * 1000) : -1;
  _item = [AVPlayerItem playerItemWithAsset:asset];
  [self setUpVideo:asset];
  _player = [AVPlayer playerWithPlayerItem:_item];
  _player.actionAtItemEnd = AVPlayerActionAtItemEndPause;
  _player.volume = _volume * shaped_;
  __weak AndropkgPlayer* weakSelf = self;
  _endObserver = [[NSNotificationCenter defaultCenter]
      addObserverForName:AVPlayerItemDidPlayToEndTimeNotification
                  object:_item
                   queue:nil
              usingBlock:^(NSNotification*) { dispatch_async([AndropkgPlayer queue], ^{ [weakSelf itemEnded]; }); }];
  // The notification above comes through the main queue, which only runs where a main run
  // loop does (not under dalvikvm on macOS): also watch the clock from our own queue.
  _timeObserver = [_player addPeriodicTimeObserverForInterval:CMTimeMake(1, 20)
                                                        queue:[AndropkgPlayer queue]
                                                   usingBlock:^(CMTime t) {
    AndropkgPlayer* me = weakSelf;
    if (!me || !me.playing || me.durationMs <= 0) return;
    if (CMTimeGetSeconds(t) * 1000 >= me.durationMs - 1) [me itemEnded];
  }];
  return 0;
}

// The player's sound goes through the effects as soon as there are any for its session. (Not
// earlier: a tap costs time, and a stream has none.)
- (void)tapEffects {
  if (!_item || _item.audioMix || !andropkg_effects::api().wanted(effects_.get())) return;
  AVAssetTrack* track = [_item.asset tracksWithMediaType:AVMediaTypeAudio].firstObject;
  if (!track) return;
  auto* t = new TapContext{effects_, _item.timebase ? (CMTimebaseRef)CFRetain(_item.timebase) : nullptr};
  MTAudioProcessingTapCallbacks callbacks = {};
  callbacks.version = kMTAudioProcessingTapCallbacksVersion_0;
  callbacks.clientInfo = t;
  callbacks.init = TapInit;
  callbacks.finalize = TapFinalize;
  callbacks.prepare = TapPrepare;
  callbacks.process = TapProcess;
  MTAudioProcessingTapRef tap = nullptr;
  if (MTAudioProcessingTapCreate(kCFAllocatorDefault, &callbacks, kMTAudioProcessingTapCreationFlag_PostEffects, &tap) != noErr) {
    delete t;
    return;
  }
  AVMutableAudioMixInputParameters* input = [AVMutableAudioMixInputParameters audioMixInputParametersWithTrack:track];
  input.audioTapProcessor = tap;
  CFRelease(tap);
  AVMutableAudioMix* mix = [AVMutableAudioMix audioMix];
  mix.inputParameters = @[ input ];
  _item.audioMix = mix;
}

- (BOOL)sendTo:(int)effect level:(float)level {
  if (!andropkg_effects::api().source_send(effects_.get(), effect, level)) return NO;
  sendTo_ = effect;
  sendLevel_ = level;
  [self tapEffects];
  return YES;
}

// Video tracks: size (as displayed, after the track's transform) and a pixel buffer output
// polled for new frames.
- (void)setUpVideo:(AVAsset*)asset {
  AVAssetTrack* track = [asset tracksWithMediaType:AVMediaTypeVideo].firstObject;
  if (!track) return;
  CGSize size = CGSizeApplyAffineTransform(track.naturalSize, track.preferredTransform);
  _videoWidth = (int)fabs(size.width);
  _videoHeight = (int)fabs(size.height);
  NSDictionary* attrs = @{
    (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
    (id)kCVPixelBufferMetalCompatibilityKey : @YES,
    (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
  };
  _videoOutput = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:attrs];
  [_item addOutput:_videoOutput];
  videoTimer_ = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, [AndropkgPlayer queue]);
  dispatch_source_set_timer(videoTimer_, DISPATCH_TIME_NOW, NSEC_PER_SEC / 60, NSEC_PER_SEC / 600);
  __weak AndropkgPlayer* weakSelf = self;
  dispatch_source_set_event_handler(videoTimer_, ^{ [weakSelf pollVideo]; });
  dispatch_resume(videoTimer_);
}

// On the player queue, 60 times a second.
- (void)pollVideo {
  int64_t surface = surface_.load();
  AVPlayerItemVideoOutput* out = _videoOutput;
  if (!surface || !out) return;
  CMTime t = [out itemTimeForHostTime:CACurrentMediaTime()];
  if (![out hasNewPixelBufferForItemTime:t]) return;
  CVPixelBufferRef pb = [out copyPixelBufferForItemTime:t itemTimeForDisplay:nullptr];
  if (!pb) return;
  PostToSurface(surface, pb);
  CVPixelBufferRelease(pb);
}

// On the player queue.
- (void)itemEnded {
  if (_ended || !_playing) return;
  if (_looping) {
    [_player seekToTime:kCMTimeZero];
    [_player playImmediatelyAtRate:_speed];
    return;
  }
  _ended = YES;
  [self stopped];
  [self post:MEDIA_PLAYBACK_COMPLETE arg1:0 arg2:0];
}

- (void)stopped {
  _playing = NO;
  shapers_->Playing(false);
  andropkg_audio::api().stop(member_);
}

// From the audio session.
- (void)hold:(BOOL)on {
  if (on == held_.exchange(on)) return;
  shapers_->Playing(!on && _playing);
  if (auto pcm = [self pcm]) pcm->Hold(on);
  if (on) [_player pause];
  else if (_playing) [_player playImmediatelyAtRate:_speed];
}

- (void)start {
  [self hold:!andropkg_audio::api().start(member_)];
  shapers_->Playing(!held_);
  if (pcm_) {
    _ended = NO;
    _playing = YES;
    pcm_->Start();
    [self post:MEDIA_STARTED arg1:0 arg2:0];
    return;
  }
  [self tapEffects];
  if (_ended) [_player seekToTime:kCMTimeZero];  // start() after completion replays
  _ended = NO;
  _playing = YES;
  if (!held_) [_player playImmediatelyAtRate:_speed];
  [self post:MEDIA_STARTED arg1:0 arg2:0];
}
@end

namespace {
void EnsurePlayerIds(JNIEnv* env);
AndropkgPlayer* Get(JNIEnv* env, jobject thiz) {
  EnsurePlayerIds(env);
  return (__bridge AndropkgPlayer*)reinterpret_cast<void*>(env->GetLongField(thiz, gNativeContext));
}

void Throw(JNIEnv* env, const char* cls, const char* msg) {
  if (jclass c = env->FindClass(cls)) env->ThrowNew(c, msg);
}

AndropkgPlayer* GetOrThrow(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = Get(env, thiz);
  if (!p) Throw(env, "java/lang/IllegalStateException", nullptr);
  return p;
}

void mp_init(JNIEnv*, jclass) {}

// Field/method IDs are looked up on first use, not in JNI_OnLoad: GetFieldID/GetMethodID
// initialize the class, and MediaPlayer's static initializer loads this very library (another
// media class may be the one loading it).
void EnsurePlayerIds(JNIEnv* env) {
  if (gNativeContext) return;
  gNativeContext = env->GetFieldID(gMediaPlayerClass, "mNativeContext", "J");
  gPostEvent = env->GetStaticMethodID(gMediaPlayerClass, "postEventFromNative", "(Ljava/lang/Object;IIILjava/lang/Object;)V");
}

struct Watch {
  __weak AndropkgPlayer* player;
  static void Session(void* self, int event) {
    AndropkgPlayer* p = static_cast<Watch*>(self)->player;
    if (event != ANDROPKG_AUDIO_ROUTE) [p hold:event == ANDROPKG_AUDIO_LOST];
    else if (p && p->watchesRoute_) [p post:MEDIA_AUDIO_ROUTING_CHANGED arg1:0 arg2:0];
  }
  // A new effect, maybe for a player that plays already.
  static void Made(void* self) {
    AndropkgPlayer* p = static_cast<Watch*>(self)->player;
    if (p) dispatch_async([AndropkgPlayer queue], ^{ [p tapEffects]; });
  }
};

void mp_setup(JNIEnv* env, jobject thiz, jobject weak, jobject /*attribution*/, jint session) {
  EnsurePlayerIds(env);
  const auto& effects = andropkg_effects::api();
  AndropkgPlayer* p = [[AndropkgPlayer alloc] init];
  p->weak_ = env->NewGlobalRef(weak);
  p->session_ = session > 0 ? session : effects.new_session();
  p->effects_ = Effects(effects.source(p->session_, 0), effects.source_free);
  p->watch_ = new Watch{p};
  effects.watch(Watch::Made, p->watch_);
  p->member_ = andropkg_audio::api().join(0, Watch::Session, p->watch_);
  env->SetLongField(thiz, gNativeContext, reinterpret_cast<jlong>((__bridge_retained void*)p));
}

void mp_release(JNIEnv* env, jobject thiz) {
  jlong ctx = env->GetLongField(thiz, gNativeContext);
  if (!ctx) return;
  env->SetLongField(thiz, gNativeContext, 0);
  AndropkgPlayer* p = (__bridge_transfer AndropkgPlayer*)reinterpret_cast<void*>(ctx);
  andropkg_effects::api().unwatch(p->watch_);
  [p teardown];
  andropkg_audio::api().leave(p->member_);
  p->member_ = nullptr;
  delete static_cast<Watch*>(p->watch_);
  if (p->weak_) env->DeleteGlobalRef(p->weak_);
  p->weak_ = nullptr;
}

void mp_reset(JNIEnv* env, jobject thiz) {
  if (AndropkgPlayer* p = Get(env, thiz)) {
    [p teardown];
    p.url = nil;
    p.mime = nil;
    p.unsupported = NO;
    p.durationMs = -1;
  }
}

struct Source {
  NSURL* url;
  NSString* mime;
  NSString* tempPath;  // a copied-out slice, deleted with the source
  bool unsupported = false;
};

/// The playable file behind (fd, offset, length); throws IOException and returns false on error.
bool ResolveFd(JNIEnv* env, jobject fdObj, jlong offset, jlong length, Source* out) {
  jclass fdc = env->FindClass("java/io/FileDescriptor");
  int fd = env->GetIntField(fdObj, env->GetFieldID(fdc, "descriptor", "I"));
  env->DeleteLocalRef(fdc);
  struct stat st;
  char path[MAXPATHLEN];
  if (fd < 0 || fstat(fd, &st) != 0) {
    Throw(env, "java/io/IOException", "bad file descriptor");
    return false;
  }
  if (offset >= st.st_size) {
    Throw(env, "java/io/IOException", "offset past the end of the file");
    return false;
  }
  length = std::min<jlong>(length, st.st_size - offset);
  uint8_t head[64];
  ssize_t n = pread(fd, head, sizeof head, offset);
  out->mime = SniffMime(head, n > 0 ? size_t(n) : 0, &out->unsupported);
  if (offset == 0 && length == st.st_size && fcntl(fd, F_GETPATH, path) == 0) {
    out->url = [NSURL fileURLWithPath:[NSString stringWithUTF8String:path]];
    return true;
  }
  // A slice of a larger file (a raw resource in the APK): copy it out.
  NSString* tmp = [NSTemporaryDirectory() stringByAppendingPathComponent:
                                             [NSString stringWithFormat:@"andropkg-media-%@", [NSUUID UUID].UUIDString]];
  int dst = open(tmp.fileSystemRepresentation, O_WRONLY | O_CREAT | O_TRUNC, 0600);
  std::vector<uint8_t> buf(1 << 16);
  for (jlong done = 0; dst >= 0 && done < length;) {
    ssize_t r = pread(fd, buf.data(), size_t(std::min<jlong>(buf.size(), length - done)), offset + done);
    if (r <= 0) break;
    write(dst, buf.data(), size_t(r));
    done += r;
  }
  if (dst >= 0) close(dst);
  out->tempPath = tmp;
  out->url = [NSURL fileURLWithPath:tmp];
  return true;
}

AVURLAsset* AssetFor(NSURL* url, NSString* mime) {
  NSMutableDictionary* opts = [NSMutableDictionary dictionary];
  if (mime) {
    if (@available(iOS 17.0, macOS 14.0, *)) opts[AVURLAssetOverrideMIMETypeKey] = mime;
  }
  return [AVURLAsset URLAssetWithURL:url options:opts];
}

void mp_setDataSourceFd(JNIEnv* env, jobject thiz, jobject fdObj, jlong offset, jlong length) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  Source src;
  if (!p || !ResolveFd(env, fdObj, offset, length, &src)) return;
  p.url = src.url;
  p.mime = src.mime;
  p.tempPath = src.tempPath;
  p.unsupported = src.unsupported;
}

void mp_setDataSourceUrl(JNIEnv* env, jobject thiz, jobject /*httpService*/, jstring jpath, jobjectArray, jobjectArray) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (!p) return;
  const char* s = env->GetStringUTFChars(jpath, nullptr);
  NSString* str = [NSString stringWithUTF8String:s];
  env->ReleaseStringUTFChars(jpath, s);
  NSURL* url = AndropkgHostURL([NSURL URLWithString:str]);
  if (!url || !url.scheme) {
    Throw(env, "java/io/IOException", "unsupported data source");
    return;
  }
  p.url = url;
}

jint mp_prepare(JNIEnv* env, jobject thiz, jobject) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (!p) return 0;
  if (int err = [p prepare]) {
    char msg[64];
    snprintf(msg, sizeof msg, "Prepare failed.: status=0x%x", err == kErrorUnsupported ? 0x80000000 : 1);
    Throw(env, "java/io/IOException", msg);
  } else if (p.videoOutput) {
    [p post:MEDIA_SET_VIDEO_SIZE arg1:p.videoWidth arg2:p.videoHeight];
  }
  return 0;
}

jint mp_prepareAsync(JNIEnv* env, jobject thiz, jobject) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (!p) return 0;
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    if (int err = [p prepare]) {
      [p post:MEDIA_ERROR arg1:kErrorUnknown arg2:err];
    } else {
      if (p.videoOutput) [p post:MEDIA_SET_VIDEO_SIZE arg1:p.videoWidth arg2:p.videoHeight];
      [p post:MEDIA_PREPARED arg1:0 arg2:0];
    }
  });
  return 0;
}

void mp_start(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (p && (p.player || p->pcm_)) [p start];
}

void mp_pause(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (p) p->shapers_->Playing(false);
  if (p && p->pcm_) {
    p->pcm_->Pause();
    [p stopped];
    [p post:MEDIA_PAUSED arg1:0 arg2:0];
    return;
  }
  if (!p || !p.player) return;
  [p.player pause];
  [p stopped];
  [p post:MEDIA_PAUSED arg1:0 arg2:0];
}

void mp_stop(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (p && p->pcm_) {
    p->pcm_->Stop();
    [p stopped];
    [p post:MEDIA_STOPPED arg1:0 arg2:0];
    return;
  }
  if (!p || !p.player) return;
  [p.player pause];
  [p.player seekToTime:kCMTimeZero];
  [p stopped];
  [p post:MEDIA_STOPPED arg1:0 arg2:0];
}

void mp_seekTo(JNIEnv* env, jobject thiz, jlong ms, jint mode) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (p && p->pcm_) {
    std::shared_ptr<PcmBackend> pcm = p->pcm_;
    p.ended = NO;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
      pcm->SeekMs(ms);
      [p post:MEDIA_SEEK_COMPLETE arg1:0 arg2:0];
    });
    return;
  }
  if (!p || !p.player) return;
  // SEEK_CLOSEST (3) is exact; the sync-frame modes may land anywhere nearby.
  CMTime tol = mode == 3 ? kCMTimeZero : CMTimeMakeWithSeconds(0.5, 1000);
  [p.player seekToTime:CMTimeMakeWithSeconds(ms / 1000.0, 1000)
       toleranceBefore:tol
        toleranceAfter:tol
     completionHandler:^(BOOL) { [p post:MEDIA_SEEK_COMPLETE arg1:0 arg2:0]; }];
  p.ended = NO;
}

jboolean mp_isPlaying(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  return p && p.playing;
}

jint mp_getCurrentPosition(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (p && p->pcm_) return jint(p->pcm_->PositionMs());
  if (!p || !p.player) return 0;
  CMTime t = p.player.currentTime;
  return CMTIME_IS_NUMERIC(t) ? jint(CMTimeGetSeconds(t) * 1000) : 0;
}

jint mp_getDuration(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  return p ? jint(p.durationMs) : -1;
}

void mp_setVolume(JNIEnv* env, jobject thiz, jfloat l, jfloat r) {
  if (AndropkgPlayer* p = GetOrThrow(env, thiz)) {
    p.volume = std::max(l, r);
    [p applyVolume];
  }
}

void mp_setLooping(JNIEnv* env, jobject thiz, jboolean on) {
  if (AndropkgPlayer* p = GetOrThrow(env, thiz)) {
    p.looping = on;
    if (p->pcm_) p->pcm_->SetLooping(on);
  }
}

jboolean mp_isLooping(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  return p && p.looping;
}

/// Of a player that is prepared, speed 0 is a pause, and any other starts it.
void mp_setPlaybackParams(JNIEnv* env, jobject thiz, jobject params) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (!p || !params) return;
  jclass c = env->GetObjectClass(params);
  jint set = env->GetIntField(params, env->GetFieldID(c, "mSet", "I"));
  float speed = set & 1 /* SET_SPEED */ ? env->GetFloatField(params, env->GetFieldID(c, "mSpeed", "F")) : p.speed;
  if (set & 2 /* SET_PITCH */) p.pitch = env->GetFloatField(params, env->GetFieldID(c, "mPitch", "F"));
  env->DeleteLocalRef(c);
  if (speed < 0) return Throw(env, "java/lang/IllegalArgumentException", nullptr);
  if (speed > 0) p.speed = speed;
  if (p->pcm_) p->pcm_->SetSpeed(p.speed, p.pitch);
  if (speed == 0) mp_pause(env, thiz);
  else if (p.playing && p.player && !p->held_) p.player.rate = p.speed;
  else if (!p.playing) mp_start(env, thiz);
}

jobject mp_getPlaybackParams(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  jclass c = env->FindClass("android/media/PlaybackParams");
  jobject o = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  jmethodID setSpeed = env->GetMethodID(c, "setSpeed", "(F)Landroid/media/PlaybackParams;");
  jmethodID setPitch = env->GetMethodID(c, "setPitch", "(F)Landroid/media/PlaybackParams;");
  env->DeleteLocalRef(env->CallObjectMethod(o, setSpeed, p ? p.speed : 1.f));
  env->DeleteLocalRef(env->CallObjectMethod(o, setPitch, p ? p.pitch : 1.f));
  env->DeleteLocalRef(c);
  return o;
}

// invoke(): track queries and selection. No in-band tracks: an empty list for every request.
jint mp_invoke(JNIEnv* env, jobject, jobject /*request*/, jobject reply) {
  jclass c = env->GetObjectClass(reply);
  env->CallVoidMethod(reply, env->GetMethodID(c, "writeInt", "(I)V"), 0);
  env->DeleteLocalRef(c);
  return 0;
}

jint mp_applyShaper(JNIEnv* env, jobject thiz, jobject configuration, jobject operation) {
  AndropkgPlayer* p = Get(env, thiz);
  return p ? p->shapers_->Apply(env, configuration, operation) : -38;
}
jobject mp_shaperState(JNIEnv* env, jobject thiz, jint id) {
  AndropkgPlayer* p = Get(env, thiz);
  return p ? p->shapers_->State(env, id) : nullptr;
}

jint mp_routedDevice(JNIEnv*, jobject) { return andropkg_audio::api().output(); }
jboolean mp_setOutputDevice(JNIEnv*, jobject, jint) { return JNI_TRUE; }  // (iOS has one for all of an app)
void mp_watchRoute(JNIEnv* env, jobject thiz, jboolean on) {
  if (AndropkgPlayer* p = Get(env, thiz)) p->watchesRoute_ = on;
}

jint mp_getAudioStreamType(JNIEnv*, jobject) { return 3; /* STREAM_MUSIC */ }

jfieldID gSurfaceNative;  // android.view.Surface.mNativeObject
void mp_setVideoSurface(JNIEnv* env, jobject thiz, jobject surface) {
  AndropkgPlayer* p = Get(env, thiz);
  if (!p) return;
  if (surface && !gSurfaceNative) {
    jclass c = env->FindClass("android/view/Surface");
    gSurfaceNative = env->GetFieldID(c, "mNativeObject", "J");
    env->DeleteLocalRef(c);
  }
  p->surface_ = surface ? env->GetLongField(surface, gSurfaceNative) : 0;
}
jint mp_getVideoWidth(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = Get(env, thiz);
  return p ? p.videoWidth : 0;
}
jint mp_getVideoHeight(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = Get(env, thiz);
  return p ? p.videoHeight : 0;
}
jint mp_getAudioSessionId(JNIEnv* env, jobject thiz) {
  AndropkgPlayer* p = Get(env, thiz);
  return p ? p->session_ : 0;
}
void mp_setAudioSessionId(JNIEnv* env, jobject thiz, jint session) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (!p) return;
  if (session < 0) return Throw(env, "java/lang/IllegalArgumentException", nullptr);
  p->session_ = session ? session : andropkg_effects::api().new_session();
  andropkg_effects::api().source_session(p->effects_.get(), p->session_);
}
void mp_attachAuxEffect(JNIEnv* env, jobject thiz, jint effect) {
  AndropkgPlayer* p = GetOrThrow(env, thiz);
  if (p && ![p sendTo:effect level:p->sendLevel_]) Throw(env, "java/lang/IllegalArgumentException", nullptr);
}
void mp_setAuxEffectSendLevel(JNIEnv* env, jobject thiz, jfloat level) {
  if (AndropkgPlayer* p = GetOrThrow(env, thiz)) [p sendTo:p->sendTo_ level:level];
}

#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
const JNINativeMethod kMediaPlayer[] = {
    M("native_init", "()V", mp_init),
    M("native_setup", "(Ljava/lang/Object;Landroid/os/Parcel;I)V", mp_setup),
    M("_release", "()V", mp_release),
    M("native_finalize", "()V", mp_release),
    M("_reset", "()V", mp_reset),
    M("_setDataSource", "(Ljava/io/FileDescriptor;JJ)V", mp_setDataSourceFd),
    M("nativeSetDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V",
      mp_setDataSourceUrl),
    M("_prepare", "(Landroid/os/Parcel;)I", mp_prepare),
    M("_prepareAsync", "(Landroid/os/Parcel;)I", mp_prepareAsync),
    M("_start", "()V", mp_start),
    M("_pause", "()V", mp_pause),
    M("_stop", "()V", mp_stop),
    M("_seekTo", "(JI)V", mp_seekTo),
    M("isPlaying", "()Z", mp_isPlaying),
    M("getCurrentPosition", "()I", mp_getCurrentPosition),
    M("getDuration", "()I", mp_getDuration),
    M("_setVolume", "(FF)V", mp_setVolume),
    M("setLooping", "(Z)V", mp_setLooping),
    M("isLooping", "()Z", mp_isLooping),
    M("setPlaybackParams", "(Landroid/media/PlaybackParams;)V", mp_setPlaybackParams),
    M("getPlaybackParams", "()Landroid/media/PlaybackParams;", mp_getPlaybackParams),
    M("native_invoke", "(Landroid/os/Parcel;Landroid/os/Parcel;)I", mp_invoke),
    M("_getAudioStreamType", "()I", mp_getAudioStreamType),
    M("native_applyVolumeShaper", "(Landroid/media/VolumeShaper$Configuration;Landroid/media/VolumeShaper$Operation;)I", mp_applyShaper),
    M("native_getVolumeShaperState", "(I)Landroid/media/VolumeShaper$State;", mp_shaperState),
    M("native_getRoutedDeviceId", "()I", mp_routedDevice),
    M("native_setOutputDevice", "(I)Z", mp_setOutputDevice),
    M("native_enableDeviceCallback", "(Z)V", mp_watchRoute),
    M("getAudioSessionId", "()I", mp_getAudioSessionId),
    M("native_setAudioSessionId", "(I)V", mp_setAudioSessionId),
    M("attachAuxEffect", "(I)V", mp_attachAuxEffect),
    M("_setAuxEffectSendLevel", "(F)V", mp_setAuxEffectSendLevel),
    M("_setVideoSurface", "(Landroid/view/Surface;)V", mp_setVideoSurface),
    M("getVideoWidth", "()I", mp_getVideoWidth),
    M("getVideoHeight", "()I", mp_getVideoHeight),
};
#undef M
}  // namespace


// ---- MediaMetadataRetriever on AVAsset metadata ------------------------------------------------
@interface AndropkgRetriever : NSObject
@property(nonatomic, strong) AVURLAsset* asset;
@property(nonatomic, strong) NSString* mime;
@property(nonatomic, strong) NSString* tempPath;
@property(nonatomic) int64_t oggDurationMs;
@property(nonatomic) int oggRate;
@property(nonatomic) int oggBitrate;
@property(nonatomic, readonly) andropkg_media::Tags* tags;  // of Ogg and FLAC files
- (NSArray<NSValue*>*)frameTimes;  // when each of the video's frames is shown
@end
@implementation AndropkgRetriever {
  NSArray<NSValue*>* _frameTimes;
  andropkg_media::Tags _tags;
}
- (andropkg_media::Tags*)tags {
  return &_tags;
}
- (NSArray<NSValue*>*)frameTimes {
  if (_frameTimes) return _frameTimes;
  AVAssetTrack* track = [_asset tracksWithMediaType:AVMediaTypeVideo].firstObject;
  AVAssetReader* reader = track ? [AVAssetReader assetReaderWithAsset:_asset error:nil] : nil;
  if (!reader) return nil;
  AVAssetReaderTrackOutput* out = [AVAssetReaderTrackOutput assetReaderTrackOutputWithTrack:track outputSettings:nil];
  out.alwaysCopiesSampleData = NO;
  [reader addOutput:out];
  NSMutableArray<NSValue*>* times = [NSMutableArray array];
  if ([reader startReading]) {
    while (CMSampleBufferRef s = [out copyNextSampleBuffer]) {
      if (CMSampleBufferGetNumSamples(s) > 0) [times addObject:[NSValue valueWithCMTime:CMSampleBufferGetPresentationTimeStamp(s)]];
      CFRelease(s);
    }
  }
  [times sortUsingComparator:^NSComparisonResult(NSValue* a, NSValue* b) {
    return NSComparisonResult(CMTimeCompare(a.CMTimeValue, b.CMTimeValue));
  }];
  return _frameTimes = times;
}
- (void)clear {
  _frameTimes = nil;
  _tags = {};
  _oggRate = 0;
  if (_tempPath) unlink(_tempPath.fileSystemRepresentation);
  _tempPath = nil;
  _asset = nil;
}
- (void)dealloc {
  [self clear];
}
@end

namespace {
jfieldID gRetrieverContext;  // MediaMetadataRetriever.mNativeContext (looked up in native_setup)
jclass gRetrieverClass;

AndropkgRetriever* GetRetriever(JNIEnv* env, jobject thiz) {
  if (!gRetrieverContext) gRetrieverContext = env->GetFieldID(gRetrieverClass, "mNativeContext", "J");
  return (__bridge AndropkgRetriever*)reinterpret_cast<void*>(env->GetLongField(thiz, gRetrieverContext));
}

void mr_setup(JNIEnv* env, jobject thiz) {
  if (!gRetrieverContext) gRetrieverContext = env->GetFieldID(gRetrieverClass, "mNativeContext", "J");
  AndropkgRetriever* r = [[AndropkgRetriever alloc] init];
  env->SetLongField(thiz, gRetrieverContext, reinterpret_cast<jlong>((__bridge_retained void*)r));
}

void mr_release(JNIEnv* env, jobject thiz) {
  jlong ctx = env->GetLongField(thiz, gRetrieverContext);
  if (!ctx) return;
  env->SetLongField(thiz, gRetrieverContext, 0);
  AndropkgRetriever* r = (__bridge_transfer AndropkgRetriever*)reinterpret_cast<void*>(ctx);
  [r clear];
}

void LoadAsset(AndropkgRetriever* r, NSURL* url, NSString* mime) {
  AVURLAsset* a = AssetFor(url, mime);
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  [a loadValuesAsynchronouslyForKeys:@[ @"metadata", @"commonMetadata", @"duration", @"tracks" ]
                   completionHandler:^{ dispatch_semaphore_signal(done); }];
  dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC));
  r.asset = a;
  r.mime = mime;
}

void mr_setDataSourceFd(JNIEnv* env, jobject thiz, jobject fdObj, jlong offset, jlong length) {
  AndropkgRetriever* r = GetRetriever(env, thiz);
  Source src;
  if (!r || !ResolveFd(env, fdObj, offset, length, &src)) return;
  [r clear];
  r.tempPath = src.tempPath;
  const bool ogg = [src.mime isEqualToString:@"audio/ogg"];
  int fd = ogg || [src.mime isEqualToString:@"audio/flac"] ? open(src.url.fileSystemRepresentation, O_RDONLY | O_CLOEXEC) : -1;
  if (fd >= 0) andropkg_media::ReadTags(fd, 0, -1, r.tags);
  auto dec = ogg && fd >= 0 ? andropkg_media::OpenDecoder(fd, 0, -1) : nullptr;
  struct stat st = {};
  if (fd >= 0) {
    fstat(fd, &st);
    close(fd);
  }
  if (ogg) {  // AVFoundation can't read it: the decoder can
    if (!dec) {
      Throw(env, "java/lang/IllegalArgumentException", "unsupported format");
      return;
    }
    r.mime = src.mime;
    r.oggDurationMs = dec->frames() > 0 ? dec->frames() * 1000 / dec->rate() : -1;
    r.oggRate = dec->rate();
    r.oggBitrate = r.oggDurationMs > 0 ? int(st.st_size * 8000 / r.oggDurationMs) : 0;
    return;
  }
  if (src.unsupported) {
    Throw(env, "java/lang/IllegalArgumentException", "unsupported format");
    return;
  }
  LoadAsset(r, src.url, src.mime);
}

void mr_setDataSourceUrl(JNIEnv* env, jobject thiz, jobject, jstring jpath, jobjectArray, jobjectArray) {
  AndropkgRetriever* r = GetRetriever(env, thiz);
  const char* s = env->GetStringUTFChars(jpath, nullptr);
  NSURL* url = AndropkgHostURL([NSURL URLWithString:[NSString stringWithUTF8String:s]]);
  env->ReleaseStringUTFChars(jpath, s);
  if (!r || !url.scheme) {
    Throw(env, "java/lang/IllegalArgumentException", "unsupported data source");
    return;
  }
  [r clear];
  LoadAsset(r, url, nil);
}

AVMetadataItem* Find(NSArray<AVMetadataItem*>* items, NSArray<NSString*>* identifiers) {
  for (NSString* ident in identifiers) {
    NSArray* hits = [AVMetadataItem metadataItemsFromArray:items filteredByIdentifier:ident];
    if (hits.count) return hits.firstObject;
  }
  return nil;
}

NSString* StringOf(AVMetadataItem* item) {
  if (!item) return nil;
  if (item.stringValue.length) return item.stringValue;
  if (item.numberValue) return item.numberValue.stringValue;
  if (item.dateValue) {
    NSDateComponents* c = [[NSCalendar currentCalendar] components:NSCalendarUnitYear fromDate:item.dateValue];
    return [NSString stringWithFormat:@"%ld", (long)c.year];
  }
  return nil;
}

/// iTunes trkn/disk atoms: [0 0 | n (BE16) | total (BE16) | ...] -> "n/total".
NSString* PairOf(AVMetadataItem* item) {
  if (!item) return nil;
  NSData* d = item.dataValue;
  if (d.length >= 6 && !item.stringValue.length) {
    const uint8_t* b = static_cast<const uint8_t*>(d.bytes);
    int n = b[2] << 8 | b[3], total = b[4] << 8 | b[5];
    return total ? [NSString stringWithFormat:@"%d/%d", n, total] : [NSString stringWithFormat:@"%d", n];
  }
  return StringOf(item);
}

// What a Vorbis comment is called that has the answer (as Android's extractors take them).
const char* TagOf(int key) {
  switch (key) {
    case 0: return "TRACKNUMBER";
    case 1: return "ALBUM";
    case 2: return "ARTIST";
    case 3: return "AUTHOR";
    case 4: return "COMPOSER";
    case 5: return "DATE";
    case 6: return "GENRE";
    case 7: return "TITLE";
    case 8: return "YEAR";
    case 11: return "LYRICIST";
    case 13: return "ALBUMARTIST";
    case 14: return "DISCNUMBER";
    case 15: return "COMPILATION";
  }
  return nullptr;
}

NSString* FromTags(const andropkg_media::Tags& tags, int key) {
  const char* name = TagOf(key);
  const std::string* v = name ? tags.Find(name) : nullptr;
  if (!v && key == 13) v = tags.Find("ALBUM ARTIST");
  if (!v && key == 8) v = tags.Find("DATE");
  NSString* s = v ? [[NSString alloc] initWithBytes:v->data() length:v->size() encoding:NSUTF8StringEncoding] : nil;
  if (key == 8 && s.length > 4) s = [s substringToIndex:4];
  return s.length ? s : nil;
}

jstring mr_extract(JNIEnv* env, jobject thiz, jint key) {
  AndropkgRetriever* r = GetRetriever(env, thiz);
  if (!r) return nullptr;
  if (NSString* tag = FromTags(*r.tags, key)) return env->NewStringUTF(tag.UTF8String);
  AVURLAsset* a = r.asset;
  if (!a && r.oggRate > 0) {
    NSString* v = nil;
    switch (key) {
      case 9: v = r.oggDurationMs >= 0 ? [NSString stringWithFormat:@"%lld", (long long)r.oggDurationMs] : nil; break;
      case 10: v = @"1"; break;
      case 12: v = r.mime; break;
      case 16: v = @"yes"; break;
      case 20: v = r.oggBitrate ? [NSString stringWithFormat:@"%d", r.oggBitrate] : nil; break;
      case 38: v = [NSString stringWithFormat:@"%d", r.oggRate]; break;
    }
    return v ? env->NewStringUTF(v.UTF8String) : nullptr;
  }
  if (!a) return nullptr;
  NSArray<AVMetadataItem*>* all = [a.commonMetadata arrayByAddingObjectsFromArray:a.metadata];
  NSArray<AVAssetTrack*>* audio = [a tracksWithMediaType:AVMediaTypeAudio];
  NSArray<AVAssetTrack*>* video = [a tracksWithMediaType:AVMediaTypeVideo];
  NSString* v = nil;
  switch (key) {
    case 7:  // TITLE
      v = StringOf(Find(all, @[ AVMetadataCommonIdentifierTitle, AVMetadataIdentifierID3MetadataTitleDescription ]));
      break;
    case 2:  // ARTIST
      v = StringOf(Find(all, @[ AVMetadataCommonIdentifierArtist, AVMetadataIdentifierID3MetadataLeadPerformer ]));
      break;
    case 1:  // ALBUM
      v = StringOf(Find(all, @[ AVMetadataCommonIdentifierAlbumName, AVMetadataIdentifierID3MetadataAlbumTitle ]));
      break;
    case 13:  // ALBUMARTIST
      v = StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataAlbumArtist, AVMetadataIdentifierID3MetadataBand ]));
      break;
    case 3:  // AUTHOR
      v = StringOf(Find(all, @[ AVMetadataCommonIdentifierAuthor ]));
      break;
    case 4:  // COMPOSER
      v = StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataComposer, AVMetadataIdentifierID3MetadataComposer ]));
      break;
    case 6:  // GENRE
      v = StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataUserGenre, AVMetadataIdentifierID3MetadataContentType,
                                AVMetadataIdentifierQuickTimeMetadataGenre ]));
      break;
    case 8:  // YEAR
    case 5:  // DATE
      if (key == 5 && video.count) {  // when it was recorded
        NSDate* date = a.creationDate.dateValue;
        if (!date) break;
        NSDateFormatter* f = [[NSDateFormatter alloc] init];
        f.locale = [NSLocale localeWithLocaleIdentifier:@"en_US_POSIX"];
        f.timeZone = [NSTimeZone timeZoneWithAbbreviation:@"UTC"];
        f.dateFormat = @"yyyyMMdd'T'HHmmss'.000Z'";
        v = [f stringFromDate:date];
        break;
      }
      v = StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataReleaseDate, AVMetadataIdentifierID3MetadataYear,
                                AVMetadataIdentifierID3MetadataRecordingTime, AVMetadataCommonIdentifierCreationDate ]));
      if (key == 8 && v.length > 4) v = [v substringToIndex:4];
      break;
    case 0:  // CD_TRACK_NUMBER
      v = PairOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataTrackNumber, AVMetadataIdentifierID3MetadataTrackNumber ]));
      break;
    case 14:  // DISC_NUMBER
      v = PairOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataDiscNumber, AVMetadataIdentifierID3MetadataPartOfASet ]));
      break;
    case 15:  // COMPILATION
      v = StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataDiscCompilation ]));
      break;
    case 11:  // WRITER
      v = StringOf(Find(all, @[ AVMetadataIdentifierID3MetadataLyricist ]));
      break;
    case 9: {  // DURATION (ms)
      CMTime d = a.duration;
      if (CMTIME_IS_NUMERIC(d)) v = [NSString stringWithFormat:@"%lld", (long long)(CMTimeGetSeconds(d) * 1000)];
      break;
    }
    case 10: v = [NSString stringWithFormat:@"%lu", (unsigned long)a.tracks.count]; break;  // NUM_TRACKS
    case 12: v = r.mime; break;                                                            // MIMETYPE
    case 16: v = audio.count ? @"yes" : nil; break;                                       // HAS_AUDIO
    case 17: v = video.count ? @"yes" : nil; break;                                       // HAS_VIDEO
    case 18:  // VIDEO_WIDTH
    case 19:  // VIDEO_HEIGHT
      if (video.count) {
        CGSize sz = video.firstObject.naturalSize;
        v = [NSString stringWithFormat:@"%d", int(key == 18 ? sz.width : sz.height)];
      }
      break;
    case 20:  // BITRATE (bit/s)
      if (audio.count || video.count) {
        float bps = 0;
        for (AVAssetTrack* t in a.tracks) bps += t.estimatedDataRate;
        v = [NSString stringWithFormat:@"%d", int(bps)];
      }
      break;
    case 23:  // LOCATION, as ISO 6709: "+41.3111+069.2797/"
      v = StringOf(Find(all, @[ AVMetadataIdentifierQuickTimeUserDataLocationISO6709,
                                AVMetadataIdentifierQuickTimeMetadataLocationISO6709, AVMetadataCommonIdentifierLocation,
                                AVMetadataIdentifier3GPUserDataLocation ]));
      if (!v) {  // Android's own way, "\xa9xyz" in an MP4: a length, a language, the text
        NSData* d = Find(all, @[ @"uiso/%A9xyz" ]).dataValue;
        if (d.length > 4) {
          v = [[NSString alloc] initWithData:[d subdataWithRange:NSMakeRange(4, d.length - 4)] encoding:NSUTF8StringEncoding];
        }
      }
      break;
    case 24:  // VIDEO_ROTATION
      if (video.count) {
        CGAffineTransform t = video.firstObject.preferredTransform;
        v = [NSString stringWithFormat:@"%d", (int(lround(atan2(t.b, t.a) * 180 / M_PI)) + 360) % 360];
      }
      break;
    case 32:  // VIDEO_FRAME_COUNT
      if (video.count) v = [NSString stringWithFormat:@"%lu", (unsigned long)[r frameTimes].count];
      break;
    case 38:  // SAMPLERATE
      if (audio.count) {
        CMFormatDescriptionRef f = (__bridge CMFormatDescriptionRef)audio.firstObject.formatDescriptions.firstObject;
        const AudioStreamBasicDescription* asbd = f ? CMAudioFormatDescriptionGetStreamBasicDescription(f) : nullptr;
        if (asbd) v = [NSString stringWithFormat:@"%d", int(asbd->mSampleRate)];
      }
      break;
  }
  return v ? env->NewStringUTF(v.UTF8String) : nullptr;
}

// ---- frames

// An ARGB_8888 Bitmap of a picture (null: none).
jobject ToBitmap(JNIEnv* env, CGImageRef image, jobject params) {
  if (!image) return nullptr;
  size_t w = CGImageGetWidth(image), h = CGImageGetHeight(image);
  std::vector<uint8_t> rgba(w * h * 4);
  CGColorSpaceRef srgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGContextRef c = CGBitmapContextCreate(rgba.data(), w, h, 8, w * 4, srgb,
                                         uint32_t(kCGImageAlphaPremultipliedLast) | uint32_t(kCGBitmapByteOrder32Big));
  CGColorSpaceRelease(srgb);
  if (!c) return nullptr;
  CGContextDrawImage(c, CGRectMake(0, 0, w, h), image);
  CGContextRelease(c);
  jclass config = env->FindClass("android/graphics/Bitmap$Config"), bitmap = env->FindClass("android/graphics/Bitmap");
  jobject argb = env->GetStaticObjectField(config, env->GetStaticFieldID(config, "ARGB_8888", "Landroid/graphics/Bitmap$Config;"));
  jobject b = env->CallStaticObjectMethod(
      bitmap, env->GetStaticMethodID(bitmap, "createBitmap", "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;"),
      jint(w), jint(h), argb);
  if (!b) return nullptr;
  jobject buffer = env->NewDirectByteBuffer(rgba.data(), jlong(rgba.size()));
  env->CallVoidMethod(b, env->GetMethodID(bitmap, "copyPixelsFromBuffer", "(Ljava/nio/Buffer;)V"), buffer);
  env->DeleteLocalRef(buffer);
  if (params) {
    jclass p = env->GetObjectClass(params);
    env->SetObjectField(params, env->GetFieldID(p, "outActualConfig", "Landroid/graphics/Bitmap$Config;"), argb);
  }
  return b;
}

// The frame shown at `t` (exact), or a key frame about there; turned as it is to be shown, no
// larger than the box (0: as it is).
CGImageRef CopyFrame(AndropkgRetriever* r, CMTime t, bool exact, int boxW, int boxH) CF_RETURNS_RETAINED {
  if (!r.asset || ![r.asset tracksWithMediaType:AVMediaTypeVideo].count) return nullptr;
  AVAssetImageGenerator* g = [AVAssetImageGenerator assetImageGeneratorWithAsset:r.asset];
  g.appliesPreferredTrackTransform = YES;
  g.requestedTimeToleranceBefore = g.requestedTimeToleranceAfter = exact ? kCMTimeZero : kCMTimePositiveInfinity;
  if (boxW > 0 && boxH > 0) g.maximumSize = CGSizeMake(boxW, boxH);
  NSError* error = nil;
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
  CGImageRef image = [g copyCGImageAtTime:t actualTime:nullptr error:&error];
#pragma clang diagnostic pop
  if (!image) fprintf(stderr, "andropkg-media W no video frame: %s\n", error.localizedDescription.UTF8String ?: "?");
  return image;
}

jobject mr_frameAtTime(JNIEnv* env, jobject thiz, jlong us, jint option, jint w, jint h, jobject params) {
  constexpr int kClosest = 3;  // MediaMetadataRetriever.OPTION_CLOSEST; the others want key frames
  AndropkgRetriever* r = GetRetriever(env, thiz);
  CMTime t = CMTimeMake(std::max<jlong>(us, 0), 1000000);
  if (r.asset && CMTIME_IS_NUMERIC(r.asset.duration) && CMTimeCompare(t, r.asset.duration) >= 0 && [r frameTimes].count) {
    t = [r frameTimes].lastObject.CMTimeValue;
  }
  CGImageRef image = CopyFrame(r, t, option == kClosest, w, h);
  jobject b = ToBitmap(env, image, params);
  CGImageRelease(image);
  return b;
}

jobject mr_frameAtIndex(JNIEnv* env, jobject thiz, jint index, jint count, jobject params) {
  AndropkgRetriever* r = GetRetriever(env, thiz);
  NSArray<NSValue*>* times = [r frameTimes];
  if (index < 0 || count <= 0 || size_t(index) + size_t(count) > times.count) {
    Throw(env, "java/lang/IllegalStateException", "No frames, or not as many");
    return nullptr;
  }
  jclass c = env->FindClass("java/util/ArrayList");
  jobject list = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  jmethodID add = env->GetMethodID(c, "add", "(Ljava/lang/Object;)Z");
  for (int i = index; i < index + count; i++) {
    CGImageRef image = CopyFrame(r, times[NSUInteger(i)].CMTimeValue, true, 0, 0);
    jobject b = ToBitmap(env, image, params);
    CGImageRelease(image);
    if (!b) continue;
    env->CallBooleanMethod(list, add, b);
    env->DeleteLocalRef(b);
  }
  return list;
}

jbyteArray mr_picture(JNIEnv* env, jobject thiz, jint) {
  AndropkgRetriever* r = GetRetriever(env, thiz);
  if (!r) return nullptr;
  const std::vector<uint8_t>& picture = r.tags->picture;
  NSData* d = [NSData dataWithBytes:picture.data() length:picture.size()];
  if (!d.length && r.asset) {
    NSArray<AVMetadataItem*>* all = [r.asset.commonMetadata arrayByAddingObjectsFromArray:r.asset.metadata];
    d = Find(all, @[ AVMetadataCommonIdentifierArtwork, AVMetadataIdentifierID3MetadataAttachedPicture,
                     AVMetadataIdentifieriTunesMetadataCoverArt ]).dataValue;
  }
  if (!d.length) return nullptr;
  jbyteArray out = env->NewByteArray(jsize(d.length));
  env->SetByteArrayRegion(out, 0, jsize(d.length), static_cast<const jbyte*>(d.bytes));
  return out;
}

#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
const JNINativeMethod kRetriever[] = {
    M("native_setup", "()V", mr_setup),
    M("release", "()V", mr_release),
    M("native_finalize", "()V", mr_release),
    M("_setDataSource", "(Ljava/io/FileDescriptor;JJ)V", mr_setDataSourceFd),
    M("_setDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V",
      mr_setDataSourceUrl),
    M("nativeExtractMetadata", "(I)Ljava/lang/String;", mr_extract),
    M("getEmbeddedPicture", "(I)[B", mr_picture),
    M("_getFrameAtTime", "(JIIILandroid/media/MediaMetadataRetriever$BitmapParams;)Landroid/graphics/Bitmap;", mr_frameAtTime),
    M("_getFrameAtIndex", "(IILandroid/media/MediaMetadataRetriever$BitmapParams;)Ljava/util/List;", mr_frameAtIndex),
};
#undef M
}  // namespace

namespace andropkg_media {
void RegisterCodecs(JNIEnv* env);  // media_codec.mm
void RegisterImageReader(JNIEnv* env);  // image_reader.mm
void RegisterImageWriter(JNIEnv* env);  // image_writer.mm
void RegisterRecorder(JNIEnv* env);  // media_recorder.mm
void RegisterMediaNatives(JNIEnv* env);  // media_natives.cc
}

extern "C" __attribute__((visibility("default"))) int andropkg_media_ready;
int andropkg_media_ready = 0;  // (as andropkg_runtime_ready)

extern "C" __attribute__((visibility("default"))) jint JNI_OnLoad(JavaVM* vm, void*) {
  gVm = vm;
  __atomic_store_n(&andropkg_media_ready, 1, __ATOMIC_RELEASE);
  JNIEnv* env = nullptr;
  vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
  jclass mp = env->FindClass("android/media/MediaPlayer");
  if (mp == nullptr) {
    env->ExceptionClear();
    return JNI_VERSION_1_6;
  }
  gMediaPlayerClass = static_cast<jclass>(env->NewGlobalRef(mp));
  env->DeleteLocalRef(mp);
  // Everything else libmedia_jni would register answers like a device without that component
  // until it is implemented.
  for (const char* c : {"android/media/MediaPlayer", "android/media/MediaRecorder", "android/media/MediaMetadataRetriever",
                        "android/media/MediaExtractor", "android/media/MediaCodec", "android/media/MediaCodecList",
                        "android/media/MediaMuxer", "android/media/MediaSync", "android/media/MediaScanner",
                        "android/media/MediaDrm", "android/media/MediaCrypto", "android/media/ImageReader",
                        "android/media/ImageWriter", "android/media/MediaDescrambler", "android/media/MediaHTTPConnection",
                        "android/media/ResampleInputStream", "android/media/MediaProfiles", "android/media/Utils",
                        "android/mtp/MtpDatabase", "android/mtp/MtpDevice", "android/mtp/MtpServer"}) {
    andropkg_media::RegisterNativeDefaults(env, c);
  }
  andropkg_media::RegisterDeclared(env, "android/media/MediaPlayer", kMediaPlayer, sizeof kMediaPlayer / sizeof kMediaPlayer[0]);
  andropkg_media::RegisterCodecs(env);  // MediaCodec, MediaCodecList, MediaExtractor (media_codec.mm)
  andropkg_media::RegisterImageReader(env);  // (image_reader.mm)
  andropkg_media::RegisterImageWriter(env);  // (image_writer.mm)
  andropkg_media::RegisterRecorder(env);  // MediaMuxer, MediaRecorder (media_recorder.mm)
  andropkg_media::RegisterMediaNatives(env);  // (media_natives.cc)
  if (jclass mr = env->FindClass("android/media/MediaMetadataRetriever")) {
    gRetrieverClass = static_cast<jclass>(env->NewGlobalRef(mr));
    env->DeleteLocalRef(mr);
    andropkg_media::RegisterDeclared(env, "android/media/MediaMetadataRetriever", kRetriever,
                                     sizeof kRetriever / sizeof kRetriever[0]);
  }
  return JNI_VERSION_1_6;
}
