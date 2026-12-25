// andropkg: camera and video frames (CVPixelBufferRef) in the size and format an app asks for:
// ImageReader's images, the old camera API's preview frames. Header-only, as its users are in
// different libraries.
#pragma once

#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <VideoToolbox/VideoToolbox.h>
#include <arm_neon.h>
#include <stdint.h>
#include <string.h>

#include "objc_log.h"

// Scales and converts frames, keeping its session and buffer from one to the next. For one thread
// at a time.
class FrameConverter {
 public:
  ~FrameConverter() {
    if (transfer_) {
      VTPixelTransferSessionInvalidate(transfer_);
      CFRelease(transfer_);
    }
    if (out_) CVPixelBufferRelease(out_);
  }

  // The frame at w x h (its centre, if the aspect ratio differs) as `type`; full-range BT.601 for
  // YUV. Valid until the next call; null on failure.
  CVPixelBufferRef Convert(CVPixelBufferRef in, int w, int h, OSType type) {
    if (!out_ || (int)CVPixelBufferGetWidth(out_) != w || (int)CVPixelBufferGetHeight(out_) != h ||
        CVPixelBufferGetPixelFormatType(out_) != type) {
      if (out_) CVPixelBufferRelease(out_);
      out_ = nullptr;
      NSDictionary* attrs = @{(id)kCVPixelBufferIOSurfacePropertiesKey : @{}};
      if (CVPixelBufferCreate(nullptr, w, h, type, (__bridge CFDictionaryRef)attrs, &out_) != kCVReturnSuccess) {
        return nullptr;
      }
    }
    return Into(in, out_) ? out_ : nullptr;
  }

  // The same into a buffer of the caller's.
  bool Into(CVPixelBufferRef in, CVPixelBufferRef out) {
    if (!transfer_) {
      if (VTPixelTransferSessionCreate(nullptr, &transfer_) != noErr) return false;
      VTSessionSetProperty(transfer_, kVTPixelTransferPropertyKey_ScalingMode, kVTScalingMode_Trim);
      VTSessionSetProperty(transfer_, kVTPixelTransferPropertyKey_DestinationYCbCrMatrix, kCVImageBufferYCbCrMatrix_ITU_R_601_4);
    }
    OSStatus st = VTPixelTransferSessionTransferImage(transfer_, in, out);
    if (st != noErr) ALog(@"frame conversion failed (%d)", (int)st);
    return st == noErr;
  }

  static size_t Nv21Size(int w, int h) {
    return static_cast<size_t>(w) * h + static_cast<size_t>((w + 1) / 2) * 2 * ((h + 1) / 2);
  }
  // NV21: the Y rows, then rows of V and U in turns, without padding. `dst`: Nv21Size bytes.
  bool Nv21(CVPixelBufferRef in, int w, int h, uint8_t* dst) {
    CVPixelBufferRef pb = Yuv(in, w, h);
    if (!pb) return false;
    dst = CopyY(pb, w, h, dst, w);
    int cw = (w + 1) / 2, ch = (h + 1) / 2;
    for (int r = 0; r < ch; r++, dst += cw * 2) {  // UV -> VU
      const uint8_t* src = Row(pb, 1, r);
      int x = 0;
      for (; x + 16 <= cw * 2; x += 16) vst1q_u8(dst + x, vrev16q_u8(vld1q_u8(src + x)));
      for (; x < cw * 2; x += 2) {
        dst[x] = src[x + 1];
        dst[x + 1] = src[x];
      }
    }
    CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    return true;
  }

  static int Align16(int v) { return (v + 15) & ~15; }
  static size_t Yv12Size(int w, int h) {  // (ImageFormat.YV12)
    int stride = Align16(w);
    return static_cast<size_t>(stride) * h + static_cast<size_t>(Align16(stride / 2)) * (h / 2) * 2;
  }
  // YV12: the Y rows, the V rows, the U rows, each padded to 16 bytes. `dst`: Yv12Size bytes.
  bool Yv12(CVPixelBufferRef in, int w, int h, uint8_t* dst) {
    CVPixelBufferRef pb = Yuv(in, w, h);
    if (!pb) return false;
    int stride = Align16(w), cstride = Align16(stride / 2), ch = h / 2;
    uint8_t* v = CopyY(pb, w, h, dst, stride);
    uint8_t* u = v + static_cast<size_t>(cstride) * ch;
    for (int r = 0; r < ch; r++, v += cstride, u += cstride) {
      const uint8_t* src = Row(pb, 1, r);
      for (int x = 0; x < w / 2; x++) {
        u[x] = src[x * 2];
        v[x] = src[x * 2 + 1];
      }
    }
    CVPixelBufferUnlockBaseAddress(pb, kCVPixelBufferLock_ReadOnly);
    return true;
  }

 private:
  // (Locked for reading.) A video decoder's planes (video range) stay as they are, as on Android.
  CVPixelBufferRef Yuv(CVPixelBufferRef in, int w, int h) {
    bool same = (int)CVPixelBufferGetWidth(in) == w && (int)CVPixelBufferGetHeight(in) == h &&
                CVPixelBufferGetPixelFormatType(in) == kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange;
    CVPixelBufferRef pb = same ? in : Convert(in, w, h, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange);
    return pb && CVPixelBufferLockBaseAddress(pb, kCVPixelBufferLock_ReadOnly) == kCVReturnSuccess ? pb : nullptr;
  }
  static const uint8_t* Row(CVPixelBufferRef pb, size_t plane, int row) {
    return static_cast<const uint8_t*>(CVPixelBufferGetBaseAddressOfPlane(pb, plane)) +
           static_cast<size_t>(row) * CVPixelBufferGetBytesPerRowOfPlane(pb, plane);
  }
  static uint8_t* CopyY(CVPixelBufferRef pb, int w, int h, uint8_t* dst, int stride) {
    for (int r = 0; r < h; r++, dst += stride) memcpy(dst, Row(pb, 0, r), static_cast<size_t>(w));
    return dst;
  }

  VTPixelTransferSessionRef transfer_ = nullptr;
  CVPixelBufferRef out_ = nullptr;
};
