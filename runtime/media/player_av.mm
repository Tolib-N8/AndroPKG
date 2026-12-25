// andropkg: the player of streams, and of the files that AVFoundation does better (player.h): an AVPlayer, whose
// pictures are fetched as their time comes and shown on the app's Surface.
#import <AVFoundation/AVFoundation.h>
#import <MediaToolbox/MediaToolbox.h>
#import <QuartzCore/QuartzCore.h>

#include <algorithm>
#include <condition_variable>
#include <mutex>

#include "audio_session.h"
#include "audio_effects.h"
#include "codecs.h"
#include "player.h"

namespace andropkg_media {
namespace {

// ---- the audio effects: a tap in the item's audio mix

struct Tap {
  Effects effects;
  CMTimebaseRef timebase;  // the item's: what is heard now
  int rate = 48000;
  bool interleaved = false, floats = true;
};

void TapInit(MTAudioProcessingTapRef, void* context, void** storage) { *storage = context; }

void TapFinalize(MTAudioProcessingTapRef tap) {
  auto* t = static_cast<Tap*>(MTAudioProcessingTapGetStorage(tap));
  if (t->timebase) CFRelease(t->timebase);
  delete t;
}

void TapPrepare(MTAudioProcessingTapRef tap, CMItemCount, const AudioStreamBasicDescription* f) {
  auto* t = static_cast<Tap*>(MTAudioProcessingTapGetStorage(tap));
  t->rate = int(f->mSampleRate);
  t->interleaved = !(f->mFormatFlags & kAudioFormatFlagIsNonInterleaved);
  t->floats = (f->mFormatFlags & kAudioFormatFlagIsFloat) && f->mBitsPerChannel == 32;
}

void TapProcess(MTAudioProcessingTapRef tap, CMItemCount frames, MTAudioProcessingTapFlags, AudioBufferList* data,
                CMItemCount* frames_out, MTAudioProcessingTapFlags* flags_out) {
  CMTimeRange range = kCMTimeRangeInvalid;
  if (MTAudioProcessingTapGetSourceAudio(tap, frames, data, flags_out, &range, frames_out) != noErr) return;
  auto* t = static_cast<Tap*>(MTAudioProcessingTapGetStorage(tap));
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

/// The item's sound goes through the effects from now on.
bool AddTap(AVPlayerItem* item, AVAssetTrack* track, const Effects& effects) {
  auto* t = new Tap{effects, item.timebase ? (CMTimebaseRef)CFRetain(item.timebase) : nullptr};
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
    return false;
  }
  AVMutableAudioMixInputParameters* input = [AVMutableAudioMixInputParameters audioMixInputParametersWithTrack:track];
  input.audioTapProcessor = tap;
  CFRelease(tap);
  AVMutableAudioMix* mix = [AVMutableAudioMix audioMix];
  mix.inputParameters = @[ input ];
  item.audioMix = mix;
  return true;
}

// ---- what AVFoundation says, in Android's words

/// One of the errors. `error` may be nil: it knows the file, but can't play it.
int ErrorOf(NSError* error) {
  if (!error) return kErrorUnsupported;
  if ([error.domain isEqualToString:NSURLErrorDomain]) return kErrorIo;
  if ([error.domain isEqualToString:AVFoundationErrorDomain]) {
    switch (error.code) {
      case AVErrorDecodeFailed:
      case AVErrorFileFormatNotRecognized:
      case AVErrorDecoderNotFound:
      case AVErrorUndecodableMediaData:
      case AVErrorOperationNotSupportedForAsset:
      case AVErrorServerIncorrectlyConfigured:  // (it sends no part of a file, but all: enough for our own reader)
      case AVErrorIncompatibleAsset: return kErrorUnsupported;
      case AVErrorFileFailedToParse:
      case AVErrorFailedToParse: return kErrorMalformed;
    }
  }
  NSError* under = error.userInfo[NSUnderlyingErrorKey];
  return under ? ErrorOf(under) : kErrorIo;
}

std::string MimeOf(AVAssetTrack* t) {
  CMFormatDescriptionRef f = (__bridge CMFormatDescriptionRef)t.formatDescriptions.firstObject;
  const FourCharCode code = f ? CMFormatDescriptionGetMediaSubType(f) : 0;
  switch (code) {
    case 'avc1': case 'avc3': return "video/avc";
    case 'hvc1': case 'hev1': return "video/hevc";
    case 'dvh1': case 'dvhe': return "video/dolby-vision";
    case 'av01': return "video/av01";
    case 'vp09': return "video/x-vnd.on2.vp9";
    case 'mp4v': return "video/mp4v-es";
    case 'h263': case 's263': return "video/3gpp";
    case 'aac ': case 'aach': case 'aacp': return "audio/mp4a-latm";
    case '.mp3': return "audio/mpeg";
    case 'ac-3': return "audio/ac3";
    case 'ec-3': return "audio/eac3";
    case 'alac': return "audio/alac";
    case 'flac': return "audio/flac";
    case 'opus': return "audio/opus";
    case 'samr': return "audio/3gpp";
    case 'sawb': return "audio/amr-wb";
    case 'lpcm': return "audio/raw";
    case 'tx3g': return "text/3gpp-tt";
  }
  return [t.mediaType isEqualToString:AVMediaTypeVideo] ? "video/unknown" : [t.mediaType isEqualToString:AVMediaTypeAudio] ? "audio/unknown" : "text/unknown";
}

Engine::Track::Type TypeOf(AVMediaType type) {
  return [type isEqualToString:AVMediaTypeVideo]      ? Engine::Track::kVideo
         : [type isEqualToString:AVMediaTypeAudio]    ? Engine::Track::kAudio
         : [type isEqualToString:AVMediaTypeText]     ? Engine::Track::kTimedText
         : [type isEqualToString:AVMediaTypeSubtitle] ? Engine::Track::kSubtitle
                                                      : Engine::Track::kUnknown;
}

class AvEngine : public Engine {
 public:
  AvEngine(ListenerRef listener, Effects effects, InputRef in)
      : listener_(std::move(listener)), effects_(std::move(effects)), in_(std::move(in)) {}

