// andropkg runtime — Android notifications as iOS (or macOS) notifications
// (dev.andropkg.system.HostNotifications).
//
// An app's notification becomes a local notification of the host (UNUserNotificationCenter):
// title, text, a picture, a group, buttons (a category for each set of them), an answer to type.
// What the user does with it comes back through andropkg_notification_answered, also when iOS
// started the host for it. The permission is asked for when the app does
// (POST_NOTIFICATIONS), or with its first notification.
//
// Tests (and the Mac's dalvikvm, which has no app bundle): ANDROPKG_TEST_NOTIFICATIONS=1, "ask"
// (not allowed until asked for) or "denied". Nothing is shown; what would be is logged as JSON.
// "provisional", on a phone: iOS's own notifications, without its question and without a sound.
#import <Foundation/Foundation.h>
#import <ImageIO/ImageIO.h>
#import <UserNotifications/UserNotifications.h>

#include <jni.h>

#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "attached_env.h"
#include "host_permissions.h"
#include "objc_log.h"

using andropkg_permissions::kNotifications;

namespace {

JavaVM* gVm;
jclass gNotifications;  // dev.andropkg.system.HostNotifications (global)
jmethodID gAnswered;    // static void answered(String key, int action, String text)
std::mutex gLock;
struct Answer {
  NSString *key, *text;  // text: nil unless something was typed
  int action;            // -1: opened, -2: swiped away, else the button
};
std::vector<Answer> gPending;  // from before the runtime was up
NSString* gLast;               // the last one posted (tests)

std::atomic<long> gStatus{-1};  // UNAuthorizationStatus
std::atomic<bool> gTestAsked{false};

NSString* Str(JNIEnv* env, jstring s) {
  if (s == nullptr) return @"";
  const jchar* c = env->GetStringChars(s, nullptr);
  NSString* r = [NSString stringWithCharacters:reinterpret_cast<const unichar*>(c) length:env->GetStringLength(s)];
  env->ReleaseStringChars(s, c);
  return r;
}

bool Provisional() {
  const char* v = getenv("ANDROPKG_TEST_NOTIFICATIONS");
  return v != nullptr && strcmp(v, "provisional") == 0 && NSBundle.mainBundle.bundleIdentifier != nil;
}

const char* TestValue() {
  const char* v = getenv("ANDROPKG_TEST_NOTIFICATIONS");
  // UNUserNotificationCenter needs an app bundle: a plain process would throw.
  if (v == nullptr && NSBundle.mainBundle.bundleIdentifier == nil) return "1";
  return Provisional() ? nullptr : v;
}

UNUserNotificationCenter* Center() { return UNUserNotificationCenter.currentNotificationCenter; }

void Refresh(void (^then)(void)) {
  [Center() getNotificationSettingsWithCompletionHandler:^(UNNotificationSettings* s) {
    gStatus = s.authorizationStatus;
    if (then) then();
  }];
}

long Status() {
  if (gStatus.load() < 0) {
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    Refresh(^{ dispatch_semaphore_signal(done); });
    dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC));
  }
  return gStatus.load();
}

// iOS asks the user, the first time (a notification added before the answer fails).
void WhenAuthorized(void (^post)(BOOL allowed)) {
  [Center() requestAuthorizationWithOptions:(UNAuthorizationOptionAlert | UNAuthorizationOptionSound |
                                             UNAuthorizationOptionBadge |
                                             (Provisional() ? UNAuthorizationOptionProvisional : 0))
                          completionHandler:^(BOOL granted, NSError* error) {
                            if (error) ALog(@"notifications not allowed (%@)", error);
                            Refresh(^{ post(granted); });
                          }];
}

NSString* Identifier(NSString* key) { return [@"andropkg." stringByAppendingString:key]; }

