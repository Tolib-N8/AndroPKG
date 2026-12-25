// andropkg runner (M1): boots ART + Android 14 libcore inside an iOS app and runs a dex's
// main(). Output goes to stdout (devicectl --console) and to the screen.
#import <UserNotifications/UserNotifications.h>
#import "Compiler.h"
#import "Launcher.h"
#import "Runtime.h"
#import "InputDevices.h"
#import "Keyboard.h"
#import "PhoneNetwork.h"
#import "Sensors.h"
#import <QuartzCore/CAMetalLayer.h>
#import <UIKit/UIGestureRecognizerSubclass.h>
#import <UIKit/UIKit.h>
#import <WebKit/WebKit.h>

#include <sys/resource.h>
#include <dlfcn.h>
#include <mach/mach.h>
#include <os/proc.h>
#include <jni.h>
#include <pthread.h>
#include <sys/stat.h>

#include <algorithm>
#include <map>
#include <string>
#include <vector>

static NSString* g_status = @"starting ART…";
static UILabel* g_status_label;  // shown until the first frame
static CFAbsoluteTime g_run_started;  // when the VM started to start
static int g_exit_code = 1;
// The screen the Android display maps to (read on the main thread before ART starts).
static int g_screen_w = 1080, g_screen_h = 2400, g_screen_dpi = 420;
static int g_inset_top = 0, g_inset_bottom = 0;  // safe area, pixels
static int g_cutout = 0;             // the Dynamic Island or notch: that much of the inset
static int g_landscape_bottom = 0;   // the inset of the home indicator, held sideways

static void Log(NSString* s) {
  printf("[ART-RUNNER] %s\n", s.UTF8String);
  fflush(stdout);
}

// ---- Android window frames -> screen ----------------------------------------------------
// The Android display is the native screen (same pixel size), so a frame maps 1:1.
static UIImageView* g_frame_view;
// The runtime renders with Metal and presents to this layer (over g_frame_view's image, which
// then stays empty); frames reach FrameSink only when they are kept (ANDROPKG_KEEP_FRAME: the first
// one). ANDROPKG_NO_GPU: CPU.
static CAMetalLayer* g_metal_layer;
static bool GpuRendering() {
  static const bool on = getenv("ANDROPKG_NO_GPU") == nullptr;
  return on;
}
static void (*g_inject_touch)(int action, float x, float y);
static void (*g_inject_pointer)(int action, int id, float x, float y, int64_t time);  // multi-touch
static void (*g_inject_key)(int action, int keycode);
static void* (*g_web_at)(float x, float y);  // the web page there, below the frame (runtime/graphics/web_layers.h)
static void (*g_touching_web)(void* view);

// Touches on the Android window, in window pixels (MotionEvent actions; first finger only
// until multi-touch lands).
@interface AndroidWindowView : UIImageView
@end

// A view backed by a CAMetalLayer (GPU rendering).
@interface MetalView : UIView
@end
@implementation MetalView
+ (Class)layerClass {
  return [CAMetalLayer class];
}
@end

// The touches on a web page, which gets them itself, for Android too: a list around the page
// scrolls with them, the app listens to them. What Android uses, the runtime takes from the page.
@interface WebTouches : UIGestureRecognizer
- (void)cancel;
@end
static NSHashTable<WebTouches*>* g_web_touches;
static UIGestureRecognizer* g_back;  // (edgeSwipe:)

@implementation AndroidWindowView {
  NSMapTable<UITouch*, NSNumber*>* _fingers;  // each touch's pointer id while it is down
}
// A point of the view on the Android display (g_screen_w x g_screen_h pixels, as turned), which it shows scaled.
- (CGPoint)pixels:(CGPoint)p {
  return CGPointMake(p.x * g_screen_w / self.bounds.size.width, p.y * g_screen_h / self.bounds.size.height);
}
- (void)send:(int)action touch:(UITouch*)t event:(UIEvent*)event {
  if (self.hidden || AndropkgSendPointer(t, event, action, [self pixels:[t locationInView:self]])) return;
  if (!_fingers) _fingers = [NSMapTable weakToStrongObjectsMapTable];
  NSNumber* finger = [_fingers objectForKey:t];
  if (action == 0 && !finger) {  // the smallest id no other finger uses
    int id = 0;
    for (BOOL taken = YES; taken; id += taken) {
      taken = NO;
      for (UITouch* other in _fingers) taken |= [_fingers objectForKey:other].intValue == id;
    }
    finger = @(id);
    [_fingers setObject:finger forKey:t];
  }
  if (!finger) return;
  CGPoint p = [self pixels:[t locationInView:self]];
  float x = static_cast<float>(p.x), y = static_cast<float>(p.y);
  if (g_inject_pointer) {
    // The screen feels for a finger more often than it tells the app: those places too, for as long as
    // there is one finger (with more, each of them would have its own times).
    if (action == 2 && _fingers.count == 1) {
      for (UITouch* c in [event coalescedTouchesForTouch:t]) {
        if (c.timestamp >= t.timestamp) continue;
        CGPoint q = [self pixels:[c locationInView:self]];
        g_inject_pointer(2, finger.intValue, static_cast<float>(q.x), static_cast<float>(q.y),
                         static_cast<int64_t>(c.timestamp * 1e9));
      }
    }
    g_inject_pointer(action, finger.intValue, x, y, static_cast<int64_t>(t.timestamp * 1e9));
  } else if (g_inject_touch && finger.intValue == 0) {
    g_inject_touch(action, x, y);
  }
  if (action == 1 || action == 3) [_fingers removeObjectForKey:t];
}
// Over a web page the touch is the page's (which lies below this view), and Android's too: see WebTouches.
- (UIView*)hitTest:(CGPoint)p withEvent:(UIEvent*)e {
  UIView* hit = [super hitTest:p withEvent:e];
  if (hit != self || !g_web_at) return hit;
  CGPoint at = [self pixels:p];
  UIView* page = (__bridge UIView*)g_web_at(static_cast<float>(at.x), static_cast<float>(at.y));
  return page ? [page hitTest:[self convertPoint:p toView:page] withEvent:e] ?: hit : hit;
}
// The iOS back gesture (swipe from the left edge) is Android's BACK key.
- (void)edgeSwipe:(UIScreenEdgePanGestureRecognizer*)g {
  if (g.state == UIGestureRecognizerStateBegan) {  // (this view's own touches are cancelled by iOS)
    for (WebTouches* w in g_web_touches) [w cancel];
  }
  if (g.state == UIGestureRecognizerStateEnded && g_inject_key) {
    g_inject_key(0, 4 /* KEYCODE_BACK */);
    g_inject_key(1, 4);
  }
}
- (void)touchesBegan:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e {
  for (UITouch* t in touches) [self send:0 touch:t event:e];
}
- (void)touchesMoved:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e {
  for (UITouch* t in touches) [self send:2 touch:t event:e];
}
- (void)touchesEnded:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e {
  for (UITouch* t in touches) [self send:1 touch:t event:e];
}
- (void)touchesCancelled:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e {
  for (UITouch* t in touches) [self send:3 touch:t event:e];
}
@end