  int Prepare() override {
    AVURLAsset* asset = AndropkgAssetOf(in_.get());
    if (!asset) return kErrorIo;
    far_ = !asset.URL.isFileURL;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_) return kErrorIo;
      asset_ = asset;
    }
    dispatch_semaphore_t loaded = dispatch_semaphore_create(0);
    [asset loadValuesAsynchronouslyForKeys:@[ @"playable", @"duration", @"tracks" ] completionHandler:^{ dispatch_semaphore_signal(loaded); }];
    dispatch_semaphore_wait(loaded, dispatch_time(DISPATCH_TIME_NOW, 90 * NSEC_PER_SEC));  // (Close() ends it as well)
    NSError* error = nil;
    if ([asset statusOfValueForKey:@"playable" error:&error] != AVKeyValueStatusLoaded || !asset.playable) return Refuse(error);

    if (CMTIME_IS_NUMERIC(asset.duration)) duration_ms = int64_t(CMTimeGetSeconds(asset.duration) * 1000);
    AVPlayerItem* item = [AVPlayerItem playerItemWithAsset:asset];
    AVAssetTrack* pictures = [asset tracksWithMediaType:AVMediaTypeVideo].firstObject;
    const bool unknown = asset.tracks.count == 0;  // (HTTP Live Streaming)
    if (pictures) {
      const CGAffineTransform t = pictures.preferredTransform;
      const CGSize size = CGSizeApplyAffineTransform(pictures.naturalSize, t);
      width = width_ = int(fabs(size.width));
      height = height_ = int(fabs(size.height));
      rotation_ = (int(lround(atan2(t.b, t.a) * 180 / M_PI)) + 360) % 360;
      fast_ = pictures.nominalFrameRate > 40;
    }
    if (pictures || unknown) {
      output_ = [[AVPlayerItemVideoOutput alloc] initWithPixelBufferAttributes:@{
        (id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA),
        (id)kCVPixelBufferMetalCompatibilityKey : @YES,
        (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
      }];
      [item addOutput:output_];
    }
    AVPlayer* player = [AVPlayer playerWithPlayerItem:item];
    player.actionAtItemEnd = AVPlayerActionAtItemEndPause;
    {
      std::unique_lock<std::mutex> l(lock_);
      if (closed_) return kErrorIo;
      item_ = item;
      player_ = player;
      player_.volume = andropkg_audio::Heard(volume_);
      // (No seek may come before it is ready.)
      while (!closed_ && item.status == AVPlayerItemStatusUnknown) changed_.wait_for(l, std::chrono::milliseconds(5));
      if (closed_) return kErrorIo;
    }
    if (item.status == AVPlayerItemStatusFailed) return Refuse(item.error);
    if (unknown && item.presentationSize.width > 0) {
      width = width_ = int(item.presentationSize.width);
      height = height_ = int(item.presentationSize.height);
    }
    Observe();
    return 0;
  }

