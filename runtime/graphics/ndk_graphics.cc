// andropkg: the NDK's drawing helpers that need Skia and Minikin (they live in libhwui):
// AImageDecoder and AndroidBitmap_compress (libjnigraphics), ASystemFontIterator, AFontMatcher
// and AFont (libandroid). The images go through the decoder of android.graphics.ImageDecoder,
// the fonts are the ones the framework has loaded.
#include "../android_runtime/bionic_availability.h"
#include <SkAndroidCodec.h>
#include <SkCodec.h>
#include <SkCodecAnimation.h>
#include <SkColorSpace.h>
#include <SkData.h>
#include <SkStream.h>
#include <android/asset_manager.h>
#include <android/bitmap.h>
#include <android/data_space.h>
#include <android/font.h>
#include <android/font_matcher.h>
#include <android/graphics/bitmap.h>
#include <android/imagedecoder.h>
#include <android/system_fonts.h>
#include <hwui/ImageDecoder.h>
#include <hwui/MinikinSkia.h>
#include <minikin/FontCollection.h>
#include <minikin/LocaleList.h>
#include <minikin/SystemFonts.h>
#include <sys/stat.h>
#include <unistd.h>
#include <utils/Color.h>

#include <memory>
#include <optional>
#include <set>
#include <string>
#include <tuple>
#include <vector>

#define EXPORT extern "C" __attribute__((visibility("default")))

using android::ImageDecoder;

// ---- AImageDecoder ---------------------------------------------------------------------------------

namespace {

ImageDecoder* D(AImageDecoder* d) { return reinterpret_cast<ImageDecoder*>(d); }
const ImageDecoder* D(const AImageDecoder* d) { return reinterpret_cast<const ImageDecoder*>(d); }
const ImageDecoder* D(const AImageDecoderHeaderInfo* d) { return reinterpret_cast<const ImageDecoder*>(d); }
const SkCodec::FrameInfo* F(const AImageDecoderFrameInfo* f) { return reinterpret_cast<const SkCodec::FrameInfo*>(f); }

int Code(SkCodec::Result r) {
  switch (r) {
    case SkCodec::kSuccess: return ANDROID_IMAGE_DECODER_SUCCESS;
    case SkCodec::kIncompleteInput: return ANDROID_IMAGE_DECODER_INCOMPLETE;
    case SkCodec::kErrorInInput: return ANDROID_IMAGE_DECODER_ERROR;
    case SkCodec::kInvalidConversion: return ANDROID_IMAGE_DECODER_INVALID_CONVERSION;
    case SkCodec::kInvalidScale: return ANDROID_IMAGE_DECODER_INVALID_SCALE;
    case SkCodec::kInvalidParameters: return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
    case SkCodec::kInvalidInput: return ANDROID_IMAGE_DECODER_INVALID_INPUT;
    case SkCodec::kCouldNotRewind: return ANDROID_IMAGE_DECODER_SEEK_ERROR;
    case SkCodec::kUnimplemented: return ANDROID_IMAGE_DECODER_UNSUPPORTED_FORMAT;
    default: return ANDROID_IMAGE_DECODER_INTERNAL_ERROR;
  }
}

int Create(std::unique_ptr<SkStream> stream, AImageDecoder** out) {
  SkCodec::Result r;
  auto codec = SkCodec::MakeFromStream(std::move(stream), &r, nullptr, SkCodec::SelectionPolicy::kPreferAnimation);
  if (codec == nullptr) return Code(r);
  auto android_codec = SkAndroidCodec::MakeFromCodec(std::move(codec));
  if (android_codec == nullptr) return ANDROID_IMAGE_DECODER_UNSUPPORTED_FORMAT;
  *out = reinterpret_cast<AImageDecoder*>(new ImageDecoder(std::move(android_codec)));
  return ANDROID_IMAGE_DECODER_SUCCESS;
}

int32_t Format(SkColorType t) {
  switch (t) {
    case kRGBA_8888_SkColorType: return ANDROID_BITMAP_FORMAT_RGBA_8888;
    case kRGB_565_SkColorType: return ANDROID_BITMAP_FORMAT_RGB_565;
    case kARGB_4444_SkColorType: return ANDROID_BITMAP_FORMAT_RGBA_4444;
    case kAlpha_8_SkColorType: return ANDROID_BITMAP_FORMAT_A_8;
    case kRGBA_F16_SkColorType: return ANDROID_BITMAP_FORMAT_RGBA_F16;
    case kRGBA_1010102_SkColorType: return ANDROID_BITMAP_FORMAT_RGBA_1010102;
    default: return ANDROID_BITMAP_FORMAT_NONE;
  }
}

}  // namespace