@implementation WebTouches {
  NSMutableSet<UITouch*>* _down;
}
- (void)tell:(int)action touches:(NSSet<UITouch*>*)touches event:(UIEvent*)e {
  if (!_down) _down = [NSMutableSet set];
  if (g_touching_web) g_touching_web((__bridge void*)self.view);
  for (UITouch* t in touches) {
    if (action == 0) {
      [_down addObject:t];
    } else if (![_down containsObject:t]) {
      continue;
    }
    [static_cast<AndroidWindowView*>(g_frame_view) send:action touch:t event:e];
    if (action == 1 || action == 3) [_down removeObject:t];
  }
  if (g_touching_web) g_touching_web(nullptr);
  if (_down.count == 0 && action != 0) self.state = UIGestureRecognizerStateFailed;  // it never is a gesture
}
- (void)cancel {
  if (_down.count) [self tell:3 touches:[_down copy] event:nil];
}
- (void)reset {
  [super reset];
  [_down removeAllObjects];
}
- (void)touchesBegan:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e { [self tell:0 touches:touches event:e]; }
- (void)touchesMoved:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e { [self tell:2 touches:touches event:e]; }
- (void)touchesEnded:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e { [self tell:1 touches:touches event:e]; }
- (void)touchesCancelled:(NSSet<UITouch*>*)touches withEvent:(UIEvent*)e { [self tell:3 touches:touches event:e]; }
- (BOOL)canPreventGestureRecognizer:(UIGestureRecognizer*)g { return NO; }
- (BOOL)canBePreventedByGestureRecognizer:(UIGestureRecognizer*)g { return NO; }
@end

// (Called by the runtime, webview/wkwebview.mm.) A web page's view is seen now: below the frame,
// which has a hole there, or over it.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_web_view(void* view, void* web, bool below) {
  UIView* page = (__bridge UIView*)view;
  UIView* root = g_frame_view.superview;
  g_metal_layer.opaque = NO;
  if (below) {
    [root insertSubview:page belowSubview:g_frame_view];
  } else {
    [root insertSubview:page aboveSubview:g_frame_view];
  }
  if (!g_web_touches) g_web_touches = [NSHashTable weakObjectsHashTable];
  for (UIGestureRecognizer* g in page.gestureRecognizers) {
    if ([g isKindOfClass:WebTouches.class]) return;
  }
  WebTouches* touches = [WebTouches new];
  touches.cancelsTouchesInView = NO;
  touches.delaysTouchesBegan = touches.delaysTouchesEnded = NO;
  [page addGestureRecognizer:touches];
  [g_web_touches addObject:touches];
  [[(__bridge WKWebView*)web scrollView].panGestureRecognizer requireGestureRecognizerToFail:g_back];
}

// (Tests, "web x,y":) which view a touch at this point of the display is for.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_test_hit(float x, float y) {
  dispatch_async(dispatch_get_main_queue(), ^{
    CGPoint p = CGPointMake(x * g_frame_view.bounds.size.width / g_screen_w, y * g_frame_view.bounds.size.height / g_screen_h);
    UIView* hit = [g_frame_view.superview hitTest:[g_frame_view convertPoint:p toView:g_frame_view.superview] withEvent:nil];
    bool page = false, both = false;
    for (UIView* v = hit; v; v = v.superview) {
      page |= [v isKindOfClass:WKWebView.class];
      for (UIGestureRecognizer* g in v.gestureRecognizers) both |= [g isKindOfClass:WebTouches.class];
    }
    Log([NSString stringWithFormat:@"test: iOS gives it to %@%@", page ? @"the page" : @"Android", both ? @" and Android" : @""]);
  });
}

static void FirstFrame(int w, int h) {
  rusage used = {};
  getrusage(RUSAGE_SELF, &used);
  Log([NSString stringWithFormat:@"first frame %dx%d after %.0f ms (%.0f ms of processor time)", w, h,
                                 (CFAbsoluteTimeGetCurrent() - g_run_started) * 1000,
                                 (used.ru_utime.tv_sec + used.ru_stime.tv_sec) * 1e3 +
                                     (used.ru_utime.tv_usec + used.ru_stime.tv_usec) / 1e3]);
}

static void FrameSink(const void* rgba, int w, int h, int stride, void*) {
  // Runs on the app's UI thread (an ART thread, no run loop): drain per frame.
  @autoreleasepool {
  static int frames = 0;
  if (frames++ == 0) FirstFrame(w, h);
  if (rgba == nullptr) {  // g_metal_layer shows it
    dispatch_async(dispatch_get_main_queue(), ^{
      g_frame_view.hidden = NO;
      g_status_label.hidden = YES;
    });
    return;
  }
  CFDataRef data = CFDataCreate(nullptr, static_cast<const UInt8*>(rgba), static_cast<CFIndex>(stride) * h);
  if (data == nullptr) return;
  CGDataProviderRef provider = CGDataProviderCreateWithCFData(data);
  CGColorSpaceRef cs = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGImageRef cg = CGImageCreate(w, h, 8, 32, stride, cs,
                                kCGImageAlphaPremultipliedLast | kCGBitmapByteOrder32Big, provider,
                                nullptr, false, kCGRenderingIntentDefault);
  UIImage* image = [UIImage imageWithCGImage:cg];
  CGImageRelease(cg);
  CGColorSpaceRelease(cs);
  CGDataProviderRelease(provider);
  CFRelease(data);
  // Keep the first frame (scripts/runner-ios.sh pulls it for checking); with a test tap,
  // keep the latest so the result of the tap can be checked too.
  if (frames == 1 || getenv("ANDROPKG_TEST_TAP")) {
    NSString* caches = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, YES).firstObject;
    [UIImagePNGRepresentation(image) writeToFile:[caches stringByAppendingPathComponent:@"frame.png"] atomically:YES];
  }
  dispatch_async(dispatch_get_main_queue(), ^{
    if (!g_metal_layer) g_frame_view.image = image;  // with Metal the layer shows the frames
    g_frame_view.hidden = NO;
    g_status_label.hidden = YES;  // windows may be translucent: no "starting ART…" behind them
  });
  }
}

// ---- The screen's orientation ----------------------------------------------------------------
// The runtime decides which way up the Android display is, from what the app in front asks for
// and how the device is held (UIDevice: unchanged while iOS's portrait lock is on). Once the app
// has drawn itself for it, it has this controller turn the iOS screen, and shows the picture
// when that begins. iOS's status bar and home indicator follow Android's system bars.
static int g_rotation;  // Surface.ROTATION_*: 1: the device's top is to the left
static bool g_status_hidden, g_home_hidden, g_dark_icons;

static UIInterfaceOrientationMask OrientationMask() {
  switch (g_rotation) {
    case 1: return UIInterfaceOrientationMaskLandscapeRight;  // (named after the home button's side)
    case 2: return UIInterfaceOrientationMaskPortraitUpsideDown;
    case 3: return UIInterfaceOrientationMaskLandscapeLeft;
    default: return UIInterfaceOrientationMaskPortrait;
  }
}

static void ScreenTurned() {
  if (auto f = Runtime<void (*)()>("andropkg_display_turned")) f();
}

