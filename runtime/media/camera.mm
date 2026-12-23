// andropkg runtime — the camera under services' CameraHal (Camera2 lives above it, in Java).
//
// A camera delivers 32BGRA frames as its sensor sees them (landscape), one at a time, on a
// thread of its own: CameraHal.onFrame decides which surfaces get the frame and posts it to
// each (nativePost -> andropkg_surface_post_camera_frame). A photo is taken aside
// (nativeTakePicture), cropped to the size asked for, and posted as a JPEG.
//
// iOS: AVCaptureSession on the wide cameras. The front one is turned by 180 degrees, so that it
// reads as Android's usual 270 (iPhone sensors are both mounted at 90).
// The Mac's dev loop, and ANDROPKG_TEST_CAMERA=1 on a device: a test camera whose picture has
// red, green, blue and white quarters (clockwise from the top left).
#import <AVFoundation/AVFoundation.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <QuartzCore/QuartzCore.h>
#import <ImageIO/ImageIO.h>
#import <VideoToolbox/VideoToolbox.h>
#include <TargetConditionals.h>

#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <time.h>

#include <atomic>
#include <condition_variable>
#include <map>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#include "../graphics/surface_consumer.h"
#include "frame_convert.h"

namespace {

JavaVM* gVm;
jmethodID gOnFrame;    // CameraHal: void onFrame(long timestampNs, boolean focusing, long exposureNs, int iso)
jmethodID gOnPicture;  // void onPicture(int id, boolean ok)
jmethodID gOnJpeg;     // void onJpeg(int id, byte[] jpeg)
jmethodID gOnError;    // void onError(boolean notAllowed)
jclass gHalClass;
jmethodID gOnPermission;  // static void onPermission()

constexpr int kFlashOff = 0, kFlashOn = 1, kFlashAuto = 2;

struct Attached {  // the calling thread, attached to the VM for the scope
  JNIEnv* env = nullptr;
  bool detach = false;
  explicit Attached(const char* name) {
    if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return;
    JavaVMAttachArgs args = {JNI_VERSION_1_6, name, nullptr};
    if (gVm->AttachCurrentThread(&env, &args) == JNI_OK) detach = true;
    else env = nullptr;
  }
  ~Attached() {
    if (detach) gVm->DetachCurrentThread();
  }
};

void ReportException(JNIEnv* env) {
  if (!env->ExceptionCheck()) return;
  env->ExceptionDescribe();
  env->ExceptionClear();
}

bool UseTestCamera() {
#if TARGET_OS_IPHONE
  static const bool test = getenv("ANDROPKG_TEST_CAMERA") != nullptr;
  return test;
#else
  return true;
#endif
}

struct CameraInfo {
  bool front = false;
  int orientation = 90;  // how far to turn its picture clockwise to stand upright in portrait
  bool flash = false, autofocus = false;
  float maxZoom = 1, focalLength = 5.0f, aperture = 1.8f;
  int photoWidth = 4032, photoHeight = 3024;
  void* device = nullptr;  // AVCaptureDevice* (kept by gDevices)
};

#if TARGET_OS_IPHONE
NSMutableArray<AVCaptureDevice*>* gDevices;
#endif

const std::vector<CameraInfo>& Cameras() {
  static const auto* cameras = [] {
    auto* v = new std::vector<CameraInfo>;
    if (UseTestCamera()) {
      CameraInfo back, front;
      back.flash = back.autofocus = true;
      back.maxZoom = 8;
      front.front = true;
      front.orientation = 270;
      front.photoWidth = 1920;
      front.photoHeight = 1440;
      v->push_back(back);
      v->push_back(front);
      return v;
    }
#if TARGET_OS_IPHONE
    gDevices = [NSMutableArray array];
    for (AVCaptureDevicePosition pos : {AVCaptureDevicePositionBack, AVCaptureDevicePositionFront}) {
      AVCaptureDevice* d = [AVCaptureDevice defaultDeviceWithDeviceType:AVCaptureDeviceTypeBuiltInWideAngleCamera
                                                              mediaType:AVMediaTypeVideo
                                                               position:pos];
      if (!d) continue;
      [gDevices addObject:d];
      CameraInfo c;
      c.device = (__bridge void*)d;
      c.front = pos == AVCaptureDevicePositionFront;
      c.orientation = c.front ? 270 : 90;
      c.flash = d.hasFlash && d.hasTorch;
      c.autofocus = [d isFocusModeSupported:AVCaptureFocusModeAutoFocus];
      c.aperture = d.lensAperture;
      int64_t best = 0;
      for (AVCaptureDeviceFormat* f in d.formats) {
        CMVideoDimensions dim = CMVideoFormatDescriptionGetDimensions(f.formatDescription);
        if (dim.width * 3 != dim.height * 4) continue;  // the whole sensor
        c.maxZoom = MAX(c.maxZoom, MIN((float)f.videoMaxZoomFactor, 10.f));
        for (NSValue* s in f.supportedMaxPhotoDimensions) {
          CMVideoDimensions p = s.CMVideoDimensionsValue;
          // (48 MP photos take seconds and 200 MB; 12 MP is what Android apps expect.)
          if (p.width > 4032 || (int64_t)p.width * p.height <= best) continue;
          best = (int64_t)p.width * p.height;
          c.photoWidth = p.width;
          c.photoHeight = p.height;
        }
        if (f.videoFieldOfView > 0) {  // for the 1/2.55" sensor CameraHal reports (5.6 mm wide)
          c.focalLength = 2.8f / tanf(f.videoFieldOfView * (float)M_PI / 360);
        }
      }
      v->push_back(c);
    }
#endif
    return v;
  }();
  return *cameras;
}

CVPixelBufferRef NewBgra(int w, int h) {
  CVPixelBufferRef pb = nullptr;
  NSDictionary* attrs = @{
    (id)kCVPixelBufferIOSurfacePropertiesKey : @{},
    (id)kCVPixelBufferMetalCompatibilityKey : @YES,
  };
  CVPixelBufferCreate(nullptr, w, h, kCVPixelFormatType_32BGRA, (__bridge CFDictionaryRef)attrs, &pb);
  return pb;
}

CVPixelBufferRef NewTestPicture(int w, int h) {
  CVPixelBufferRef pb = NewBgra(w, h);
  if (!pb) return nullptr;
  CVPixelBufferLockBaseAddress(pb, 0);
  auto* base = static_cast<uint8_t*>(CVPixelBufferGetBaseAddress(pb));
  size_t stride = CVPixelBufferGetBytesPerRow(pb);
  constexpr uint32_t kRed = 0xffff0000, kGreen = 0xff00ff00, kBlue = 0xff0000ff, kWhite = 0xffffffff;
  for (int y = 0; y < h; y++) {
    auto* row = reinterpret_cast<uint32_t*>(base + y * stride);  // ARGB words are BGRA bytes
    for (int x = 0; x < w; x++) row[x] = y < h / 2 ? (x < w / 2 ? kRed : kGreen) : (x < w / 2 ? kWhite : kBlue);
  }
  CVPixelBufferUnlockBaseAddress(pb, 0);
  return pb;
}

// The centre of `in` with the aspect ratio of w x h, scaled to it (+1 reference; null on failure).
CVPixelBufferRef CropAndScale(CVPixelBufferRef in, int w, int h) {
  if ((int)CVPixelBufferGetWidth(in) == w && (int)CVPixelBufferGetHeight(in) == h) return CVPixelBufferRetain(in);
  CVPixelBufferRef out = NewBgra(w, h);
  VTPixelTransferSessionRef t = nullptr;
  if (!out || VTPixelTransferSessionCreate(nullptr, &t) != noErr) {
    if (out) CVPixelBufferRelease(out);
    return nullptr;
  }
  VTSessionSetProperty(t, kVTPixelTransferPropertyKey_ScalingMode, kVTScalingMode_Trim);
  OSStatus st = VTPixelTransferSessionTransferImage(t, in, out);
  VTPixelTransferSessionInvalidate(t);
  CFRelease(t);
  if (st == noErr) return out;
  CVPixelBufferRelease(out);
  return nullptr;
}

// `degrees` clockwise to stand upright -> the EXIF orientation that says so.
int ExifOrientation(int degrees) {
  switch (((degrees % 360) + 360) % 360) {
    case 90: return 6;
    case 180: return 3;
    case 270: return 8;
    default: return 1;
  }
}

NSData* EncodeJpeg(CVPixelBufferRef pb, int quality, int degrees, NSDictionary* metadata) {
  CGImageRef image = nullptr;
  if (VTCreateCGImageFromCVPixelBuffer(pb, nullptr, &image) != noErr) return nil;
  NSMutableDictionary* props = metadata ? [metadata mutableCopy] : [NSMutableDictionary dictionary];
  NSNumber* orientation = @(ExifOrientation(degrees));
  props[(id)kCGImagePropertyOrientation] = orientation;
  NSMutableDictionary* tiff = [props[(id)kCGImagePropertyTIFFDictionary] mutableCopy] ?: [NSMutableDictionary dictionary];
  tiff[(id)kCGImagePropertyTIFFOrientation] = orientation;
  props[(id)kCGImagePropertyTIFFDictionary] = tiff;
  props[(id)kCGImageDestinationLossyCompressionQuality] = @(MAX(1, MIN(quality, 100)) / 100.0);
  NSMutableData* data = [NSMutableData data];
  CGImageDestinationRef dst = CGImageDestinationCreateWithData((__bridge CFMutableDataRef)data, CFSTR("public.jpeg"), 1, nullptr);
  bool ok = false;
  if (dst) {
    CGImageDestinationAddImage(dst, image, (__bridge CFDictionaryRef)props);
    ok = CGImageDestinationFinalize(dst);
    CFRelease(dst);
  }
  CGImageRelease(image);
  return ok ? data : nil;
}

struct Controls {
  float zoom = 1, exposureBias = 0;
  bool torch = false, exposureLock = false;
};

class Camera;
typedef void (^PhotoDone)(CVPixelBufferRef pb, NSDictionary* metadata);  // null: failed

}  // namespace

