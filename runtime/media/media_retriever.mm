// andropkg: android.media.MediaMetadataRetriever.
//   what is in a file   our readers of it (demuxer.h), as MediaExtractor has it
//   tags                Ogg's and FLAC's tags.cc; the others' AVFoundation
//   frames              AVFoundation; where it can't read the file (Matroska, an app's MediaDataSource) MediaCodec's decoder
//   images              HEIF and AVIF, as iPhones take them: ImageIO. (ExifInterface asks here where their Exif data are.)
#import <AVFoundation/AVFoundation.h>
#import <ImageIO/ImageIO.h>
#import <VideoToolbox/VideoToolbox.h>
#include <jni.h>
#include <math.h>

#include <algorithm>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "attached_env.h"
#include "codecs.h"
#include "jni_defaults.h"
#include "media_extractor.h"
#include "media_input.h"
#include "media_util.h"
#include "tags.h"

namespace andropkg_media {
namespace {

enum Key {  // METADATA_KEY_*
  kTrackNumber, kAlbum, kArtist, kAuthor, kComposer, kDate, kGenre, kTitle, kYear, kDuration, kTracks, kWriter, kMime,
  kAlbumArtist, kDisc, kCompilation, kHasAudio, kHasVideo, kWidth, kHeight, kBitrate, kTextLanguages, kDrm, kLocation,
  kRotation, kCaptureRate, kHasImage, kImages, kPrimary, kImageWidth, kImageHeight, kImageRotation, kFrames, kExifAt,
  kExifSize, kStandard, kTransfer, kRange, kRate, kBits, kVideoMime, kXmpAt, kXmpSize,
};
constexpr int kClosest = 3;  // OPTION_CLOSEST; those before it are SeekMode's

/// A picture, and how it is to be shown.
struct Picture {
  CGImageRef image = nullptr;
  int width = 0, height = 0;  // before it is turned
  int rotation = 0;           // clockwise

  Picture() = default;
  Picture(CGImageRef i, int w, int h, int r) : image(i), width(w), height(h), rotation(r) {}
  Picture(Picture&& p) noexcept : image(std::exchange(p.image, nullptr)), width(p.width), height(p.height), rotation(p.rotation) {}
  Picture& operator=(Picture&&) = delete;
  ~Picture() { CGImageRelease(image); }
};

// ---- tags

AVMetadataItem* Find(NSArray<AVMetadataItem*>* items, NSArray<NSString*>* identifiers) {
  for (NSString* ident in identifiers) {
    NSArray* hits = [AVMetadataItem metadataItemsFromArray:items filteredByIdentifier:ident];
    if (hits.count) return hits.firstObject;
  }
  return nil;
}

NSString* StringOf(AVMetadataItem* item) {
  if (!item) return nil;
  if (item.stringValue.length) return item.stringValue;
  if (item.numberValue) return item.numberValue.stringValue;
  if (item.dateValue) {
    NSDateComponents* c = [[NSCalendar currentCalendar] components:NSCalendarUnitYear fromDate:item.dateValue];
    return [NSString stringWithFormat:@"%ld", (long)c.year];
  }
  return nil;
}

/// iTunes trkn/disk atoms: [0 0 | n (BE16) | total (BE16) | ...] -> "n/total".
NSString* PairOf(AVMetadataItem* item) {
  if (!item) return nil;
  NSData* d = item.dataValue;
  if (d.length >= 6 && !item.stringValue.length) {
    const uint8_t* b = static_cast<const uint8_t*>(d.bytes);
    int n = b[2] << 8 | b[3], total = b[4] << 8 | b[5];
    return total ? [NSString stringWithFormat:@"%d/%d", n, total] : [NSString stringWithFormat:@"%d", n];
  }
  return StringOf(item);
}

/// When it was recorded.
NSString* DateOf(AVMetadataItem* item) {
  if (!item.dateValue) return nil;
  NSDateFormatter* f = [[NSDateFormatter alloc] init];
  f.locale = [NSLocale localeWithLocaleIdentifier:@"en_US_POSIX"];
  f.timeZone = [NSTimeZone timeZoneWithAbbreviation:@"UTC"];
  f.dateFormat = @"yyyyMMdd'T'HHmmss'.000Z'";
  return [f stringFromDate:item.dateValue];
}

/// As ISO 6709: "+41.3111+069.2797/"
NSString* LocationOf(NSArray<AVMetadataItem*>* all) {
  NSString* v = StringOf(Find(all, @[ AVMetadataIdentifierQuickTimeUserDataLocationISO6709, AVMetadataIdentifierQuickTimeMetadataLocationISO6709,
                                      AVMetadataCommonIdentifierLocation, AVMetadataIdentifier3GPUserDataLocation ]));
  if (v) return v;
  // Android's own way, "\xa9xyz" in an MP4: a length, a language, the text.
  NSData* d = Find(all, @[ @"uiso/%A9xyz" ]).dataValue;
  return d.length > 4 ? [[NSString alloc] initWithData:[d subdataWithRange:NSMakeRange(4, d.length - 4)] encoding:NSUTF8StringEncoding] : nil;
}

NSString* TagOf(AVURLAsset* asset, int key, bool video) {
  NSArray<AVMetadataItem*>* all = [asset.commonMetadata arrayByAddingObjectsFromArray:asset.metadata];
  switch (key) {
    case kTitle: return StringOf(Find(all, @[ AVMetadataCommonIdentifierTitle, AVMetadataIdentifierID3MetadataTitleDescription ]));
    case kArtist: return StringOf(Find(all, @[ AVMetadataCommonIdentifierArtist, AVMetadataIdentifierID3MetadataLeadPerformer ]));
    case kAlbum: return StringOf(Find(all, @[ AVMetadataCommonIdentifierAlbumName, AVMetadataIdentifierID3MetadataAlbumTitle ]));
    case kAlbumArtist: return StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataAlbumArtist, AVMetadataIdentifierID3MetadataBand ]));
    case kAuthor: return StringOf(Find(all, @[ AVMetadataCommonIdentifierAuthor ]));
    case kComposer: return StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataComposer, AVMetadataIdentifierID3MetadataComposer ]));
    case kGenre:
      return StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataUserGenre, AVMetadataIdentifierID3MetadataContentType,
                                   AVMetadataIdentifierQuickTimeMetadataGenre ]));
    case kDate:
      if (video) return DateOf(asset.creationDate);
      [[fallthrough]];
    case kYear: {
      NSString* v = StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataReleaseDate, AVMetadataIdentifierID3MetadataYear,
                                          AVMetadataIdentifierID3MetadataRecordingTime, AVMetadataCommonIdentifierCreationDate ]));
      return key == kYear && v.length > 4 ? [v substringToIndex:4] : v;
    }
    case kTrackNumber: return PairOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataTrackNumber, AVMetadataIdentifierID3MetadataTrackNumber ]));
    case kDisc: return PairOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataDiscNumber, AVMetadataIdentifierID3MetadataPartOfASet ]));
    case kCompilation: return StringOf(Find(all, @[ AVMetadataIdentifieriTunesMetadataDiscCompilation ]));
    case kWriter: return StringOf(Find(all, @[ AVMetadataIdentifierID3MetadataLyricist ]));
    case kLocation: return LocationOf(all);
    case kCaptureRate: {  // (of slow motion)
      NSNumber* fps = Find(all, @[ @"mdta/com.android.capture.fps" ]).numberValue;
      return fps ? [NSString stringWithFormat:@"%f", fps.floatValue] : nil;
    }
  }
  return nil;
}