@interface AndroidViewController : UIViewController
@end
@implementation AndroidViewController
// Gets the keys of a hardware keyboard while there is no text field for them.
- (BOOL)canBecomeFirstResponder {
  return YES;
}
- (void)viewDidAppear:(BOOL)animated {
  [super viewDidAppear:animated];
  [self becomeFirstResponder];
}
- (void)pressesBegan:(NSSet<UIPress*>*)presses withEvent:(UIPressesEvent*)e {
  if (self.isFirstResponder) presses = AndropkgSendPresses(presses, YES, NO);
  if (presses.count) [super pressesBegan:presses withEvent:e];
}
- (void)pressesEnded:(NSSet<UIPress*>*)presses withEvent:(UIPressesEvent*)e {
  if (self.isFirstResponder) presses = AndropkgSendPresses(presses, NO, NO);
  if (presses.count) [super pressesEnded:presses withEvent:e];
}
- (void)pressesCancelled:(NSSet<UIPress*>*)presses withEvent:(UIPressesEvent*)e {
  if (self.isFirstResponder) presses = AndropkgSendPresses(presses, NO, NO);
  if (presses.count) [super pressesCancelled:presses withEvent:e];
}
- (UIInterfaceOrientationMask)supportedInterfaceOrientations {
  return OrientationMask();
}
- (void)viewWillTransitionToSize:(CGSize)size
       withTransitionCoordinator:(id<UIViewControllerTransitionCoordinator>)coordinator {
  [super viewWillTransitionToSize:size withTransitionCoordinator:coordinator];
  [coordinator animateAlongsideTransition:^(id<UIViewControllerTransitionCoordinatorContext>) {
    ScreenTurned();
    [NSNotificationCenter.defaultCenter postNotificationName:AndropkgScreenTurned object:nil];
  } completion:^(id<UIViewControllerTransitionCoordinatorContext>) {
    UIEdgeInsets safe = self.view.safeAreaInsets;
    CGSize size = self.view.bounds.size;
    Log([NSString stringWithFormat:@"screen turned: %.0fx%.0f, interface %ld, safe area %.0f,%.0f,%.0f,%.0f, drawable %.0fx%.0f",
                                   size.width, size.height,
                                   (long)self.view.window.windowScene.effectiveGeometry.interfaceOrientation, safe.left,
                                   safe.top, safe.right, safe.bottom, g_metal_layer.drawableSize.width,
                                   g_metal_layer.drawableSize.height]);
  }];
}
- (BOOL)prefersStatusBarHidden {
  return g_status_hidden;
}
- (UIStatusBarStyle)preferredStatusBarStyle {
  return g_dark_icons ? UIStatusBarStyleDarkContent : UIStatusBarStyleLightContent;
}
- (BOOL)prefersHomeIndicatorAutoHidden {
  return g_home_hidden;
}
- (UIRectEdge)preferredScreenEdgesDeferringSystemGestures {
  return g_home_hidden ? UIRectEdgeBottom | UIRectEdgeTop : UIRectEdgeNone;  // (a game's edges are its own)
}
@end
static AndroidViewController* g_android_controller;

// The runtime (any thread): the display has this rotation and size now.
static void DisplayTurned(int rotation, int w, int h) {
  dispatch_async(dispatch_get_main_queue(), ^{
    g_rotation = rotation;
    g_screen_w = w;
    g_screen_h = h;
    AndroidViewController* vc = g_android_controller;
    UIWindowScene* scene = vc.viewIfLoaded.window.windowScene;
    CGSize size = vc.viewIfLoaded.bounds.size;
    BOOL resized = scene && (size.width > size.height) != (w > h);
    Log([NSString stringWithFormat:@"display turned to %d: %dx%d", rotation * 90, w, h]);
    [vc setNeedsUpdateOfSupportedInterfaceOrientations];
    [scene requestGeometryUpdateWithPreferences:[[UIWindowSceneGeometryPreferencesIOS alloc]
                                                    initWithInterfaceOrientations:OrientationMask()]
                                   errorHandler:^(NSError* error) {
                                     Log([NSString stringWithFormat:@"the screen is not turned: %@", error]);
                                   }];
    if (!resized) ScreenTurned();  // nothing to wait for
  });
}

// (runtime/media/host_bridge.mm) What the app in front shows of Android's system bars.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_system_bars(bool status, bool navigation,
                                                                                        bool dark_icons) {
  dispatch_async(dispatch_get_main_queue(), ^{
    g_status_hidden = !status;
    g_home_hidden = !navigation;
    g_dark_icons = dark_icons;
    [g_android_controller setNeedsStatusBarAppearanceUpdate];
    [g_android_controller setNeedsUpdateOfHomeIndicatorAutoHidden];
    [g_android_controller setNeedsUpdateOfScreenEdgesDeferringSystemGestures];
  });
}

// ---- The phone's settings: Android's own (dev.andropkg.system.HostSettings) ------------------
static NSString* g_phone;  // as the runtime knows them

// (main thread)
static NSString* PhoneSettings() {
  NSMutableArray<NSString*>* locales = [NSMutableArray array];
  NSString* region = NSLocale.currentLocale.countryCode;
  for (NSString* tag in NSLocale.preferredLanguages) {  // (BCP 47; with the region, as a rule)
    BOOL whole = [NSLocale localeWithLocaleIdentifier:tag].countryCode != nil || region == nil;
    [locales addObject:whole ? tag : [NSString stringWithFormat:@"%@-%@", tag, region]];
  }
  [NSTimeZone resetSystemTimeZone];
  NSString* hours = [NSDateFormatter dateFormatFromTemplate:@"j" options:0 locale:NSLocale.currentLocale];
  UITraitCollection* t = UIScreen.mainScreen.traitCollection;
  // Text sizes as Android's: 1 is iOS's default, up to 2 with the accessibility sizes.
  CGFloat body = [[UIFontMetrics metricsForTextStyle:UIFontTextStyleBody] scaledValueForValue:100
                                                              compatibleWithTraitCollection:t] / 100;
  // (Low power mode shows 60 pictures a second. ANDROPKG_HZ: to compare.)
  NSInteger most = UIScreen.mainScreen.maximumFramesPerSecond, hz = most;
  if (NSProcessInfo.processInfo.lowPowerModeEnabled) hz = MIN(hz, 60);
  if (const char* test = getenv("ANDROPKG_HZ")) hz = MIN(MAX(atoi(test), 30), most);
  return [NSString stringWithFormat:@"locales=%@ zone=%@ hour24=%d night=%d font=%.2f bold=%d hz=%ld/%ld%@",
                                    [locales componentsJoinedByString:@","], NSTimeZone.systemTimeZone.name,
                                    [hours rangeOfString:@"a"].location == NSNotFound,
                                    t.userInterfaceStyle == UIUserInterfaceStyleDark, MIN(MAX(body, 0.85), 2.0),
                                    t.legibilityWeight == UILegibilityWeightBold, static_cast<long>(hz),
                                    static_cast<long>(most), AndropkgInputSettings()];
}

static void PhoneChanged() {
  auto tell = Runtime<void (*)(const char*)>("andropkg_phone_changed");
  if (!tell || !g_phone || getenv("ANDROPKG_TEST_PHONE")) return;
  NSString* now = PhoneSettings();
  if ([now isEqualToString:g_phone]) return;
  g_phone = now;
  Log([@"phone settings: " stringByAppendingString:now]);
  tell(now.UTF8String);
}

// The network, which apps are told of with the settings. (ANDROPKG_TEST_PHONE may have "net=...".)
static void WithRuntime(const char* name, void (^use)(void* function));
static NSString* g_net;  // (under @synchronized of NSProcessInfo.processInfo)
static dispatch_semaphore_t g_net_known;

static void WatchNetwork() {
  const char* test = getenv("ANDROPKG_TEST_PHONE");
  if (g_net_known || (test && strstr(test, "net="))) return;
  g_net_known = dispatch_semaphore_create(0);
  AndropkgWatchNetwork(^(NSString* net) {
    bool first;
    @synchronized(NSProcessInfo.processInfo) {
      first = g_net == nil;
      g_net = net;
    }
    Log([@"network: " stringByAppendingString:[net componentsSeparatedByString:@",if="].firstObject]);
    if (first) dispatch_semaphore_signal(g_net_known);
    dispatch_async(dispatch_get_main_queue(), ^{  // (told twice what it knows, the runtime does nothing)
      WithRuntime("andropkg_phone_changed", ^(void* f) { reinterpret_cast<void (*)(const char*)>(f)(net.UTF8String); });
    });
  });
}

