// andropkg: surfaces as seen from outside the window system (window_jni.cc): frames in from
// video decoders and the camera, frames out to an ImageReader or a video encoder.
//
// A surface is the native object behind android.view.Surface. Surfaces are never freed (a
// producer may outlive the window or reader that showed it), so an id stays valid.
#pragma once

#include <jni.h>
#include <stdint.h>

extern "C" {

struct andropkg_surface_info {
  int width, height;  // the size its producer should draw at
  int format;         // HAL pixel format: RGBA_8888 (1), YCBCR_420_888 (0x23), BLOB (0x21), ...
  int dataspace;
  uint64_t usage;     // HardwareBuffer.USAGE_*: what the consumer does with the frames
  bool consumer;      // an ImageReader's or an encoder's
};

// A frame for a consumer: exactly one of the three is set. Valid during the call only.
struct andropkg_surface_frame {
  void* pixel_buffer;    // CVPixelBufferRef: 32BGRA, or what the consumer's format asks for
  const uint32_t* rgba;  // drawn on the CPU: width * height RGBA8888 pixels
  const void* blob;      // a JPEG
  size_t blob_size;
  int width, height;
  int64_t timestamp_ns;
  bool alpha;  // pixel_buffer: its alpha counts (drawn with OpenGL); else opaque
};
typedef void (*andropkg_surface_consumer_fn)(void* ctx, const andropkg_surface_frame* frame);

// The id behind an android.view.Surface (0: null or released).
int64_t andropkg_surface_of(JNIEnv* env, jobject surface);
bool andropkg_surface_get_info(int64_t surface, andropkg_surface_info* info);

// A surface whose frames go to `fn` instead of a window, called without locks held (it may call
// Java). A call may still be running when detach returns, so `ctx` must stay valid.
int64_t andropkg_surface_create_consumer(int width, int height, int format, int dataspace, uint64_t usage,
                                         andropkg_surface_consumer_fn fn, void* ctx);
void andropkg_surface_detach_consumer(int64_t surface);
// The surface, which must be a consumer's, gets a new one and its size.
void andropkg_surface_attach_consumer(int64_t surface, int width, int height, andropkg_surface_consumer_fn fn, void* ctx);
// A new android.view.Surface for it.
jobject andropkg_surface_to_java(JNIEnv* env, int64_t surface);

// A decoded video frame (32BGRA CVPixelBufferRef): shown as it is. timestamp_ns < 0: now.
void andropkg_surface_post_pixel_buffer(int64_t surface, void* pixel_buffer, int64_t timestamp_ns);
// A camera frame (32BGRA) for a stream of stream_w x stream_h: the centre of the frame with the
// stream's aspect ratio. On a window or SurfaceTexture it is turned `rotation` degrees clockwise,
// then mirrored, as the camera service's buffer transform does; an ImageReader gets it as the
// sensor sees it. With ANDROPKG_FRAME_DEVICE_UPRIGHT in `rotation`, that is right for the device
// held upright: a SurfaceView's layer takes the display's own rotation out of it.
#define ANDROPKG_FRAME_DEVICE_UPRIGHT 0x10000
void andropkg_surface_post_camera_frame(int64_t surface, void* pixel_buffer, int stream_w, int stream_h, int rotation,
                                        bool mirror, int64_t timestamp_ns);
// A frame drawn with OpenGL (32BGRA, premultiplied) for an ANativeWindow*: scaled to its size, at the
// time set for it (eglPresentationTimeANDROID).
void andropkg_window_post_gl_frame(void* window, void* pixel_buffer);
// Whether what lies under the window's transparent pixels is seen. If not, they are opaque.
bool andropkg_window_keeps_alpha(void* window);
// A frame of RGBA8888 rows, copied.
void andropkg_surface_post_rgba(int64_t surface, const void* pixels, size_t stride, int width, int height,
                                int64_t timestamp_ns);
void andropkg_surface_post_blob(int64_t surface, const void* data, size_t size, int64_t timestamp_ns);

}  // extern "C"
