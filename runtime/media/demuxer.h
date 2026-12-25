// andropkg: media files taken apart piece by piece, as MediaExtractor hands them out: where their bytes come from, and
// readers for
//   MP4, MOV, 3GP, whole or in fragments   demuxer_mp4.cc
//   Matroska and WebM                      demuxer_matroska.cc
//   Ogg, MP3, ADTS and AMR                 demuxer_streams.cc
// A film is never in memory as a whole: only its tables are, and the sample that is asked for.
#pragma once
#include <stdint.h>
#include <string.h>
#include <sys/types.h>

#include <algorithm>
#include <memory>
#include <string>
#include <vector>

namespace andropkg_media {

using Bytes = std::vector<uint8_t>;

class Source {
 public:
  virtual ~Source() = default;
  /// Reads up to `n` bytes from `at` on: fewer than `least` only at the end. -1: an error.
  virtual ssize_t ReadAt(int64_t at, void* to, size_t n, size_t least) = 0;
  virtual int64_t size() const = 0;              // -1: not known
  virtual bool local() const { return false; }   // a read costs next to nothing, wherever it is
  virtual bool failed() const { return false; }  // there is more, but it can't be read any more
};

/// A source read through a few blocks that stay in memory: headers come in small pieces, and tracks lie side by side.
/// A block from afar fills as it is needed (of a radio station's it holds half a minute).
class Reader {
 public:
  explicit Reader(std::unique_ptr<Source> source)
      : source_(std::move(source)), block_(source_->local() ? 32 * 1024 : 256 * 1024) {}

  int64_t size() const { return source_->size(); }
  int64_t end() const { return size() < 0 ? end_ : size(); }
  bool local() const { return source_->local(); }
  bool failed() const { return source_->failed(); }

  size_t Some(int64_t at, void* to, size_t n);
  bool Read(int64_t at, void* to, size_t n) { return Some(at, to, n) == n; }
  /// (Less than `n` bytes: the file ends there.)
  Bytes Get(int64_t at, size_t n);

 private:
  struct Block {
    int64_t index = -1;
    uint64_t used = 0;
    size_t have = 0;  // of `data`
    Bytes data;
  };
  std::unique_ptr<Source> source_;
  const size_t block_;
  Block blocks_[8];
  uint64_t clock_ = 0;
  int64_t place_ = 0;  // where the source has been read to
  int returns_ = 0;    // to a block that isn't full. Each may cost a connection: after a few, blocks are read whole
  int64_t end_ = INT64_MAX;  // where it turned out to end, if its size isn't known
};

inline uint32_t Be16(const uint8_t* p) { return uint32_t(p[0]) << 8 | p[1]; }
inline uint32_t Be24(const uint8_t* p) { return uint32_t(p[0]) << 16 | uint32_t(p[1]) << 8 | p[2]; }
inline uint32_t Be32(const uint8_t* p) { return Be16(p) << 16 | Be16(p + 2); }
inline uint64_t Be64(const uint8_t* p) { return uint64_t(Be32(p)) << 32 | Be32(p + 4); }
inline uint32_t Le16(const uint8_t* p) { return uint32_t(p[1]) << 8 | p[0]; }
inline uint32_t Le32(const uint8_t* p) { return Le16(p + 2) << 16 | Le16(p); }

/// What a MediaFormat says of a track (0, -1, empty: not known).
struct TrackFormat {
  std::string mime, language;
  int id = 0;
  int64_t duration_us = -1;
  size_t max_size = 0;     // of its samples
  std::vector<Bytes> csd;  // csd-0, csd-1, ...
  int bitrate = 0, max_bitrate = 0;
  int profile = 0, level = 0;  // MediaCodecInfo.CodecProfileLevel's
  // Sound.
  int rate = 0, channels = 0;
  int pcm_encoding = 0;         // (audio/raw) AudioFormat.ENCODING_PCM_*
  int bits = 0;                 // of a sample in the file
  int delay = -1, padding = -1;  // frames to leave out at the beginning and the end
  // Pictures.
  int width = 0, height = 0, display_width = 0, display_height = 0;
  int sar_width = 0, sar_height = 0;  // of its pixels
  int rotation = 0;  // clockwise, to show it
  float frame_rate = 0;
  int color_standard = 0, color_transfer = 0, color_range = 0;  // MediaFormat's
  Bytes hdr;                                                    // hdr-static-info
};

/// SEEK_TO_PREVIOUS_SYNC, _NEXT_SYNC, _CLOSEST_SYNC.
enum class SeekMode { kPrevious = 0, kNext = 1, kClosest = 2 };

class Demuxer {
 public:
  virtual ~Demuxer() = default;
  virtual const char* container() const = 0;  // its MIME type
  std::vector<TrackFormat> tracks;

  struct Sample {
    int64_t time_us = 0;
    bool sync = true;
  };
  /// The sample that a track is at; false behind its last one.
  virtual bool At(int track, Sample* s) = 0;
  /// Its bytes, as MediaCodec takes them. False: they can't be read (the file was cut off).
  /// (Vorbis' end with four more: with the first packet of an Ogg page how many samples of sound the page has; or -1.)
  virtual bool Read(int track, Bytes* data) = 0;
  virtual void Next(int track) = 0;
  virtual void Seek(int track, int64_t us, SeekMode mode) = 0;
};

std::unique_ptr<Demuxer> OpenMp4(std::shared_ptr<Reader> in);
std::unique_ptr<Demuxer> OpenMatroska(std::shared_ptr<Reader> in);
std::unique_ptr<Demuxer> OpenOgg(std::shared_ptr<Reader> in);
std::unique_ptr<Demuxer> OpenMp3(std::shared_ptr<Reader> in);
std::unique_ptr<Demuxer> OpenAdts(std::shared_ptr<Reader> in);
std::unique_ptr<Demuxer> OpenAmr(std::shared_ptr<Reader> in);
/// Whichever it is. Null: none of them, or nothing in it that is known.
std::unique_ptr<Demuxer> OpenDemuxer(std::shared_ptr<Reader> in);

// ---- What several containers have in common (demuxer.cc)

/// An "avcC" or "hvcC": sets the parameter sets, profile and level; returns how many bytes the lengths of NAL units have.
int ReadAvcConfig(const uint8_t* d, size_t n, TrackFormat* t);
int ReadHevcConfig(const uint8_t* d, size_t n, TrackFormat* t);
/// "av1C"; "vpcC" (its contents, behind version and flags).
void ReadAv1Config(const uint8_t* d, size_t n, TrackFormat* t);
void ReadVp9Config(const uint8_t* d, size_t n, TrackFormat* t);
/// NAL units with lengths before them -> with start codes. False: they don't fit.
bool ToStartCodes(int length_size, Bytes* sample);
/// An AudioSpecificConfig: rate, channels, profile.
void ReadAacConfig(const uint8_t* d, size_t n, TrackFormat* t);
/// ITU-T H.273's numbers -> MediaFormat's.
void SetColors(int primaries, int transfer, int matrix, int full_range /* -1: not said */, TrackFormat* t);
/// csd-1 and csd-2 of Opus: nanoseconds.
Bytes Nanoseconds(int64_t ns);
/// a * b / c, whatever is in between.
inline int64_t Scale(int64_t a, int64_t b, int64_t c) { return c ? int64_t(__int128(a) * b / c) : 0; }

}  // namespace andropkg_media