// iOS tells within a few milliseconds.
static std::string NetworkNow() {
  if (!g_net_known) return "";
  dispatch_semaphore_wait(g_net_known, dispatch_time(DISPATCH_TIME_NOW, 200 * NSEC_PER_MSEC));
  @synchronized(NSProcessInfo.processInfo) {
    return g_net ? std::string(" ") + g_net.UTF8String : "";
  }
}

static void WatchPhone(UIViewController* vc) {
  // (In the background iOS takes pictures of the app both light and dark: that is no change.)
  void (^changed)(void) = ^{
    if (UIApplication.sharedApplication.applicationState != UIApplicationStateBackground) PhoneChanged();
  };
  for (NSNotificationName n in @[ NSCurrentLocaleDidChangeNotification, NSSystemTimeZoneDidChangeNotification,
                                  NSProcessInfoPowerStateDidChangeNotification, UIApplicationDidBecomeActiveNotification ]) {
    [NSNotificationCenter.defaultCenter addObserverForName:n object:nil queue:NSOperationQueue.mainQueue
                                                usingBlock:^(NSNotification*) { changed(); }];
  }
  [vc registerForTraitChanges:@[ UITraitUserInterfaceStyle.class, UITraitPreferredContentSizeCategory.class,
                                 UITraitLegibilityWeight.class ]
                  withHandler:^(id<UITraitEnvironment>, UITraitCollection*) { changed(); }];
}

// The screen's clock for the runtime (runtime/graphics/vsync.h): it ticks while an app waits for its
// next frame, on a thread of its own, since the main one has views and web pages to see to.
@interface ScreenClock : NSObject
@end
static bool (*g_vsync)(int64_t time, int64_t period);
static CADisplayLink* g_screen_link;
static CFRunLoopRef g_screen_loop;
@implementation ScreenClock
- (void)tick:(CADisplayLink*)link {
  const CFTimeInterval period = link.targetTimestamp - link.timestamp;
  if (!g_vsync(static_cast<int64_t>(link.timestamp * 1e9), static_cast<int64_t>(period * 1e9))) link.paused = YES;
}
- (void)run:(dispatch_semaphore_t)ready {
  g_screen_loop = CFRunLoopGetCurrent();
  g_screen_link = [CADisplayLink displayLinkWithTarget:self selector:@selector(tick:)];
  g_screen_link.paused = YES;
  [g_screen_link addToRunLoop:NSRunLoop.currentRunLoop forMode:NSDefaultRunLoopMode];
  dispatch_semaphore_signal(ready);
  CFRunLoopRun();
}
@end

static void RunScreen(float hz) {  // (any thread)
  CFRunLoopPerformBlock(g_screen_loop, kCFRunLoopDefaultMode, ^{
    g_screen_link.preferredFrameRateRange = CAFrameRateRangeMake(hz > 60 ? 80 : MIN(hz, 30), hz, hz);
    g_screen_link.paused = NO;
  });
  CFRunLoopWakeUp(g_screen_loop);
}

static void InstallScreenClock() {
  auto set = Runtime<void (*)(void (*)(float))>("andropkg_set_vsync_source");
  g_vsync = Runtime<bool (*)(int64_t, int64_t)>("andropkg_vsync_tick");
  if (!set || !g_vsync || getenv("ANDROPKG_NO_SCREEN_CLOCK")) return;
  dispatch_semaphore_t ready = dispatch_semaphore_create(0);
  NSThread* t = [[NSThread alloc] initWithTarget:[ScreenClock new] selector:@selector(run:) object:ready];
  t.name = @"screen clock";
  t.qualityOfService = NSQualityOfServiceUserInteractive;
  [t start];
  dispatch_semaphore_wait(ready, DISPATCH_TIME_FOREVER);
  set(RunScreen);
}

static void DeviceTurned() {  // (main thread; again when the runtime is there)
  static int rotation = 0;
  switch (UIDevice.currentDevice.orientation) {
    case UIDeviceOrientationPortrait: rotation = 0; break;
    case UIDeviceOrientationLandscapeLeft: rotation = 1; break;
    case UIDeviceOrientationLandscapeRight: rotation = 3; break;
    default: break;  // lying flat, upside down: as before
  }
  if (auto f = Runtime<void (*)(int)>("andropkg_device_turned")) f(rotation);
}

static void InstallRotation() {
  auto set = Runtime<void (*)(void (*)(int, int, int))>("andropkg_set_turn_listener");
  if (!set) return;
  set(DisplayTurned);
  dispatch_async(dispatch_get_main_queue(), ^{
    [UIDevice.currentDevice beginGeneratingDeviceOrientationNotifications];
    [NSNotificationCenter.defaultCenter addObserverForName:UIDeviceOrientationDidChangeNotification object:nil
                                                     queue:nil usingBlock:^(NSNotification*) { DeviceTurned(); }];
    DeviceTurned();
  });
}

static std::vector<std::string> g_extra_vm_options;  // e.g. -Dandropkg.nativeLibraryDir=...

std::string AndropkgSetUpAndroid() {
  NSString* root = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"android-root"];
  // /data lives in Library/Application Support: tmp/ is purged by iOS (logins, databases lost).
  NSString* support =
      NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, YES).firstObject;
  [NSFileManager.defaultManager createDirectoryAtPath:support withIntermediateDirectories:YES attributes:nil error:nil];
  NSString* data = [support stringByAppendingPathComponent:@"android-data"];
  NSString* old_data = [NSTemporaryDirectory() stringByAppendingPathComponent:@"android-data"];
  if (access(data.fileSystemRepresentation, F_OK) != 0 && access(old_data.fileSystemRepresentation, F_OK) == 0)
    rename(old_data.fileSystemRepresentation, data.fileSystemRepresentation);
  mkdir(data.fileSystemRepresentation, 0700);
  [[NSURL fileURLWithPath:data] setResourceValue:@YES forKey:NSURLIsExcludedFromBackupKey error:nil];
  mkdir([data stringByAppendingPathComponent:@"dalvik-cache"].fileSystemRepresentation, 0700);

  auto path = [&](NSString* rel) { return std::string([root stringByAppendingPathComponent:rel].fileSystemRepresentation); };
  setenv("ANDROID_ROOT", path(@"").c_str(), 1);
  setenv("ANDROID_ART_ROOT", path(@"apex/com.android.art").c_str(), 1);
  setenv("ANDROID_I18N_ROOT", path(@"apex/com.android.i18n").c_str(), 1);
  setenv("ANDROID_TZDATA_ROOT", path(@"apex/com.android.tzdata").c_str(), 1);
  setenv("ANDROID_DATA", data.fileSystemRepresentation, 1);
  setenv("ANDROPKG_ANDROID_ROOT", root.fileSystemRepresentation, 1);  // /system/... -> bundle
  // Shared storage (/storage/emulated/0, /sdcard): the app's Documents, shown in the Files app.
  NSString* docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES).firstObject;
  setenv("ANDROPKG_STORAGE_DIR", docs.fileSystemRepresentation, 1);

  // Full Android 14 BOOTCLASSPATH (device paths, staged into the bundle).
  std::string bcp;
  NSString* list = [NSString stringWithContentsOfFile:[root stringByAppendingPathComponent:@"bootclasspath.txt"]
                                             encoding:NSUTF8StringEncoding
                                                error:nil];
  for (NSString* dev in [list componentsSeparatedByString:@"\n"]) {
    if (dev.length == 0) continue;
    if (!bcp.empty()) bcp += ":";
    bcp += path([dev substringFromIndex:1]);
  }
  return bcp;
}

