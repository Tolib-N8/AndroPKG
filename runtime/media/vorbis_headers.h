// andropkg: Vorbis' headers and packets, for Tremolo (which wants them as Ogg's references).
#pragma once
#include <stdint.h>

#include <algorithm>
#include <vector>

extern "C" {
#include "ivorbiscodec.h"
#include "codec_internal.h"
}

namespace andropkg_media {

struct VorbisPacket {
  ogg_buffer buffer{};
  ogg_reference reference{};
  ogg_packet packet{};
  VorbisPacket(const uint8_t* data, size_t size) {
    buffer.data = const_cast<uint8_t*>(data);
    buffer.size = long(size);
    buffer.refcount = 1;
    reference.buffer = &buffer;
    reference.length = long(size);
    packet.packet = &reference;
    packet.bytes = long(size);
  }
};

class VorbisHeaders {
 public:
  VorbisHeaders() {
    vorbis_info_init(&info);
    vorbis_comment_init(&comments_);
  }
  ~VorbisHeaders() {
    vorbis_comment_clear(&comments_);
    vorbis_info_clear(&info);
  }
  VorbisHeaders(const VorbisHeaders&) = delete;
  VorbisHeaders& operator=(const VorbisHeaders&) = delete;

  /// The identification and setup headers: csd-0 and csd-1.
  bool Read(const std::vector<uint8_t>& id, const std::vector<uint8_t>& setup) {
    // (An empty comment header between them: Tremolo requires one.)
    static const uint8_t kComment[] = {3, 'v', 'o', 'r', 'b', 'i', 's', 0, 0, 0, 0, 0, 0, 0, 0, 1};
    return Header(id.data(), id.size(), true) && Header(kComment, sizeof kComment, false) &&
           Header(setup.data(), setup.size(), false);
  }
  /// How many samples a packet's block has (a quarter of it and of the one before make sound). 0: no sound in it.
  int BlockSize(const uint8_t* data, size_t size) {
    if (size == 0) return 0;
    VorbisPacket p(data, size);
    return int(std::max(0L, vorbis_packet_blocksize(&info, &p.packet)));
  }
  vorbis_info info{};

 private:
  bool Header(const uint8_t* data, size_t size, bool first) {
    VorbisPacket p(data, size);
    p.packet.b_o_s = first;
    return vorbis_dsp_headerin(&info, &comments_, &p.packet) == 0;
  }
  vorbis_comment comments_{};
};

}  // namespace andropkg_media
