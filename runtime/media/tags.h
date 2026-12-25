// andropkg: the title, artist, cover ... of Ogg (Vorbis, Opus) and FLAC files, which AVFoundation doesn't tell: they are
// "Vorbis comments", NAME=value.
#pragma once
#include <stdint.h>

#include <map>
#include <string>
#include <vector>

namespace andropkg_media {

struct Tags {
  std::map<std::string, std::string> values;  // names in capitals; of several with one name the first
  std::vector<uint8_t> picture;               // a JPEG or PNG
  const std::string* Find(const char* name) const {
    auto it = values.find(name);
    return it == values.end() ? nullptr : &it->second;
  }
};

/// The tags of an Ogg or FLAC file at [offset, offset + length) of `fd` (length < 0: to the end). False: it is another
/// kind of file.
bool ReadTags(int fd, int64_t offset, int64_t length, Tags* out);

}  // namespace andropkg_media