static int RunDex(NSString* dex_path, const char* main_class, const std::vector<std::string>& main_args) {
  const std::string bcp = AndropkgSetUpAndroid();
  std::vector<std::string> opts = {
      "-Xbootclasspath:" + bcp, "-Xbootclasspath-locations:" + bcp, "-Xusejit:false",
      // -Xint keeps every method in the switch interpreter (ANDROPKG_NO_NTERP); nterp needs it off.
      getenv("ANDROPKG_NO_NTERP") ? "-Xint" : "-Xusejit:false",
      // A phone's heap configuration (dalvik.vm.heapgrowthlimit / heapsize).
      "-Xms8m", "-Xmx512m", "-XX:HeapGrowthLimit=256m", "-XX:HeapTargetUtilization=0.75",
      "-XX:HeapMinFree=2m", "-XX:HeapMaxFree=8m",
      std::string("-Djava.class.path=") + dex_path.fileSystemRepresentation,
      // andropkg's system services are the platform: they may use @hide APIs.
      "-Xhidden-api-policy:disabled",
      "-Dandropkg.display.width=" + std::to_string(g_screen_w),
      "-Dandropkg.display.height=" + std::to_string(g_screen_h),
      "-Dandropkg.display.dpi=" + std::to_string(g_screen_dpi),
      "-Dandropkg.display.insetTop=" + std::to_string(g_inset_top),
      "-Dandropkg.display.insetBottom=" + std::to_string(g_inset_bottom),
      "-Dandropkg.display.landscapeInsetTop=0",  // (an iPhone has no status bar then)
      "-Dandropkg.display.landscapeInsetBottom=" + std::to_string(g_landscape_bottom),
      "-Dandropkg.display.cutout=" + std::to_string(g_cutout),
  };
  if (g_phone) opts.push_back(std::string("-Dandropkg.phone=") + g_phone.UTF8String + NetworkNow());
  if (getenv("ANDROPKG_AUTOFINISH")) opts.push_back("-Dandropkg.test.autofinish=1");
  for (const auto& o : g_extra_vm_options) opts.push_back(o);
  for (NSString* o in [@(getenv("ANDROPKG_VM_OPTIONS") ?: "") componentsSeparatedByString:@" "]) {
    if (o.length) opts.push_back(o.UTF8String);
  }
  std::vector<JavaVMOption> vm_opts;
  for (auto& o : opts) vm_opts.push_back({const_cast<char*>(o.c_str()), nullptr});
  JavaVMInitArgs args = {JNI_VERSION_1_6, static_cast<jint>(vm_opts.size()), vm_opts.data(), JNI_FALSE};

  CFAbsoluteTime t0 = g_run_started = CFAbsoluteTimeGetCurrent();
  JavaVM* vm = nullptr;
  JNIEnv* env = nullptr;
  if (JNI_CreateJavaVM(&vm, &env, &args) != JNI_OK) {
    Log(@"JNI_CreateJavaVM failed");
    return 1;
  }
  Log([NSString stringWithFormat:@"VM started in %.0f ms", (CFAbsoluteTimeGetCurrent() - t0) * 1000]);
  // libandroid_runtime is loaded by now (Runtime::InitNativeMethods).
  using SetSink = void (*)(void (*)(const void*, int, int, int, void*), void*);
  if (auto set_sink = Runtime<SetSink>("andropkg_set_frame_sink")) {
    set_sink(FrameSink, nullptr);
  }
  if (GpuRendering()) {
    if (auto set_layer = Runtime<void (*)(void*)>("andropkg_set_metal_layer")) {
      dispatch_async(dispatch_get_main_queue(), ^{
        if (g_metal_layer) set_layer((__bridge void*)g_metal_layer);
      });
    }
  }
  g_inject_touch = Runtime<void (*)(int, float, float)>("andropkg_inject_touch");
  g_inject_pointer = Runtime<void (*)(int, int, float, float, int64_t)>("andropkg_inject_pointer_at");
  g_inject_key = Runtime<void (*)(int, int)>("andropkg_inject_key");
  g_web_at = Runtime<void* (*)(float, float)>("andropkg_web_at");
  g_touching_web = Runtime<void (*)(void*)>("andropkg_touching_web");

  InstallScreenClock();
  InstallSensors();
  InstallRotation();
  dispatch_async(dispatch_get_main_queue(), ^{ AndropkgWatchInputDevices(^{ PhoneChanged(); }); });

  jclass cls = env->FindClass(main_class);
  jmethodID main = cls ? env->GetStaticMethodID(cls, "main", "([Ljava/lang/String;)V") : nullptr;
  if (main == nullptr) {
    env->ExceptionDescribe();
    Log(@"main class/method not found");
    return 1;
  }
  jobjectArray argv = env->NewObjectArray(static_cast<jsize>(main_args.size()),
                                          env->FindClass("java/lang/String"), nullptr);
  for (size_t i = 0; i < main_args.size(); i++) {
    env->SetObjectArrayElement(argv, static_cast<jsize>(i), env->NewStringUTF(main_args[i].c_str()));
  }
  t0 = CFAbsoluteTimeGetCurrent();
  env->CallStaticVoidMethod(cls, main, argv);
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    Log(@"main() threw");
    return 1;
  }
  Log([NSString stringWithFormat:@"main() returned after %.0f ms", (CFAbsoluteTimeGetCurrent() - t0) * 1000]);
  return 0;
}

static NSString* g_chosen_apk;   // the launcher's choice
static NSString* g_running_apk;  // what the VM runs
static bool g_launcher;           // no APK given: AndroPkg opens on its list of apps
static void* VMThread(void*);
static void StartVM() {
  static bool started;
  if (started) return;
  started = true;
  if (!g_phone) g_phone = @(getenv("ANDROPKG_TEST_PHONE") ?: PhoneSettings().UTF8String);
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setstacksize(&attr, 8 << 20);  // ART expects a large main-thread stack
  pthread_t t;
  pthread_create(&t, &attr, VMThread, nullptr);
}