#if TARGET_OS_IPHONE
@interface AndropkgCapture : NSObject <AVCaptureVideoDataOutputSampleBufferDelegate>
@property(nonatomic, strong) dispatch_queue_t queue;  // the session is configured and run on it
@property(nonatomic, strong) AVCaptureSession* session;
@property(nonatomic, strong) AVCaptureDevice* device;
@property(nonatomic, strong) AVCaptureVideoDataOutput* video;
@property(nonatomic, strong) AVCapturePhotoOutput* photo;
@property(nonatomic, copy) void (^onFrame)(CVPixelBufferRef pb, int64_t timestampNs);
@property(nonatomic, copy) void (^onError)(bool notAllowed);
@property(nonatomic) BOOL wanted, closed;
@end

// One photo; keeps itself until it is done (the output does not retain its delegate).
@interface AndropkgPhoto : NSObject <AVCapturePhotoCaptureDelegate>
@property(nonatomic, copy) PhotoDone done;
@property(nonatomic, strong) AndropkgPhoto* selfRef;
@end

@implementation AndropkgPhoto
- (void)captureOutput:(AVCapturePhotoOutput*)output
    didFinishProcessingPhoto:(AVCapturePhoto*)photo
                       error:(NSError*)error {
  if (error) NSLog(@"andropkg: camera: photo failed: %@", error);
  PhotoDone done = self.done;
  self.done = nil;
  if (done) done(error ? nullptr : photo.pixelBuffer, photo.metadata);
}
- (void)captureOutput:(AVCapturePhotoOutput*)output
    didFinishCaptureForResolvedSettings:(AVCaptureResolvedPhotoSettings*)settings
                                  error:(NSError*)error {
  if (self.done) self.done(nullptr, nil);  // no photo came
  self.done = nil;
  self.selfRef = nil;
}
@end

