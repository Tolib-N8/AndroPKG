// andropkg: the player of sound files (player.h): whatever decoder.h opens, starting over without a gap.
#import <Foundation/Foundation.h>

#include <algorithm>
#include <deque>
#include <mutex>
#include <vector>

#include "channels.h"
#include "decoder.h"
#include "player.h"

namespace andropkg_media {
namespace {

class SoundEngine : public Engine, public SoundOut::Feed {
 public:
  SoundEngine(ListenerRef listener, Effects effects, InputRef in, bool alone)
      : listener_(std::move(listener)), effects_(std::move(effects)), in_(std::move(in)), alone_(alone) {}
  int Prepare() override {
    decoder_ = OpenDecoder(in_->fd, in_->offset, in_->length);
    if (!decoder_ || (decoder_->channels() > 2 && !alone_)) return kErrorUnsupported;
    channels_ = std::min(decoder_->channels(), 2);
    mix_ = StereoMix(decoder_->channels());
    if (decoder_->frames() > 0) duration_ms = decoder_->frames() * 1000 / decoder_->rate();
    out_ = SoundOut::Open(effects_, this, decoder_->rate(), channels_);
    return out_ ? 0 : kErrorUnsupported;
  }
  void Close() override {
    {
      std::lock_guard<std::mutex> l(lock_);
      closed_ = true;
    }
    if (out_) out_->Close();
    dispatch_sync(work_, ^{});
  }

  void Start() override { StartAt(0); }
  bool StartAt(uint64_t host) override {
    std::lock_guard<std::mutex> c(control_);
    bool again;
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_) return false;
      plays_ = true;
      if (seeks_) return true;  // (it starts when the place is found)
      again = ended_;
    }
    if (again) {
      out_->Reset(0);
      Place(0);
    }
    if (host) out_->StartAt(host);
    else out_->Start();
    return true;
  }
  void Pause() override {
    std::lock_guard<std::mutex> c(control_);
    {
      std::lock_guard<std::mutex> l(lock_);
      plays_ = false;
    }
    out_->Pause();
  }
  void Seek(int64_t ms, int) override {
    {
      std::lock_guard<std::mutex> c(control_);
      std::lock_guard<std::mutex> l(lock_);
      seeks_++;
      ended_ = false;
    }
    out_->Pause();
    // (On another thread: to find the place takes time in some files.)
    dispatch_async(work_, ^{
      int64_t to = std::max<int64_t>(0, ms) * decoder_->rate() / 1000;
      if (decoder_->frames() > 0) to = std::min(to, decoder_->frames());
      out_->Reset(to);
      Place(to);
      {
        std::lock_guard<std::mutex> c(control_);
        bool start;
        {
          std::lock_guard<std::mutex> l(lock_);
          start = --seeks_ == 0 && plays_ && !closed_;
        }
        if (start) out_->Start();
      }
      Tell([](Listener& l) { l.Seeked(); });
    });
  }
  int64_t PositionMs() override {
    const int64_t now = out_->Now();
    std::lock_guard<std::mutex> l(lock_);
    while (rounds_.size() > 1 && rounds_[1] <= now) rounds_.pop_front();
    int64_t at = std::max<int64_t>(0, now - rounds_.front());
    if (decoder_->frames() > 0) at = std::min(at, decoder_->frames());
    return at * 1000 / decoder_->rate();
  }
  void Hold(bool on) override { out_->Hold(SoundOut::kSession, on); }
  void SetVolume(float v) override { out_->SetVolume(v); }
  void SetSpeed(float speed, float pitch) override { out_->SetSpeed(speed, pitch); }
  void SetLooping(bool on) override {
    std::lock_guard<std::mutex> l(lock_);
    looping_ = on;
  }
  std::vector<Track> Tracks() override { return {{Track::kAudio, in_->mime, "und"}}; }
  int Selected(int type) override { return type == Track::kAudio ? 0 : -1; }

 private:
  template <class F>
  void Tell(F f) {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (closed_) return;
    }
    if (auto l = listener_.lock()) f(*l);
  }

  /// (Nothing plays.)
  void Place(int64_t frame) {
    std::lock_guard<std::mutex> l(lock_);
    decoder_->Seek(frame);
    rounds_ = {0};
    at_ = frame;
    ended_ = false;
  }

  int Pull(float* to, int n) override {
    std::lock_guard<std::mutex> l(lock_);
    const int from = decoder_->channels();
    for (;;) {
      float* in = to;
      if (from > 2) {
        source_.resize(size_t(n * from));
        in = source_.data();
      }
      const int got = decoder_->Read(in, n);
      if (got > 0) {
        for (int i = 0; from > 2 && i < got; i++) mix_.Frame(in + i * from, to + i * channels_);
        at_ += got;
        return got;
      }
      if (!looping_ || at_ == rounds_.back()) return 0;  // (or there is nothing in it)
      decoder_->Seek(0);
      rounds_.push_back(at_);
    }
  }
  void Ending(uint64_t host) override {
    dispatch_async(work_, ^{
      Tell([host](Listener& l) { l.Ending(host); });
    });
  }
  void Dry(bool) override {
    {
      std::lock_guard<std::mutex> l(lock_);
      if (seeks_) return;
      ended_ = true;
    }
    dispatch_async(work_, ^{ Over(); });
  }
  void Over() {
    {
      std::lock_guard<std::mutex> c(control_);
      {
        std::lock_guard<std::mutex> l(lock_);
        if (!ended_ || closed_) return;
        if (!looping_) plays_ = false;
      }
      if (plays_) {  // (it has only just been told to loop)
        out_->Reset(0);
        Place(0);
        out_->Start();
        return;
      }
    }
    Tell([](Listener& l) { l.Completed(); });
  }

  const ListenerRef listener_;
  const Effects effects_;
  const InputRef in_;
  const bool alone_;
  std::unique_ptr<PcmDecoder> decoder_;
  std::shared_ptr<SoundOut> out_;
  StereoMix mix_{2};
  int channels_ = 2;
  const dispatch_queue_t work_ = dispatch_queue_create("andropkg.player.sound", DISPATCH_QUEUE_SERIAL);

  std::mutex control_;  // who starts it, one at a time. Before out_'s own locks, and those before lock_
  std::mutex lock_;
  std::vector<float> source_;
  int64_t at_ = 0;                 // the frame that is decoded next
  std::deque<int64_t> rounds_{0};  // the frames that the file begins at: it goes round if it loops
  int seeks_ = 0;
  bool plays_ = false, looping_ = false, ended_ = false, closed_ = false;
};
}  // namespace

std::shared_ptr<Engine> MakeSoundEngine(ListenerRef listener, Effects effects, InputRef in, bool alone) {
  return std::make_shared<SoundEngine>(std::move(listener), std::move(effects), std::move(in), alone);
}

}  // namespace andropkg_media
