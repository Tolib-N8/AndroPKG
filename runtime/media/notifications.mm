// andropkg runtime — Android notifications as iOS (or macOS) notifications.
//
// services' NotificationManagerImpl posts an app's notifications here (title, text, a key);
// they become local notifications of the host (UNUserNotificationCenter), with permission asked
// the first time. Tapping one opens the host, which tells the runtime
// (andropkg_notification_opened), and the app's contentIntent is sent from Java.
// Media and ongoing notifications are not posted: the lock screen's Now Playing stands for a
// player's notification (audio_track.mm).
#include <dlfcn.h>
#import <Foundation/Foundation.h>
#import <UserNotifications/UserNotifications.h>

#include <jni.h>

#include <mutex>
#include <string>
#include <vector>

namespace {

JavaVM* gVm;
jclass gNotifications;   // dev.andropkg.system.NotificationManagerImpl (global)
jmethodID gOpened;       // static void hostOpened(String key)
jclass gBridge;          // dev.andropkg.system.HostBridge (global)
jmethodID gMediaPicked;  // static void onMediaPicked(int, String[])
std::mutex gLock;
std::vector<std::string> gPendingOpens;  // taps before the runtime was bound

std::string Utf(JNIEnv* env, jstring s) {
  if (s == nullptr) return {};
  const char* c = env->GetStringUTFChars(s, nullptr);
  std::string r = c ? c : "";
  if (c) env->ReleaseStringUTFChars(s, c);
  return r;
}

// UNUserNotificationCenter needs an app bundle (a plain process, as the Mac's dalvikvm, would
// throw): there, notifications are only logged.
bool HostHasNotifications() {
  static const bool ok = NSBundle.mainBundle.bundleIdentifier != nil;
  return ok;
}

// Runs `post` once notifications are allowed: the first one asks (and waits for the answer: a
// notification added before it fails, UNErrorDomain 2003).
void WhenAuthorized(void (^post)(void)) {
  UNUserNotificationCenter* center = UNUserNotificationCenter.currentNotificationCenter;
  [center requestAuthorizationWithOptions:(UNAuthorizationOptionAlert | UNAuthorizationOptionSound |
                                           UNAuthorizationOptionBadge)
                        completionHandler:^(BOOL granted, NSError* error) {
                          if (granted) {
                            post();
                          } else {
                            NSLog(@"andropkg: notifications not allowed (%@)", error);
                          }
                        }];
}

void n_post(JNIEnv* env, jclass, jstring jkey, jstring jtitle, jstring jtext, jboolean silent) {
  std::string key = Utf(env, jkey), title = Utf(env, jtitle), text = Utf(env, jtext);
  if (!HostHasNotifications()) {
    NSLog(@"andropkg: notification %s: %s — %s", key.c_str(), title.c_str(), text.c_str());
    return;
  }
  UNMutableNotificationContent* content = [UNMutableNotificationContent new];
  content.title = @(title.c_str());
  content.body = @(text.c_str());
  if (!silent) content.sound = UNNotificationSound.defaultSound;
  content.userInfo = @{@"andropkg.key" : @(key.c_str())};
  NSString* ident = [@"andropkg." stringByAppendingString:@(key.c_str())];
  UNNotificationRequest* request = [UNNotificationRequest requestWithIdentifier:ident content:content trigger:nil];
  WhenAuthorized(^{
    [UNUserNotificationCenter.currentNotificationCenter addNotificationRequest:request
                                                         withCompletionHandler:^(NSError* error) {
                                                           if (error) NSLog(@"andropkg: notification: %@", error);
                                                         }];
  });
}

void n_cancel(JNIEnv* env, jclass, jstring jkey) {
  if (!HostHasNotifications()) return;
  NSString* ident = [@"andropkg." stringByAppendingString:@(Utf(env, jkey).c_str())];
  UNUserNotificationCenter* c = UNUserNotificationCenter.currentNotificationCenter;
  [c removeDeliveredNotificationsWithIdentifiers:@[ ident ]];
  [c removePendingNotificationRequestsWithIdentifiers:@[ ident ]];
}

void DeliverOpen(const std::string& key) {
  JNIEnv* env = nullptr;
  if (gVm == nullptr || gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
  jstring k = env->NewStringUTF(key.c_str());
  env->CallStaticVoidMethod(gNotifications, gOpened, k);
  if (env->ExceptionCheck()) env->ExceptionClear();
  env->DeleteLocalRef(k);
}

}  // namespace

// Called once the services' classes are loadable (andropkg_media_bind_services).
void andropkg_bind_notifications(JNIEnv* env, jclass c) {
  static const JNINativeMethod kMethods[] = {
      {const_cast<char*>("nativePost"), const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)V"),
       reinterpret_cast<void*>(n_post)},
      {const_cast<char*>("nativeCancel"), const_cast<char*>("(Ljava/lang/String;)V"), reinterpret_cast<void*>(n_cancel)},
  };
  if (env->RegisterNatives(c, kMethods, 2) != JNI_OK) {
    env->ExceptionClear();
    return;
  }
  env->GetJavaVM(&gVm);
  std::vector<std::string> pending;
  {
    std::lock_guard<std::mutex> g(gLock);
    gNotifications = static_cast<jclass>(env->NewGlobalRef(c));
    gOpened = env->GetStaticMethodID(c, "hostOpened", "(Ljava/lang/String;)V");
    pending.swap(gPendingOpens);
  }
  for (const std::string& key : pending) DeliverOpen(key);
}

