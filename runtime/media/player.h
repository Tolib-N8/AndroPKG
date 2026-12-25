// andropkg: what plays for android.media.MediaPlayer (media_player.mm). There are three engines:
//   player_sound.mm  sound files: a decoder (decoder.h) into an AudioQueue (sound_out.h)
//   player_film.mm   films, and whatever an app hands out itself: our readers (demuxer.h) and decoders (codecs.h)
//   player_av.mm     streams, and what is left: AVPlayer
#pragma once
#include <stdint.h>

#include <memory>
#include <string>
#include <vector>

#include "media_input.h"
#include "sound_out.h"

namespace andropkg_media {

/// MEDIA_ERROR's second number, MEDIA_INFO's first (android.media.MediaPlayer).
enum { kErrorIo = -1004, kErrorMalformed = -1007, kErrorUnsupported = -1010 };
enum { kInfoStartedAsNext = 2, kInfoRendering = 3, kInfoBuffering = 701, kInfoBuffered = 702, kInfoNoSound = 804, kInfoNoPictures = 805 };

class Engine : public std::enable_shared_from_this<Engine> {
 public:
  /// What it tells, on any thread, but never from within a call to it.
  class Listener {
   public:
    virtual ~Listener() = default;
    virtual void Completed() = 0;       // the end (not if it loops)
    virtual void Failed(int extra) = 0;
    virtual void Info(int what, int extra) = 0;
    virtual void Resized(int width, int height) = 0;
    virtual void Buffered(int percent) = 0;
    virtual void Seeked() = 0;          // one for each Seek()
    /// The end of its sound is heard at `host` (mach_absolute_time()): another's may follow right then.
    virtual void Ending(uint64_t host) = 0;
  };
  struct Track {  // MediaPlayer.TrackInfo
    enum Type { kUnknown = 0, kVideo = 1, kAudio = 2, kTimedText = 3, kSubtitle = 4 } type = kUnknown;
    std::string mime, language;
  };

  virtual ~Engine() = default;
  /// Opens what it plays, waiting for it. 0, or one of the errors.
  virtual int Prepare() = 0;
  /// It has stopped for good, and the listener hears no more, once this returns; Prepare() doesn't wait any longer.
  /// (To be called before it goes, but not by the listener.)
  virtual void Close() = 0;

  virtual void Start() = 0;
  /// The first sound is heard at `host`. False: it can't, and doesn't play.
  virtual bool StartAt(uint64_t /*host*/) { return false; }
  virtual void Pause() = 0;
  /// To `ms`, or a key frame near it (SeekMode; 3: exactly). Plays on if it did.
  virtual void Seek(int64_t ms, int mode) = 0;
  virtual int64_t PositionMs() = 0;
  /// iOS doesn't let it sound: it stands still.
  virtual void Hold(bool on) = 0;
  virtual void SetVolume(float v) = 0;
  virtual void SetSpeed(float speed, float pitch) = 0;
  virtual void SetLooping(bool on) = 0;
  /// android.view.Surface.mNativeObject; 0: none.
  virtual void SetSurface(int64_t /*surface*/) {}
  /// There are other audio effects now.
  virtual void EffectsChanged() {}
  virtual std::vector<Track> Tracks() { return {}; }
  /// -1: none of that type.
  virtual int Selected(int /*type*/) { return -1; }
  virtual bool Select(int /*track*/, bool /*on*/) { return false; }

  int64_t duration_ms = -1;
  int width = 0, height = 0;  // as they are to be shown
};

using ListenerRef = std::weak_ptr<Engine::Listener>;

/// Of a file. `alone`: AVPlayer couldn't play it (it does more with more than two channels).
std::shared_ptr<Engine> MakeSoundEngine(ListenerRef listener, Effects effects, InputRef in, bool alone);
std::shared_ptr<Engine> MakeFilmEngine(ListenerRef listener, Effects effects, InputRef in);
std::shared_ptr<Engine> MakeAvEngine(ListenerRef listener, Effects effects, InputRef in);

}  // namespace andropkg_media