@implementation AndropkgCapture
- (instancetype)initWithDevice:(AVCaptureDevice*)device {
  self = [super init];
  _device = device;
  _queue = dispatch_queue_create("andropkg.camera", DISPATCH_QUEUE_SERIAL);
  return self;
}

// The smallest format that covers w x h with its aspect ratio, at 30 fps.
- (AVCaptureDeviceFormat*)formatForWidth:(int)w height:(int)h {
  AVCaptureDeviceFormat* best = nil;
  double bestScore = 1e18;
  for (AVCaptureDeviceFormat* f in self.device.formats) {
    if (CMFormatDescriptionGetMediaSubType(f.formatDescription) != kCVPixelFormatType_420YpCbCr8BiPlanarFullRange) continue;
    CMVideoDimensions d = CMVideoFormatDescriptionGetDimensions(f.formatDescription);
    if (d.width > 1920) continue;  // (preview, analysis; photos have their own size)
    double fps = 0;
    for (AVFrameRateRange* r in f.videoSupportedFrameRateRanges) fps = MAX(fps, r.maxFrameRate);
    if (fps < 30) continue;
    double score = fabs((double)d.width / d.height - (double)w / h) * 1e9;  // the aspect ratio first,
    if (d.width < w || d.height < h) score += 1e8;                          // then no upscaling,
    score += d.width * d.height;                                            // then the least pixels,
    CMVideoDimensions p = {0, 0};
    for (NSValue* s in f.supportedMaxPhotoDimensions) {
      if (s.CMVideoDimensionsValue.width > p.width) p = s.CMVideoDimensionsValue;
    }
    score -= p.width / 100.0;       // then the larger photos
    score += fps > 60 ? 1000 : 0;   // (high-speed formats read the sensor binned)
    if (score < bestScore) {
      bestScore = score;
      best = f;
    }
  }
  return best;
}