static void* VMThread(void*) {
  NSString* root = [NSBundle.mainBundle.resourcePath stringByAppendingPathComponent:@"android-root"];
  std::vector<std::string> main_args;
  const char* dex_rel;
  const char* main_class;
  // The APK to run: the one of an app converted to an IPA (scripts/convert-ipa.sh, in Info.plist),
  // ANDROPKG_APK (scripts/runner-ios.sh), or picked in the launcher (an absolute path).
  NSString* chosen = NSBundle.mainBundle.infoDictionary[@"AndroPkgAPK"];
  if (const char* env_apk = getenv("ANDROPKG_APK")) chosen = @(env_apk);
  if (g_chosen_apk) chosen = g_chosen_apk;
  bool plain_java = getenv("ANDROPKG_DEX") || getenv("ANDROPKG_MAIN");
  if (const char* apk = (chosen && !plain_java) ? chosen.UTF8String : nullptr) {
    // An Android app: andropkg's system services boot ActivityThread for the APK.
    dex_rel = "system/framework/andropkg-services.dex";
    main_class = "dev/andropkg/system/AndroPkgSystem";
    NSString* name = [@(apk).lastPathComponent stringByDeletingPathExtension];
    g_running_apk = @(apk);
    // The shortcut for which this app replaces another.
    NSArray* next = [NSUserDefaults.standardUserDefaults arrayForKey:@"andropkg.nextShortcut"];
    [NSUserDefaults.standardUserDefaults removeObjectForKey:@"andropkg.nextShortcut"];
    if (next.count == 3 && [next[0] isEqual:@(apk).lastPathComponent] && NSDate.date.timeIntervalSince1970 - [next[2] doubleValue] < 120) {
      NSString* ident = [next[1] stringByAddingPercentEncodingWithAllowedCharacters:NSCharacterSet.alphanumericCharacterSet];
      setenv("ANDROPKG_LINK", [@"andropkg-shortcut:" stringByAppendingString:ident].UTF8String, 1);
    }
    // App-private data (/data/user/0/<pkg>): Library/Application Support, not user-visible.
    NSString* support =
        NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, YES).firstObject;
    NSString* data = [[support stringByAppendingPathComponent:@"andropkg/data/app"] stringByAppendingPathComponent:name];
    [NSFileManager.defaultManager createDirectoryAtPath:data withIntermediateDirectories:YES attributes:nil error:nil];
    NSString* apk_path = @(apk).stringByExpandingTildeInPath;  // (~: AndroPkg's data)
    if (![apk_path hasPrefix:@"/"]) apk_path = [root stringByAppendingPathComponent:apk_path];
    // (The launcher has done it already; scripts/test-compile-ios.sh starts without it.)
    if (!g_launcher && AndropkgNeedsCompiling(apk_path)) AndropkgCompile(apk_path, ^(float) {});
    AndropkgUseCode(apk_path);
    main_args = {apk_path.fileSystemRepresentation, data.fileSystemRepresentation};
    // The runtime writes the app's name and icon here the first time it runs (the launcher's).
    g_extra_vm_options.push_back(std::string("-Dandropkg.metaDir=") + AndropkgMetaDir(name).fileSystemRepresentation);
    // Converted, signed native libraries of this APK (scripts/prepare-native-libs.sh).
    NSString* native = [[root stringByAppendingPathComponent:@"native"] stringByAppendingPathComponent:name];
    // Or converted and signed on this device (the launcher, Sources/NativeInstaller.swift).
    if (![NSFileManager.defaultManager fileExistsAtPath:native]) native = AndropkgDeviceNativeDir(name);
    if ([NSFileManager.defaultManager fileExistsAtPath:native]) {
      g_extra_vm_options.push_back(std::string("-Dandropkg.nativeLibraryDir=") + native.fileSystemRepresentation);
    }
  } else {
    // ANDROPKG_DEX / ANDROPKG_MAIN select a plain-Java test (default: test/hello.dex, Hello),
    // ANDROPKG_ARGS its arguments.
    dex_rel = getenv("ANDROPKG_DEX") ?: "test/hello.dex";
    main_class = getenv("ANDROPKG_MAIN") ?: "Hello";
    if (const char* args = getenv("ANDROPKG_ARGS")) {
      for (NSString* arg in [@(args) componentsSeparatedByString:@" "])
        if (arg.length) main_args.push_back(arg.UTF8String);
    }
  }
  NSString* dex = [root stringByAppendingPathComponent:@(dex_rel)];
  g_exit_code = RunDex(dex, main_class, main_args);
  g_status = g_exit_code == 0 ? @"Hello ran on ART ✓ (see console)" : @"ART run failed (see console)";
  Log([NSString stringWithFormat:@"exit code %d", g_exit_code]);
  if (getenv("ANDROPKG_EXIT")) exit(g_exit_code);
  return nullptr;
}

// (runtime/media/host_bridge.mm) The Android app has something to finish: a wake lock, a download.
// iOS lets an app go on for about half a minute in the background when it says so.
static bool g_busy;  // (main thread, with these)
static UIBackgroundTaskIdentifier g_background_task = UIBackgroundTaskInvalid;

static void RunInBackground(bool on) {
  UIApplication* app = UIApplication.sharedApplication;
  if (on == (g_background_task != UIBackgroundTaskInvalid)) return;
  if (on) {
    g_background_task = [app beginBackgroundTaskWithName:@"andropkg.busy" expirationHandler:^{ RunInBackground(false); }];
  } else {
    [app endBackgroundTask:g_background_task];
    g_background_task = UIBackgroundTaskInvalid;
  }
}

extern "C" __attribute__((visibility("default"), used)) void andropkg_host_keep_running(bool on) {
  dispatch_async(dispatch_get_main_queue(), ^{
    g_busy = on;
    RunInBackground(on && UIApplication.sharedApplication.applicationState == UIApplicationStateBackground);
  });
}

// iOS app lifecycle -> the Android task (top activity paused+stopped / restarted+resumed).
static void SetAppVisible(int visible) {
  auto set = Runtime<void (*)(int)>("andropkg_app_visibility");  // after ART is up
  if (set) set(visible);
  // iOS may end the app now: which of its methods ran (Compiler.mm).
  auto save = getenv("ANDROPKG_RAN") ? Runtime<void (*)()>("andropkg_write_method_profile") : nullptr;
  if (save && !visible) dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ save(); });
}

// Calls `use` with a function of the runtime's: at once, or when ART has loaded its libraries.
static void WithRuntime(const char* name, void (^use)(void* function)) {
  if (void* f = AndropkgRuntime(name)) return use(f);
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), dispatch_get_main_queue(),
                 ^{ WithRuntime(name, use); });
}

// A link of the Android app's (its schemes are in the converted app's Info.plist).
static void OpenLink(NSURL* url) {
  setenv("ANDROPKG_LINK", url.absoluteString.UTF8String, 1);
  WithRuntime("andropkg_link_opened", ^(void* f) { reinterpret_cast<void (*)()>(f)(); });
}

// The running (or, in the launcher, the chosen) app's file name.
static NSString* RunningApp() { return g_running_apk.lastPathComponent; }

// The running app's shortcuts (dev.andropkg.system.Shortcuts): quick actions of the icon. In
// AndroPkg they are those of the app that ran last, whose name they carry.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_shortcuts(const char* json, const char* app) {
  NSArray* items = [NSJSONSerialization JSONObjectWithData:[NSData dataWithBytes:json length:strlen(json)] options:0 error:nil];
  NSString* name = g_launcher ? @(app) : nil;
  NSMutableArray<UIApplicationShortcutItem*>* out = [NSMutableArray array];
  for (NSDictionary* i in items) {
    [out addObject:[[UIApplicationShortcutItem alloc] initWithType:@"andropkg.shortcut" localizedTitle:i[@"title"] localizedSubtitle:name
                                                              icon:[UIApplicationShortcutIcon iconWithSystemImageName:@"arrow.up.forward.app"]
                                                          userInfo:@{@"id" : i[@"id"], @"app" : g_running_apk ?: @""}]];
  }
  dispatch_async(dispatch_get_main_queue(), ^{ UIApplication.sharedApplication.shortcutItems = out; });
}

static NSString* const kNextShortcut = @"andropkg.nextShortcut";  // {app, id, when}, for the start that follows

static void OpenShortcut(UIApplicationShortcutItem* item) {
  NSString *app = static_cast<NSString*>(item.userInfo[@"app"]), *ident = static_cast<NSString*>(item.userInfo[@"id"]);
  if (!ident) return;
  if (app.length && RunningApp() && ![RunningApp() isEqualToString:app.lastPathComponent]) {  // another app's (asks)
    [NSUserDefaults.standardUserDefaults setObject:@[ app.lastPathComponent, ident, @(NSDate.date.timeIntervalSince1970) ]
                                            forKey:kNextShortcut];
    andropkg_host_open_app(app.fileSystemRepresentation);
    return;
  }
  if (g_launcher && !RunningApp()) [NSNotificationCenter.defaultCenter postNotificationName:AndropkgOpenApp object:app];
  OpenLink([NSURL URLWithString:[@"andropkg-shortcut:" stringByAppendingString:
      [ident stringByAddingPercentEncodingWithAllowedCharacters:NSCharacterSet.alphanumericCharacterSet]]]);
}

