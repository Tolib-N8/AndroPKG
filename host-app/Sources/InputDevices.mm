// andropkg host — keyboards, mice, trackpads, Apple Pencil and game controllers for the Android
// app: UIKey, UIPointer events and GameController become Android's key and motion events
// (runtime/graphics/window_jni.cc). All of it on the main thread.
#import "InputDevices.h"

#import <CoreHaptics/CoreHaptics.h>
#import <GameController/GameController.h>

#include <dlfcn.h>

#include <algorithm>
#include <map>
#include <set>
#include <string>
#include <vector>

// The runtime's functions: there once ART has loaded its libraries.
template <typename F>
static F Runtime(const char* name) {
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}

static void SendKey(int action, int code, int device, int source, int meta) {
  static auto send = Runtime<void (*)(int, int, int, int, int, int)>("andropkg_inject_device_key");
  if (!send) send = Runtime<void (*)(int, int, int, int, int, int)>("andropkg_inject_device_key");
  if (send) send(action, code, device, source, meta, 0);
}

// ---- a keyboard ------------------------------------------------------------------------------

static constexpr int kKeyboard = 3, kSourceKeyboard = 0x101, kSourceGamepad = 0x501;  // (InputManagerImpl.java)

// android.view.KeyEvent.KEYCODE_* of a key by its place (USB HID usage), as on a US keyboard.
// Command is Control: Cmd+C copies in Android apps, too.
static int KeyCode(long usage) {
  if (usage >= 0x04 && usage <= 0x1D) return 29 + int(usage - 0x04);    // A..Z
  if (usage >= 0x1E && usage <= 0x26) return 8 + int(usage - 0x1E);     // 1..9
  if (usage >= 0x3A && usage <= 0x45) return 131 + int(usage - 0x3A);   // F1..F12
  if (usage >= 0x59 && usage <= 0x61) return 145 + int(usage - 0x59);   // keypad 1..9
  static const std::map<long, int> codes = {
      {0x27, 7}, {0x28, 66}, {0x29, 111}, {0x2A, 67}, {0x2B, 61}, {0x2C, 62},           // 0 enter esc backspace tab space
      {0x2D, 69}, {0x2E, 70}, {0x2F, 71}, {0x30, 72}, {0x31, 73}, {0x32, 73}, {0x64, 73},  // - = [ ] backslash
      {0x33, 74}, {0x34, 75}, {0x35, 68}, {0x36, 55}, {0x37, 56}, {0x38, 76},           // ; ' ` , . /
      {0x46, 120}, {0x47, 116}, {0x48, 121}, {0x49, 124}, {0x4A, 122}, {0x4B, 92},      // print scroll pause insert home pgup
      {0x4C, 112}, {0x4D, 123}, {0x4E, 93}, {0x4F, 22}, {0x50, 21}, {0x51, 20}, {0x52, 19},  // del end pgdn arrows
      {0x53, 143}, {0x54, 154}, {0x55, 155}, {0x56, 156}, {0x57, 157}, {0x58, 160},     // keypad num / * - + enter
      {0x62, 144}, {0x63, 158}, {0x67, 161}, {0x65, 82},                                // keypad 0 . =, menu
      {0xE0, 113}, {0xE1, 59}, {0xE2, 57}, {0xE3, 113}, {0xE4, 114}, {0xE5, 60}, {0xE6, 58}, {0xE7, 114},
  };
  auto it = codes.find(usage);
  return it == codes.end() ? 0 : it->second;  // (0x39, Caps Lock, is iOS's: it changes the language)
}

// KeyEvent.META_*
static int Meta(UIKeyModifierFlags f) {
  return (f & UIKeyModifierShift ? 0x41 : 0) | (f & UIKeyModifierAlternate ? 0x12 : 0) |
         (f & (UIKeyModifierControl | UIKeyModifierCommand) ? 0x3000 : 0) | (f & UIKeyModifierAlphaShift ? 0x100000 : 0);
}