// The category with these buttons: iOS keeps the sets of buttons apart from the notifications.
NSString* CategoryFor(NSArray<NSDictionary*>* buttons) {
  static NSMutableDictionary<NSString*, UNNotificationCategory*>* categories;
  static dispatch_once_t once;
  dispatch_once(&once, ^{ categories = [NSMutableDictionary dictionary]; });
  NSData* json = [NSJSONSerialization dataWithJSONObject:buttons options:NSJSONWritingSortedKeys error:nil];
  NSString* name = [NSString stringWithFormat:@"andropkg.%lx.%lu", (unsigned long)[[NSString alloc]
      initWithData:json encoding:NSUTF8StringEncoding].hash, (unsigned long)buttons.count];
  @synchronized(categories) {
    if (categories[name]) return name;
    NSMutableArray<UNNotificationAction*>* actions = [NSMutableArray array];
    for (NSDictionary* b in buttons) {
      UNNotificationActionOptions o = UNNotificationActionOptionNone;
      if ([b[@"opens"] boolValue]) o |= UNNotificationActionOptionForeground;
      if ([b[@"deletes"] boolValue]) o |= UNNotificationActionOptionDestructive;
      if ([b[@"locked"] boolValue]) o |= UNNotificationActionOptionAuthenticationRequired;
      NSString* ident = [NSString stringWithFormat:@"%lu", (unsigned long)actions.count];
      [actions addObject:b[@"answer"] ? [UNTextInputNotificationAction actionWithIdentifier:ident title:b[@"title"]
                                                                                   options:o
                                                                      textInputButtonTitle:b[@"title"]
                                                                      textInputPlaceholder:b[@"answer"]]
                                      : [UNNotificationAction actionWithIdentifier:ident title:b[@"title"] options:o]];
    }
    categories[name] = [UNNotificationCategory categoryWithIdentifier:name actions:actions intentIdentifiers:@[]
                                                              options:UNNotificationCategoryOptionCustomDismissAction];
    [Center() setNotificationCategories:[NSSet setWithArray:categories.allValues]];
  }
  return name;
}

void LogDelivered() {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC), dispatch_get_main_queue(), ^{
    [Center() getDeliveredNotificationsWithCompletionHandler:^(NSArray<UNNotification*>* all) {
      for (UNNotification* n in all) {
        UNNotificationContent* c = n.request.content;
        ALog(@"iOS shows %@: %@, %@, %@, %lu picture(s), category %@, thread %@, badge %@", n.request.identifier,
              c.title, c.subtitle, c.body, (unsigned long)c.attachments.count, c.categoryIdentifier, c.threadIdentifier, c.badge);
      }
    }];
  });
}