/// The same, of Vorbis comments: NAME=value (as Android's extractors take them).
std::string TagOf(const Tags& tags, int key) {
  static const std::map<int, std::vector<const char*>> kNames = {
      {kTrackNumber, {"TRACKNUMBER"}}, {kAlbum, {"ALBUM"}}, {kArtist, {"ARTIST"}}, {kAuthor, {"AUTHOR"}}, {kComposer, {"COMPOSER"}},
      {kDate, {"DATE"}}, {kGenre, {"GENRE"}}, {kTitle, {"TITLE"}}, {kYear, {"YEAR", "DATE"}}, {kWriter, {"LYRICIST"}},
      {kAlbumArtist, {"ALBUMARTIST", "ALBUM ARTIST"}}, {kDisc, {"DISCNUMBER"}}, {kCompilation, {"COMPILATION"}}};
  const auto names = kNames.find(key);
  if (names == kNames.end()) return "";
  for (const char* name : names->second) {
    const std::string* v = tags.Find(name);
    if (!v) continue;
    return [[NSString alloc] initWithBytes:v->data() length:v->size() encoding:NSUTF8StringEncoding] ? key == kYear ? v->substr(0, 4) : *v : "";
  }
  return "";
}

// ---- a HEIF file's boxes

/// Calls `f(type, contents, size)` for each of the boxes at `d`.
template <class F>
void Boxes(const uint8_t* d, size_t n, F f) {
  while (n >= 8) {
    size_t size = Be32(d), head = 8;
    if (size == 1 && n >= 16) size = size_t(std::min<uint64_t>(Be64(d + 8), n)), head = 16;
    if (size == 0) size = n;
    if (size < head || size > n) return;
    f(d + 4, d + head, size - head);
    d += size;
    n -= size;
  }
}

/// Where the Exif and XMP data of a HEIF file are: items of its "meta" box. (As Android gives it: from "Exif\0\0" on.)
struct HeifItems {
  int64_t exif = 0, exif_size = 0, xmp = 0, xmp_size = 0;