  void Close() override {
    AVPlayer* player;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (std::exchange(closed_, true)) return;
      [asset_ cancelLoading];
      player = player_;
      if (timer_) dispatch_source_cancel(timer_);
      timer_ = nil;
      for (id o in observers_) [NSNotificationCenter.defaultCenter removeObserver:o];
      observers_ = nil;
      changed_.notify_all();
    }
    [player pause];
    [player replaceCurrentItemWithPlayerItem:nil];
  }

  void Start() override {
    std::lock_guard<std::mutex> l(lock_);
    if (std::exchange(ended_, false)) Restart();
    playing_ = seen_ = true;
    TapLocked();
    Run();
  }
  void Pause() override {
    std::lock_guard<std::mutex> l(lock_);
    playing_ = false;
    Run();
  }
  void Hold(bool on) override {
    std::lock_guard<std::mutex> l(lock_);
    held_ = on;
    Run();
  }
  void Seek(int64_t ms, int mode) override {
    std::lock_guard<std::mutex> l(lock_);
    seen_ = true;
    ended_ = false;
    const bool exact = mode == 3 || (!width_ && !output_);  // (sound has no key frames)
    Go(CMTimeMake(ms, 1000), exact || mode == 1 ? kCMTimeZero : kCMTimePositiveInfinity,
       exact || mode == 0 ? kCMTimeZero : kCMTimePositiveInfinity, true);
  }
  int64_t PositionMs() override {
    std::lock_guard<std::mutex> l(lock_);
    if (ended_ && duration_ms >= 0) return duration_ms;
    const CMTime t = player_.currentTime;
    return CMTIME_IS_NUMERIC(t) ? std::max<int64_t>(0, int64_t(CMTimeGetSeconds(t) * 1000)) : 0;
  }
  void SetVolume(float v) override {
    std::lock_guard<std::mutex> l(lock_);
    volume_ = v;
    player_.volume = andropkg_audio::Heard(v);
  }
  void SetSpeed(float speed, float pitch) override {
    std::lock_guard<std::mutex> l(lock_);
    speed_ = std::clamp(speed, 1 / 32.f, 32.f);
    // (It keeps the pitch, or lets that go with the speed; there is nothing else.)
    const bool tape = speed != 1 && fabsf(pitch - speed) < 0.01f;
    AVAudioTimePitchAlgorithm how = tape ? AVAudioTimePitchAlgorithmVarispeed : AVAudioTimePitchAlgorithmTimeDomain;
    if (![item_.audioTimePitchAlgorithm isEqualToString:how]) item_.audioTimePitchAlgorithm = how;
    if (playing_ && !held_) player_.rate = speed_;
  }
  void SetLooping(bool on) override {
    std::lock_guard<std::mutex> l(lock_);
    looping_ = on;
  }
  void SetSurface(int64_t surface) override {
    std::lock_guard<std::mutex> l(lock_);
    surface_ = surface;
    again_ = surface != 0;
    misses_ = 0;
    Pace();
  }
  void EffectsChanged() override {
    std::lock_guard<std::mutex> l(lock_);
    if (playing_) TapLocked();
  }

