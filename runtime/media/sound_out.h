// andropkg: a player's sound on its way out: an AudioQueue that asks for what comes next, and knows to the frame what
// of it is heard now.
//
// The clock is the queue's own (AudioQueueGetCurrentTime): a buffer comes back up to 130 ms before its end is heard.
// It goes on while the queue has nothing to play, and what comes too late is left out: so the queue stops when it runs
// dry, and starts anew with what comes then.
#pragma once
#include <AudioToolbox/AudioToolbox.h>
#include <stdint.h>

#include <deque>
#include <memory>
#include <mutex>
#include <vector>

namespace andropkg_media {

/// The player's way through the audio effects (audio_effects.h).
using Effects = std::shared_ptr<void>;

class SoundOut : public std::enable_shared_from_this<SoundOut> {
 public:
  /// What is played. (None of these may call the SoundOut: they come with its locks held.)
  class Feed {
   public:
    virtual ~Feed() = default;
    /// Up to `n` frames (floats, interleaved). 0: there are no more. -1: not yet (then Refill()). On any thread, one
    /// call at a time.
    virtual int Pull(float* to, int n) = 0;
    /// The last frame is in the queue: it ends at `host` (mach_absolute_time()), if nobody interferes.
    virtual void Ending(uint64_t /*host*/) {}
    /// All that came has been heard. `over`: there is no more, and it has stopped.
    virtual void Dry(bool over) = 0;
  };

  /// Null: there is no such output.
  static std::shared_ptr<SoundOut> Open(Effects effects, Feed* feed, int rate, int channels);
  ~SoundOut();
  /// It has stopped for good, and calls the feed no more. (Not to be called by the feed.)
  void Close();

  void Start();
  /// The first frame is heard at `host`.
  void StartAt(uint64_t host);
  void Pause();
  /// It stands still although it is started: iOS doesn't let it sound (kSession), or it waits for pictures (kWaiting).
  enum Why { kSession = 1, kWaiting = 2 };
  void Hold(Why why, bool on);
  /// What is in the queue is dropped, the next frame is number `at`; it doesn't play then.
  void Reset(int64_t at);
  /// Pull() has frames again.
  void Refill();

  /// The number of the frame that is heard now.
  int64_t Now();
  bool playing();

  void SetVolume(float v);
  /// 0.5 to 2.
  void SetSpeed(float speed, float pitch);

 private:
  struct Span {  // a buffer on the queue's timeline
    double starts;
    int64_t frame;
    int frames;
  };
  SoundOut(Effects effects, Feed* feed, int rate, int channels) : effects_(std::move(effects)), rate_(rate), channels_(channels), feed_(feed) {}
  static void Callback(void* self, AudioQueueRef, AudioQueueBufferRef b) { static_cast<SoundOut*>(self)->Returned(b); }
  void Returned(AudioQueueBufferRef b);
  void Run(const AudioTimeStamp* when);  // (with control_)
  void Stop();                           // (with control_)
  void FillLocked();
  bool QueueTime(double* sample, double* host_ns);
  int64_t NowLocked(bool known, double sample);
  void WatchSoon(int generation, double seconds);
  void Watch(int generation);
  void TellEnding();

  const Effects effects_;
  const int rate_, channels_;
  int buffer_frames_ = 0;
  AudioQueueRef queue_ = nullptr;
  std::vector<AudioQueueBufferRef> buffers_;

  std::mutex control_;  // Start() and the like, one at a time (never taken by the queue's thread)
  std::mutex telling_;  // Ending(), Dry()
  std::mutex lock_;     // what follows
  Feed* feed_;          // null: it is closed
  std::vector<AudioQueueBufferRef> free_;
  std::deque<Span> spans_;    // what is in the queue, and what was a moment ago
  std::vector<float> last_;   // the frames that went into it last: number n is at n % (their number)
  std::vector<float> again_;  // some of them that weren't heard: they come first
  int64_t at_ = 0;      // the frame that is pulled next
  int64_t stands_ = 0;  // what is heard, while it doesn't run
  int queued_ = 0;      // buffers that the queue has
  int generation_ = 1;  // counts what makes the queue start anew
  int holds_ = 0;
  int unknown_ = 0;     // how often its time wasn't known yet
  bool playing_ = false, running_ = false, filling_ = false;
  bool over_ = false, waiting_ = false;  // Pull()'s last word was 0, -1
  bool told_ = false;                    // Ending()
  float speed_ = 1, pitch_ = 1;
  bool stretch_ = false;
};

/// Nanoseconds of mach_absolute_time().
double HostNs(uint64_t host);
uint64_t HostTime(double ns);

}  // namespace andropkg_media