  explicit HeifItems(Reader* in) {
    uint8_t h[16];
    for (int64_t at = 0; in->Read(at, h, 8);) {
      int64_t size = Be32(h), head = 8;
      if (size == 1 && in->Read(at + 8, h + 8, 8)) size = int64_t(Be64(h + 8)), head = 16;
      if (size < head) return;
      if (memcmp(h + 4, "meta", 4) == 0) {
        const Bytes meta = in->Get(at + head + 4, size_t(std::min<int64_t>(size - head, 1 << 20)));
        Boxes(meta.data(), meta.size(), [&](const uint8_t* type, const uint8_t* d, size_t n) {
          if (!memcmp(type, "iinf", 4)) Infos(d, n);
        });
        Boxes(meta.data(), meta.size(), [&](const uint8_t* type, const uint8_t* d, size_t n) {
          if (!memcmp(type, "iloc", 4)) Places(d, n);
        });
        break;
      }
      at += size;
    }
    uint8_t skip[4];  // four bytes say how far behind them the TIFF header is, before which there is "Exif\0\0"
    const int64_t before = exif_size > 4 && in->Read(exif, skip, 4) ? int64_t(Be32(skip)) - 2 : 0;
    if (before < 4 || before + 6 > exif_size) exif_size = 0;
    exif += before;
    exif_size = std::max<int64_t>(0, exif_size - before);
  }

 private:
  void Infos(const uint8_t* d, size_t n) {
    const size_t head = n > 0 && d[0] ? 8 : 6;
    if (n < head) return;
    Boxes(d + head, n - head, [&](const uint8_t* type, const uint8_t* e, size_t m) {
      if (memcmp(type, "infe", 4) || m < 14 || e[0] < 2) return;
      const size_t wide = e[0] > 2 ? 2 : 0;  // (the number has four bytes)
      const uint32_t id = wide ? Be32(e + 4) : Be16(e + 4);
      const uint8_t* kind = e + 8 + wide;
      if (!memcmp(kind, "Exif", 4)) exif_id_ = id;
      const std::string rest(reinterpret_cast<const char*>(kind + 4), size_t(e + m - kind) - 4);  // a name, the MIME type
      if (!memcmp(kind, "mime", 4) && rest.find(std::string("\0application/rdf+xml", 20)) != std::string::npos) xmp_id_ = id;
    });
  }
  void Places(const uint8_t* d, size_t n) {
    const uint8_t* const end = d + n;
    const auto take = [&](size_t bytes) {
      uint64_t v = 0;
      if (size_t(end - d) < bytes) return d = end, v;
      while (bytes--) v = v << 8 | *d++;
      return v;
    };
    const int version = int(take(1));
    take(3);
    const uint32_t sizes = uint32_t(take(2));
    const size_t offset = sizes >> 12, length = sizes >> 8 & 15, base = sizes >> 4 & 15, index = version ? sizes & 15 : 0;
    for (uint64_t count = take(version < 2 ? 2 : 4); count > 0 && d < end; count--) {
      const uint32_t id = uint32_t(take(version < 2 ? 2 : 4));
      const uint64_t method = version ? take(2) & 15 : 0;  // 0: of the file
      take(2);
      const uint64_t from = take(base);
      for (uint64_t parts = take(2), i = 0; i < parts && d < end; i++) {
        take(index);
        const int64_t at = int64_t(from + take(offset)), size = int64_t(take(length));
        if (i || method) continue;
        if (id == exif_id_) exif = at, exif_size = size;
        if (id == xmp_id_) xmp = at, xmp_size = size;
      }
    }
  }
  uint32_t exif_id_ = 0, xmp_id_ = 0;
};

// ---- what a data source holds

class Contents {
 public:
  explicit Contents(InputRef in) : in_(std::move(in)) {}
  ~Contents() {
    if (images_) CFRelease(images_);
  }

  /// False: nothing that is known.
  bool Open(JNIEnv* env) {
    const bool file = in_->kind == Input::kFile;
    if (!file || Image()) {
      auto source = in_->Open(env);
      if (!source) return false;
      reader_ = std::make_shared<Reader>(std::move(source));
      uint8_t head[64];
      if (in_->mime.empty()) in_->mime = MimeOf(head, reader_->Some(0, head, sizeof head));
    }
    if (Image()) return OpenImages(env);
    if (file) ReadTags(in_->fd, in_->offset, in_->length, &tags_);
    demuxer_ = file ? OpenAny(in_->fd, in_->offset, in_->length) : OpenAny(reader_);
    if (demuxer_ && !demuxer_->tracks.empty()) Facts(file ? in_->length : reader_->size());
    else if (Asset()) AssetFacts();
    else return false;
    return true;
  }

  /// Empty: there is no answer.
  const std::string& Get(int key) {
    const auto known = values_.find(key);
    if (known != values_.end()) return known->second;
    std::string& v = values_[key];
    if (key == kFrames) {
      if (!Times().empty()) v = std::to_string(Times().size());
    } else if (!images_) {
      v = TagOf(tags_, key);
      if (v.empty()) v = TagOf(Asset(), key, video_ >= 0 || values_.count(kHasVideo)).UTF8String ?: "";
    }
    return v;
  }

