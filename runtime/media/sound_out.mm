// andropkg: a player's sound on its way out (sound_out.h).
#include "sound_out.h"

#import <Foundation/Foundation.h>
#include <mach/mach_time.h>
#include <math.h>
#include <stdio.h>

#include <algorithm>

#include "audio_effects.h"
#include "audio_session.h"

namespace andropkg_media {
namespace {
constexpr int kBuffers = 3, kBuffersPerSecond = 10;
constexpr int kLast = kBuffersPerSecond;  // buffers' worth of sound that is kept

mach_timebase_info_data_t Timebase() {
  static const mach_timebase_info_data_t info = [] {
    mach_timebase_info_data_t i;
    mach_timebase_info(&i);
    return i;
  }();
  return info;
}
}  // namespace

double HostNs(uint64_t host) { return double(host) * Timebase().numer / Timebase().denom; }
uint64_t HostTime(double ns) { return uint64_t(ns * Timebase().denom / Timebase().numer); }

std::shared_ptr<SoundOut> SoundOut::Open(Effects effects, Feed* feed, int rate, int channels) {
  if (rate <= 0 || channels < 1 || channels > 2) return nullptr;
  std::shared_ptr<SoundOut> s(new SoundOut(std::move(effects), feed, rate, channels));
  AudioStreamBasicDescription f = {};
  f.mSampleRate = rate;
  f.mFormatID = kAudioFormatLinearPCM;
  f.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
  f.mChannelsPerFrame = UInt32(channels);
  f.mBitsPerChannel = 32;
  f.mBytesPerFrame = f.mBytesPerPacket = UInt32(4 * channels);
  f.mFramesPerPacket = 1;
  if (AudioQueueNewOutput(&f, &SoundOut::Callback, s.get(), nullptr, nullptr, 0, &s->queue_) != noErr) return nullptr;
  s->SetVolume(1);
  s->buffer_frames_ = std::max(256, rate / kBuffersPerSecond);
  for (int i = 0; i < kBuffers; i++) {
    AudioQueueBufferRef b;
    if (AudioQueueAllocateBuffer(s->queue_, UInt32(s->buffer_frames_) * f.mBytesPerFrame, &b) != noErr) return nullptr;
    s->buffers_.push_back(b);
  }
  s->free_ = s->buffers_;
  s->last_.resize(size_t(s->buffer_frames_ * kLast * channels));
  andropkg_effects::api().source_delay(s->effects_.get(), kBuffers * 1000 / kBuffersPerSecond);
  return s;
}

SoundOut::~SoundOut() {
  if (queue_) AudioQueueDispose(queue_, true);
}

void SoundOut::Close() {
  std::lock_guard<std::mutex> c(control_);
  Stop();
  std::lock_guard<std::mutex> t(telling_);
  std::lock_guard<std::mutex> l(lock_);
  feed_ = nullptr;
  playing_ = false;
}

// ---- control. No call into Core Audio holds lock_ that could wait for the queue's thread.

void SoundOut::Start() {
  std::lock_guard<std::mutex> c(control_);
  Run(nullptr);
}

void SoundOut::StartAt(uint64_t host) {
  AudioTimeStamp when = {};
  when.mHostTime = host;
  when.mFlags = kAudioTimeStampHostTimeValid;
  std::lock_guard<std::mutex> c(control_);
  Run(host > mach_absolute_time() ? &when : nullptr);
}

void SoundOut::Run(const AudioTimeStamp* when) {
  int generation;
  bool nothing;
  {
    std::lock_guard<std::mutex> l(lock_);
    if (!feed_) return;
    playing_ = true;
    if (holds_ || running_) return;
    filling_ = true;
    FillLocked();
    nothing = queued_ == 0 && stands_ >= at_;
    if (nothing && !over_) return;  // (Refill() starts it)
    running_ = true;
    unknown_ = 0;
    generation = queued_ == 0 ? generation_ : 0;
  }
  if (!nothing) {
    const OSStatus e = AudioQueueStart(queue_, when);
    if (e != noErr) {
      fprintf(stderr, "andropkg-media W the sound's queue does not start: %d\n", int(e));
      std::lock_guard<std::mutex> l(lock_);
      running_ = false;
      return;
    }
  }
  if (generation) WatchSoon(generation, 0);
  TellEnding();
}

void SoundOut::Pause() {
  std::lock_guard<std::mutex> c(control_);
  const int64_t now = Now();  // (a queue that is paused doesn't know)
  {
    std::lock_guard<std::mutex> l(lock_);
    playing_ = false;
    if (!running_) return;
    running_ = filling_ = told_ = false;
    stands_ = now;
  }
  AudioQueuePause(queue_);
}

void SoundOut::Hold(Why why, bool on) {
  std::lock_guard<std::mutex> c(control_);
  const int64_t now = Now();
  {
    std::lock_guard<std::mutex> l(lock_);
    const bool held = holds_;
    holds_ = on ? holds_ | why : holds_ & ~why;
    if (!playing_ || held == bool(holds_)) return;
    if (holds_) {
      if (!running_) return;
      running_ = filling_ = told_ = false;
      stands_ = now;
    }
  }
  if (on) AudioQueuePause(queue_);
  else Run(nullptr);
}

/// Everything out of the queue, and a new timeline: at_ and stands_ are for the caller to set.
void SoundOut::Stop() {
  {
    std::lock_guard<std::mutex> l(lock_);
    running_ = filling_ = false;
  }
  AudioQueueStop(queue_, true);
  std::lock_guard<std::mutex> l(lock_);
  generation_++;
  free_ = buffers_;
  queued_ = 0;
  spans_.clear();
  told_ = false;
}

void SoundOut::Reset(int64_t at) {
  std::lock_guard<std::mutex> c(control_);
  Stop();
  std::lock_guard<std::mutex> l(lock_);
  playing_ = over_ = waiting_ = false;
  again_.clear();
  at_ = stands_ = std::max<int64_t>(0, at);
}

void SoundOut::Refill() {
  double t = 0, ns;
  const bool known = QueueTime(&t, &ns);
  {
    std::lock_guard<std::mutex> l(lock_);
    if (!waiting_) return;
    waiting_ = false;
    if (!playing_ || holds_) return;
    // (What comes after the end of the last buffer would be cut: then it is better to begin anew.)
    if (running_ && (queued_ > 0 || (known && !spans_.empty() && t < spans_.back().starts + spans_.back().frames - rate_ / 100))) {
      FillLocked();
      return;
    }
  }
  std::lock_guard<std::mutex> c(control_);
  bool running;
  {
    std::lock_guard<std::mutex> l(lock_);
    if (!playing_ || holds_ || queued_ > 0) return;
    running = running_;
  }
  if (running) {
    Stop();
    std::lock_guard<std::mutex> l(lock_);
    stands_ = at_;
  }
  Run(nullptr);
}

void SoundOut::SetVolume(float v) { AudioQueueSetParameter(queue_, kAudioQueueParam_Volume, andropkg_audio::Heard(v)); }

void SoundOut::SetSpeed(float speed, float pitch) {
  speed = std::clamp(speed, 0.5f, 2.f);  // (AudioQueue's range)
  std::lock_guard<std::mutex> c(control_);
  bool again = false;
  if (!stretch_ && (speed != 1 || pitch != 1)) {  // what does it goes only into a queue that is stopped
    const int64_t now = Now();
    {
      std::lock_guard<std::mutex> l(lock_);
      again = playing_;
    }
    Stop();
    {
      // What it had and wasn't heard goes in once more.
      std::lock_guard<std::mutex> l(lock_);
      const int64_t kept = buffer_frames_ * kLast, from = std::max(now, at_ - kept);
      std::vector<float> all;
      for (int64_t f = from; f < at_; f++) {
        const float* v = &last_[size_t(f % kept * channels_)];
        all.insert(all.end(), v, v + channels_);
      }
      all.insert(all.end(), again_.begin(), again_.end());
      again_.swap(all);
      at_ = stands_ = from;
    }
    UInt32 on = 1, how = kAudioQueueTimePitchAlgorithm_Spectral;
    stretch_ = AudioQueueSetProperty(queue_, kAudioQueueProperty_EnableTimePitch, &on, sizeof on) == noErr;
    AudioQueueSetProperty(queue_, kAudioQueueProperty_TimePitchAlgorithm, &how, sizeof how);
  }
  {
    std::lock_guard<std::mutex> l(lock_);
    speed_ = speed;
    pitch_ = pitch;
    told_ = false;
  }
  AudioQueueSetParameter(queue_, kAudioQueueParam_PlayRate, speed);
  AudioQueueSetParameter(queue_, kAudioQueueParam_Pitch, std::clamp(1200 * log2f(std::max(pitch, 0.1f)), -2400.f, 2400.f));
  if (again) Run(nullptr);
  else TellEnding();
}

bool SoundOut::playing() {
  std::lock_guard<std::mutex> l(lock_);
  return playing_;
}

// ---- the clock

bool SoundOut::QueueTime(double* sample, double* host_ns) {
  AudioTimeStamp t = {};
  if (AudioQueueGetCurrentTime(queue_, nullptr, &t, nullptr) != noErr || !(t.mFlags & kAudioTimeStampSampleTimeValid)) return false;
  *sample = t.mSampleTime;
  *host_ns = HostNs(t.mFlags & kAudioTimeStampHostTimeValid ? t.mHostTime : mach_absolute_time());
  return true;
}

int64_t SoundOut::Now() {
  int generation;
  {
    std::lock_guard<std::mutex> l(lock_);
    if (!running_) return stands_;
    generation = generation_;
  }
  double t = 0, ns;
  const bool known = QueueTime(&t, &ns);
  std::lock_guard<std::mutex> l(lock_);
  return generation == generation_ ? NowLocked(known, t) : stands_;
}

int64_t SoundOut::NowLocked(bool known, double t) {
  if (!running_ || !known) return stands_;
  int64_t now = stands_;
  for (const Span& s : spans_) {
    if (t >= s.starts) now = s.frame + std::min<int64_t>(int64_t(t - s.starts), s.frames);
  }
  return stands_ = std::max(stands_, now);
}

// ---- the queue's side

void SoundOut::FillLocked() {
  while (!free_.empty() && (!again_.empty() || (!over_ && !waiting_))) {
    AudioQueueBufferRef b = free_.back();
    float* out = static_cast<float*>(b->mAudioData);
    int n = 0;
    if (!again_.empty()) {
      n = std::min(buffer_frames_, int(again_.size()) / channels_);
      std::copy(again_.begin(), again_.begin() + n * channels_, out);
      again_.erase(again_.begin(), again_.begin() + n * channels_);
    } else {
      while (n < buffer_frames_) {
        const int got = feed_->Pull(out + n * channels_, buffer_frames_ - n);
        if (got == 0) over_ = true;
        if (got < 0) waiting_ = true;
        if (got <= 0) break;
        n += got;
      }
      if (n == 0) break;
      float* channels[] = {out, out + 1};
      andropkg_effects::api().process(effects_.get(), channels, channels_, channels_, n, rate_);
    }
    for (int i = 0; i < n; i++) std::copy_n(out + i * channels_, channels_, &last_[size_t((at_ + i) % (buffer_frames_ * kLast) * channels_)]);
    b->mAudioDataByteSize = UInt32(n * 4 * channels_);
    b->mUserData = reinterpret_cast<void*>(intptr_t(generation_));
    AudioTimeStamp starts = {};
    if (AudioQueueEnqueueBufferWithParameters(queue_, b, 0, nullptr, 0, 0, 0, nullptr, nullptr, &starts) != noErr) break;
    free_.pop_back();
    queued_++;
    const double after = spans_.empty() ? 0 : spans_.back().starts + spans_.back().frames;
    spans_.push_back({starts.mFlags & kAudioTimeStampSampleTimeValid ? starts.mSampleTime : after, at_, n});
    if (spans_.size() > 2 * kLast) spans_.pop_front();
    at_ += n;
  }
}

void SoundOut::Returned(AudioQueueBufferRef b) {
  int watch = 0;
  {
    std::lock_guard<std::mutex> l(lock_);
    if (b->mUserData != reinterpret_cast<void*>(intptr_t(generation_))) return;  // (of before it stopped)
    free_.push_back(b);
    queued_--;
    if (!filling_) return;
    FillLocked();
    if (queued_ == 0) watch = generation_;
  }
  if (watch) WatchSoon(watch, 0);
  TellEnding();
}

/// All buffers are back: when has the last one been heard?
void SoundOut::WatchSoon(int generation, double seconds) {
  static dispatch_queue_t queue = dispatch_queue_create("andropkg.soundout", DISPATCH_QUEUE_CONCURRENT);
  std::weak_ptr<SoundOut> weak = weak_from_this();
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, int64_t(seconds * NSEC_PER_SEC)), queue, ^{
    if (auto self = weak.lock()) self->Watch(generation);
  });
}