- (void)configureWidth:(int)w height:(int)h {
  if (!self.session) {
    self.session = [AVCaptureSession new];
    self.session.automaticallyConfiguresApplicationAudioSession = NO;
    NSError* error = nil;
    AVCaptureDeviceInput* input = [AVCaptureDeviceInput deviceInputWithDevice:self.device error:&error];
    self.video = [AVCaptureVideoDataOutput new];
    self.video.videoSettings = @{(id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA)};
    self.video.alwaysDiscardsLateVideoFrames = YES;
    [self.video setSampleBufferDelegate:self queue:dispatch_queue_create("andropkg.camera.frames", DISPATCH_QUEUE_SERIAL)];
    self.photo = [AVCapturePhotoOutput new];
    [self.session beginConfiguration];
    self.session.sessionPreset = AVCaptureSessionPresetInputPriority;
    if (input && [self.session canAddInput:input]) [self.session addInput:input];
    else NSLog(@"andropkg: camera: no input: %@", error);
    if ([self.session canAddOutput:self.video]) [self.session addOutput:self.video];
    if ([self.session canAddOutput:self.photo]) [self.session addOutput:self.photo];
    [self.session commitConfiguration];
    __weak AndropkgCapture* weak = self;
    [NSNotificationCenter.defaultCenter addObserverForName:AVCaptureSessionRuntimeErrorNotification
                                                    object:self.session
                                                     queue:nil
                                                usingBlock:^(NSNotification* n) {
      NSLog(@"andropkg: camera: %@", n.userInfo[AVCaptureSessionErrorKey]);
      AndropkgCapture* c = weak;
      if (c) dispatch_async(c.queue, ^{
        if (c.wanted && !c.closed && !c.session.running) [c.session startRunning];
        if (c.wanted && !c.closed && !c.session.running && c.onError) c.onError(false);
      });
    }];
  }
  AVCaptureDeviceFormat* format = [self formatForWidth:w height:h];
  NSError* error = nil;
  if (!format || ![self.device lockForConfiguration:&error]) {
    NSLog(@"andropkg: camera: no format for %dx%d (%@)", w, h, error);
    return;
  }
  [self.session beginConfiguration];
  self.device.activeFormat = format;
  self.device.activeVideoMinFrameDuration = CMTimeMake(1, 30);
  CMVideoDimensions photo = {0, 0};
  for (NSValue* s in format.supportedMaxPhotoDimensions) {
    CMVideoDimensions p = s.CMVideoDimensionsValue;
    if (p.width <= 4224 && p.width > photo.width) photo = p;
  }
  if (photo.width) self.photo.maxPhotoDimensions = photo;
  if (self.device.position == AVCaptureDevicePositionFront) {
    AVCaptureConnection* c = [self.video connectionWithMediaType:AVMediaTypeVideo];
    if ([c isVideoRotationAngleSupported:180]) c.videoRotationAngle = 180;
    c.automaticallyAdjustsVideoMirroring = NO;
    c.videoMirrored = NO;
  }
  [self.session commitConfiguration];
  [self.device unlockForConfiguration];
  // (The first photo would otherwise wait for its buffers and processing to be set up.)
  [self.photo setPreparedPhotoSettingsArray:@[ [self photoSettingsWidth:1920 height:1440 flash:kFlashOff] ] completionHandler:nil];
  CMVideoDimensions d = CMVideoFormatDescriptionGetDimensions(format.formatDescription);
  NSLog(@"andropkg: camera: %dx%d for a stream of %dx%d, photos up to %dx%d", d.width, d.height, w, h, photo.width, photo.height);
}

- (void)startWidth:(int)w height:(int)h {
  dispatch_async(self.queue, ^{
    self.wanted = YES;
    void (^start)(void) = ^{
      if (!self.wanted || self.closed) return;
      [self configureWidth:w height:h];
      [self.session startRunning];
    };
    switch ([AVCaptureDevice authorizationStatusForMediaType:AVMediaTypeVideo]) {
      case AVAuthorizationStatusAuthorized: start(); break;
      case AVAuthorizationStatusNotDetermined: {
        // Android's CAMERA permission is granted as far as the app can tell; iOS asks now, and
        // the first frame comes once the user agrees.
        [AVCaptureDevice requestAccessForMediaType:AVMediaTypeVideo completionHandler:^(BOOL granted) {
          dispatch_async(self.queue, ^{
            if (granted) start();
            else if (self.onError && !self.closed) self.onError(true);
          });
        }];
        break;
      }
      default:
        if (self.onError) self.onError(true);
    }
  });
}

- (void)stop {
  dispatch_async(self.queue, ^{
    self.wanted = NO;
    [self.session stopRunning];
  });
}

- (void)close {
  dispatch_async(self.queue, ^{
    self.closed = YES;
    self.wanted = NO;
    [self.session stopRunning];
    self.onFrame = nil;
    self.onError = nil;
  });
}

- (void)captureOutput:(AVCaptureOutput*)output
    didOutputSampleBuffer:(CMSampleBufferRef)sample
           fromConnection:(AVCaptureConnection*)connection {
  CVPixelBufferRef pb = CMSampleBufferGetImageBuffer(sample);
  // The capture clock is the host's, which Android's monotonic clock is here too.
  CMTime t = CMTimeConvertScale(CMSampleBufferGetPresentationTimeStamp(sample), 1000000000, kCMTimeRoundingMethod_Default);
  void (^f)(CVPixelBufferRef, int64_t) = self.onFrame;
  if (pb && f) f(pb, t.value);
}