  Bytes Cover() {
    if (!tags_.picture.empty()) return tags_.picture;
    AVURLAsset* a = images_ ? nil : Asset();
    NSArray<AVMetadataItem*>* all = a ? [a.commonMetadata arrayByAddingObjectsFromArray:a.metadata] : @[];
    NSData* d = Find(all, @[ AVMetadataCommonIdentifierArtwork, AVMetadataIdentifierID3MetadataAttachedPicture,
                             AVMetadataIdentifieriTunesMetadataCoverArt ]).dataValue;
    const uint8_t* b = static_cast<const uint8_t*>(d.bytes);
    return Bytes(b, b + d.length);
  }

  /// `us` < 0: any that shows something.
  Picture Frame(int64_t us, int option) {
    if (video_ < 0) return AssetFrame(std::max<int64_t>(0, us), option == kClosest);
    if (us < 0) us = Telling();
    int64_t at = -1;
    Demuxer::Sample s;
    if (option == kClosest) {
      at = Nearest(us);
    } else {
      demuxer_->Seek(video_, us, SeekMode(option));
      if (demuxer_->At(video_, &s)) at = s.time_us;
    }
    return at < 0 ? Picture() : FrameOf(at);
  }

  /// When each of the frames is shown. (Android doesn't count those of all files either.)
  const std::vector<int64_t>& Times() {
    if (!times_.empty() || video_ < 0 || foreign_ || in_->kind == Input::kNetwork) return times_;
    demuxer_->Seek(video_, INT64_MIN / 4, SeekMode::kPrevious);
    for (Demuxer::Sample s; demuxer_->At(video_, &s); demuxer_->Next(video_)) times_.push_back(s.time_us);
    std::sort(times_.begin(), times_.end());
    return times_;
  }

  /// One that is shown at that time.
  Picture FrameOf(int64_t at) {
    const bool known = VideoDecoder::Knows(demuxer_->tracks[size_t(video_)].mime);
    // (Of a file AVFoundation gives it: it makes good colors of HDR.)
    if (in_->kind == Input::kFile || !known) {
      Picture p = AssetFrame(at + 1, true);
      if (p.image) return p;
    }
    return known ? Decoded(at) : Picture();
  }

  /// `index` < 0: the main one. `longest`: a side; 0: as it is.
  Picture ImageAt(int index, int longest) {
    if (!images_) return {};
    const size_t i = index < 0 ? CGImageSourceGetPrimaryImageIndex(images_) : size_t(index);
    if (i >= CGImageSourceGetCount(images_)) return {};
    if (longest > 0) {
      NSDictionary* options = @{
        (id)kCGImageSourceCreateThumbnailFromImageAlways : @YES,
        (id)kCGImageSourceCreateThumbnailWithTransform : @YES,
        (id)kCGImageSourceThumbnailMaxPixelSize : @(longest),
      };
      CGImageRef small = CGImageSourceCreateThumbnailAtIndex(images_, i, (__bridge CFDictionaryRef)options);
      return small ? Picture(small, int(CGImageGetWidth(small)), int(CGImageGetHeight(small)), 0) : Picture();
    }
    CGImageRef image = CGImageSourceCreateImageAtIndex(images_, i, nullptr);
    return image ? Picture(image, int(CGImageGetWidth(image)), int(CGImageGetHeight(image)), Turned(i)) : Picture();
  }

 private:
  static constexpr int64_t kMost = 64 << 20;  // of what an app hands out, AVFoundation gets a copy up to this size

  bool Image() const { return in_->mime.compare(0, 6, "image/") == 0; }
  void Set(int key, std::string v) { values_[key] = std::move(v); }
  void Set(int key, int64_t v) { values_[key] = std::to_string(v); }

  void Facts(int64_t size) {
    const TrackFormat *sound = nullptr, *video = nullptr;
    int64_t longest = 0;
    std::string texts;
    for (const TrackFormat& t : demuxer_->tracks) {
      longest = std::max(longest, t.duration_us);  // (as MediaExtractor's, with the silence that encoders put around a sound)
      if (!sound && t.mime.compare(0, 6, "audio/") == 0) sound = &t;
      if (!video && t.mime.compare(0, 6, "video/") == 0) video = &t;
      if (t.mime == "text/3gpp-tt") texts += (texts.empty() ? "" : ":") + t.language;
    }
    const std::string mime = demuxer_->container();
    foreign_ = mime == "video/x-matroska" || mime == "video/webm" || mime == "audio/webm" || mime == "audio/ogg";
    if (longest == 0 && Asset() && CMTIME_IS_NUMERIC(asset_.duration)) longest = int64_t(CMTimeGetSeconds(asset_.duration) * 1000000);
    const bool alone = demuxer_->tracks.size() == 1;
    Set(kTracks, int64_t(demuxer_->tracks.size()));
    Set(kMime, alone && sound && mime == "video/x-matroska" ? "audio/x-matroska" : mime);
    Set(kDuration, (longest + 500) / 1000);
    if (!texts.empty()) Set(kTextLanguages, texts);
    if (sound) {
      Set(kHasAudio, "yes");
      Set(kRate, sound->rate);
      if (sound->bits) Set(kBits, sound->bits);
    }
    if (video) {
      video_ = int(video - demuxer_->tracks.data());
      Set(kHasVideo, "yes");
      Set(kVideoMime, video->mime);
      Set(kWidth, video->width);
      Set(kHeight, video->height);
      Set(kRotation, video->rotation);
      if (video->color_standard) Set(kStandard, video->color_standard);
      if (video->color_transfer) Set(kTransfer, video->color_transfer);
      if (video->color_range) Set(kRange, video->color_range);
    }
    if (alone && sound && sound->bitrate > 0) Set(kBitrate, sound->bitrate);
    else if (size > 0 && longest > 0) Set(kBitrate, Scale(size, 8000000, longest));
  }