// The asset or buffer stays the caller's, and has to outlive the decoder.
EXPORT int AImageDecoder_createFromAAsset(AAsset* asset, AImageDecoder** out) {
  if (asset == nullptr || out == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  *out = nullptr;
  const void* bytes = AAsset_getBuffer(asset);
  if (bytes == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  return Create(std::make_unique<SkMemoryStream>(bytes, AAsset_getLength64(asset), false), out);
}
EXPORT int AImageDecoder_createFromBuffer(const void* bytes, size_t length, AImageDecoder** out) {
  if (bytes == nullptr || length == 0 || out == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  *out = nullptr;
  return Create(std::make_unique<SkMemoryStream>(bytes, length, false), out);
}
EXPORT int AImageDecoder_createFromFd(int fd, AImageDecoder** out) {
  if (fd < 0 || out == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  *out = nullptr;
  struct stat st;
  off_t at = lseek(fd, 0, SEEK_CUR);  // (the picture starts where the file is)
  if (at < 0 || fstat(fd, &st) != 0) return ANDROID_IMAGE_DECODER_SEEK_ERROR;
  if (!S_ISREG(st.st_mode) || st.st_size <= at) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  sk_sp<SkData> data = SkData::MakeUninitialized(static_cast<size_t>(st.st_size - at));
  auto* p = static_cast<uint8_t*>(data->writable_data());
  size_t got = 0;
  while (got < data->size()) {
    ssize_t n = pread(fd, p + got, data->size() - got, at + static_cast<off_t>(got));
    if (n <= 0) break;
    got += static_cast<size_t>(n);
  }
  return Create(std::make_unique<SkMemoryStream>(SkData::MakeSubset(data.get(), 0, got)), out);
}
EXPORT void AImageDecoder_delete(AImageDecoder* d) { delete D(d); }

EXPORT const char* AImageDecoder_resultToString(int r) {
  switch (r) {
    case ANDROID_IMAGE_DECODER_SUCCESS: return "ANDROID_IMAGE_DECODER_SUCCESS";
    case ANDROID_IMAGE_DECODER_INCOMPLETE: return "ANDROID_IMAGE_DECODER_INCOMPLETE";
    case ANDROID_IMAGE_DECODER_ERROR: return "ANDROID_IMAGE_DECODER_ERROR";
    case ANDROID_IMAGE_DECODER_INVALID_CONVERSION: return "ANDROID_IMAGE_DECODER_INVALID_CONVERSION";
    case ANDROID_IMAGE_DECODER_INVALID_SCALE: return "ANDROID_IMAGE_DECODER_INVALID_SCALE";
    case ANDROID_IMAGE_DECODER_BAD_PARAMETER: return "ANDROID_IMAGE_DECODER_BAD_PARAMETER";
    case ANDROID_IMAGE_DECODER_INVALID_INPUT: return "ANDROID_IMAGE_DECODER_INVALID_INPUT";
    case ANDROID_IMAGE_DECODER_SEEK_ERROR: return "ANDROID_IMAGE_DECODER_SEEK_ERROR";
    case ANDROID_IMAGE_DECODER_INTERNAL_ERROR: return "ANDROID_IMAGE_DECODER_INTERNAL_ERROR";
    case ANDROID_IMAGE_DECODER_UNSUPPORTED_FORMAT: return "ANDROID_IMAGE_DECODER_UNSUPPORTED_FORMAT";
    case ANDROID_IMAGE_DECODER_FINISHED: return "ANDROID_IMAGE_DECODER_FINISHED";
    case ANDROID_IMAGE_DECODER_INVALID_STATE: return "ANDROID_IMAGE_DECODER_INVALID_STATE";
  }
  return nullptr;
}

EXPORT int AImageDecoder_setAndroidBitmapFormat(AImageDecoder* d, int32_t format) {
  if (d == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  SkColorType t;
  switch (format) {
    case ANDROID_BITMAP_FORMAT_RGBA_8888: t = kRGBA_8888_SkColorType; break;
    case ANDROID_BITMAP_FORMAT_RGB_565: t = kRGB_565_SkColorType; break;
    case ANDROID_BITMAP_FORMAT_RGBA_4444: t = kARGB_4444_SkColorType; break;
    case ANDROID_BITMAP_FORMAT_A_8: t = kGray_8_SkColorType; break;  // (a grey picture as a mask)
    case ANDROID_BITMAP_FORMAT_RGBA_F16: t = kRGBA_F16_SkColorType; break;
    case ANDROID_BITMAP_FORMAT_RGBA_1010102: t = kRGBA_1010102_SkColorType; break;
    default: return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  }
  return D(d)->setOutColorType(t) ? ANDROID_IMAGE_DECODER_SUCCESS : ANDROID_IMAGE_DECODER_INVALID_CONVERSION;
}
EXPORT int AImageDecoder_setUnpremultipliedRequired(AImageDecoder* d, bool unpremultiplied) {
  if (d == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  return D(d)->setUnpremultipliedRequired(unpremultiplied) ? ANDROID_IMAGE_DECODER_SUCCESS
                                                           : ANDROID_IMAGE_DECODER_INVALID_CONVERSION;
}
EXPORT int AImageDecoder_setDataSpace(AImageDecoder* d, int32_t dataspace) {
  if (d == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  sk_sp<SkColorSpace> cs = android::uirenderer::DataSpaceToColorSpace(static_cast<android_dataspace>(dataspace));
  if (cs == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  D(d)->setOutColorSpace(std::move(cs));
  return ANDROID_IMAGE_DECODER_SUCCESS;
}
EXPORT int AImageDecoder_setTargetSize(AImageDecoder* d, int32_t width, int32_t height) {
  if (d == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  if (width <= 0 || height <= 0) return ANDROID_IMAGE_DECODER_INVALID_SCALE;
  return D(d)->setTargetSize(width, height) ? ANDROID_IMAGE_DECODER_SUCCESS : ANDROID_IMAGE_DECODER_INVALID_SCALE;
}
EXPORT int AImageDecoder_computeSampledSize(const AImageDecoder* d, int sample, int32_t* width, int32_t* height) {
  if (d == nullptr || width == nullptr || height == nullptr || sample < 1) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  SkISize size = D(d)->getSampledDimensions(sample);
  *width = size.width();
  *height = size.height();
  return ANDROID_IMAGE_DECODER_SUCCESS;
}
EXPORT int AImageDecoder_setCrop(AImageDecoder* d, ARect crop) {
  if (d == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  SkIRect rect = SkIRect::MakeLTRB(crop.left, crop.top, crop.right, crop.bottom);
  bool none = rect == SkIRect::MakeEmpty();
  return D(d)->setCropRect(none ? nullptr : &rect) ? ANDROID_IMAGE_DECODER_SUCCESS
                                                   : ANDROID_IMAGE_DECODER_BAD_PARAMETER;
}

EXPORT const AImageDecoderHeaderInfo* AImageDecoder_getHeaderInfo(const AImageDecoder* d) {
  return reinterpret_cast<const AImageDecoderHeaderInfo*>(d);
}
EXPORT int32_t AImageDecoderHeaderInfo_getWidth(const AImageDecoderHeaderInfo* i) {
  return i ? D(i)->width() : ANDROID_IMAGE_DECODER_BAD_PARAMETER;
}
EXPORT int32_t AImageDecoderHeaderInfo_getHeight(const AImageDecoderHeaderInfo* i) {
  return i ? D(i)->height() : ANDROID_IMAGE_DECODER_BAD_PARAMETER;
}
EXPORT const char* AImageDecoderHeaderInfo_getMimeType(const AImageDecoderHeaderInfo* i) {
  if (i == nullptr) return nullptr;
  switch (D(i)->mCodec->getEncodedFormat()) {
    case SkEncodedImageFormat::kBMP: return "image/bmp";
    case SkEncodedImageFormat::kGIF: return "image/gif";
    case SkEncodedImageFormat::kICO: return "image/x-ico";
    case SkEncodedImageFormat::kJPEG: return "image/jpeg";
    case SkEncodedImageFormat::kPNG: return "image/png";
    case SkEncodedImageFormat::kWBMP: return "image/vnd.wap.wbmp";
    case SkEncodedImageFormat::kWEBP: return "image/webp";
    case SkEncodedImageFormat::kHEIF: return "image/heif";
    case SkEncodedImageFormat::kAVIF: return "image/avif";
    case SkEncodedImageFormat::kDNG: return "image/x-adobe-dng";
    default: return "";
  }
}
EXPORT int32_t AImageDecoderHeaderInfo_getAndroidBitmapFormat(const AImageDecoderHeaderInfo* i) {
  if (i == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  return Format(D(i)->mCodec->computeOutputColorType(kRGBA_8888_SkColorType));
}
EXPORT int AImageDecoderHeaderInfo_getAlphaFlags(const AImageDecoderHeaderInfo* i) {
  if (i == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  return D(i)->mCodec->getInfo().isOpaque() ? ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE : ANDROID_BITMAP_FLAGS_ALPHA_PREMUL;
}
EXPORT int32_t AImageDecoderHeaderInfo_getDataSpace(const AImageDecoderHeaderInfo* i) {
  if (i == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  sk_sp<SkColorSpace> cs = D(i)->getDefaultColorSpace();
  if (cs == nullptr) return ADATASPACE_UNKNOWN;
  return android::uirenderer::ColorSpaceToADataSpace(
      cs.get(), D(i)->mCodec->computeOutputColorType(kRGBA_8888_SkColorType));
}

EXPORT size_t AImageDecoder_getMinimumStride(AImageDecoder* d) { return d ? D(d)->getOutputInfo().minRowBytes() : 0; }
EXPORT int AImageDecoder_decodeImage(AImageDecoder* d, void* pixels, size_t stride, size_t size) {
  if (d == nullptr || pixels == nullptr || stride == 0) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  SkImageInfo info = D(d)->getOutputInfo();
  if (!info.validRowBytes(stride)) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  if (size < info.computeByteSize(stride)) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  if (D(d)->finished()) return ANDROID_IMAGE_DECODER_FINISHED;
  return Code(D(d)->decode(pixels, stride));
}

EXPORT bool AImageDecoder_isAnimated(AImageDecoder* d) { return d != nullptr && D(d)->isAnimated(); }
EXPORT int32_t AImageDecoder_getRepeatCount(AImageDecoder* d) {
  if (d == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  int n = D(d)->mCodec->codec()->getRepetitionCount();
  return n == SkCodec::kRepetitionCountInfinite ? ANDROID_IMAGE_DECODER_INFINITE : n;
}
EXPORT int AImageDecoder_advanceFrame(AImageDecoder* d) {
  if (d == nullptr || !D(d)->isAnimated()) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  if (D(d)->advanceFrame()) return ANDROID_IMAGE_DECODER_SUCCESS;
  return D(d)->finished() ? ANDROID_IMAGE_DECODER_FINISHED : ANDROID_IMAGE_DECODER_INCOMPLETE;
}
EXPORT int AImageDecoder_rewind(AImageDecoder* d) {
  if (d == nullptr || !D(d)->isAnimated()) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  return D(d)->rewind() ? ANDROID_IMAGE_DECODER_SUCCESS : ANDROID_IMAGE_DECODER_SEEK_ERROR;
}
EXPORT void AImageDecoder_setInternallyHandleDisposePrevious(AImageDecoder* d, bool handle) {
  if (d != nullptr) D(d)->setHandleRestorePrevious(handle);
}

EXPORT AImageDecoderFrameInfo* AImageDecoderFrameInfo_create() {
  return reinterpret_cast<AImageDecoderFrameInfo*>(new SkCodec::FrameInfo());
}
EXPORT void AImageDecoderFrameInfo_delete(AImageDecoderFrameInfo* f) { delete F(f); }
EXPORT int AImageDecoder_getFrameInfo(AImageDecoder* d, AImageDecoderFrameInfo* out) {
  if (d == nullptr || out == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  if (D(d)->finished()) return ANDROID_IMAGE_DECODER_FINISHED;
  *reinterpret_cast<SkCodec::FrameInfo*>(out) = D(d)->getCurrentFrameInfo();
  return ANDROID_IMAGE_DECODER_SUCCESS;
}
EXPORT int64_t AImageDecoderFrameInfo_getDuration(const AImageDecoderFrameInfo* f) {
  return f ? F(f)->fDuration * int64_t{1000000} : 0;
}
EXPORT ARect AImageDecoderFrameInfo_getFrameRect(const AImageDecoderFrameInfo* f) {
  if (f == nullptr) return {0, 0, 0, 0};
  const SkIRect& r = F(f)->fFrameRect;
  return {r.left(), r.top(), r.right(), r.bottom()};
}
EXPORT bool AImageDecoderFrameInfo_hasAlphaWithinBounds(const AImageDecoderFrameInfo* f) {
  return f != nullptr && F(f)->fHasAlphaWithinBounds;
}
EXPORT int32_t AImageDecoderFrameInfo_getDisposeOp(const AImageDecoderFrameInfo* f) {
  if (f == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  switch (F(f)->fDisposalMethod) {
    case SkCodecAnimation::DisposalMethod::kKeep: return ANDROID_IMAGE_DECODER_DISPOSE_OP_NONE;
    case SkCodecAnimation::DisposalMethod::kRestoreBGColor: return ANDROID_IMAGE_DECODER_DISPOSE_OP_BACKGROUND;
    case SkCodecAnimation::DisposalMethod::kRestorePrevious: return ANDROID_IMAGE_DECODER_DISPOSE_OP_PREVIOUS;
  }
}
EXPORT int32_t AImageDecoderFrameInfo_getBlendOp(const AImageDecoderFrameInfo* f) {
  if (f == nullptr) return ANDROID_IMAGE_DECODER_BAD_PARAMETER;
  return F(f)->fBlend == SkCodecAnimation::Blend::kSrc ? ANDROID_IMAGE_DECODER_BLEND_OP_SRC
                                                       : ANDROID_IMAGE_DECODER_BLEND_OP_SRC_OVER;
}

// ---- AndroidBitmap_compress ----------------------------------------------------------------------------

EXPORT int AndroidBitmap_compress(const AndroidBitmapInfo* info, int32_t dataspace, const void* pixels,
                                  int32_t format, int32_t quality, void* user, AndroidBitmap_CompressWriteFunc fn) {
  if (info == nullptr || pixels == nullptr || fn == nullptr || quality < 0 || quality > 100)
    return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  return ABitmap_compress(info, static_cast<ADataSpace>(dataspace), pixels,
                          static_cast<AndroidBitmapCompressFormat>(format), quality, user, fn);
}

// ---- fonts -----------------------------------------------------------------------------------------------

struct AFont {
  std::string path;
  std::optional<std::string> locale;
  uint16_t weight;
  bool italic;
  size_t index;
  std::vector<std::pair<uint32_t, float>> axes;

  explicit AFont(const minikin::Font& f)
      : path(f.typeface()->GetFontPath()),
        weight(f.style().weight()),
        italic(f.style().slant() == minikin::FontStyle::Slant::ITALIC),
        index(static_cast<size_t>(f.typeface()->GetFontIndex())) {
    if (f.getLocaleListId() != minikin::kEmptyLocaleListId) locale = minikin::getLocaleString(f.getLocaleListId());
    for (const auto& a : f.typeface()->GetAxes()) axes.emplace_back(a.axisTag, a.value);
  }
  bool operator<(const AFont& o) const {
    return std::tie(path, locale, weight, italic, index, axes) <
           std::tie(o.path, o.locale, o.weight, o.italic, o.index, o.axes);
  }
};
struct ASystemFontIterator {
  std::vector<AFont> fonts;
  size_t next = 0;
};
struct AFontMatcher {
  minikin::FontStyle style;
  uint32_t locales = minikin::kEmptyLocaleListId;
  uint32_t variant = AFAMILY_VARIANT_DEFAULT;
};

EXPORT ASystemFontIterator* ASystemFontIterator_open() {
  std::set<AFont> all;  // (a font belongs to several families)
  minikin::SystemFonts::getFontSet([&](const std::vector<std::shared_ptr<minikin::Font>>& set) {
    for (const auto& f : set) all.emplace(*f);
  });
  auto* i = new ASystemFontIterator();
  i->fonts.assign(all.begin(), all.end());
  return i;
}
EXPORT void ASystemFontIterator_close(ASystemFontIterator* i) { delete i; }
EXPORT AFont* ASystemFontIterator_next(ASystemFontIterator* i) {
  return i != nullptr && i->next < i->fonts.size() ? new AFont(i->fonts[i->next++]) : nullptr;
}

EXPORT AFontMatcher* AFontMatcher_create() { return new AFontMatcher(); }
EXPORT void AFontMatcher_destroy(AFontMatcher* m) { delete m; }
EXPORT void AFontMatcher_setStyle(AFontMatcher* m, uint16_t weight, bool italic) {
  m->style = minikin::FontStyle(weight, static_cast<minikin::FontStyle::Slant>(italic));
}
EXPORT void AFontMatcher_setLocales(AFontMatcher* m, const char* tags) { m->locales = minikin::registerLocaleList(tags); }
EXPORT void AFontMatcher_setFamilyVariant(AFontMatcher* m, uint32_t variant) { m->variant = variant; }
EXPORT AFont* AFontMatcher_match(const AFontMatcher* m, const char* family, const uint16_t* text, uint32_t length,
                                 uint32_t* run) {
  auto fonts = minikin::SystemFonts::findFontCollection(family);
  minikin::U16StringPiece piece(text, length);
  auto runs = fonts->itemize(piece, m->style, m->locales, static_cast<minikin::FamilyVariant>(m->variant), 1);
  if (run != nullptr) *run = static_cast<uint32_t>(runs[0].end);
  return new AFont(*fonts->getBestFont(piece, runs[0], m->style).font);
}

EXPORT void AFont_close(AFont* f) { delete f; }
EXPORT const char* AFont_getFontFilePath(const AFont* f) { return f->path.c_str(); }
EXPORT uint16_t AFont_getWeight(const AFont* f) { return f->weight; }
EXPORT bool AFont_isItalic(const AFont* f) { return f->italic; }
EXPORT const char* AFont_getLocale(const AFont* f) { return f->locale ? f->locale->c_str() : nullptr; }
EXPORT size_t AFont_getCollectionIndex(const AFont* f) { return f->index; }
EXPORT size_t AFont_getAxisCount(const AFont* f) { return f->axes.size(); }
EXPORT uint32_t AFont_getAxisTag(const AFont* f, uint32_t i) { return i < f->axes.size() ? f->axes[i].first : 0; }
EXPORT float AFont_getAxisValue(const AFont* f, uint32_t i) { return i < f->axes.size() ? f->axes[i].second : 0; }
