// andropkg runtime — calls into the iOS host (dev.andropkg.system.HostBridge): what Android's
// system apps would do (pick a photo, open a page, share, choose a file) and iOS's screens do
// here. The host (host-app: main.mm, SystemApps.mm) defines the andropkg_host_* functions, found
// at run time; it answers a request through andropkg_media_picked. The Mac's dalvikvm has none
// of them.
//
// Tests, without a host:
//   ANDROPKG_TEST_CAPTURE=<file>             a copy of that file is what the camera took
//   ANDROPKG_TEST_HOST="<kind>=<a>,<b>;..."  the answers to requests by kind (none: closed), each
//                                            logged with its arguments; documents get their bookmarks;
//                                            for "signin", the pages that the browser would go to.
//                                            "<kind>@<ms>=..." answers after a while;
//                                            "<kind>=<first>|<second>|...": one after another;
//                                            "can-open=<scheme>,...": the schemes iOS has apps for
#include <dlfcn.h>
#import <Foundation/Foundation.h>

#include <jni.h>

#include <mutex>
#include <string>
#include <vector>

#include "attached_env.h"

extern "C" void andropkg_media_picked(int request_id, const char* const* answer, int count);
extern "C" char* andropkg_sign_in_goes_to(const char* url);

namespace {

JavaVM* gVm;
std::mutex gLock;
jclass gBridge;          // dev.andropkg.system.HostBridge (global)
jmethodID gMediaPicked;  // static void onMediaPicked(int, String[])
jmethodID gSignInGoesTo;  // static String signInGoesTo(String)

template <typename F>
F Host(const char* name) {
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}

// Through NSString: links and names have characters that modified UTF-8 spells differently.
NSString* Str(JNIEnv* env, jstring s) {
  if (s == nullptr) return @"";
  const jchar* c = env->GetStringChars(s, nullptr);
  NSString* r = [NSString stringWithCharacters:reinterpret_cast<const unichar*>(c) length:env->GetStringLength(s)];
  env->ReleaseStringChars(s, c);
  return r;
}
jstring JavaString(JNIEnv* env, NSString* s) {
  std::vector<unichar> c(s.length + 1);
  [s getCharacters:c.data() range:NSMakeRange(0, s.length)];
  return env->NewString(reinterpret_cast<const jchar*>(c.data()), static_cast<jsize>(s.length));
}

// nativeOpenApp(path): another installed app is to be opened (an app store's "Open"). One ART
// per process: the host asks, then relaunches into it.
void hb_open_app(JNIEnv* env, jclass, jstring jpath) {
  NSString* path = Str(env, jpath);
  auto open = Host<void (*)(const char*)>("andropkg_host_open_app");
  if (open == nullptr) {
    NSLog(@"andropkg: open app %@: not supported by this host", path);
    return;
  }
  open(path.UTF8String);
}

// nativePickMedia: the iOS photo picker. False where the host has none.
jboolean hb_pick_media(JNIEnv*, jclass, jint request_id, jboolean multiple, jboolean images_only) {
  auto pick = Host<void (*)(int, bool, bool)>("andropkg_host_pick_media");
  if (pick == nullptr) return JNI_FALSE;
  pick(static_cast<int>(request_id), multiple == JNI_TRUE, images_only == JNI_TRUE);
  return JNI_TRUE;
}

// nativeCaptureMedia: the iOS camera screen, for a photo or a video.
jboolean hb_capture_media(JNIEnv*, jclass, jint request_id, jboolean video) {
  if (const char* taken = getenv("ANDROPKG_TEST_CAPTURE")) {
    NSString* file = [NSTemporaryDirectory()
        stringByAppendingPathComponent:[NSUUID.UUID.UUIDString stringByAppendingPathExtension:@(taken).pathExtension]];
    [NSFileManager.defaultManager copyItemAtPath:@(taken) toPath:file error:nil];
    const char* path = file.fileSystemRepresentation;
    andropkg_media_picked(request_id, &path, 1);
    return JNI_TRUE;
  }
  auto capture = Host<void (*)(int, bool)>("andropkg_host_capture_media");
  if (capture == nullptr) return JNI_FALSE;
  capture(static_cast<int>(request_id), video == JNI_TRUE);
  return JNI_TRUE;
}

// ANDROPKG_TEST_HOST's answers to `kind`; nil without the variable.
NSArray<NSString*>* TestAnswer(NSString* kind, int* delay_ms = nullptr) {
  const char* test = getenv("ANDROPKG_TEST_HOST");
  if (test == nullptr) return nil;
  for (NSString* entry in [@(test) componentsSeparatedByString:@";"]) {
    NSRange eq = [entry rangeOfString:@"="];
    if (eq.location == NSNotFound) continue;
    NSArray<NSString*>* key = [[entry substringToIndex:eq.location] componentsSeparatedByString:@"@"];
    if (![key[0] isEqualToString:kind]) continue;
    if (delay_ms && key.count > 1) *delay_ms = key[1].intValue;
    NSArray<NSString*>* turns = [[entry substringFromIndex:eq.location + 1] componentsSeparatedByString:@"|"];
    static NSMutableDictionary<NSString*, NSNumber*>* asked = [NSMutableDictionary dictionary];
    NSUInteger turn = 0;
    if (turns.count > 1) {
      @synchronized(asked) {
        turn = MIN(asked[kind].unsignedIntegerValue, turns.count - 1);
        asked[kind] = @(turn + 1);
      }
    }
    return turns[turn].length || turns.count == 1 ? [turns[turn] componentsSeparatedByString:@","] : @[];
  }
  return @[];
}

// nativeRequest(id, kind, {"key=value", ...}): one of SystemIntents' requests.
jboolean hb_request(JNIEnv* env, jclass, jint request_id, jstring jkind, jobjectArray jargs) {
  @autoreleasepool {
    NSString* kind = Str(env, jkind);
    NSMutableArray<NSString*>* args = [NSMutableArray array];
    for (jsize i = 0; i < env->GetArrayLength(jargs); i++) {
      auto a = static_cast<jstring>(env->GetObjectArrayElement(jargs, i));
      [args addObject:Str(env, a)];
      env->DeleteLocalRef(a);
    }
    int delay_ms = 0;
    if (NSArray<NSString*>* test = TestAnswer(kind, &delay_ms)) {
      NSLog(@"andropkg: host request %@ %@", kind, [args componentsJoinedByString:@" "]);
      std::vector<std::string> answer;
      for (NSString* a in test) {
        answer.push_back(a.UTF8String);
        if ([kind containsString:@"document"] || [kind isEqualToString:@"open-tree"]) {
          NSData* bookmark = [[NSURL fileURLWithPath:a] bookmarkDataWithOptions:0 includingResourceValuesForKeys:nil
                                                                  relativeToURL:nil error:nil];
          answer.push_back([bookmark base64EncodedStringWithOptions:0].UTF8String ?: "");
        }
      }
      dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay_ms * NSEC_PER_MSEC),
                     dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), ^{
                       std::vector<const char*> c;
                       for (const std::string& a : answer) {
                         if ([kind isEqualToString:@"signin"]) {
                           char* to = andropkg_sign_in_goes_to(a.c_str());
                           NSLog(@"andropkg: the browser at %s: %s", a.c_str(), to ?: "goes on");
                           bool back = to != nullptr && strcmp(to, "app") == 0;
                           free(to);
                           if (!back) continue;
                         }
                         c.push_back(a.c_str());
                       }
                       andropkg_media_picked(request_id, c.data(), static_cast<int>(c.size()));
                     });
      return JNI_TRUE;
    }
    auto request = Host<void (*)(int, const char*, const char* const*, int)>("andropkg_host_request");
    if (request == nullptr) return JNI_FALSE;
    std::vector<const char*> c;
    for (NSString* a in args) c.push_back(a.UTF8String ?: "");  // (NULL: half a surrogate pair; the host copies them)
    request(static_cast<int>(request_id), kind.UTF8String, c.data(), static_cast<int>(c.size()));
    return JNI_TRUE;
  }
}