  /// Of what only AVFoundation knows.
  void AssetFacts() {
    AVAssetTrack* sound = [asset_ tracksWithMediaType:AVMediaTypeAudio].firstObject;
    AVAssetTrack* video = [asset_ tracksWithMediaType:AVMediaTypeVideo].firstObject;
    Set(kTracks, int64_t(asset_.tracks.count));
    if (!in_->mime.empty()) Set(kMime, in_->mime);
    if (CMTIME_IS_NUMERIC(asset_.duration)) Set(kDuration, int64_t(CMTimeGetSeconds(asset_.duration) * 1000));
    if (sound) {
      Set(kHasAudio, "yes");
      CMFormatDescriptionRef f = (__bridge CMFormatDescriptionRef)sound.formatDescriptions.firstObject;
      const AudioStreamBasicDescription* d = f ? CMAudioFormatDescriptionGetStreamBasicDescription(f) : nullptr;
      if (d) Set(kRate, int64_t(d->mSampleRate));
    }
    if (video) {
      const CGAffineTransform t = video.preferredTransform;
      Set(kHasVideo, "yes");
      Set(kWidth, int64_t(video.naturalSize.width));
      Set(kHeight, int64_t(video.naturalSize.height));
      Set(kRotation, (lround(atan2(t.b, t.a) * 180 / M_PI) + 360) % 360);
    }
    float bits = 0;
    for (AVAssetTrack* t in asset_.tracks) bits += t.estimatedDataRate;
    if (bits > 0) Set(kBitrate, int64_t(bits));
  }