// A photo at least w x h (as large as there is otherwise).
- (AVCapturePhotoSettings*)photoSettingsWidth:(int)w height:(int)h flash:(int)flash {
  AVCapturePhotoSettings* s = [AVCapturePhotoSettings
      photoSettingsWithFormat:@{(id)kCVPixelBufferPixelFormatTypeKey : @(kCVPixelFormatType_32BGRA)}];
  CMVideoDimensions best = self.photo.maxPhotoDimensions;
  for (NSValue* v in self.device.activeFormat.supportedMaxPhotoDimensions) {
    CMVideoDimensions p = v.CMVideoDimensionsValue;
    if (p.width >= w && p.height >= h && p.width < best.width) best = p;
  }
  if (best.width) s.maxPhotoDimensions = best;
  AVCaptureFlashMode mode = flash == kFlashOn     ? AVCaptureFlashModeOn
                            : flash == kFlashAuto ? AVCaptureFlashModeAuto
                                                  : AVCaptureFlashModeOff;
  if ([self.photo.supportedFlashModes containsObject:@(mode)]) s.flashMode = mode;
  return s;
}

- (void)takePhotoWidth:(int)w height:(int)h flash:(int)flash done:(PhotoDone)done {
  dispatch_async(self.queue, ^{
    if (!self.session.running || ![self.photo connectionWithMediaType:AVMediaTypeVideo]) {
      done(nullptr, nil);
      return;
    }
    AVCapturePhotoSettings* s = [self photoSettingsWidth:w height:h flash:flash];
    AndropkgPhoto* p = [AndropkgPhoto new];
    CFTimeInterval asked = CACurrentMediaTime();
    p.done = ^(CVPixelBufferRef pb, NSDictionary* metadata) {
      NSLog(@"andropkg: camera: a photo of %zux%zu took %.0f ms", pb ? CVPixelBufferGetWidth(pb) : 0,
            pb ? CVPixelBufferGetHeight(pb) : 0, (CACurrentMediaTime() - asked) * 1000);
      done(pb, metadata);
    };
    p.selfRef = p;
    [self.photo capturePhotoWithSettings:s delegate:p];
  });
}

- (void)apply:(Controls)c {
  dispatch_async(self.queue, ^{
    AVCaptureDevice* d = self.device;
    if (self.closed || ![d lockForConfiguration:nil]) return;
    d.videoZoomFactor = MAX(d.minAvailableVideoZoomFactor, MIN(c.zoom, d.maxAvailableVideoZoomFactor));
    [d setExposureTargetBias:MAX(d.minExposureTargetBias, MIN(c.exposureBias, d.maxExposureTargetBias)) completionHandler:nil];
    AVCaptureTorchMode torch = c.torch ? AVCaptureTorchModeOn : AVCaptureTorchModeOff;
    if (d.hasTorch && d.torchMode != torch && [d isTorchModeSupported:torch]) d.torchMode = torch;
    AVCaptureExposureMode e = c.exposureLock ? AVCaptureExposureModeLocked : AVCaptureExposureModeContinuousAutoExposure;
    if (d.exposureMode != e && [d isExposureModeSupported:e]) d.exposureMode = e;
    [d unlockForConfiguration];
  });
}

// Focuses at a point (0..1, as the sensor sees it) once, or keeps focusing.
- (void)focusX:(float)x y:(float)y continuous:(bool)continuous {
  dispatch_async(self.queue, ^{
    AVCaptureDevice* d = self.device;
    if (self.closed || ![d lockForConfiguration:nil]) return;
    CGPoint p = CGPointMake(x, y);
    if (d.focusPointOfInterestSupported) d.focusPointOfInterest = p;
    AVCaptureFocusMode m = continuous ? AVCaptureFocusModeContinuousAutoFocus : AVCaptureFocusModeAutoFocus;
    if ([d isFocusModeSupported:m]) d.focusMode = m;
    if (d.exposurePointOfInterestSupported) {
      d.exposurePointOfInterest = p;
      if (d.exposureMode == AVCaptureExposureModeContinuousAutoExposure) d.exposureMode = d.exposureMode;  // (applies it)
    }
    [d unlockForConfiguration];
  });
}
@end
#endif  // TARGET_OS_IPHONE

namespace {

class Camera : public std::enable_shared_from_this<Camera> {
 public:
  Camera(int index, jobject callback) : info_(Cameras()[index]), callback_(callback) {}

  void Open() {
#if TARGET_OS_IPHONE
    if (info_.device) {
      capture_ = [[AndropkgCapture alloc] initWithDevice:(__bridge AVCaptureDevice*)info_.device];
      std::weak_ptr<Camera> weak = weak_from_this();
      capture_.onFrame = ^(CVPixelBufferRef pb, int64_t ts) {
        if (auto c = weak.lock()) c->Offer(pb, ts);
      };
      capture_.onError = ^(bool notAllowed) {
        if (auto c = weak.lock()) c->Error(notAllowed);
      };
    }
#endif
    // Not joined on close: the app closes a camera holding locks that onFrame may wait for.
    std::thread([self = shared_from_this()] { self->Frames(); }).detach();
  }

