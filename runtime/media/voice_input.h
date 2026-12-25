// andropkg: the microphone through iOS' voice processing (echo canceller, noise suppressor, gain control), for
// calls: audio_input.mm. Mono floats at any rate, in blocks, on a thread of its own.
#pragma once
#include <TargetConditionals.h>
#if TARGET_OS_IPHONE
#import <AudioToolbox/AudioToolbox.h>
#include <dispatch/dispatch.h>
#include <pthread.h>
#include <stdio.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <functional>
#include <memory>
#include <thread>
#include <utility>
#include <vector>

namespace andropkg_media {

class VoiceInput {
 public:
  using Sound = std::function<void(const float* mono, int frames, int64_t firstNs)>;
  using Clock = int64_t (*)(uint64_t hostTime);

  /// Null if iOS has none.
  static std::unique_ptr<VoiceInput> Open(int rate, int block, Clock clock, Sound sound) {
    std::unique_ptr<VoiceInput> v(new VoiceInput(rate, block, clock, std::move(sound)));
    return v->Init() ? std::move(v) : nullptr;
  }

  ~VoiceInput() {
    if (unit_) {
      AudioOutputUnitStop(unit_);
      AudioUnitUninitialize(unit_);
      AudioComponentInstanceDispose(unit_);
    }
    ending_ = true;
    dispatch_semaphore_signal(there_);
    if (thread_.joinable()) thread_.join();
  }

  bool Start() {
    OSStatus e = AudioOutputUnitStart(unit_);
    if (e != noErr) fprintf(stderr, "andropkg-audio W the voice unit does not start: %d\n", int(e));
    return e == noErr;
  }
  void Stop() { AudioOutputUnitStop(unit_); }

  void SetGainControl(bool on) {
    UInt32 v = on;
    AudioUnitSetProperty(unit_, kAUVoiceIOProperty_VoiceProcessingEnableAGC, kAudioUnitScope_Global, 1, &v, sizeof v);
  }

 private:
  VoiceInput(int rate, int block, Clock clock, Sound sound)
      : rate_(rate), block_(size_t(block)), clock_(clock), sound_(std::move(sound)), rendered_(kMost),
        ring_(std::max(size_t(rate), 4 * std::max(size_t(block), size_t(kMost)))) {}

  template <typename T>
  OSStatus Set(AudioUnitPropertyID what, AudioUnitScope scope, AudioUnitElement element, const T& value) {
    return AudioUnitSetProperty(unit_, what, scope, element, &value, sizeof value);
  }

  bool Init() {
    AudioComponentDescription d = {kAudioUnitType_Output, kAudioUnitSubType_VoiceProcessingIO, kAudioUnitManufacturer_Apple, 0, 0};
    AudioComponent c = AudioComponentFindNext(nullptr, &d);
    if (!c || AudioComponentInstanceNew(c, &unit_) != noErr) return false;
    AudioStreamBasicDescription f = {};
    f.mSampleRate = rate_;
    f.mFormatID = kAudioFormatLinearPCM;
    f.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    f.mBitsPerChannel = 32;
    f.mChannelsPerFrame = f.mFramesPerPacket = 1;
    f.mBytesPerFrame = f.mBytesPerPacket = 4;
    // (Element 1 is the microphone, 0 the speaker. That one has to run too, and says nothing: what the app plays
    // comes from its players, and the canceller hears it all the same.)
    const UInt32 on = 1, most = kMost;
    OSStatus e = Set(kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Input, 1, on);
    if (e == noErr) e = Set(kAudioOutputUnitProperty_EnableIO, kAudioUnitScope_Output, 0, on);
    if (e == noErr) e = Set(kAudioUnitProperty_StreamFormat, kAudioUnitScope_Output, 1, f);
    if (e == noErr) e = Set(kAudioUnitProperty_StreamFormat, kAudioUnitScope_Input, 0, f);
    if (e == noErr) e = Set(kAudioUnitProperty_MaximumFramesPerSlice, kAudioUnitScope_Global, 0, most);
    if (e == noErr) e = Set(kAudioOutputUnitProperty_SetInputCallback, kAudioUnitScope_Global, 1, AURenderCallbackStruct{Input, this});
    if (e == noErr) e = Set(kAudioUnitProperty_SetRenderCallback, kAudioUnitScope_Input, 0, AURenderCallbackStruct{Silence, this});
    if (@available(iOS 17.0, *)) {  // (Android does not make a call's other sounds quieter)
      Set(kAUVoiceIOProperty_OtherAudioDuckingConfiguration, kAudioUnitScope_Global, 0,
          AUVoiceIOOtherAudioDuckingConfiguration{false, kAUVoiceIOOtherAudioDuckingLevelMin});
    }
    // (It is known to fail now and then right after the audio session has changed.)
    for (int i = 0; e == noErr && i < 5; i++) {
      if (i > 0) usleep(100000);
      if (AudioUnitInitialize(unit_) == noErr) {
        thread_ = std::thread([this] { Pump(); });
        return true;
      }
    }
    fprintf(stderr, "andropkg-audio W no voice processing: %d\n", int(e));
    return false;
  }