  AVURLAsset* Asset() {
    if (std::exchange(asked_, true) || foreign_) return asset_;
    if (in_->kind == Input::kApp) copy_ = Input::Copy(AttachedEnv(in_->vm).get(), reader_.get(), kMost);
    AVURLAsset* a = AndropkgAssetOf(copy_ ? copy_.get() : in_.get());
    if (!a) return nil;
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    [a loadValuesAsynchronouslyForKeys:@[ @"metadata", @"commonMetadata", @"duration", @"tracks" ]
                     completionHandler:^{ dispatch_semaphore_signal(done); }];
    dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC));
    if ([a statusOfValueForKey:@"tracks" error:nil] == AVKeyValueStatusLoaded && a.tracks.count) asset_ = a;
    return asset_;
  }

  // ---- frames

  /// Of the first key frames the one that takes the most bytes, as Android chooses it: not the black one of a beginning.
  int64_t Telling() {
    if (in_->kind == Input::kNetwork) return 0;
    int64_t best = 0;
    size_t most = 0;
    Bytes data;
    Demuxer::Sample s;
    demuxer_->Seek(video_, 0, SeekMode::kNext);
    for (int i = 0; i < 20 && demuxer_->At(video_, &s) && demuxer_->Read(video_, &data); i++) {
      if (data.size() > most) most = data.size(), best = s.time_us;
      demuxer_->Seek(video_, s.time_us + 1, SeekMode::kNext);
    }
    return best;
  }

  /// When the frame is shown that comes closest to that time.
  int64_t Nearest(int64_t us) {
    int64_t best = -1;
    Demuxer::Sample s;
    demuxer_->Seek(video_, us, SeekMode::kPrevious);
    // (They lie in the order they are decoded in: earlier ones may follow.)
    for (int behind = 0; behind < 32 && demuxer_->At(video_, &s); demuxer_->Next(video_)) {
      if (best < 0 || llabs(s.time_us - us) < llabs(best - us)) best = s.time_us;
      behind = s.time_us > us ? behind + 1 : 0;
    }
    return best;
  }

  /// The one that is shown then (`exact`), or a key frame about there.
  Picture AssetFrame(int64_t us, bool exact) {
    if (![Asset() tracksWithMediaType:AVMediaTypeVideo].count) return {};
    CMTime t = CMTimeMake(us, 1000000);
    if (CMTIME_IS_NUMERIC(asset_.duration)) t = CMTimeMinimum(t, CMTimeSubtract(asset_.duration, CMTimeMake(1, 1000)));
    AVAssetImageGenerator* g = [AVAssetImageGenerator assetImageGeneratorWithAsset:asset_];
    g.appliesPreferredTrackTransform = YES;
    g.requestedTimeToleranceBefore = g.requestedTimeToleranceAfter = exact ? kCMTimeZero : kCMTimePositiveInfinity;
    NSError* error = nil;
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    CGImageRef image = [g copyCGImageAtTime:t actualTime:nullptr error:&error];
#pragma clang diagnostic pop
    if (!image) fprintf(stderr, "andropkg-media W no video frame: %s\n", error.localizedDescription.UTF8String ?: "?");
    return image ? Picture(image, int(CGImageGetWidth(image)), int(CGImageGetHeight(image)), 0) : Picture();
  }

  Picture Decoded(int64_t at) {
    const TrackFormat& t = demuxer_->tracks[size_t(video_)];
    VideoDecoder decoder(t.mime);
    if (!decoder.Init(FormatOf(t))) return {};
    demuxer_->Seek(video_, at, SeekMode::kPrevious);
    Bytes data;
    CVPixelBufferRef frame = nullptr;
    while (!frame && !decoder.Drained()) {
      Demuxer::Sample s;
      if (demuxer_->At(video_, &s) && demuxer_->Read(video_, &data)) {
        decoder.Decode(data.data(), data.size(), s.time_us);
        demuxer_->Next(video_);
        if (s.sync && s.time_us == at) decoder.Drain();  // (it needs no other)
      } else {
        decoder.Drain();
      }
      CVPixelBufferRef next;
      for (int64_t us; !frame && decoder.Take(&next, &us);) {
        if (us >= at) frame = next;
        else CVPixelBufferRelease(next);
      }
    }
    CGImageRef image = nullptr;
    if (frame) VTCreateCGImageFromCVPixelBuffer(frame, nullptr, &image);
    CVPixelBufferRelease(frame);
    if (!image) return {};
    auto [w, h] = ShownSize(t, int(CGImageGetWidth(image)), int(CGImageGetHeight(image)));
    if (t.rotation % 180) std::swap(w, h);
    return Picture(image, w, h, t.rotation);
  }

  // ---- images

  bool OpenImages(JNIEnv* env) {
    if (in_->kind != Input::kFile) copy_ = Input::Copy(env, reader_.get(), kMost);
    Input* in = copy_ ? copy_.get() : in_.get();
    NSURL* url = in->kind == Input::kFile ? [NSURL URLWithString:@(in->Url().c_str())] : nil;
    images_ = url ? CGImageSourceCreateWithURL((__bridge CFURLRef)url, nullptr) : nullptr;
    const size_t n = images_ ? CGImageSourceGetCount(images_) : 0;
    if (n == 0) return false;
    const size_t first = CGImageSourceGetPrimaryImageIndex(images_);
    NSDictionary* p = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(images_, first, nullptr));
    Set(kMime, in_->mime);
    Set(kTracks, int64_t(n));
    Set(kHasImage, "yes");
    Set(kImages, int64_t(n));
    Set(kPrimary, int64_t(first));
    Set(kImageWidth, [p[(id)kCGImagePropertyPixelWidth] intValue]);
    Set(kImageHeight, [p[(id)kCGImagePropertyPixelHeight] intValue]);
    Set(kImageRotation, Turned(first));
    const HeifItems items(reader_.get());
    if (items.exif_size > 6) Set(kExifAt, items.exif), Set(kExifSize, items.exif_size);
    if (items.xmp_size > 0) Set(kXmpAt, items.xmp), Set(kXmpSize, items.xmp_size);
    return true;
  }
  int Turned(size_t image) const {
    NSDictionary* p = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(images_, image, nullptr));
    switch ([p[(id)kCGImagePropertyOrientation] intValue]) {
      case kCGImagePropertyOrientationDown: return 180;
      case kCGImagePropertyOrientationRight: return 90;
      case kCGImagePropertyOrientationLeft: return 270;
    }
    return 0;
  }

  const InputRef in_;
  std::shared_ptr<Reader> reader_;  // of what isn't a file
  InputRef copy_;                   // for those who need one
  std::unique_ptr<Demuxer> demuxer_;
  int video_ = -1;        // its track of pictures
  bool foreign_ = false;  // AVFoundation can't read it
  bool asked_ = false;
  AVURLAsset* asset_ = nil;
  CGImageSourceRef images_ = nullptr;
  Tags tags_;
  std::map<int, std::string> values_;
  std::vector<int64_t> times_;
};

// ---- android.media.MediaMetadataRetriever

struct Retriever {
  std::mutex lock;
  std::unique_ptr<Contents> contents;
};
using RetrieverRef = std::shared_ptr<Retriever>;
std::mutex gContexts;

jfieldID ContextField(JNIEnv* env) {
  static const jfieldID field = [env] {  // (the class is initialized by now: there is an instance)
    jclass c = env->FindClass("android/media/MediaMetadataRetriever");
    const jfieldID f = env->GetFieldID(c, "mNativeContext", "J");
    env->DeleteLocalRef(c);
    return f;
  }();
  return field;
}