  void Start(int w, int h) {
#if TARGET_OS_IPHONE
    if (capture_) return [capture_ startWidth:w height:h];
#endif
    std::lock_guard<std::mutex> g(lock_);
    if (closed_) return;
    int run = ++testRun_;  // (ends the one before)
    bool wide = w * 3 > h * 4 + 4;
    std::thread([self = shared_from_this(), wide, run] { self->TestFrames(wide ? 1920 : 1440, 1080, run); }).detach();
  }

  void Stop() {
#if TARGET_OS_IPHONE
    if (capture_) [capture_ stop];
#endif
    std::lock_guard<std::mutex> g(lock_);
    testRun_++;
    wake_.notify_all();
  }

  void Close() {
#if TARGET_OS_IPHONE
    if (capture_) [capture_ close];
#endif
    std::lock_guard<std::mutex> g(lock_);
    closed_ = true;
    testRun_++;
    wake_.notify_all();
  }

  void Apply(const Controls& c) {
#if TARGET_OS_IPHONE
    if (capture_) [capture_ apply:c];
#endif
  }

  void Focus(float x, float y, bool continuous) {
#if TARGET_OS_IPHONE
    if (info_.front) {  // (its frames are turned by 180 degrees)
      x = 1 - x;
      y = 1 - y;
    }
    if (capture_) [capture_ focusX:x y:y continuous:continuous];
#endif
  }

  // On the frame thread, inside onFrame: the frame being handled goes to a surface.
  void Post(int64_t surface, int w, int h, int rotation, bool mirror, int64_t ts) {
    if (current_) andropkg_surface_post_camera_frame(surface, current_, w, h, rotation, mirror, ts);
  }

  // Likewise, as the sensor sees it, into an app's NV21 or YV12 buffer. False: too small.
  bool Copy(uint8_t* dst, size_t size, int w, int h, bool yv12) {
    if (!current_ || size < (yv12 ? FrameConverter::Yv12Size(w, h) : FrameConverter::Nv21Size(w, h))) return false;
    if (!converter_) converter_ = std::make_unique<FrameConverter>();
    return yv12 ? converter_->Yv12(current_, w, h, dst) : converter_->Nv21(current_, w, h, dst);
  }

  void TakePicture(int id, int64_t surface, int w, int h, int quality, int orientation, int flash, int64_t ts) {
    std::shared_ptr<Camera> self = shared_from_this();
    PhotoDone done = ^(CVPixelBufferRef pb, NSDictionary* metadata) {
      @autoreleasepool {
        NSData* jpeg = nil;
        if (CVPixelBufferRef sized = pb ? CropAndScale(pb, w, h) : nullptr) {
          // A photo comes as the sensor sees it, the front camera's without the 180-degree turn.
          int turn = self->info_.device && self->info_.front ? 180 : 0;
          jpeg = EncodeJpeg(sized, quality, orientation + turn, metadata);
          CVPixelBufferRelease(sized);
        }
        Attached a("CameraPicture");
        if (!a.env) return;
        if (surface == 0) {
          jbyteArray bytes = jpeg ? a.env->NewByteArray(static_cast<jsize>(jpeg.length)) : nullptr;
          if (bytes) {
            a.env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(jpeg.length), static_cast<const jbyte*>(jpeg.bytes));
          }
          a.env->ExceptionClear();
          a.env->CallVoidMethod(self->callback_, gOnJpeg, id, bytes);
          if (bytes) a.env->DeleteLocalRef(bytes);
        } else {
          if (jpeg) andropkg_surface_post_blob(surface, jpeg.bytes, jpeg.length, ts);
          a.env->CallVoidMethod(self->callback_, gOnPicture, id, static_cast<jboolean>(jpeg != nil));
        }
        ReportException(a.env);
      }
    };
#if TARGET_OS_IPHONE
    if (capture_) return [capture_ takePhotoWidth:w height:h flash:flash done:done];
#endif
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
      CVPixelBufferRef pb = NewTestPicture(self->info_.photoWidth, self->info_.photoHeight);
      done(pb, nil);
      if (pb) CVPixelBufferRelease(pb);
    });
  }

 private:
  void Offer(CVPixelBufferRef pb, int64_t ts) {  // the latest frame; one not taken yet is dropped
    std::lock_guard<std::mutex> g(lock_);
    if (closed_) return;
    CVPixelBufferRetain(pb);
    if (next_) CVPixelBufferRelease(next_);
    next_ = pb;
    nextTimestamp_ = ts;
    wake_.notify_all();
  }

  void Error(bool notAllowed) {
    Attached a("CameraError");
    if (!a.env) return;
    a.env->CallVoidMethod(callback_, gOnError, static_cast<jboolean>(notAllowed));
    ReportException(a.env);
  }

  void TestFrames(int w, int h, int run) {
    pthread_setname_np("andropkg test camera");
    CVPixelBufferRef pb = NewTestPicture(w, h);
    std::unique_lock<std::mutex> g(lock_);
    while (testRun_ == run && pb) {
      g.unlock();
      Offer(pb, static_cast<int64_t>(clock_gettime_nsec_np(CLOCK_UPTIME_RAW)));
      g.lock();
      wake_.wait_for(g, std::chrono::milliseconds(33), [&] { return testRun_ != run; });
    }
    if (pb) CVPixelBufferRelease(pb);
  }

  void Frames() {
    pthread_setname_np("andropkg camera");
    Attached a("CameraFrames");
    std::unique_lock<std::mutex> g(lock_);
    while (a.env) {
      wake_.wait(g, [this] { return closed_ || next_; });
      if (closed_) break;
      current_ = next_;
      next_ = nullptr;
      int64_t ts = nextTimestamp_;
      g.unlock();
      @autoreleasepool {
        bool focusing = false;
        jlong exposure = 10000000;
        jint iso = 100;
#if TARGET_OS_IPHONE
        if (AVCaptureDevice* d = capture_.device) {
          focusing = d.adjustingFocus;
          double seconds = CMTimeGetSeconds(d.exposureDuration);
          if (seconds > 0 && seconds < 10) exposure = static_cast<jlong>(seconds * 1e9);
          iso = static_cast<jint>(d.ISO);
        }
#endif
        a.env->CallVoidMethod(callback_, gOnFrame, static_cast<jlong>(ts), static_cast<jboolean>(focusing), exposure, iso);
        ReportException(a.env);
      }
      CVPixelBufferRelease(current_);
      current_ = nullptr;
      g.lock();
    }
    if (next_) CVPixelBufferRelease(next_);
    next_ = nullptr;
    // (callback_ stays: a photo may still be on its way. One small object per camera opened.)
  }

  const CameraInfo info_;
  const jobject callback_;  // (global) CameraHal