static bool Writes(long usage, UIKeyModifierFlags f) {
  if (f & (UIKeyModifierControl | UIKeyModifierCommand)) return false;
  return (usage >= 0x04 && usage <= 0x38 && usage != 0x29 && usage != 0x2B) || (usage >= 0x54 && usage <= 0x64) || usage == 0x67;
}

static std::set<long> g_keys_down;  // those the Android app has been told of

// Whether the Android app gets it.
static bool KeyPressed(long usage, UIKeyModifierFlags flags, bool down, bool typing) {
  int code = KeyCode(usage);
  if (code == 0) return false;
  if (down) {
    if (typing && Writes(usage, flags)) return false;
    g_keys_down.insert(usage);
  } else if (!g_keys_down.erase(usage)) {
    return false;
  }
  SendKey(down ? 0 : 1, code, kKeyboard, kSourceKeyboard, Meta(flags));
  return true;
}

NSSet<UIPress*>* AndropkgSendPresses(NSSet<UIPress*>* presses, BOOL down, BOOL typing) {
  NSMutableSet<UIPress*>* others = [NSMutableSet set];
  for (UIPress* p in presses) {
    if (!p.key || !KeyPressed(p.key.keyCode, p.key.modifierFlags, down, typing)) [others addObject:p];
  }
  return others;
}

// ---- a pointer, a pencil ---------------------------------------------------------------------

static void SendMouse(int action, CGPoint p, UIEventButtonMask buttons, UIKeyModifierFlags flags, CGPoint wheel = CGPointZero) {
  static auto send = Runtime<void (*)(int, float, float, int, int, float, float)>("andropkg_inject_mouse");
  if (!send) send = Runtime<void (*)(int, float, float, int, int, float, float)>("andropkg_inject_mouse");
  // (iOS's bits are Android's: 1 the main button, 2 the other, 4 the third.)
  if (send) send(action, float(p.x), float(p.y), int(buttons & 0x1F), Meta(flags), float(wheel.x), float(wheel.y));
}

BOOL AndropkgSendPointer(UITouch* t, UIEvent* event, int action, CGPoint p) {
  if (t.type == UITouchTypeIndirectPointer) {
    SendMouse(action, p, event.buttonMask, event.modifierFlags);
    return YES;
  }
  if (t.type == UITouchTypePencil) {
    static auto send = Runtime<void (*)(int, float, float, float, float, float)>("andropkg_inject_stylus");
    // Azimuth is from the right, clockwise; Android's orientation from the top.
    double direction = remainder([t azimuthAngleInView:t.view] + M_PI_2, 2 * M_PI);
    if (send) {
      send(action, float(p.x), float(p.y), float(t.maximumPossibleForce > 0 ? t.force / t.maximumPossibleForce : 1),
           float(M_PI_2 - t.altitudeAngle), float(direction));
    }
    return YES;
  }
  return NO;
}

@interface AndropkgPointer : NSObject <UIGestureRecognizerDelegate>
@property(nonatomic, copy) CGPoint (^pixels)(CGPoint p);
@end
@implementation AndropkgPointer
- (void)hover:(UIHoverGestureRecognizer*)g {
  bool there = g.state == UIGestureRecognizerStateBegan || g.state == UIGestureRecognizerStateChanged;
  SendMouse(there ? 7 : 10, _pixels([g locationInView:g.view]), 0, g.modifierFlags);
}
- (void)scroll:(UIPanGestureRecognizer*)g {
  if (g.state != UIGestureRecognizerStateBegan && g.state != UIGestureRecognizerStateChanged) return;
  CGPoint by = [g translationInView:g.view];
  [g setTranslation:CGPointZero inView:g.view];
  // One notch of a wheel scrolls a list by 64 dp; as many points, then.
  SendMouse(8, _pixels([g locationInView:g.view]), 0, g.modifierFlags, CGPointMake(by.x / 64, by.y / 64));
}
- (BOOL)gestureRecognizer:(UIGestureRecognizer*)a shouldRecognizeSimultaneouslyWithGestureRecognizer:(UIGestureRecognizer*)b {
  return YES;
}
@end

