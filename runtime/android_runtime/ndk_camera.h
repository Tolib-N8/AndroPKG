// andropkg: libcamera2ndk's types (as in the NDK's <camera/NdkCamera*.h>, whose ABI they have).
#pragma once
#include <stddef.h>
#include <stdint.h>

struct ANativeWindow;
struct ACameraManager;
struct ACameraDevice;
struct ACameraMetadata;
struct ACaptureRequest;
struct ACameraOutputTarget;
struct ACaptureSessionOutput;
struct ACaptureSessionOutputContainer;
struct ACameraCaptureSession;

enum camera_status_t : int {
  ACAMERA_OK = 0,
  ACAMERA_ERROR_UNKNOWN = -10000,
  ACAMERA_ERROR_INVALID_PARAMETER = -10001,
  ACAMERA_ERROR_CAMERA_DISCONNECTED = -10002,
  ACAMERA_ERROR_NOT_ENOUGH_MEMORY = -10003,
  ACAMERA_ERROR_METADATA_NOT_FOUND = -10004,
  ACAMERA_ERROR_CAMERA_DEVICE = -10005,
  ACAMERA_ERROR_CAMERA_SERVICE = -10006,
  ACAMERA_ERROR_SESSION_CLOSED = -10007,
  ACAMERA_ERROR_INVALID_OPERATION = -10008,
  ACAMERA_ERROR_STREAM_CONFIGURE_FAIL = -10009,
  ACAMERA_ERROR_CAMERA_IN_USE = -10010,
  ACAMERA_ERROR_MAX_CAMERA_IN_USE = -10011,
  ACAMERA_ERROR_CAMERA_DISABLED = -10012,
  ACAMERA_ERROR_PERMISSION_DENIED = -10013,
  ACAMERA_ERROR_UNSUPPORTED_OPERATION = -10014,
};

struct ACameraMetadata_rational {
  int32_t numerator, denominator;
};
struct ACameraMetadata_const_entry {
  uint32_t tag;
  uint8_t type;
  uint32_t count;
  union {
    const uint8_t* u8;
    const int32_t* i32;
    const float* f;
    const int64_t* i64;
    const double* d;
    const ACameraMetadata_rational* r;
  } data;
};

struct ACameraIdList {
  int numCameras;
  const char** cameraIds;
};
using ACameraManager_AvailabilityCallback = void (*)(void* context, const char* cameraId);
struct ACameraManager_AvailabilityCallbacks {
  void* context;
  ACameraManager_AvailabilityCallback onCameraAvailable;
  ACameraManager_AvailabilityCallback onCameraUnavailable;
};
struct ACameraManager_ExtendedAvailabilityCallbacks {
  ACameraManager_AvailabilityCallbacks availabilityCallbacks;
  void* others[7];
};

struct ACameraDevice_StateCallbacks {
  void* context;
  void (*onDisconnected)(void* context, ACameraDevice*);
  void (*onError)(void* context, ACameraDevice*, int error);
};

using ACameraCaptureSession_stateCallback = void (*)(void* context, ACameraCaptureSession*);
struct ACameraCaptureSession_stateCallbacks {
  void* context;
  ACameraCaptureSession_stateCallback onClosed;
  ACameraCaptureSession_stateCallback onReady;
  ACameraCaptureSession_stateCallback onActive;
};
using ACameraCaptureSession_prepareCallback = void (*)(void* context, ANativeWindow*, ACameraCaptureSession*);

struct ACameraCaptureFailure {
  int64_t frameNumber;
  int reason;
  int sequenceId;
  bool wasImageCaptured;
};
struct ALogicalCameraCaptureFailure {
  ACameraCaptureFailure captureFailure;
  const char* physicalCameraId;
};

using ACameraCaptureSession_captureCallback_start = void (*)(void* context, ACameraCaptureSession*,
                                                             const ACaptureRequest*, int64_t timestamp);
using ACameraCaptureSession_captureCallback_startV2 = void (*)(void* context, ACameraCaptureSession*,
                                                               const ACaptureRequest*, int64_t timestamp,
                                                               int64_t frameNumber);
using ACameraCaptureSession_captureCallback_result = void (*)(void* context, ACameraCaptureSession*, ACaptureRequest*,
                                                              const ACameraMetadata* result);
using ACameraCaptureSession_captureCallback_failed = void (*)(void* context, ACameraCaptureSession*, ACaptureRequest*,
                                                              ACameraCaptureFailure*);
using ACameraCaptureSession_captureCallback_sequenceEnd = void (*)(void* context, ACameraCaptureSession*,
                                                                   int sequenceId, int64_t frameNumber);
using ACameraCaptureSession_captureCallback_sequenceAbort = void (*)(void* context, ACameraCaptureSession*,
                                                                     int sequenceId);
using ACameraCaptureSession_captureCallback_bufferLost = void (*)(void* context, ACameraCaptureSession*,
                                                                  ACaptureRequest*, ANativeWindow*, int64_t frameNumber);
using ACameraCaptureSession_logicalCamera_captureCallback_result = void (*)(
    void* context, ACameraCaptureSession*, ACaptureRequest*, const ACameraMetadata* result, size_t physicalResultCount,
    const char** physicalCameraIds, const ACameraMetadata** physicalResults);
using ACameraCaptureSession_logicalCamera_captureCallback_failed = void (*)(void* context, ACameraCaptureSession*,
                                                                            ACaptureRequest*,
                                                                            ALogicalCameraCaptureFailure*);

template <typename Start, typename Completed, typename Failed>
struct ACaptureCallbacksOf {
  void* context;
  Start onCaptureStarted;
  ACameraCaptureSession_captureCallback_result onCaptureProgressed;  // (never: results are whole)
  Completed onCaptureCompleted;
  Failed onCaptureFailed;
  ACameraCaptureSession_captureCallback_sequenceEnd onCaptureSequenceCompleted;
  ACameraCaptureSession_captureCallback_sequenceAbort onCaptureSequenceAborted;
  ACameraCaptureSession_captureCallback_bufferLost onCaptureBufferLost;
};
using ACameraCaptureSession_captureCallbacks =
    ACaptureCallbacksOf<ACameraCaptureSession_captureCallback_start, ACameraCaptureSession_captureCallback_result,
                        ACameraCaptureSession_captureCallback_failed>;
using ACameraCaptureSession_captureCallbacksV2 =
    ACaptureCallbacksOf<ACameraCaptureSession_captureCallback_startV2, ACameraCaptureSession_captureCallback_result,
                        ACameraCaptureSession_captureCallback_failed>;
using ACameraCaptureSession_logicalCamera_captureCallbacks =
    ACaptureCallbacksOf<ACameraCaptureSession_captureCallback_start,
                        ACameraCaptureSession_logicalCamera_captureCallback_result,
                        ACameraCaptureSession_logicalCamera_captureCallback_failed>;
using ACameraCaptureSession_logicalCamera_captureCallbacksV2 =
    ACaptureCallbacksOf<ACameraCaptureSession_captureCallback_startV2,
                        ACameraCaptureSession_logicalCamera_captureCallback_result,
                        ACameraCaptureSession_logicalCamera_captureCallback_failed>;