#if TARGET_OS_IPHONE
  AndropkgCapture* capture_ = nil;
#endif
  std::mutex lock_;
  std::condition_variable wake_;
  CVPixelBufferRef next_ = nullptr;
  int64_t nextTimestamp_ = 0;
  CVPixelBufferRef current_ = nullptr;  // the frame thread's
  std::unique_ptr<FrameConverter> converter_;
  int testRun_ = 0;  // the test camera's frames are those of the latest Start
  bool closed_ = false;
};

// Handles are looked up, not dereferenced: a frame being delivered may outlive the close.
std::mutex gLock;
std::map<jlong, std::shared_ptr<Camera>> gCameras;
jlong gNextHandle = 1;

std::shared_ptr<Camera> Get(jlong handle) {
  std::lock_guard<std::mutex> g(gLock);
  auto it = gCameras.find(handle);
  return it == gCameras.end() ? nullptr : it->second;
}

// Per camera: front, orientation, flash, autofocus, zoom x100, focal length (um), aperture x100,
// photo width, photo height.
jintArray c_list(JNIEnv* env, jclass) {
  std::vector<jint> v;
  for (const CameraInfo& c : Cameras()) {
    v.insert(v.end(), {c.front, c.orientation, c.flash, c.autofocus, static_cast<jint>(c.maxZoom * 100),
                       static_cast<jint>(c.focalLength * 1000), static_cast<jint>(c.aperture * 100), c.photoWidth,
                       c.photoHeight});
  }
  jintArray a = env->NewIntArray(static_cast<jsize>(v.size()));
  if (a) env->SetIntArrayRegion(a, 0, static_cast<jsize>(v.size()), v.data());
  return a;
}

jlong c_open(JNIEnv* env, jclass, jint index, jobject callback) {
  if (index < 0 || index >= static_cast<jint>(Cameras().size())) return 0;
  auto camera = std::make_shared<Camera>(index, env->NewGlobalRef(callback));
  camera->Open();
  std::lock_guard<std::mutex> g(gLock);
  gCameras[gNextHandle] = camera;
  return gNextHandle++;
}

void c_close(JNIEnv*, jclass, jlong handle) {
  std::shared_ptr<Camera> camera = Get(handle);
  if (!camera) return;
  {
    std::lock_guard<std::mutex> g(gLock);
    gCameras.erase(handle);
  }
  camera->Close();
}