void AndropkgFollowPointer(UIView* view, CGPoint (^pixels)(CGPoint p)) {
  static AndropkgPointer* pointer;
  pointer = [AndropkgPointer new];
  pointer.pixels = pixels;
  UIHoverGestureRecognizer* hover = [[UIHoverGestureRecognizer alloc] initWithTarget:pointer action:@selector(hover:)];
  hover.delegate = pointer;
  [view addGestureRecognizer:hover];
  UIPanGestureRecognizer* scroll = [[UIPanGestureRecognizer alloc] initWithTarget:pointer action:@selector(scroll:)];
  scroll.allowedScrollTypesMask = UIScrollTypeMaskAll;
  scroll.allowedTouchTypes = @[];  // the wheel, or two fingers on a trackpad; not touches
  scroll.delegate = pointer;
  [view addGestureRecognizer:scroll];
}

// ---- game controllers ------------------------------------------------------------------------

// android.view.MotionEvent.AXIS_*: sticks, D-pad, triggers (each twice, as Android has them)
static const int kAxes[] = {0, 1, 11, 14, 15, 16, 17, 18, 23, 22};
static constexpr int kAxisCount = sizeof kAxes / sizeof *kAxes;

@interface AndropkgPad : NSObject {
 @public
  int number;  // 1 is the first; its Android device is 9 + number
  GCController* controller;
  CHHapticEngine* engine;
  std::set<int> down;  // KEYCODE_BUTTON_*
  std::vector<float> axes;
}
@end
@implementation AndropkgPad
@end

static NSMutableArray<AndropkgPad*>* g_pads;

static void SendState(AndropkgPad* pad, const std::set<int>& down, const std::vector<float>& axes) {
  int device = 9 + pad->number;
  for (int code : pad->down) {
    if (!down.count(code)) SendKey(1, code, device, kSourceGamepad, 0);
  }
  for (int code : down) {
    if (!pad->down.count(code)) SendKey(0, code, device, kSourceGamepad, 0);
  }
  pad->down = down;
  if (axes == pad->axes) return;
  pad->axes = axes;
  static auto send = Runtime<void (*)(int, const int*, const float*, int)>("andropkg_inject_joystick");
  if (!send) send = Runtime<void (*)(int, const int*, const float*, int)>("andropkg_inject_joystick");
  if (send) send(device, kAxes, axes.data(), kAxisCount);
}

static void PadChanged(AndropkgPad* pad) {
  GCExtendedGamepad* g = pad->controller.extendedGamepad;
  std::set<int> down;
  auto button = [&](GCControllerButtonInput* b, int code) {
    if (b.isPressed) down.insert(code);
  };
  button(g.buttonA, 96);  // KEYCODE_BUTTON_A..
  button(g.buttonB, 97);
  button(g.buttonX, 99);
  button(g.buttonY, 100);
  button(g.leftShoulder, 102);
  button(g.rightShoulder, 103);
  // An Xbox controller's triggers are axes only.
  if (![pad->controller.productCategory isEqualToString:GCProductCategoryXboxOne]) {
    button(g.leftTrigger, 104);
    button(g.rightTrigger, 105);
  }
  button(g.leftThumbstickButton, 106);
  button(g.rightThumbstickButton, 107);
  button(g.buttonMenu, 108);
  button(g.buttonOptions, 109);
  button(g.buttonHome, 110);
  float l = g.leftTrigger.value, r = g.rightTrigger.value;
  auto digital = [](GCControllerButtonInput* less, GCControllerButtonInput* more) {
    return float(more.isPressed) - float(less.isPressed);
  };
  SendState(pad, down,  // (Android's Y axes point down)
            {g.leftThumbstick.xAxis.value, -g.leftThumbstick.yAxis.value, g.rightThumbstick.xAxis.value,
             -g.rightThumbstick.yAxis.value, digital(g.dpad.left, g.dpad.right), digital(g.dpad.up, g.dpad.down), l, r, l, r});
}

