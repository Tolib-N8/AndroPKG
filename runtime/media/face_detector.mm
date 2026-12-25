// andropkg: android.media.FaceDetector (libFFTEm on a device). iOS's Vision finds the faces and
// their eyes; it is loaded when the first detector is made, not with the runtime.
#import <Foundation/Foundation.h>
#import <Vision/Vision.h>
#include <android/bitmap.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <iterator>
#include <vector>

#include "../android_runtime/jni_util.h"
#include "objc_log.h"

namespace {

struct Face {
  float confidence, x, y, eyes;  // the point between the eyes, and how far they are apart
};
struct Detector {
  int max;
  std::vector<Face> found;
};

jfieldID Field(JNIEnv* env, jobject o, const char* name, const char* type) {
  jclass c = env->GetObjectClass(o);
  jfieldID f = env->GetFieldID(c, name, type);
  env->DeleteLocalRef(c);
  return f;
}
Detector* Get(JNIEnv* env, jobject thiz) {
  return reinterpret_cast<Detector*>(env->GetLongField(thiz, Field(env, thiz, "mFD", "J")));
}

CGImageRef CopyImage(JNIEnv* env, jobject bitmap) {
  AndroidBitmapInfo info;
  void* pixels = nullptr;
  if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || AndroidBitmap_lockPixels(env, bitmap, &pixels) != 0) return nullptr;
  const size_t w = info.width, h = info.height;
  NSMutableData* data = [NSMutableData dataWithLength:w * h * 4];
  auto* to = static_cast<uint8_t*>(data.mutableBytes);
  const bool rgb565 = info.format == ANDROID_BITMAP_FORMAT_RGB_565;
  for (size_t y = 0; y < h && (rgb565 || info.format == ANDROID_BITMAP_FORMAT_RGBA_8888); y++, to += w * 4) {
    const auto* row = static_cast<const uint8_t*>(pixels) + y * info.stride;
    if (!rgb565) {
      memcpy(to, row, w * 4);
      continue;
    }
    for (size_t x = 0; x < w; x++) {
      const unsigned p = reinterpret_cast<const uint16_t*>(row)[x];
      to[x * 4] = static_cast<uint8_t>((p >> 11) * 255 / 31);
      to[x * 4 + 1] = static_cast<uint8_t>((p >> 5 & 63) * 255 / 63);
      to[x * 4 + 2] = static_cast<uint8_t>((p & 31) * 255 / 31);
      to[x * 4 + 3] = 255;
    }
  }
  AndroidBitmap_unlockPixels(env, bitmap);
  CGDataProviderRef provider = CGDataProviderCreateWithCFData((__bridge CFDataRef)data);
  CGColorSpaceRef rgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGImageRef image = CGImageCreate(w, h, 8, 32, w * 4, rgb, uint32_t(kCGImageAlphaNoneSkipLast) | uint32_t(kCGBitmapByteOrder32Big),
                                   provider, nullptr, false, kCGRenderingIntentDefault);
  CGColorSpaceRelease(rgb);
  CGDataProviderRelease(provider);
  return image;
}

CGPoint Middle(VNFaceLandmarkRegion2D* region, CGSize size) {
  const CGPoint* p = [region pointsInImageOfSize:size];
  CGPoint sum = CGPointZero;
  for (NSUInteger i = 0; i < region.pointCount; i++) sum.x += p[i].x, sum.y += p[i].y;
  return CGPointMake(sum.x / region.pointCount, size.height - sum.y / region.pointCount);  // (from the top)
}

void ClassInit(JNIEnv*, jclass) {}

jint Initialize(JNIEnv* env, jobject thiz, jint, jint, jint max) {
  env->SetLongField(thiz, Field(env, thiz, "mFD", "J"), reinterpret_cast<jlong>(new Detector{max, {}}));
  return 1;
}

void Destroy(JNIEnv* env, jobject thiz) {
  delete Get(env, thiz);
  env->SetLongField(thiz, Field(env, thiz, "mFD", "J"), 0);
}

jint Detect(JNIEnv* env, jobject thiz, jobject bitmap) {
  Detector* d = Get(env, thiz);
  if (d == nullptr || bitmap == nullptr) return 0;
  d->found.clear();
  @autoreleasepool {
    static const BOOL loaded = [[NSBundle bundleWithPath:@"/System/Library/Frameworks/Vision.framework"] load];
    CGImageRef image = loaded ? CopyImage(env, bitmap) : nullptr;
    if (image == nullptr) return 0;
    const CGSize size = CGSizeMake(CGImageGetWidth(image), CGImageGetHeight(image));
    VNDetectFaceLandmarksRequest* request = [[NSClassFromString(@"VNDetectFaceLandmarksRequest") alloc] init];
    VNImageRequestHandler* handler = [[NSClassFromString(@"VNImageRequestHandler") alloc] initWithCGImage:image options:@{}];
    CGImageRelease(image);
    NSError* error = nil;
    if (![handler performRequests:@[ request ] error:&error]) ALog(@"faces: %@", error.localizedDescription);
    for (VNFaceObservation* face in request.results) {
      VNFaceLandmarks2D* marks = face.landmarks;
      VNFaceLandmarkRegion2D* left = marks.leftPupil.pointCount ? marks.leftPupil : marks.leftEye;
      VNFaceLandmarkRegion2D* right = marks.rightPupil.pointCount ? marks.rightPupil : marks.rightEye;
      if (left.pointCount == 0 || right.pointCount == 0) continue;
      const CGPoint a = Middle(left, size), b = Middle(right, size);
      d->found.push_back({face.confidence, static_cast<float>(a.x + b.x) / 2, static_cast<float>(a.y + b.y) / 2,
                          static_cast<float>(std::hypot(a.x - b.x, a.y - b.y))});
    }
  }
  std::stable_sort(d->found.begin(), d->found.end(), [](const Face& a, const Face& b) { return a.eyes > b.eyes; });
  return static_cast<jint>(std::min<size_t>(d->found.size(), static_cast<size_t>(d->max)));
}

void GetFace(JNIEnv* env, jobject thiz, jobject face, jint i) {
  Detector* d = Get(env, thiz);
  if (d == nullptr || face == nullptr || i < 0 || static_cast<size_t>(i) >= d->found.size()) return;
  const Face& f = d->found[i];
  const std::pair<const char*, float> kFields[] = {{"mConfidence", f.confidence}, {"mMidPointX", f.x}, {"mMidPointY", f.y},
                                                   {"mEyesDist", f.eyes}, {"mPoseEulerX", 0}, {"mPoseEulerY", 0}, {"mPoseEulerZ", 0}};
  for (const auto& [name, value] : kFields) env->SetFloatField(face, Field(env, face, name, "F"), value);
}

const JNINativeMethod kMethods[] = {
    {"nativeClassInit", "()V", reinterpret_cast<void*>(ClassInit)},
    {"fft_initialize", "(III)I", reinterpret_cast<void*>(Initialize)},
    {"fft_detect", "(Landroid/graphics/Bitmap;)I", reinterpret_cast<void*>(Detect)},
    {"fft_get_face", "(Landroid/media/FaceDetector$Face;I)V", reinterpret_cast<void*>(GetFace)},
    {"fft_destroy", "()V", reinterpret_cast<void*>(Destroy)},
};

}  // namespace

void andropkg_load_face_detector(JNIEnv* env) {
  andropkg::RegisterIfDeclared(env, "android/media/FaceDetector", kMethods, static_cast<int>(std::size(kMethods)));
}