void n_post(JNIEnv* env, jclass, jstring json) {
  @autoreleasepool {
    NSString* text = Str(env, json);
    NSDictionary* n = [NSJSONSerialization JSONObjectWithData:[text dataUsingEncoding:NSUTF8StringEncoding] options:0
                                                        error:nil];
    if (!n) return;
    {
      std::lock_guard<std::mutex> g(gLock);
      gLast = n[@"key"];
    }
    NSURL* picture = n[@"picture"] ? [NSURL fileURLWithPath:n[@"picture"]] : nil;
    if (const char* test = TestValue()) {
      NSMutableDictionary* shown = [n mutableCopy];
      [shown removeObjectForKey:@"app"];
      if (picture) {
        CGImageSourceRef src = CGImageSourceCreateWithURL((__bridge CFURLRef)picture, nullptr);
        NSDictionary* p = src ? CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(src, 0, nullptr)) : nil;
        if (src) CFRelease(src);
        shown[@"picture"] = [NSString stringWithFormat:@"%@x%@", p[@"PixelWidth"], p[@"PixelHeight"]];
        [NSFileManager.defaultManager removeItemAtURL:picture error:nil];
      }
      if (strcmp(test, "denied") == 0) return;
      gTestAsked = true;
      NSData* d = [NSJSONSerialization dataWithJSONObject:shown options:NSJSONWritingSortedKeys | NSJSONWritingWithoutEscapingSlashes
                                                    error:nil];
      ALog(@"notification %@", [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding]);
      return;
    }
    UNMutableNotificationContent* c = [UNMutableNotificationContent new];
    c.title = n[@"title"] ?: @"";
    c.subtitle = n[@"subtitle"] ?: @"";
    c.body = n[@"body"] ?: @"";
    c.badge = n[@"badge"];
    if (n[@"thread"]) c.threadIdentifier = n[@"thread"];
    if ([n[@"sound"] boolValue]) c.sound = UNNotificationSound.defaultSound;
    c.interruptionLevel = [n[@"passive"] boolValue] ? UNNotificationInterruptionLevelPassive : UNNotificationInterruptionLevelActive;
    c.userInfo = @{@"andropkg.key" : n[@"key"], @"andropkg.app" : n[@"app"] ?: @""};
    if (picture) {  // (iOS moves the file into its own store)
      NSError* error = nil;
      UNNotificationAttachment* a = [UNNotificationAttachment attachmentWithIdentifier:@"picture" URL:picture options:nil
                                                                                 error:&error];
      if (a) c.attachments = @[ a ];
      else ALog(@"a notification's picture: %@", error);
    }
    WhenAuthorized(^(BOOL allowed) {
      if (!allowed) return;
      c.categoryIdentifier = CategoryFor(n[@"actions"] ?: @[]);
      [Center() addNotificationRequest:[UNNotificationRequest requestWithIdentifier:Identifier(n[@"key"]) content:c trigger:nil]
                 withCompletionHandler:^(NSError* error) {
                   if (error) ALog(@"notification: %@", error);
                   if (getenv("ANDROPKG_LOG_MEDIA")) LogDelivered();
                 }];
    });
  }
}

void n_cancel(JNIEnv* env, jclass, jstring jkey, jint badge) {
  NSString* key = Str(env, jkey);
  if (TestValue()) {
    ALog(@"notification %@ gone, badge %d", key, badge);
    return;
  }
  [Center() removeDeliveredNotificationsWithIdentifiers:@[ Identifier(key) ]];
  [Center() removePendingNotificationRequestsWithIdentifiers:@[ Identifier(key) ]];
  if (gStatus.load() == UNAuthorizationStatusAuthorized) [Center() setBadgeCount:badge withCompletionHandler:nil];
}

// nativeSchedule: shown by iOS at that time, whatever the app does then; 0: taken back.
void n_schedule(JNIEnv* env, jclass, jstring jkey, jstring jtitle, jstring jbody, jlong when) {
  NSString *key = Str(env, jkey), *title = Str(env, jtitle), *body = Str(env, jbody);
  if (TestValue()) {
    if (when != 0) ALog(@"scheduled notification %@: %@, %@", key, title, body);
    return;
  }
  [Center() removePendingNotificationRequestsWithIdentifiers:@[ Identifier(key) ]];
  if (when == 0 || gStatus.load() != UNAuthorizationStatusAuthorized) return;  // (no question while it goes to the back)
  UNMutableNotificationContent* c = [UNMutableNotificationContent new];
  c.title = title;
  c.body = body;
  c.sound = UNNotificationSound.defaultSound;
  NSTimeInterval wait = MAX(1, when / 1000.0 - NSDate.date.timeIntervalSince1970);
  [Center() addNotificationRequest:[UNNotificationRequest
                                       requestWithIdentifier:Identifier(key) content:c
                                       trigger:[UNTimeIntervalNotificationTrigger triggerWithTimeInterval:wait repeats:NO]]
             withCompletionHandler:nil];
}

void Deliver(const Answer& a) {
  AttachedEnv env(gVm);
  if (!env) return;
  auto java = [&](NSString* s) -> jstring {
    if (s == nil) return nullptr;
    std::vector<unichar> c(s.length + 1);
    [s getCharacters:c.data() range:NSMakeRange(0, s.length)];
    return env->NewString(reinterpret_cast<const jchar*>(c.data()), static_cast<jsize>(s.length));
  };
  jstring key = java(a.key), text = java(a.text);
  env->CallStaticVoidMethod(gNotifications, gAnswered, key, static_cast<jint>(a.action), text);
  env->DeleteLocalRef(key);
  if (text) env->DeleteLocalRef(text);
}