// nativeCanOpen(url): whether iOS has an app for the link.
jboolean hb_can_open(JNIEnv* env, jclass, jstring jurl) {
  @autoreleasepool {
    NSString* url = Str(env, jurl);
    if (NSArray<NSString*>* schemes = TestAnswer(@"can-open")) {
      return [schemes containsObject:[url componentsSeparatedByString:@":"].firstObject];
    }
    auto can_open = Host<bool (*)(const char*)>("andropkg_host_can_open");
    return can_open != nullptr && can_open(url.UTF8String ?: "");
  }
}

// nativeOpenBookmark(base64): the file of a security-scoped bookmark (the host made it when the
// user chose the file), accessible from now on; its path, or null if it is gone.
jstring hb_open_bookmark(JNIEnv* env, jclass, jstring jbookmark) {
  @autoreleasepool {
    NSData* data = [[NSData alloc] initWithBase64EncodedString:Str(env, jbookmark) options:0];
    if (data == nil) return nullptr;
    BOOL stale = NO;
    NSError* error = nil;
    NSURL* url = [NSURL URLByResolvingBookmarkData:data options:0 relativeToURL:nil bookmarkDataIsStale:&stale error:&error];
    if (url == nil) {
      NSLog(@"andropkg: a document is no longer there: %@", error);
      return nullptr;
    }
    [url startAccessingSecurityScopedResource];  // (until the process ends; NO for the app's own files)
    return JavaString(env, url.path);
  }
}