  // On iOS' audio thread: nothing here may wait.
  static OSStatus Input(void* self, AudioUnitRenderActionFlags* flags, const AudioTimeStamp* t, UInt32, UInt32 frames, AudioBufferList*) {
    auto* v = static_cast<VoiceInput*>(self);
    if (frames > kMost) return noErr;
    AudioBufferList list = {1, {{1, UInt32(frames * sizeof(float)), v->rendered_.data()}}};
    OSStatus e = AudioUnitRender(v->unit_, flags, t, 1, frames, &list);
    if (e != noErr) return e;
    const int64_t end = v->written_.load(std::memory_order_relaxed);
    if (end + frames - v->read_.load(std::memory_order_acquire) > int64_t(v->ring_.size())) return noErr;  // nobody reads
    for (UInt32 i = 0; i < frames; i++) v->ring_[size_t(end + i) % v->ring_.size()] = v->rendered_[i];
    v->zeroNs_ = v->clock_(t->mHostTime) - end * 1000000000 / v->rate_;
    v->written_.store(end + frames, std::memory_order_release);
    dispatch_semaphore_signal(v->there_);
    return noErr;
  }

  static OSStatus Silence(void*, AudioUnitRenderActionFlags* flags, const AudioTimeStamp*, UInt32, UInt32, AudioBufferList* out) {
    for (UInt32 i = 0; i < out->mNumberBuffers; i++) memset(out->mBuffers[i].mData, 0, out->mBuffers[i].mDataByteSize);
    *flags |= kAudioUnitRenderAction_OutputIsSilence;
    return noErr;
  }

  void Pump() {
    pthread_setname_np("andropkg-voice");
    pthread_set_qos_class_self_np(QOS_CLASS_USER_INTERACTIVE, 0);
    std::vector<float> block(block_);
    while (!ending_) {
      dispatch_semaphore_wait(there_, DISPATCH_TIME_FOREVER);
      for (int64_t at = read_; !ending_ && written_.load(std::memory_order_acquire) - at >= int64_t(block_);) {
        for (size_t i = 0; i < block_; i++) block[i] = ring_[(size_t(at) + i) % ring_.size()];
        const int64_t first = zeroNs_ + at * 1000000000 / rate_;
        read_.store(at += int64_t(block_), std::memory_order_release);
        sound_(block.data(), int(block_), first);
      }
    }
  }

  static constexpr UInt32 kMost = 4096;  // frames at once
  const int rate_;
  const size_t block_;
  const Clock clock_;
  const Sound sound_;
  AudioUnit unit_ = nullptr;
  std::vector<float> rendered_, ring_;
  std::atomic<int64_t> written_{0}, read_{0}, zeroNs_{0};  // frames; when the first one of all was captured
  std::atomic<bool> ending_{false};
  const dispatch_semaphore_t there_ = dispatch_semaphore_create(0);
  std::thread thread_;
};

}  // namespace andropkg_media
#endif