  std::vector<Track> Tracks() override {
    std::vector<Track> all;
    for (AVAssetTrack* t in asset_.tracks) {
      NSString* language = t.languageCode;
      all.push_back({TypeOf(t.mediaType), MimeOf(t), language.length ? language.UTF8String : "und"});
    }
    if (!all.empty()) return all;
    // A stream's: its pictures, and the sounds that there are to choose from.
    if (item_.presentationSize.width > 0) all.push_back({Track::kVideo, "video/avc", "und"});
    for (AVMediaSelectionOption* o in Sounds().options) {
      NSString* language = o.locale.localeIdentifier;
      all.push_back({Track::kAudio, "audio/mp4a-latm", language.length ? language.UTF8String : "und"});
    }
    if (!Sounds().options.count) all.push_back({Track::kAudio, "audio/mp4a-latm", "und"});
    return all;
  }
  int Selected(int type) override {
    const std::vector<Track> all = Tracks();
    std::lock_guard<std::mutex> l(lock_);
    if (type == Track::kAudio && sound_ >= 0) return sound_;
    for (size_t i = 0; i < all.size(); i++) {
      if (all[i].type == type) return type == Track::kAudio || type == Track::kVideo ? int(i) : -1;
    }
    return -1;
  }
  bool Select(int track, bool on) override {
    const std::vector<Track> all = Tracks();
    if (!on || track < 0 || size_t(track) >= all.size() || all[size_t(track)].type != Track::kAudio) return false;
    std::lock_guard<std::mutex> l(lock_);
    if (asset_.tracks.count) {
      const CMPersistentTrackID chosen = asset_.tracks[NSUInteger(track)].trackID;
      for (AVPlayerItemTrack* t in item_.tracks) {
        if ([t.assetTrack.mediaType isEqualToString:AVMediaTypeAudio]) t.enabled = t.assetTrack.trackID == chosen;
      }
    } else if (AVMediaSelectionGroup* group = Sounds()) {
      size_t first = 0;
      while (all[first].type != Track::kAudio) first++;
      [item_ selectMediaOption:group.options[NSUInteger(track) - first] inMediaSelectionGroup:group];
    }
    sound_ = track;
    return true;
  }

 private:
  std::shared_ptr<AvEngine> Self() { return std::static_pointer_cast<AvEngine>(shared_from_this()); }