/// Null, with an exception, after release().
RetrieverRef Get(JNIEnv* env, jobject thiz) {
  const jfieldID field = ContextField(env);
  {
    std::lock_guard<std::mutex> g(gContexts);
    if (auto* r = reinterpret_cast<RetrieverRef*>(env->GetLongField(thiz, field))) return *r;
  }
  Throw(env, "java/lang/IllegalStateException", "No retriever available");
  return nullptr;
}

void mr_setup(JNIEnv* env, jobject thiz) {
  env->SetLongField(thiz, ContextField(env), reinterpret_cast<jlong>(new RetrieverRef(std::make_shared<Retriever>())));
}

void mr_release(JNIEnv* env, jobject thiz) {
  const jfieldID field = ContextField(env);
  std::unique_ptr<RetrieverRef> r;
  std::lock_guard<std::mutex> g(gContexts);
  r.reset(reinterpret_cast<RetrieverRef*>(env->GetLongField(thiz, field)));
  env->SetLongField(thiz, field, 0);
}

void Use(JNIEnv* env, Retriever& r, InputRef in) {
  std::lock_guard<std::mutex> l(r.lock);
  r.contents = nullptr;
  auto contents = in ? std::make_unique<Contents>(std::move(in)) : nullptr;
  if (contents && contents->Open(env)) {
    r.contents = std::move(contents);
    return;
  }
  env->ExceptionClear();  // (of the network)
  Throw(env, "java/lang/RuntimeException", "setDataSource failed: status = 0x80000000");
}

void mr_setDataSourceFd(JNIEnv* env, jobject thiz, jobject fd, jlong offset, jlong length) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return;
  if (!fd || offset < 0 || length < 0) return Throw(env, "java/lang/IllegalArgumentException", "bad file descriptor, offset or length");
  Use(env, *r, InputFile(env, fd, offset, length));
}
void mr_setDataSourceUrl(JNIEnv* env, jobject thiz, jobject service, jstring url, jobjectArray names, jobjectArray values) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return;
  if (!url) return Throw(env, "java/lang/IllegalArgumentException", "Null pointer");
  Use(env, *r, InputUrl(env, service, Str(env, url), names, values));
}
void mr_setDataSourceApp(JNIEnv* env, jobject thiz, jobject source) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return;
  if (!source) return Throw(env, "java/lang/IllegalArgumentException", "null dataSource");
  Use(env, *r, InputApp(env, source));
}

jstring mr_extract(JNIEnv* env, jobject thiz, jint key) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return nullptr;
  std::lock_guard<std::mutex> l(r->lock);
  if (!r->contents || r->contents->Get(key).empty()) return nullptr;
  return env->NewStringUTF(r->contents->Get(key).c_str());
}

jbyteArray mr_picture(JNIEnv* env, jobject thiz, jint) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return nullptr;
  std::lock_guard<std::mutex> l(r->lock);
  const Bytes cover = r->contents ? r->contents->Cover() : Bytes();
  if (cover.empty()) return nullptr;
  jbyteArray out = env->NewByteArray(jsize(cover.size()));
  if (out) env->SetByteArrayRegion(out, 0, jsize(cover.size()), reinterpret_cast<const jbyte*>(cover.data()));
  return out;
}

/// An ARGB_8888 Bitmap, as large as fits into the box (0: as it is). Null: there is no picture.
jobject ToBitmap(JNIEnv* env, const Picture& p, int box_width, int box_height, jobject params) {
  if (!p.image || p.width <= 0 || p.height <= 0) return nullptr;
  const bool lies = p.rotation % 180 != 0;
  int w = lies ? p.height : p.width, h = lies ? p.width : p.height;
  if (box_width > 0 && box_height > 0) {
    const float factor = std::min(float(box_width) / float(w), float(box_height) / float(h));
    w = std::max(1, int(lroundf(float(w) * factor)));
    h = std::max(1, int(lroundf(float(h) * factor)));
  }
  Bytes rgba(size_t(w) * size_t(h) * 4);
  CGColorSpaceRef srgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGContextRef c = CGBitmapContextCreate(rgba.data(), size_t(w), size_t(h), 8, size_t(w) * 4, srgb,
                                         uint32_t(kCGImageAlphaPremultipliedLast) | uint32_t(kCGBitmapByteOrder32Big));
  CGColorSpaceRelease(srgb);
  if (!c) return nullptr;
  CGContextSetInterpolationQuality(c, kCGInterpolationHigh);
  CGContextTranslateCTM(c, w / 2., h / 2.);
  CGContextRotateCTM(c, -p.rotation * M_PI / 180);
  const double across = lies ? h : w, up = lies ? w : h;
  CGContextDrawImage(c, CGRectMake(-across / 2, -up / 2, across, up), p.image);
  CGContextRelease(c);

  jclass config = env->FindClass("android/graphics/Bitmap$Config"), bitmap = env->FindClass("android/graphics/Bitmap");
  jobject argb = env->GetStaticObjectField(config, env->GetStaticFieldID(config, "ARGB_8888", "Landroid/graphics/Bitmap$Config;"));
  jobject b = env->CallStaticObjectMethod(
      bitmap, env->GetStaticMethodID(bitmap, "createBitmap", "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;"), jint(w), jint(h), argb);
  if (b) {
    jobject buffer = env->NewDirectByteBuffer(rgba.data(), jlong(rgba.size()));
    env->CallVoidMethod(b, env->GetMethodID(bitmap, "copyPixelsFromBuffer", "(Ljava/nio/Buffer;)V"), buffer);
    env->DeleteLocalRef(buffer);
    if (params) {
      jclass type = env->GetObjectClass(params);
      env->SetObjectField(params, env->GetFieldID(type, "outActualConfig", "Landroid/graphics/Bitmap$Config;"), argb);
      env->DeleteLocalRef(type);
    }
  }
  env->DeleteLocalRef(argb);
  env->DeleteLocalRef(config);
  env->DeleteLocalRef(bitmap);
  return b;
}