// nativeSystemBars(status, navigation, darkIcons): what the app in front shows of the system bars.
void hb_system_bars(JNIEnv*, jclass, jboolean status, jboolean navigation, jboolean dark_icons) {
  auto set = Host<void (*)(bool, bool, bool)>("andropkg_host_system_bars");
  if (set != nullptr) set(status == JNI_TRUE, navigation == JNI_TRUE, dark_icons == JNI_TRUE);
}

// nativeShortcuts(items, app): the quick actions of the icon on the home screen.
void hb_shortcuts(JNIEnv* env, jclass, jstring items, jstring app) {
  @autoreleasepool {
    if (auto set = Host<void (*)(const char*, const char*)>("andropkg_host_shortcuts")) set(Str(env, items).UTF8String, Str(env, app).UTF8String);
  }
}

// nativeKeepRunning: something is to be finished if the app goes to the background now.
void hb_keep_running(JNIEnv*, jclass, jboolean on) {
  if (getenv("ANDROPKG_LOG_MEDIA")) NSLog(@"andropkg: keep running: %d", on);
  if (auto keep = Host<void (*)(bool)>("andropkg_host_keep_running")) keep(on == JNI_TRUE);
}

}  // namespace

void andropkg_bind_host_bridge(JNIEnv* env, jclass c) {
#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
  static const JNINativeMethod kMethods[] = {
      M("nativeOpenApp", "(Ljava/lang/String;)V", hb_open_app),
      M("nativePickMedia", "(IZZ)Z", hb_pick_media),
      M("nativeCaptureMedia", "(IZ)Z", hb_capture_media),
      M("nativeRequest", "(ILjava/lang/String;[Ljava/lang/String;)Z", hb_request),
      M("nativeCanOpen", "(Ljava/lang/String;)Z", hb_can_open),
      M("nativeSystemBars", "(ZZZ)V", hb_system_bars),
      M("nativeShortcuts", "(Ljava/lang/String;Ljava/lang/String;)V", hb_shortcuts),
      M("nativeKeepRunning", "(Z)V", hb_keep_running),
      M("nativeOpenBookmark", "(Ljava/lang/String;)Ljava/lang/String;", hb_open_bookmark),
  };
#undef M
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionClear();
    return;
  }
  env->GetJavaVM(&gVm);
  std::lock_guard<std::mutex> g(gLock);
  gBridge = static_cast<jclass>(env->NewGlobalRef(c));
  gMediaPicked = env->GetStaticMethodID(c, "onMediaPicked", "(I[Ljava/lang/String;)V");
  gSignInGoesTo = env->GetStaticMethodID(c, "signInGoesTo", "(Ljava/lang/String;)Ljava/lang/String;");
}

// The host's browser, not on the main thread: what to do with a link that a page goes to. NULL:
// go there; "app": it is the app's, the sign-in is done; "none"; or another page. To be freed.
extern "C" __attribute__((visibility("default"))) char* andropkg_sign_in_goes_to(const char* url) {
  jclass bridge;
  jmethodID method;
  {
    std::lock_guard<std::mutex> g(gLock);
    bridge = gBridge;
    method = gSignInGoesTo;
  }
  if (bridge == nullptr) return nullptr;
  AttachedEnv env(gVm);
  if (!env) return nullptr;
  @autoreleasepool {
    jstring link = JavaString(env.get(), @(url) ?: @"");
    auto to = static_cast<jstring>(env->CallStaticObjectMethod(bridge, method, link));
    env->DeleteLocalRef(link);
    if (to == nullptr) return nullptr;
    char* r = strdup(Str(env.get(), to).UTF8String ?: "");
    env->DeleteLocalRef(to);
    return r;
  }
}

// The host: a request is answered (NULL/0: cancelled). For the photo picker and the camera, the
// files; for others, what SystemIntents expects.
extern "C" __attribute__((visibility("default"))) void andropkg_media_picked(int request_id, const char* const* answer,
                                                                             int count) {
  jclass bridge;
  jmethodID method;
  {
    std::lock_guard<std::mutex> g(gLock);
    bridge = gBridge;
    method = gMediaPicked;
  }
  if (bridge == nullptr) return;
  AttachedEnv env(gVm);
  if (!env) return;
  jclass string = env->FindClass("java/lang/String");
  jobjectArray arr = env->NewObjectArray(count < 0 ? 0 : count, string, nullptr);
  env->DeleteLocalRef(string);
  for (int i = 0; i < count; i++) {
    jstring s = JavaString(env.get(), @(answer[i] ?: "") ?: @"");
    env->SetObjectArrayElement(arr, i, s);
    env->DeleteLocalRef(s);
  }
  env->CallStaticVoidMethod(bridge, method, request_id, arr);
  env->DeleteLocalRef(arr);
}