  template <class F>
  void Tell(F f) {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_) return;
    }
    if (auto l = listener_.lock()) f(*l);
  }

  int Refuse(NSError* error) {
    fprintf(stderr, "andropkg-media W AVPlayer: %s\n", error ? error.description.UTF8String : "it can't play this");
    return ErrorOf(error);
  }

  AVMediaSelectionGroup* Sounds() const {
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    return [asset_ mediaSelectionGroupForMediaCharacteristic:AVMediaCharacteristicAudible];
#pragma clang diagnostic pop
  }

  // ---- (what follows is called with lock_)

  /// Has the player do what is wanted of it.
  void Run() {
    if (closed_) return;
    if (!playing_ || held_) [player_ pause];
    else if (far_) player_.rate = speed_;  // (it begins when enough has come)
    else [player_ playImmediatelyAtRate:speed_];
    Pace();
  }
  void Go(CMTime to, CMTime before, CMTime after, bool told) {
    seeks_++;
    const std::weak_ptr<AvEngine> weak = Self();
    const dispatch_queue_t queue = queue_;
    [player_ seekToTime:to toleranceBefore:before toleranceAfter:after completionHandler:^(BOOL) {
      dispatch_async(queue, ^{
        if (auto self = weak.lock()) self->Sought(told);
      });
    }];
  }
  void Restart() { Go(kCMTimeZero, kCMTimeZero, kCMTimeZero, false); }

  /// The effects, as soon as there are any for the session. (Not earlier: a tap costs time, and a live stream has none.)
  void TapLocked() {
    if (closed_ || !item_ || item_.audioMix || !andropkg_effects::api().wanted(effects_.get())) return;
    if (AVAssetTrack* t = [asset_ tracksWithMediaType:AVMediaTypeAudio].firstObject) AddTap(item_, t, effects_);
  }

  /// How often Tick() has something to do.
  void Pace() {
    if (closed_ || !timer_) return;
    const bool plays = playing_ && !held_;
    const double pace = output_ && surface_ && seen_ && (plays || again_) ? (fast_ ? 1 / 120. : 1 / 60.)
                        : plays                                          ? 1 / 20.
                        : far_ && percent_ < 100                         ? 1 / 4.
                                                                         : 0;
    if (pace == std::exchange(pace_, pace)) return;
    dispatch_source_set_timer(timer_, pace > 0 ? DISPATCH_TIME_NOW : DISPATCH_TIME_FOREVER, uint64_t(pace * NSEC_PER_SEC), uint64_t(pace * NSEC_PER_SEC / 10));
  }

  // ---- on queue_

  void Observe() {
    std::lock_guard<std::mutex> l(lock_);
    if (closed_) return;
    std::weak_ptr<AvEngine> weak = Self();
    const auto on = [&](NSNotificationName name, void (AvEngine::*what)()) {
      const dispatch_queue_t queue = queue_;
      const std::weak_ptr<AvEngine> own = weak;  // (a block would keep the lambda's reference, not what it refers to)
      id o = [NSNotificationCenter.defaultCenter addObserverForName:name object:item_ queue:nil usingBlock:^(NSNotification*) {
        dispatch_async(queue, ^{
          if (auto self = own.lock()) (self.get()->*what)();
        });
      }];
      [observers_ addObject:o];
    };
    on(AVPlayerItemDidPlayToEndTimeNotification, &AvEngine::End);
    on(AVPlayerItemFailedToPlayToEndTimeNotification, &AvEngine::Fail);
    timer_ = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, queue_);
    dispatch_source_set_timer(timer_, DISPATCH_TIME_FOREVER, NSEC_PER_SEC, 0);
    dispatch_source_set_event_handler(timer_, ^{
      if (auto self = weak.lock()) self->Tick();
    });
    dispatch_resume(timer_);
    Pace();
  }

  void Tick() {
    Picture();
    const double now = CACurrentMediaTime();
    if (now - watched_ < 0.05) return;
    watched_ = now;
    int percent = -1, w = 0, h = 0, info = 0;
    bool end, failed;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_) return;
      const CMTime at = player_.currentTime;
      end = playing_ && duration_ms > 0 && CMTimeGetSeconds(at) * 1000 >= double(duration_ms) - 1;
      failed = item_.status == AVPlayerItemStatusFailed;
      if (far_) {
        const bool waits = playing_ && !held_ && player_.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate;
        if (waits != std::exchange(short_, waits)) info = waits ? kInfoBuffering : kInfoBuffered;
        if (duration_ms > 0) {
          double loaded = 0;
          for (NSValue* v in item_.loadedTimeRanges) {
            const CMTimeRange r = v.CMTimeRangeValue;
            if (CMTimeCompare(r.start, at) <= 0) loaded = std::max(loaded, CMTimeGetSeconds(CMTimeRangeGetEnd(r)));
          }
          percent = std::clamp(int(loaded * 100000 / double(duration_ms) + 0.5), 0, 100);
          if (percent == std::exchange(percent_, percent)) percent = -1;
        }
        const CGSize size = item_.presentationSize;
        if (!asset_.tracks.count && size.width > 0 && (int(size.width) != width_ || int(size.height) != height_)) {
          w = width_ = int(size.width);
          h = height_ = int(size.height);
        }
      }
      Pace();
    }
    if (w) Tell([w, h](Listener& l) { l.Resized(w, h); });
    if (info) Tell([info](Listener& l) { l.Info(info, 0); });
    if (percent >= 0) Tell([percent](Listener& l) { l.Buffered(percent); });
    if (failed) Fail();
    else if (end) End();
  }

  /// Shows the picture whose time it is, if it is a new one (or the surface is).
  void Picture() {
    AVPlayerItemVideoOutput* output;
    int64_t surface;
    bool again, plays;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_ || !output_ || !surface_ || !seen_) return;
      output = output_;
      surface = surface_;
      again = again_;
      plays = playing_ && !held_;
    }
    const CMTime t = [output itemTimeForHostTime:CACurrentMediaTime()];
    if (!again && ![output hasNewPixelBufferForItemTime:t]) return;
    CVPixelBufferRef frame = [output copyPixelBufferForItemTime:t itemTimeForDisplay:nullptr];
    if (!frame) {
      std::lock_guard<std::mutex> l(lock_);
      if (!plays && ++misses_ > 120) again_ = false;  // (there is none)
      Pace();
      return;
    }
    PostToSurface(surface, frame, rotation_, -1);
    CVPixelBufferRelease(frame);
    bool first;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (surface == surface_ && !seeks_) again_ = false;
      first = plays && !std::exchange(shows_, shows_ || plays);
      Pace();
    }
    if (first) Tell([](Listener& l) { l.Info(kInfoRendering, 0); });
  }

  void Sought(bool told) {
    {
      std::lock_guard<std::mutex> l(lock_);
      seeks_--;
      again_ = output_ != nil;
      misses_ = 0;
      Pace();
    }
    Picture();
    if (told) Tell([](Listener& l) { l.Seeked(); });
  }

  void End() {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_ || ended_ || !playing_ || seeks_) return;
      // (The notification may be of the round before.)
      if (duration_ms > 0 && CMTimeGetSeconds(player_.currentTime) * 1000 < double(duration_ms) - 100) return;
      if (looping_) {
        Restart();
        Run();
        return;
      }
      ended_ = true;
      playing_ = false;
      Pace();
    }
    Tell([](Listener& l) { l.Completed(); });
  }

  void Fail() {
    int extra;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_ || std::exchange(broken_, true)) return;
      playing_ = false;
      extra = item_.error ? ErrorOf(item_.error) : kErrorIo;
    }
    Tell([extra](Listener& l) { l.Failed(extra); });
  }

  const ListenerRef listener_;
  const Effects effects_;
  const InputRef in_;
  const dispatch_queue_t queue_ = dispatch_queue_create("andropkg.player.av", DISPATCH_QUEUE_SERIAL);

  // These stay as they are, once it is prepared.
  bool far_ = false, fast_ = false;  // fast_: more pictures than one in 25 ms
  int rotation_ = 0;
  AVPlayerItemVideoOutput* output_ = nil;

  std::mutex lock_;
  std::condition_variable changed_;
  AVURLAsset* asset_ = nil;
  AVPlayerItem* item_ = nil;
  AVPlayer* player_ = nil;
  NSMutableArray* observers_ = [NSMutableArray array];
  dispatch_source_t timer_ = nil;
  double pace_ = 0, watched_ = 0;
  float volume_ = 1, speed_ = 1;
  int64_t surface_ = 0;
  int width_ = 0, height_ = 0, percent_ = 0, sound_ = -1;
  int seeks_ = 0;       // that go on
  int misses_ = 0;      // how often there was no picture
  bool again_ = false;  // a picture is to be shown even if it isn't new
  bool seen_ = false;   // it was started or sought: until then no picture is shown
  bool shows_ = false;  // told that they are
  bool playing_ = false, held_ = false, looping_ = false, ended_ = false, closed_ = false;
  bool short_ = false, broken_ = false;
};

}  // namespace

std::shared_ptr<Engine> MakeAvEngine(ListenerRef listener, Effects effects, InputRef in) {
  return std::make_shared<AvEngine>(std::move(listener), std::move(effects), std::move(in));
}

}  // namespace andropkg_media