jobject mr_frameAtTime(JNIEnv* env, jobject thiz, jlong us, jint option, jint width, jint height, jobject params) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return nullptr;
  std::lock_guard<std::mutex> l(r->lock);
  return r->contents ? ToBitmap(env, r->contents->Frame(us, option), width, height, params) : nullptr;
}

jobject mr_framesAtIndex(JNIEnv* env, jobject thiz, jint index, jint count, jobject params) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return nullptr;
  std::lock_guard<std::mutex> l(r->lock);
  const std::vector<int64_t> times = r->contents ? r->contents->Times() : std::vector<int64_t>();
  if (index < 0 || count <= 0 || size_t(index) + size_t(count) > times.size()) {
    Throw(env, "java/lang/IllegalStateException", "No frames from retriever");
    return nullptr;
  }
  jclass c = env->FindClass("java/util/ArrayList");
  jobject list = env->NewObject(c, env->GetMethodID(c, "<init>", "()V"));
  jmethodID add = env->GetMethodID(c, "add", "(Ljava/lang/Object;)Z");
  for (int i = index; i < index + count; i++) {
    jobject b = ToBitmap(env, r->contents->FrameOf(times[size_t(i)]), 0, 0, params);
    if (!b) continue;
    env->CallBooleanMethod(list, add, b);
    env->DeleteLocalRef(b);
  }
  return list;
}

jobject mr_imageAtIndex(JNIEnv* env, jobject thiz, jint index, jobject params) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return nullptr;
  std::lock_guard<std::mutex> l(r->lock);
  return r->contents ? ToBitmap(env, r->contents->ImageAt(index, 0), 0, 0, params) : nullptr;
}
/// For ThumbnailUtils: `target` long, and no more than so many pixels.
jobject mr_thumbnailAtIndex(JNIEnv* env, jobject thiz, jint index, jobject params, jint target, jint pixels) {
  const RetrieverRef r = Get(env, thiz);
  if (!r) return nullptr;
  std::lock_guard<std::mutex> l(r->lock);
  if (!r->contents) return nullptr;
  const Picture p = r->contents->ImageAt(index, std::max(1, target));
  const double factor = std::min(1., sqrt(double(std::max(1, pixels)) / std::max(1., double(p.width) * p.height)));
  return ToBitmap(env, p, int(p.width * factor), int(p.height * factor), params);
}

#define M(name, sig, fn) {name, sig, reinterpret_cast<void*>(fn)}
const JNINativeMethod kRetriever[] = {
    M("native_setup", "()V", mr_setup),
    M("release", "()V", mr_release),
    M("native_finalize", "()V", mr_release),
    M("_setDataSource", "(Ljava/io/FileDescriptor;JJ)V", mr_setDataSourceFd),
    M("_setDataSource", "(Landroid/os/IBinder;Ljava/lang/String;[Ljava/lang/String;[Ljava/lang/String;)V", mr_setDataSourceUrl),
    M("_setDataSource", "(Landroid/media/MediaDataSource;)V", mr_setDataSourceApp),
    M("nativeExtractMetadata", "(I)Ljava/lang/String;", mr_extract),
    M("getEmbeddedPicture", "(I)[B", mr_picture),
    M("_getFrameAtTime", "(JIIILandroid/media/MediaMetadataRetriever$BitmapParams;)Landroid/graphics/Bitmap;", mr_frameAtTime),
    M("_getFrameAtIndex", "(IILandroid/media/MediaMetadataRetriever$BitmapParams;)Ljava/util/List;", mr_framesAtIndex),
    M("_getImageAtIndex", "(ILandroid/media/MediaMetadataRetriever$BitmapParams;)Landroid/graphics/Bitmap;", mr_imageAtIndex),
    M("getThumbnailImageAtIndex", "(ILandroid/media/MediaMetadataRetriever$BitmapParams;II)Landroid/graphics/Bitmap;", mr_thumbnailAtIndex),
};
#undef M

}  // namespace

void RegisterRetriever(JNIEnv* env) {
  RegisterDeclared(env, "android/media/MediaMetadataRetriever", kRetriever, sizeof kRetriever / sizeof kRetriever[0]);
}

}  // namespace andropkg_media