@interface SceneDelegate : UIResponder <UIWindowSceneDelegate>
@property(nonatomic, strong) UIWindow* window;
@end
@implementation SceneDelegate
- (void)scene:(UIScene*)scene willConnectToSession:(UISceneSession*)s options:(UISceneConnectionOptions*)o {
  UILabel* label = [UILabel new];
  label.numberOfLines = 0;
  label.textAlignment = NSTextAlignmentCenter;
  label.text = g_status;
  g_status_label = label;
  AndroidViewController* vc = [AndroidViewController new];
  g_android_controller = vc;
  WatchPhone(vc);
  UIView* root = [UIView new];
  root.backgroundColor = UIColor.blackColor;  // what shows through translucent windows
  label.frame = root.bounds;
  label.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  [root addSubview:label];
  vc.view = root;
  [NSTimer scheduledTimerWithTimeInterval:0.5 repeats:YES block:^(NSTimer*) { label.text = g_status; }];
  g_frame_view = [[AndroidWindowView alloc] initWithFrame:root.bounds];
  g_frame_view.userInteractionEnabled = YES;
  g_frame_view.multipleTouchEnabled = YES;
  UIScreenEdgePanGestureRecognizer* back =
      [[UIScreenEdgePanGestureRecognizer alloc] initWithTarget:g_frame_view action:@selector(edgeSwipe:)];
  back.edges = UIRectEdgeLeft;
  [root addGestureRecognizer:back];  // (also over web pages)
  g_back = back;
  AndropkgSetUpKeyboard(g_frame_view, ^(CGFloat height) { return height * g_screen_h / g_frame_view.bounds.size.height; }, vc);
  AndropkgFollowPointer(g_frame_view, ^(CGPoint p) { return [static_cast<AndroidWindowView*>(g_frame_view) pixels:p]; });
  g_frame_view.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
  g_frame_view.contentMode = UIViewContentModeScaleToFill;
  g_frame_view.hidden = YES;
  if (GpuRendering()) {
    MetalView* metal = [[MetalView alloc] initWithFrame:g_frame_view.bounds];
    metal.userInteractionEnabled = NO;  // touches go to g_frame_view
    metal.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
    g_metal_layer = (CAMetalLayer*)metal.layer;
    g_metal_layer.opaque = YES;
    [g_frame_view addSubview:metal];
  }
  [root addSubview:g_frame_view];
  self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene*)scene];
  [NSNotificationCenter.defaultCenter addObserverForName:UISceneDidEnterBackgroundNotification object:scene
                                                   queue:nil usingBlock:^(NSNotification*) {
                                                     // The app saves its state now, and says when it is done
                                                     // (dev.andropkg.system.AppProcess).
                                                     RunInBackground(g_busy || AndropkgRuntime("andropkg_app_visibility"));
                                                     SetAppVisible(0);
                                                   }];
  [NSNotificationCenter.defaultCenter addObserverForName:UISceneWillEnterForegroundNotification object:scene
                                                   queue:nil usingBlock:^(NSNotification*) {
                                                     RunInBackground(false);
                                                     SetAppVisible(1);
                                                   }];
  if (g_launcher) {
    __weak UIWindow* window = self.window;
    self.window.rootViewController = AndropkgLauncherController(^(NSString* apk) {
      g_chosen_apk = apk;
      window.rootViewController = vc;
      [vc setNeedsUpdateOfSupportedInterfaceOrientations];
      AndropkgAddHomeButton(window);  // over everything the app shows
      StartVM();
    });
  } else {
    self.window.rootViewController = vc;
  }
  [self.window makeKeyAndVisible];
  if (o.URLContexts.count) [self importApks:o.URLContexts];
  if (UIApplicationShortcutItem* item = o.shortcutItem) {
    dispatch_async(dispatch_get_main_queue(), ^{ OpenShortcut(item); });  // (once the launcher is there)
  }
}
- (void)windowScene:(UIWindowScene*)scene performActionForShortcutItem:(UIApplicationShortcutItem*)item
    completionHandler:(void (^)(BOOL))done {
  OpenShortcut(item);
  done(YES);
}
// An APK opened in AndroPkg (Files, the share sheet): installed for the launcher.
- (void)scene:(UIScene*)scene openURLContexts:(NSSet<UIOpenURLContext*>*)contexts {
  [self importApks:contexts];
}
- (void)importApks:(NSSet<UIOpenURLContext*>*)contexts {
  BOOL files = NO;
  for (UIOpenURLContext* c in contexts) {
    if (!c.URL.isFileURL) {
      if (!AndropkgCertificateGiven(c.URL)) OpenLink(c.URL);
      continue;
    }
    files = YES;
    if ([c.URL.pathExtension.lowercaseString isEqualToString:@"p12"] ||
        [c.URL.pathExtension.lowercaseString isEqualToString:@"pfx"]) {
      AndropkgCertificateOpened(c.URL);  // the launcher asks for its password
      continue;
    }
    NSString* err = nil;
    if (AndropkgImportApk(c.URL, &err)) {
      Log([NSString stringWithFormat:@"installed %@", c.URL.lastPathComponent]);
    } else {
      Log([NSString stringWithFormat:@"could not install %@: %@", c.URL.lastPathComponent, err]);
    }
  }
  if (files) [NSNotificationCenter.defaultCenter postNotificationName:AndropkgAppsChanged object:nil];
}
@end

// An upright screen's safe area: status bar with the notch or Dynamic Island, home indicator.
static UIEdgeInsets SafeArea(CGSize screen) {
  if (UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPad) return UIEdgeInsetsMake(24, 0, 20, 0);
  if (screen.height < screen.width * 2) return UIEdgeInsetsMake(20, 0, 0, 0);  // with a home button
  CGFloat top = 59;
  switch (static_cast<int>(screen.height)) {
    case 812: top = 50; break;
    case 844: case 926: top = 47; break;
    case 896: top = 48; break;
    case 874: case 956: top = 62; break;
    case 912: top = 68; break;
  }
  return UIEdgeInsetsMake(top, 0, 34, 0);
}

// The mapped memory that counts (written to, or compressed), by its kind (VM_MEMORY_*), largest first.
static NSString* MemoryByKind() {
  std::map<unsigned, uint64_t> pages;
  vm_address_t at = 0;
  vm_size_t size = 0;
  for (natural_t depth = 0;; ) {
    vm_region_submap_info_data_64_t info;
    mach_msg_type_number_t count = VM_REGION_SUBMAP_INFO_COUNT_64;
    if (vm_region_recurse_64(mach_task_self(), &at, &size, &depth, reinterpret_cast<vm_region_recurse_info_t>(&info),
                             &count) != KERN_SUCCESS) break;
    if (info.is_submap) {
      depth++;
      continue;
    }
    unsigned kind = info.user_tag <= VM_MEMORY_MALLOC_MEDIUM && info.user_tag ? VM_MEMORY_MALLOC : info.user_tag;
    pages[kind] += info.pages_dirtied + info.pages_swapped_out;
    at += size;
  }
  std::vector<std::pair<uint64_t, unsigned>> kinds;
  for (auto [kind, n] : pages) kinds.push_back({n * vm_page_size >> 20, kind});
  std::sort(kinds.rbegin(), kinds.rend());
  NSMutableArray* parts = [NSMutableArray new];
  for (auto [mb, kind] : kinds) {
    if (mb < 2) break;
    NSString* name = kind == 0                  ? @"mapped"
        : kind == VM_MEMORY_MALLOC              ? @"malloc"
        : kind == VM_MEMORY_JAVA                ? @"ART"
        : kind == VM_MEMORY_STACK               ? @"stacks"
        : kind == VM_MEMORY_DYLIB               ? @"libraries"
        : kind == VM_MEMORY_IOSURFACE           ? @"surfaces"
        : kind == VM_MEMORY_IOACCELERATOR       ? @"GPU"
                                                : [NSString stringWithFormat:@"kind %u", kind];
    [parts addObject:[NSString stringWithFormat:@"%@ %llu", name, mb]];
  }
  return [parts componentsJoinedByString:@", "];
}