static void Describe(AndropkgPad* pad, bool there) {
  static const std::map<std::string, std::pair<int, int>> kinds = {  // USB vendor and product, which games go by
      {"DualSense", {0x054c, 0x0ce6}}, {"DualShock 4", {0x054c, 0x09cc}}, {"Xbox One", {0x045e, 0x02e0}},
      {"Switch Pro Controller", {0x057e, 0x2009}}};
  GCController* c = pad->controller;
  NSMutableString* s = [NSMutableString stringWithFormat:@"id=%d", 9 + pad->number];
  if (there) {
    auto kind = kinds.find(c.productCategory.UTF8String ?: "");
    [s appendFormat:@" kind=gamepad number=%d", pad->number];
    if (kind != kinds.end()) [s appendFormat:@" vendor=%d product=%d", kind->second.first, kind->second.second];
    if (c.battery && c.battery.batteryState != GCDeviceBatteryStateUnknown) {
      [s appendFormat:@" battery=%d%@", int(c.battery.batteryLevel * 100),
                      c.battery.batteryState == GCDeviceBatteryStateDischarging ? @"" : @" charging=1"];
    }
    if (c.haptics) [s appendString:@" rumble=1"];
    [s appendFormat:@" name=%@", c.vendorName ?: @"Controller"];
  }
  NSLog(@"andropkg: controller %@", s);
  if (auto tell = Runtime<void (*)(const char*)>("andropkg_input_device")) tell(s.UTF8String);
}

static void PadConnected(GCController* c) {
  if (!c.extendedGamepad) return;
  for (AndropkgPad* p in g_pads) if (p->controller == c) return;
  AndropkgPad* pad = [AndropkgPad new];
  pad->controller = c;
  pad->number = 1;
  while ([g_pads indexOfObjectPassingTest:^BOOL(AndropkgPad* p, NSUInteger, BOOL*) { return p->number == pad->number; }] !=
         NSNotFound) {
    pad->number++;
  }
  pad->axes.resize(kAxisCount);
  [g_pads addObject:pad];
  if (pad->number <= 4) c.playerIndex = GCControllerPlayerIndex(pad->number - 1);
  // (Else iOS keeps the Home and the share button for itself.)
  c.extendedGamepad.buttonHome.preferredSystemGestureState = GCSystemGestureStateDisabled;
  c.extendedGamepad.buttonOptions.preferredSystemGestureState = GCSystemGestureStateDisabled;
  __weak AndropkgPad* weak = pad;
  c.extendedGamepad.valueChangedHandler = ^(GCExtendedGamepad*, GCControllerElement*) {
    if (AndropkgPad* p = weak) PadChanged(p);
  };
  Describe(pad, true);
}

static void PadGone(GCController* c) {
  for (AndropkgPad* p in [g_pads copy]) {
    if (p->controller != c) continue;
    SendState(p, {}, std::vector<float>(kAxisCount));
    c.extendedGamepad.valueChangedHandler = nil;
    Describe(p, false);
    [g_pads removeObject:p];
  }
}

// (runtime/media/device.mm, any thread) The motors of the controller with this Android id, retained.
extern "C" __attribute__((visibility("default"), used)) void* andropkg_host_haptic_engine(int device) {
  __block CHHapticEngine* engine = nil;
  void (^find)(void) = ^{
    for (AndropkgPad* p in g_pads) {
      if (9 + p->number != device) continue;
      if (!p->engine) p->engine = [p->controller.haptics createEngineWithLocality:GCHapticsLocalityDefault];
      engine = p->engine;
    }
  };
  if (NSThread.isMainThread) find(); else dispatch_sync(dispatch_get_main_queue(), find);
  return (__bridge_retained void*)engine;
}

// ---- what there is ---------------------------------------------------------------------------

NSString* AndropkgInputSettings() {
  return [NSString stringWithFormat:@" kbd=%d mouse=%d", GCKeyboard.coalescedKeyboard != nil, GCMouse.mice.count > 0];
}

