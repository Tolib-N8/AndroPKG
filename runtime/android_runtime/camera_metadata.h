// andropkg: camera metadata: a map from tag to raw values, behind Java's CameraMetadataNative
// (camera_metadata.cc) and the NDK's ACameraMetadata (ndk_camera.cc).
#pragma once

#include <stdint.h>

#include <map>
#include <mutex>
#include <string>
#include <vector>

namespace andropkg_camera {

using Entries = std::map<uint32_t, std::vector<uint8_t>>;

struct Metadata {  // CameraMetadataNative.mMetadataPtr
  std::mutex lock;
  Entries entries;
};
Entries EntriesOf(Metadata* m);

constexpr int kTypeSize[] = {1, 4, 4, 8, 8, 8};  // byte, int32, float, int64, double, rational
int TypeOf(uint32_t tag);                         // -1: no such tag
// "android.control.aeMode"; false: no such key.
bool TagOf(const std::string& key, uint32_t* tag);

}  // namespace andropkg_camera