@interface AppDelegate : UIResponder <UIApplicationDelegate, UNUserNotificationCenterDelegate>
@end
@implementation AppDelegate
// Android notifications (runtime/media/notifications.mm): shown while the app is open too, as
// Android shows them; what the user does with one goes to the app, which may have to be started.
- (void)userNotificationCenter:(UNUserNotificationCenter*)center
       willPresentNotification:(UNNotification*)notification
         withCompletionHandler:(void (^)(UNNotificationPresentationOptions))done {
  done(UNNotificationPresentationOptionBanner | UNNotificationPresentationOptionList |
       UNNotificationPresentationOptionSound);
}
- (void)userNotificationCenter:(UNUserNotificationCenter*)center
    didReceiveNotificationResponse:(UNNotificationResponse*)response
             withCompletionHandler:(void (^)(void))done {
  NSDictionary* info = response.notification.request.content.userInfo;
  NSString *key = info[@"andropkg.key"], *app = info[@"andropkg.app"], *action = response.actionIdentifier;
  if (!key) return done();
  int what = [action isEqualToString:UNNotificationDefaultActionIdentifier]   ? -1
             : [action isEqualToString:UNNotificationDismissActionIdentifier] ? -2
                                                                              : action.intValue;
  NSString* text = [response isKindOfClass:UNTextInputNotificationResponse.class]
                       ? ((UNTextInputNotificationResponse*)response).userText : nil;
  if (app.length && RunningApp() && ![RunningApp() isEqualToString:app.lastPathComponent]) {
    if (what == -1) andropkg_host_open_app(app.fileSystemRepresentation);  // another app's (asks)
    return done();
  }
  if (g_launcher && !RunningApp()) {
    if (what == -2) return done();
    [NSNotificationCenter.defaultCenter postNotificationName:AndropkgOpenApp object:app];
  }
  WithRuntime("andropkg_notification_answered", ^(void* f) {
    reinterpret_cast<void (*)(const char*, int, const char*)>(f)(key.UTF8String, what, text.UTF8String);
    // (An answer sent from the lock screen: iOS suspends the app again after this.)
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC), dispatch_get_main_queue(), done);
  });
}
- (BOOL)application:(UIApplication*)app didFinishLaunchingWithOptions:(NSDictionary*)opts {
  UNUserNotificationCenter.currentNotificationCenter.delegate = self;
  WatchNetwork();
  UIScreen* screen = UIScreen.mainScreen;
  // Android renders on the CPU, so it draws at (at most) 2 pixels per point and the window is
  // scaled to the screen: a 3x iPhone has 2.25x the pixels to fill per frame otherwise.
  // ANDROPKG_RENDER_SCALE overrides (e.g. 3 for native resolution).
  CGFloat scale = MIN(screen.nativeScale, 2.0);
  if (const char* env = getenv("ANDROPKG_RENDER_SCALE")) {
    if (atof(env) >= 1.0) scale = MIN(atof(env), screen.nativeScale);
  }
  // (fixedCoordinateSpace: held upright, however the device is held now)
  CGSize upright = screen.fixedCoordinateSpace.bounds.size;
  g_screen_w = static_cast<int>(lround(upright.width * scale));
  g_screen_h = static_cast<int>(lround(upright.height * scale));
  g_screen_dpi = static_cast<int>(160 * scale);  // Android dp == iOS point
  // The safe area isn't known before a window exists, which is after ART starts: by the screen's
  // height, in points.
  UIEdgeInsets safe = SafeArea(upright);
  g_inset_top = static_cast<int>(safe.top * scale);
  g_inset_bottom = static_cast<int>(safe.bottom * scale);
  g_landscape_bottom = safe.bottom > 0 ? static_cast<int>(21 * scale) : 0;
  g_cutout = safe.top > 24 ? g_inset_top : 0;
  if (getenv("ANDROPKG_LOG_MEMORY")) {  // the app's footprint (what jetsam counts) every 2 s, and its load
    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0,
                                                     dispatch_get_global_queue(QOS_CLASS_UTILITY, 0));
    dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW, 0), 2 * NSEC_PER_SEC, NSEC_PER_SEC / 10);
    dispatch_source_set_event_handler(timer, ^{
      task_vm_info_data_t vm = {};
      mach_msg_type_number_t count = TASK_VM_INFO_COUNT;
      if (task_info(mach_task_self(), TASK_VM_INFO, reinterpret_cast<task_info_t>(&vm), &count) == KERN_SUCCESS) {
        Log([NSString stringWithFormat:@"memory: footprint %llu MB, limit left %llu MB; graphics %lld MB, %@",
                                       vm.phys_footprint >> 20,
                                       static_cast<unsigned long long>(os_proc_available_memory()) >> 20,
                                       vm.ledger_tag_graphics_footprint >> 20, MemoryByKind()]);
      }
      static CFTimeInterval before = 0;
      static double cpu_before = 0, energy_before = 0;
      task_power_info_v2_data_t power = {};
      rusage used = {};
      count = TASK_POWER_INFO_V2_COUNT;
      getrusage(RUSAGE_SELF, &used);
      if (task_info(mach_task_self(), TASK_POWER_INFO_V2, reinterpret_cast<task_info_t>(&power), &count) == KERN_SUCCESS) {
        const CFTimeInterval now = CACurrentMediaTime();
        const double cpu = used.ru_utime.tv_sec + used.ru_stime.tv_sec + (used.ru_utime.tv_usec + used.ru_stime.tv_usec) / 1e6;
        const double energy = power.task_energy / 1e9;  // (the CPU's, in joules)
        if (before) {
          Log([NSString stringWithFormat:@"load: CPU %.0f %% of a core, %.0f mW", (cpu - cpu_before) / (now - before) * 100,
                                         (energy - energy_before) / (now - before) * 1000]);
        }
        before = now;
        cpu_before = cpu;
        energy_before = energy;
      }
    });
    dispatch_resume(timer);
    static dispatch_source_t keep;
    keep = timer;
  }
  [NSNotificationCenter.defaultCenter addObserverForName:UIApplicationDidReceiveMemoryWarningNotification object:nil
                                                   queue:nil usingBlock:^(NSNotification*) {
                                                     auto warn = Runtime<void (*)()>("andropkg_low_memory");
                                                     if (warn) warn();
                                                   }];
  // An APK to run (the runner's ANDROPKG_APK, a test's ANDROPKG_DEX/MAIN, a converted IPA's
  // AndroPkgAPK) starts right away; otherwise the launcher lists the apps first.
  g_launcher = !getenv("ANDROPKG_APK") && !getenv("ANDROPKG_DEX") && !getenv("ANDROPKG_MAIN") &&
               !NSBundle.mainBundle.infoDictionary[@"AndroPkgAPK"];
  if (!g_launcher) StartVM();
  return YES;
}
- (UISceneConfiguration*)application:(UIApplication*)app
    configurationForConnectingSceneSession:(UISceneSession*)session
                                   options:(UISceneConnectionOptions*)options {
  UISceneConfiguration* c = [UISceneConfiguration configurationWithName:@"Default" sessionRole:session.role];
  c.delegateClass = SceneDelegate.class;
  return c;
}
@end

int main(int argc, char* argv[]) {
  @autoreleasepool {
    return UIApplicationMain(argc, argv, nil, NSStringFromClass(AppDelegate.class));
  }
}
