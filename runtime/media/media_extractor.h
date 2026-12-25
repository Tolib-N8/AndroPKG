// andropkg: android.media.MediaExtractor's natives (media_extractor.cc), and what the player has in common with it: where
// media come from.
#pragma once
#include <jni.h>

#include <memory>
#include <string>

#include "demuxer.h"

namespace andropkg_media {
void RegisterExtractor(JNIEnv* env);

/// A part of a file. (`fd` is the source's then.)
std::unique_ptr<Source> OpenFileSource(int fd, int64_t offset, int64_t length);
/// An app's android.media.MediaDataSource. It and the next one are used on threads that the VM knows, and go on such.
std::unique_ptr<Source> OpenAppSource(JNIEnv* env, jobject source);
/// Through an android.media.MediaHTTPService. `headers`: lines. Null: it can't be reached (there may be an exception).
std::unique_ptr<Source> OpenNetworkSource(JNIEnv* env, jobject service, const std::string& url, const std::string& headers);

/// Whichever of the readers knows it. What isn't compressed for a codec here (WAV, FLAC, AIFF, CAF) comes decoded, as
/// audio/raw. Null: nothing that is known.
std::unique_ptr<Demuxer> OpenAny(std::shared_ptr<Reader> in);
/// The same, of a part of a file. (`fd` stays the caller's.)
std::unique_ptr<Demuxer> OpenAny(int fd, int64_t offset, int64_t length);
}  // namespace andropkg_media
