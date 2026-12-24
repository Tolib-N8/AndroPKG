// andropkg: AHardwareBuffer (android.hardware.HardwareBuffer): pixels that the CPU, the GPU and
// the camera or a video decoder share without copying. Each is an IOSurface.
#pragma once

#include "../android_runtime/bionic_availability.h"

#include <CoreVideo/CVPixelBuffer.h>
#include <IOSurface/IOSurfaceRef.h>
#include <android/hardware_buffer.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// (Found with dlsym by the libraries that don't link this one.)

// The buffer's memory. Null for the formats that no GPU takes (BLOB): only the CPU sees them.
IOSurfaceRef andropkg_hardware_buffer_surface(const AHardwareBuffer *b);
// kCVPixelFormatType_32RGBA, _32BGRA, _420YpCbCr8BiPlanarFullRange, ...: how it lies there.
OSType andropkg_hardware_buffer_layout(const AHardwareBuffer *b);

// A buffer around a camera's or decoder's frame, which it keeps. `format`: what the app is told.
AHardwareBuffer *andropkg_hardware_buffer_of_pixel_buffer(CVPixelBufferRef pb, uint32_t format, uint64_t usage);
// The other way (a new reference); null if CoreVideo doesn't know the layout.
CVPixelBufferRef andropkg_hardware_buffer_pixel_buffer(const AHardwareBuffer *b);

// The picture as RGBA8888 rows of `stride` bytes. False: not a picture.
bool andropkg_hardware_buffer_read_rgba(const AHardwareBuffer *b, void *dst, size_t stride);

#ifdef __cplusplus
}
#endif