void c_start(JNIEnv*, jclass, jlong handle, jint w, jint h) {
  if (auto c = Get(handle)) c->Start(w, h);
}
void c_stop(JNIEnv*, jclass, jlong handle) {
  if (auto c = Get(handle)) c->Stop();
}
void c_controls(JNIEnv*, jclass, jlong handle, jfloat zoom, jfloat ev, jboolean torch, jboolean lock) {
  if (auto c = Get(handle)) c->Apply({zoom, ev, torch == JNI_TRUE, lock == JNI_TRUE});
}
void c_focus(JNIEnv*, jclass, jlong handle, jfloat x, jfloat y, jboolean continuous) {
  if (auto c = Get(handle)) c->Focus(x, y, continuous);
}
void c_post(JNIEnv* env, jclass, jlong handle, jobject surface, jint w, jint h, jint rotation, jboolean mirror, jlong ts) {
  if (auto c = Get(handle)) c->Post(andropkg_surface_of(env, surface), w, h, rotation, mirror, ts);
}
jboolean c_copy(JNIEnv* env, jclass, jlong handle, jbyteArray to, jint w, jint h, jboolean yv12) {
  auto c = Get(handle);
  if (!c || w <= 0 || h <= 0) return JNI_FALSE;
  jbyte* bytes = env->GetByteArrayElements(to, nullptr);
  if (!bytes) return JNI_FALSE;
  bool ok = c->Copy(reinterpret_cast<uint8_t*>(bytes), static_cast<size_t>(env->GetArrayLength(to)), w, h, yv12);
  env->ReleaseByteArrayElements(to, bytes, ok ? 0 : JNI_ABORT);
  return ok;
}
jboolean c_takePicture(JNIEnv* env, jclass, jlong handle, jint id, jobject surface, jint w, jint h, jint quality,
                       jint orientation, jint flash, jlong ts) {
  auto c = Get(handle);
  int64_t s = andropkg_surface_of(env, surface);
  if (!c || (surface && s == 0)) return JNI_FALSE;
  c->TakePicture(id, s, w, h, quality, orientation, flash, ts);
  return JNI_TRUE;
}

// Whether iOS lets the app use the camera. ANDROPKG_TEST_CAMERA=ask: the test camera answers yes,
// but only once asked.
std::atomic<bool> gTestAsked{false};
bool Allowed() {
#if TARGET_OS_IPHONE
  if (!UseTestCamera()) {
    return [AVCaptureDevice authorizationStatusForMediaType:AVMediaTypeVideo] == AVAuthorizationStatusAuthorized;
  }
#endif
  const char* v = getenv("ANDROPKG_TEST_CAMERA");
  return v == nullptr || strcmp(v, "ask") != 0 || gTestAsked;
}

jboolean c_permission(JNIEnv*, jclass) { return Allowed(); }

void c_requestPermission(JNIEnv* env, jclass) {
#if TARGET_OS_IPHONE
  if (!UseTestCamera()) {
    [AVCaptureDevice requestAccessForMediaType:AVMediaTypeVideo completionHandler:^(BOOL) {
      Attached a("CameraPermission");
      if (!a.env) return;
      a.env->CallStaticVoidMethod(gHalClass, gOnPermission);
      ReportException(a.env);
    }];
    return;
  }
#endif
  gTestAsked = true;
  env->CallStaticVoidMethod(gHalClass, gOnPermission);
}

// The torch without a camera open (flashlight apps). False if there is none.
jboolean c_torch(JNIEnv*, jclass, jint index, jboolean on) {
  if (index < 0 || index >= static_cast<jint>(Cameras().size()) || !Cameras()[index].flash) return JNI_FALSE;
#if TARGET_OS_IPHONE
  if (void* p = Cameras()[index].device) {
    AVCaptureDevice* d = (__bridge AVCaptureDevice*)p;
    if (![d lockForConfiguration:nil]) return JNI_FALSE;
    d.torchMode = on ? AVCaptureTorchModeOn : AVCaptureTorchModeOff;
    [d unlockForConfiguration];
  }
#endif
  return JNI_TRUE;
}

}  // namespace

// Called once the services' classes are loadable (andropkg_media_bind_services).
void andropkg_bind_camera(JNIEnv* env, jclass c) {
#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
  static const JNINativeMethod kMethods[] = {
      M("nativeList", "()[I", c_list),
      M("nativePermission", "()Z", c_permission),
      M("nativeRequestPermission", "()V", c_requestPermission),
      M("nativeOpen", "(ILdev/andropkg/system/CameraHal;)J", c_open),
      M("nativeClose", "(J)V", c_close),
      M("nativeStart", "(JII)V", c_start),
      M("nativeStop", "(J)V", c_stop),
      M("nativeControls", "(JFFZZ)V", c_controls),
      M("nativeFocus", "(JFFZ)V", c_focus),
      M("nativePost", "(JLandroid/view/Surface;IIIZJ)V", c_post),
      M("nativeCopy", "(J[BIIZ)Z", c_copy),
      M("nativeTakePicture", "(JILandroid/view/Surface;IIIIIJ)Z", c_takePicture),
      M("nativeTorch", "(IZ)Z", c_torch),
  };
#undef M
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    NSLog(@"andropkg: camera natives not registered");
    env->ExceptionClear();
    return;
  }
  env->GetJavaVM(&gVm);
  gOnFrame = env->GetMethodID(c, "onFrame", "(JZJI)V");
  gOnPicture = env->GetMethodID(c, "onPicture", "(IZ)V");
  gOnJpeg = env->GetMethodID(c, "onJpeg", "(I[B)V");
  gOnError = env->GetMethodID(c, "onError", "(Z)V");
  gHalClass = static_cast<jclass>(env->NewGlobalRef(c));
  gOnPermission = env->GetStaticMethodID(c, "onPermission", "()V");
}
