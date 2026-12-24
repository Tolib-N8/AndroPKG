// andropkg: libmediandk's types (as in the NDK's <media/Ndk*.h>, whose ABI they have).
#pragma once
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

struct ANativeWindow;

enum media_status_t : int {
  AMEDIA_OK = 0,
  AMEDIA_ERROR_UNKNOWN = -10000,
  AMEDIA_ERROR_MALFORMED = -10001,
  AMEDIA_ERROR_UNSUPPORTED = -10002,
  AMEDIA_ERROR_INVALID_OBJECT = -10003,
  AMEDIA_ERROR_INVALID_PARAMETER = -10004,
  AMEDIA_ERROR_INVALID_OPERATION = -10005,
  AMEDIA_ERROR_END_OF_STREAM = -10006,
  AMEDIA_ERROR_IO = -10007,
  AMEDIA_ERROR_WOULD_BLOCK = -10008,
  AMEDIA_IMGREADER_NO_BUFFER_AVAILABLE = -30001,
  AMEDIA_IMGREADER_MAX_IMAGES_ACQUIRED = -30002,
  AMEDIA_IMGREADER_CANNOT_LOCK_IMAGE = -30003,
};

struct AMediaFormat;
struct AMediaCodec;
struct AMediaCrypto;
struct AMediaDrm;
struct AMediaExtractor;
struct AMediaMuxer;
struct AMediaDataSource;
struct AMediaCodecCryptoInfo;

struct AMediaCodecBufferInfo {
  int32_t offset;
  int32_t size;
  int64_t presentationTimeUs;
  uint32_t flags;
};

struct AMediaCodecOnAsyncNotifyCallback {
  void (*onAsyncInputAvailable)(AMediaCodec*, void* userdata, int32_t index);
  void (*onAsyncOutputAvailable)(AMediaCodec*, void* userdata, int32_t index, AMediaCodecBufferInfo*);
  void (*onAsyncFormatChanged)(AMediaCodec*, void* userdata, AMediaFormat*);  // (the callee deletes it)
  void (*onAsyncError)(AMediaCodec*, void* userdata, media_status_t, int32_t actionCode, const char* detail);
};
using AMediaCodecOnFrameRendered = void (*)(AMediaCodec*, void* userdata, int64_t mediaTimeUs, int64_t systemNano);

using AMediaDataSourceReadAt = ssize_t (*)(void* userdata, int64_t offset, void* buffer, size_t size);
using AMediaDataSourceGetSize = ssize_t (*)(void* userdata);
using AMediaDataSourceClose = void (*)(void* userdata);
using AMediaDataSourceGetAvailableSize = ssize_t (*)(void* userdata, int64_t offset);

struct cryptoinfo_pattern_t {
  int32_t encryptBlocks;
  int32_t skipBlocks;
};

struct AImage;
struct AImageReader;
struct AHardwareBuffer;
struct AImageCropRect {
  int32_t left, top, right, bottom;
};
struct AImageReader_ImageListener {
  void* context;
  void (*onImageAvailable)(void* context, AImageReader*);
};
struct AImageReader_BufferRemovedListener {
  void* context;
  void (*onBufferRemoved)(void* context, AImageReader*, AHardwareBuffer*);
};