void Answered(const Answer& a) {
  {
    std::lock_guard<std::mutex> g(gLock);
    if (gNotifications == nullptr) {
      gPending.push_back(a);
      return;
    }
  }
  const Answer copy = a;  // (a block keeps a reference as it is)
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ Deliver(copy); });
}

}  // namespace

// ---- the permission (host_permissions.mm)

bool andropkg_notifications_allowed() {
  if (const char* v = TestValue()) return strcmp(v, "denied") != 0 && (strcmp(v, "ask") != 0 || gTestAsked);
  long s = Status();
  return s == UNAuthorizationStatusAuthorized || (Provisional() && s == UNAuthorizationStatusProvisional);
}

bool andropkg_notifications_denied() {
  if (const char* v = TestValue()) return strcmp(v, "denied") == 0;
  return Status() == UNAuthorizationStatusDenied;
}

void andropkg_notifications_ask() {
  if (TestValue()) {
    gTestAsked = true;
    andropkg_permissions::Answered(kNotifications);
    return;
  }
  WhenAuthorized(^(BOOL) { andropkg_permissions::Answered(kNotifications); });
}

// The app is in front again: the user may have been in iOS's settings.
void andropkg_notifications_refresh() {
  if (!TestValue()) Refresh(nil);
}

// Called once the services' classes are loadable (andropkg_media_bind_services).
void andropkg_bind_notifications(JNIEnv* env, jclass c) {
  static const JNINativeMethod kMethods[] = {
      {const_cast<char*>("nativePost"), const_cast<char*>("(Ljava/lang/String;)V"), reinterpret_cast<void*>(n_post)},
      {const_cast<char*>("nativeCancel"), const_cast<char*>("(Ljava/lang/String;I)V"), reinterpret_cast<void*>(n_cancel)},
      {const_cast<char*>("nativeSchedule"),
       const_cast<char*>("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;J)V"),
       reinterpret_cast<void*>(n_schedule)},
  };
  if (env->RegisterNatives(c, kMethods, 3) != JNI_OK) {
    env->ExceptionClear();
    return;
  }
  env->GetJavaVM(&gVm);
  if (!TestValue()) {
    Refresh(^{ if (getenv("ANDROPKG_LOG_MEDIA")) ALog(@"notifications: status %ld", gStatus.load()); });
  }
  std::vector<Answer> pending;
  {
    std::lock_guard<std::mutex> g(gLock);
    gNotifications = static_cast<jclass>(env->NewGlobalRef(c));
    gAnswered = env->GetStaticMethodID(c, "answered", "(Ljava/lang/String;ILjava/lang/String;)V");
    pending.swap(gPending);
  }
  for (const Answer& a : pending) Answered(a);
}

// The host: the user opened a notification posted above (action -1), swiped it away (-2) or
// pressed one of its buttons (0...), with what they typed (or NULL).
extern "C" __attribute__((visibility("default"))) void andropkg_notification_answered(const char* key, int action,
                                                                                       const char* text) {
  Answered({@(key ?: "") ?: @"", text ? @(text) : nil, action});
}

// ANDROPKG_TEST_SCRIPT's "notify KEY|last open|dismiss|N [answer]".
extern "C" void andropkg_test_notify(const char* arg) {
  NSArray<NSString*>* p = [@(arg) componentsSeparatedByString:@" "];
  if (p.count < 2) return;
  NSString* key = p[0];
  if ([key isEqualToString:@"last"]) {
    std::lock_guard<std::mutex> g(gLock);
    key = gLast ?: @"";
  }
  NSString* text = p.count > 2 ? [[p subarrayWithRange:NSMakeRange(2, p.count - 2)] componentsJoinedByString:@" "] : nil;
  Answered({key, text, [p[1] isEqualToString:@"open"] ? -1 : [p[1] isEqualToString:@"dismiss"] ? -2 : p[1].intValue});
}