// ANDROPKG_TEST_PAD=1: iOS's on-screen controller, played here; ANDROPKG_TEST_KEYS=<usage>[+<usage>...],...:
// keys of a keyboard that is not there (hex; the first ones are held).
static void PlayTest() {
  if (const char* keys = getenv("ANDROPKG_TEST_KEYS")) {
    NSTimeInterval at = 0;
    for (NSString* chord in [@(keys) componentsSeparatedByString:@","]) {
      std::vector<long> usages;
      for (NSString* k in [chord componentsSeparatedByString:@"+"]) usages.push_back(strtol(k.UTF8String, nullptr, 16));
      UIKeyModifierFlags flags = 0;
      for (long u : usages) {
        flags |= u == 0xE1 ? UIKeyModifierShift : u == 0xE0 ? UIKeyModifierControl : u == 0xE3 ? UIKeyModifierCommand : 0;
      }
      dispatch_after(dispatch_time(DISPATCH_TIME_NOW, int64_t((at += 0.2) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        for (long u : usages) KeyPressed(u, flags, true, false);
        for (auto u = usages.rbegin(); u != usages.rend(); ++u) KeyPressed(*u, flags, false, false);
      });
    }
  }
  if (!getenv("ANDROPKG_TEST_PAD")) return;
  GCVirtualControllerConfiguration* configuration = [GCVirtualControllerConfiguration new];
  configuration.elements = [NSSet setWithArray:@[ GCInputButtonA, GCInputButtonB, GCInputLeftThumbstick, GCInputRightTrigger,
                                                  GCInputLeftShoulder ]];
  static GCVirtualController* v;
  v = [GCVirtualController virtualControllerWithConfiguration:configuration];
  [v connectWithReplyHandler:^(NSError* e) { NSLog(@"andropkg: the test's controller: %@", e ?: @"connected"); }];
  __block int64_t at = 1500;
  void (^then)(void (^)(void)) = ^(void (^what)(void)) {
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (at += 250) * int64_t(NSEC_PER_MSEC)), dispatch_get_main_queue(), what);
  };
  then(^{ [v setValue:1 forButtonElement:GCInputButtonA]; });
  then(^{ [v setValue:0 forButtonElement:GCInputButtonA]; });
  then(^{ [v setPosition:CGPointMake(0.4, 0.25) forDirectionPadElement:GCInputLeftThumbstick]; });
  then(^{ [v setValue:0.7 forButtonElement:GCInputRightTrigger]; });
  then(^{ [v setValue:0 forButtonElement:GCInputRightTrigger]; });
  then(^{ [v setPosition:CGPointZero forDirectionPadElement:GCInputLeftThumbstick]; });
  then(^{ [v setValue:1 forButtonElement:GCInputButtonB]; });
  then(^{ [v setValue:0 forButtonElement:GCInputButtonB]; });
  then(^{ [v disconnect]; });
}

void AndropkgWatchInputDevices(void (^changed)(void)) {
  if (g_pads) return;
  g_pads = [NSMutableArray array];
  auto on = [](NSNotificationName name, void (^what)(NSNotification*)) {
    [NSNotificationCenter.defaultCenter addObserverForName:name object:nil queue:NSOperationQueue.mainQueue usingBlock:what];
  };
  on(GCControllerDidConnectNotification, ^(NSNotification* n) { PadConnected(n.object); });
  on(GCControllerDidDisconnectNotification, ^(NSNotification* n) { PadGone(n.object); });
  for (NSNotificationName n in @[ GCKeyboardDidConnectNotification, GCKeyboardDidDisconnectNotification,
                                  GCMouseDidConnectNotification, GCMouseDidDisconnectNotification ]) {
    on(n, ^(NSNotification*) { changed(); });
  }
  // Nothing stays pressed while another app is in front.
  on(UIApplicationWillResignActiveNotification, ^(NSNotification*) {
    for (AndropkgPad* p in g_pads) SendState(p, {}, std::vector<float>(kAxisCount));
    for (long usage : std::set<long>(g_keys_down)) KeyPressed(usage, 0, false, false);
  });
  for (GCController* c in GCController.controllers) PadConnected(c);
  PlayTest();
}