void SoundOut::Watch(int generation) {
  std::lock_guard<std::mutex> c(control_);
  double t = 0, ns, left = 0;
  const bool known = QueueTime(&t, &ns);
  {
    std::lock_guard<std::mutex> l(lock_);
    if (generation != generation_ || !running_ || queued_ > 0) return;
    if (!spans_.empty() && known) {
      left = (spans_.back().starts + spans_.back().frames - t) / rate_ / double(speed_);
    } else if (!spans_.empty() && unknown_++ * 0.02 < double(at_ - stands_) / rate_ / double(speed_) + 1) {
      left = 0.02;  // (it has only just started)
    }
  }
  if (left > 0.0005) {
    WatchSoon(generation, std::min(left, 0.2));
    TellEnding();
    return;
  }
  Stop();
  bool over;
  {
    std::lock_guard<std::mutex> l(lock_);
    stands_ = at_;
    over = over_;
    if (over) playing_ = false;
  }
  std::lock_guard<std::mutex> l(telling_);
  if (feed_) feed_->Dry(over);
}

void SoundOut::TellEnding() {
  double t = 0, ns = 0;
  {
    std::lock_guard<std::mutex> l(lock_);
    if (!over_ || told_ || !running_ || !again_.empty() || spans_.empty()) return;
  }
  if (!QueueTime(&t, &ns)) return;
  uint64_t host;
  {
    std::lock_guard<std::mutex> l(lock_);
    if (!over_ || told_ || !running_ || !again_.empty() || spans_.empty()) return;
    told_ = true;
    host = HostTime(ns + (spans_.back().starts + spans_.back().frames - t) / rate_ / double(speed_) * 1e9);
  }
  std::lock_guard<std::mutex> l(telling_);
  if (feed_) feed_->Ending(host);
}

}  // namespace andropkg_media
