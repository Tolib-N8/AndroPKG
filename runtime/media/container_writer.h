// andropkg: files made of encoded packets, for MediaMuxer and MediaRecorder: MP4 / 3GP
// (H.264, H.265, AAC, Opus), Ogg (Opus) and ADTS (AAC).
#pragma once

#include <stdint.h>

#include <memory>
#include <string>
#include <vector>

#include "media_util.h"

namespace andropkg_media {

struct TrackInfo {
  std::string mime;
  int width = 0, height = 0;    // video
  int rate = 0, channels = 0;   // audio
  int packetFrames = 0;         // audio: PCM frames in a packet (0: the codec's usual)
  int delay = 0;                // audio: PCM frames of silence at the start (MediaFormat.KEY_ENCODER_DELAY)
  int bitrate = 0;
  std::vector<Bytes> csd;       // as MediaFormat's csd-0, csd-1, csd-2
};

class ContainerWriter {
 public:
  enum Kind { kMp4, k3gp, kOgg, kAdts };
  // Writes to `fd` (its own from now on) from the start.
  static std::unique_ptr<ContainerWriter> Create(Kind kind, int fd);
  virtual ~ContainerWriter();

  // The track's index; -1 if this kind of file cannot hold it.
  virtual int AddTrack(const TrackInfo& t) = 0;
  virtual void SetOrientation(int /*degrees*/) {}
  virtual void SetLocation(double /*latitude*/, double /*longitude*/) {}
  virtual bool Start() = 0;
  // The next packet of a track in decoding order; its presentation time.
  virtual bool Write(int track, const uint8_t* data, size_t size, int64_t ptsUs, bool key) = 0;
  // The time at which the track's last packet ends (otherwise it is as long as the one before).
  virtual void EndTrack(int /*track*/, int64_t /*ptsUs*/) {}
  virtual bool Finish() = 0;
  int64_t written() const { return written_; }

 protected:
  explicit ContainerWriter(int fd) : fd_(fd) {}
  bool Append(const void* data, size_t size);
  bool FlushBuffer();
  bool WriteAt(int64_t offset, const void* data, size_t size);
  void Truncate();  // to what was written
  int fd_;
  bool ok_ = true;

 private:
  Bytes buffer_;
  int64_t written_ = 0, flushed_ = 0;
};

}  // namespace andropkg_media