// The host: the user tapped a notification posted above.
extern "C" __attribute__((visibility("default"))) void andropkg_notification_opened(const char* key) {
  std::string k = key ? key : "";
  {
    std::lock_guard<std::mutex> g(gLock);
    if (gNotifications == nullptr) {
      gPendingOpens.push_back(k);
      return;
    }
  }
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ DeliverOpen(k); });
}

// dev.andropkg.system.HostBridge.nativeOpenApp(path): another installed app is to be opened (an
// app store's "Open"). One ART per process: the host (host-app main.mm) asks, then relaunches
// into it. A host without that function (the Mac's dalvikvm) logs it.
static void hb_open_app(JNIEnv* env, jclass, jstring jpath) {
  std::string path = Utf(env, jpath);
  auto open = reinterpret_cast<void (*)(const char*)>(dlsym(RTLD_DEFAULT, "andropkg_host_open_app"));
  if (open == nullptr) {
    NSLog(@"andropkg: open app %s: not supported by this host", path.c_str());
    return;
  }
  open(path.c_str());
}

// dev.andropkg.system.HostBridge.nativePickMedia: show the iOS photo picker. The host answers
// later through andropkg_media_picked. False where the host has no picker (the Mac's dalvikvm).
static jboolean hb_pick_media(JNIEnv*, jclass, jint request_id, jboolean multiple, jboolean images_only) {
  auto pick = reinterpret_cast<void (*)(int, bool, bool)>(dlsym(RTLD_DEFAULT, "andropkg_host_pick_media"));
  if (pick == nullptr) return JNI_FALSE;
  pick(static_cast<int>(request_id), multiple == JNI_TRUE, images_only == JNI_TRUE);
  return JNI_TRUE;
}

extern "C" void andropkg_media_picked(int request_id, const char* const* paths, int count);

// nativeCaptureMedia: the iOS camera screen, for a photo or a video; answered in the same way.
// ANDROPKG_TEST_CAPTURE=<file>: a copy of that file is what was taken (tests).
static jboolean hb_capture_media(JNIEnv*, jclass, jint request_id, jboolean video) {
  if (const char* taken = getenv("ANDROPKG_TEST_CAPTURE")) {
    NSString* file = [NSTemporaryDirectory()
        stringByAppendingPathComponent:[NSUUID.UUID.UUIDString stringByAppendingPathExtension:@(taken).pathExtension]];
    [NSFileManager.defaultManager copyItemAtPath:@(taken) toPath:file error:nil];
    const char* path = file.fileSystemRepresentation;
    andropkg_media_picked(request_id, &path, 1);
    return JNI_TRUE;
  }
  auto capture = reinterpret_cast<void (*)(int, bool)>(dlsym(RTLD_DEFAULT, "andropkg_host_capture_media"));
  if (capture == nullptr) return JNI_FALSE;
  capture(static_cast<int>(request_id), video == JNI_TRUE);
  return JNI_TRUE;
}

void andropkg_bind_host_bridge(JNIEnv* env, jclass c) {
  static const JNINativeMethod kMethods[] = {
      {const_cast<char*>("nativeOpenApp"), const_cast<char*>("(Ljava/lang/String;)V"), reinterpret_cast<void*>(hb_open_app)},
      {const_cast<char*>("nativePickMedia"), const_cast<char*>("(IZZ)Z"), reinterpret_cast<void*>(hb_pick_media)},
      {const_cast<char*>("nativeCaptureMedia"), const_cast<char*>("(IZ)Z"), reinterpret_cast<void*>(hb_capture_media)},
  };
  if (env->RegisterNatives(c, kMethods, 3) != JNI_OK) {
    env->ExceptionClear();
    return;
  }
  env->GetJavaVM(&gVm);
  std::lock_guard<std::mutex> g(gLock);
  gBridge = static_cast<jclass>(env->NewGlobalRef(c));
  gMediaPicked = env->GetStaticMethodID(c, "onMediaPicked", "(I[Ljava/lang/String;)V");
}

// The host: the photo picker finished. `paths` are the chosen files (NULL/empty = cancelled),
// already copied into shared storage.
extern "C" __attribute__((visibility("default"))) void andropkg_media_picked(int request_id,
                                                                             const char* const* paths, int count) {
  JNIEnv* env = nullptr;
  jclass bridge;
  jmethodID method;
  {
    std::lock_guard<std::mutex> g(gLock);
    bridge = gBridge;
    method = gMediaPicked;
  }
  if (gVm == nullptr || bridge == nullptr || gVm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
  jobjectArray arr = env->NewObjectArray(count < 0 ? 0 : count, env->FindClass("java/lang/String"), nullptr);
  for (int i = 0; i < count; i++) {
    jstring s = env->NewStringUTF(paths[i] ? paths[i] : "");
    env->SetObjectArrayElement(arr, i, s);
    env->DeleteLocalRef(s);
  }
  env->CallStaticVoidMethod(bridge, method, request_id, arr);
  if (env->ExceptionCheck()) env->ExceptionClear();
  env->DeleteLocalRef(arr);
}
