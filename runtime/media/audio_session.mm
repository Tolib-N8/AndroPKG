// andropkg: the app's sound among the phone's. See audio_session.h.
//
// How Android's audio focus becomes iOS's audio session:
//   none                      the app's sounds mix with those of other apps, as they do on Android;
//   GAIN, GAIN_TRANSIENT, ... other apps' sound stops; after a transient one they hear that they can go on;
//   GAIN_TRANSIENT_MAY_DUCK   other apps get quieter while it lasts.
// An interruption by iOS (a call, an alarm, Siri, another app that wants the sound for itself) is to the
// app a loss of the focus (AudioServiceImpl); what goes on playing nevertheless stands still until
// the session is active again.
//
// The Mac (tests) has no session: what would be asked of iOS is written to the log, and a test's
// commands (andropkg_test_audio) take iOS's part.
#include "audio_session.h"

#import <AVFoundation/AVFoundation.h>
#import <Foundation/Foundation.h>
#include <TargetConditionals.h>
#if TARGET_OS_IPHONE
#import <MediaPlayer/MediaPlayer.h>
#import <UIKit/UIKit.h>
#endif
#include <math.h>
#include <sys/sysctl.h>

#include <algorithm>
#include <atomic>
#include <map>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "attached_env.h"

#define EXPORT extern "C" __attribute__((visibility("default")))

namespace {

struct Member {
  bool records, started;
  andropkg_audio_fn fn;
  void* ctx;
};

// AudioManager's
enum { kGain = 1, kGainTransient = 2, kMayDuck = 3 };
enum { kInCall = 2, kInCommunication = 3 };
// AudioServiceImpl's
enum { kNoDevice = 0, kSpeaker = 1, kEarpiece = 2, kWired = 3, kBluetooth = 4 };

enum Others { kStop, kMix, kDuck };

/// What the session is to be like.
struct Look {
  bool record = false, voice = false;
  int device = kNoDevice;
  Others others = kMix;
  bool operator==(const Look& o) const {
    return record == o.record && voice == o.voice && device == o.device && others == o.others;
  }
};

std::mutex gLock;  // the state
std::vector<Member*> gMembers;
int gFocus = 0, gHeld = 0;  // what the app has; had, when it was interrupted
int gMode = 0, gDevice = kNoDevice;
bool gNowPlaying = false;
bool gInterrupted = false, gWaiting = false;  // the app does not have the sound; and asks for it
int gTurn = 0;  // how often gInterrupted has changed: Java hears of it later, and may have it from a call by then
bool gOwed = false;  // other apps are to hear that they can go on
int gOutput = 2, gInput = 3;
std::atomic<bool> gMuted{false};
std::atomic<int> gLatency{0};          // of the output, in microseconds
std::atomic<uint64_t> gLatencyAt{0};  // when it was asked for, in nanoseconds

// Only on the queue:
bool gActive = false, gLooked = false;
Look gLook;

struct {  // what a test pretends
  bool refuses = false, others = false;
  float volume = 11 / 15.f;
  std::vector<std::vector<std::string>> ports;  // {type, name}: what is plugged in, the last one is in use
} gTest;

JavaVM* gVm;
jclass gService;
jmethodID gHostInterrupted, gHostDevices, gHostVolume, gHostRecords;

void Log(char level, const char* format, ...) __attribute__((format(printf, 2, 3)));
void Log(char level, const char* format, ...) {
  char text[512];
  va_list args;
  va_start(args, format);
  vsnprintf(text, sizeof text, format, args);
  va_end(args);
  fprintf(stderr, "andropkg-audio %c %s\n", level, text);
}

// ---- the queue: whatever is asked of iOS, and every event -------------------------------------------

char kQueueKey;

dispatch_queue_t Queue() {
  static dispatch_queue_t queue = [] {
    dispatch_queue_t q = dispatch_queue_create(
        "andropkg.audiosession", dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INITIATED, 0));
    dispatch_queue_set_specific(q, &kQueueKey, &kQueueKey, nullptr);
    return q;
  }();
  return queue;
}

template <typename F>
void OnQueue(const F& f) {
  if (dispatch_get_specific(&kQueueKey)) f();
  else dispatch_sync(Queue(), ^{ f(); });
}

void Later(double seconds, dispatch_block_t f) {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, int64_t(seconds * NSEC_PER_SEC)), Queue(), f);
}

bool AnyStarted() {
  std::lock_guard<std::mutex> g(gLock);
  for (Member* m : gMembers) if (m->started) return true;
  return false;
}

bool gTelling = false;  // (then one that leaves waits for the queue before it goes)

void Tell(int event) {
  std::vector<Member*> all;
  {
    std::lock_guard<std::mutex> g(gLock);
    all = gMembers;
    gTelling = true;
  }
  for (Member* m : all) {
    {
      std::lock_guard<std::mutex> g(gLock);
      if (std::find(gMembers.begin(), gMembers.end(), m) == gMembers.end()) continue;
      if (event != ANDROPKG_AUDIO_ROUTE && !m->started) continue;
    }
    m->fn(m->ctx, event);
  }
  std::lock_guard<std::mutex> g(gLock);
  gTelling = false;
}

/// Not on the session's queue: Java holds AudioServiceImpl's lock when it waits for that.
template <typename... Args>
void TellJava(jmethodID method, Args... args) {
  if (!gService) return;
  static dispatch_queue_t events = dispatch_queue_create("andropkg.audioevents", DISPATCH_QUEUE_SERIAL);
  dispatch_async(events, ^{
    AttachedEnv env(gVm);
    if (env) env->CallStaticVoidMethod(gService, method, args...);
  });
}

/// (gLock is held.)
void SetInterrupted(bool on) {
  if (std::exchange(gInterrupted, on) != on) gTurn++;
}

// ---- iOS's session ------------------------------------------------------------------------------------

Look WantedLook() {
  std::lock_guard<std::mutex> g(gLock);
  Look l;
  for (Member* m : gMembers) l.record |= m->records && m->started;
  l.voice = gMode == kInCommunication || gMode == kInCall;
  l.device = gDevice;
  l.record |= l.voice || l.device == kBluetooth;  // (a headset's microphone comes with its call quality)
  l.others = gFocus == kMayDuck ? kDuck : gFocus != 0 || gNowPlaying ? kStop : kMix;
  return l;
}

#if TARGET_OS_IPHONE
void Warn(const char* what, NSError* error) {
  if (error) Log('W', "session: %s: %s (%ld)", what, error.localizedDescription.UTF8String, long(error.code));
}
#endif

void SetLook(const Look& l) {
#if TARGET_OS_IPHONE
  AVAudioSession* s = AVAudioSession.sharedInstance;
  AVAudioSessionCategoryOptions options = l.others == kMix    ? AVAudioSessionCategoryOptionMixWithOthers
                                          : l.others == kDuck ? AVAudioSessionCategoryOptionDuckOthers
                                                              : 0;
  NSError* error = nil;
  if (l.record) {
    options |= AVAudioSessionCategoryOptionAllowBluetoothHFP;
    if (!l.voice) options |= AVAudioSessionCategoryOptionAllowBluetoothA2DP;
    // (iOS's own choice is the earpiece, which Android uses in a call only.)
    if (!l.voice || l.device == kSpeaker) options |= AVAudioSessionCategoryOptionDefaultToSpeaker;
  }
  [s setCategory:l.record ? AVAudioSessionCategoryPlayAndRecord : AVAudioSessionCategoryPlayback
            mode:l.voice ? AVAudioSessionModeVoiceChat : AVAudioSessionModeDefault
         options:options
           error:&error];
  Warn("category", error);
#endif
  static const char* const kDevices[] = {"", ", speaker", ", earpiece", ", wired", ", bluetooth"};
  static const char* const kOthers[] = {"alone", "beside others", "others quieter"};
  Log('I', "session: %s%s, %s", l.voice ? "call" : l.record ? "record" : "play", kDevices[l.device], kOthers[l.others]);
}

/// The device that the app has chosen, where it is not the one iOS would take.
void SetRoute(const Look& l) {
#if TARGET_OS_IPHONE
  static bool forced = false;  // to the speaker, also over headphones
  if (!l.record) {
    forced = false;  // (that ends with the category)
    return;
  }
  AVAudioSession* s = AVAudioSession.sharedInstance;
  AVAudioSessionPortDescription* input = nil;
  for (AVAudioSessionPortDescription* p in s.availableInputs) {
    bool bluetooth = [p.portType isEqualToString:AVAudioSessionPortBluetoothHFP] || [p.portType isEqualToString:AVAudioSessionPortBluetoothLE];
    bool own = [p.portType isEqualToString:AVAudioSessionPortBuiltInMic];
    bool wired = !bluetooth && !own;
    if (l.device == kBluetooth ? bluetooth : l.device == kWired ? wired : l.device != kNoDevice && own) input = p;
  }
  NSError* error = nil;
  [s setPreferredInput:input error:&error];
  Warn("input", error);
  bool force = l.device == kSpeaker;
  if (force != forced) {
    error = nil;
    [s overrideOutputAudioPort:force ? AVAudioSessionPortOverrideSpeaker : AVAudioSessionPortOverrideNone error:&error];
    Warn("speaker", error);
    forced = force;
  }
#endif
}

bool SetActive(bool on) {
  if (on && gTest.refuses) return false;
#if TARGET_OS_IPHONE
  NSError* error = nil;
  BOOL ok = on ? [AVAudioSession.sharedInstance setActive:YES error:&error]
               : [AVAudioSession.sharedInstance setActive:NO
                                              withOptions:AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
                                                    error:&error];
  Warn(on ? "not active" : "still active", error);
  return ok;
#else
  return true;
#endif
}

/// Other apps' sound.
bool OthersPlay() {
#if TARGET_OS_IPHONE
  if (AVAudioSession.sharedInstance.otherAudioPlaying) return true;
#endif
  return gTest.others;
}

void Devices(bool unplugged);
void VolumeChanged();

void MeasureLatency() {
  double seconds = 0;
#if TARGET_OS_IPHONE
  seconds = AVAudioSession.sharedInstance.outputLatency;
#endif
  if (const char* ms = getenv("ANDROPKG_TEST_LATENCY")) seconds = atof(ms) / 1000;
  gLatency = int(std::clamp(seconds, 0., 2.) * 1e6);
  gLatencyAt = clock_gettime_nsec_np(CLOCK_UPTIME_RAW);
}

/// Makes the session what it is to be, and active. False: iOS does not let it. On the queue.
bool Apply(bool again = false) {
  Look l = WantedLook();
  bool changed = !gLooked || !(l == gLook);
  if (changed) {
    SetLook(l);
    gLook = l;
    gLooked = true;
  }
  if (!gActive || again) {
    bool on = SetActive(true);
    if (on != gActive) Log('I', on ? "session: active" : "session: iOS does not let it be active now");
    gActive = on;
    changed = true;
    if (on) VolumeChanged();  // (iOS does not say while it is not)
  }
  if (!gActive) return false;
  if (changed) {
    SetRoute(l);
    Devices(false);
  }
  MeasureLatency();
  return true;
}

void Retry();
void Release();

/// The app is without sound from now on.
void Lost() {
  bool before;
  int turn;
  {
    std::lock_guard<std::mutex> g(gLock);
    before = gInterrupted;
    SetInterrupted(true);
    turn = gTurn;
    if (!before) gHeld = gWaiting ? 0 : gFocus;
    if (!gWaiting) gFocus = 0;
  }
  gActive = false;
  Tell(ANDROPKG_AUDIO_LOST);
  if (!before) TellJava(gHostInterrupted, jint(turn), jboolean(true), jboolean(false));
}

/// The app has the sound again. `resume`: what stopped for this is to go on (else: the app that took the sound
/// has it for good).
bool Back(bool resume) {
  bool needed;
  {
    std::lock_guard<std::mutex> g(gLock);
    if (!gInterrupted) return true;
    if (!gWaiting) gFocus = resume ? gHeld : 0;
    needed = gFocus != 0;
    for (Member* m : gMembers) needed |= m->started;
  }
  if (needed && !Apply(true)) {
    std::lock_guard<std::mutex> g(gLock);
    if (!gWaiting) gFocus = 0;
    return false;
  }
  int turn;
  {
    std::lock_guard<std::mutex> g(gLock);
    SetInterrupted(false);
    turn = gTurn;
    gWaiting = false;
  }
  if (needed) Tell(ANDROPKG_AUDIO_BACK);
  TellJava(gHostInterrupted, jint(turn), jboolean(false), jboolean(resume));
  Later(0.3, ^{ Release(); });
  return true;
}

void Interrupted() {
  Log('I', "session: interrupted");
  Lost();
  // What plays on without the focus: iOS lets it beside another app's sound, not during a call.
  Later(1, ^{
    bool still;
    {
      std::lock_guard<std::mutex> g(gLock);
      still = gInterrupted;
    }
    if (still && AnyStarted() && !Back(false)) Retry();
  });
}

void Over(bool resume) {
  Log('I', "session: the interruption is over%s", resume ? "" : ", for others to play");
  if (!Back(resume)) Retry();
}

/// iOS does not always say when an interruption is over, and nothing at all of a call that was there before.
void Retry() {
  static bool waits = false;
  if (std::exchange(waits, true)) return;
  Later(2, ^{
    waits = false;
    bool wanted;
    {
      std::lock_guard<std::mutex> g(gLock);
      if (!gInterrupted) return;
      wanted = gWaiting;
    }
    if ((wanted || AnyStarted()) && !Back(true)) Retry();
  });
}

/// The app has given back a focus that was for a while, and is silent: other apps go on.
void Release() {
  {
    std::lock_guard<std::mutex> g(gLock);
    if (!gOwed || gFocus != 0) return;
    for (Member* m : gMembers) if (m->started) return;  // (when it stops)
    gOwed = false;
  }
  if (!gActive) return;
  SetActive(false);
  gActive = false;
  Log('I', "session: others can go on");
}

/// The app asks for the focus. False: iOS does not let it have the sound now; `waits`: it gets it
/// (hostInterrupted) when iOS does.
bool SetFocus(int gain, bool waits, int* turn) {
  bool ok = true;
  OnQueue([&] {
    bool interrupted;
    int before;
    {
      std::lock_guard<std::mutex> g(gLock);
      interrupted = gInterrupted;
      before = std::exchange(gFocus, gain);
      gWaiting = gOwed = false;
    }
    ok = Apply(interrupted);
    {
      std::lock_guard<std::mutex> g(gLock);
      if (ok) SetInterrupted(false);
      else if (waits) gWaiting = true;
      else gFocus = before;
    }
    if (!ok) {
      Lost();
      Retry();
    } else if (interrupted) {
      Tell(ANDROPKG_AUDIO_BACK);
    }
    std::lock_guard<std::mutex> g(gLock);
    *turn = gTurn;
  });
  return ok;
}

/// It has given one back; `gain`: what it still has.
void LeaveFocus(int gain) {
  OnQueue([&] {
    {
      std::lock_guard<std::mutex> g(gLock);
      if (gFocus > kGain && gain == 0) gOwed = true;
      if (gInterrupted) {
        gHeld = gain;
        if (gain == 0) gWaiting = false;
        gFocus = gWaiting ? gain : 0;
        return;
      }
      gFocus = gain;
    }
    if (gActive && AnyStarted()) Apply();
    if (gain == 0) Later(0.3, ^{ Release(); });
  });
}

// ---- devices ----------------------------------------------------------------------------------------

struct Port {
  bool out, current;
  std::string type, uid, name;  // AVAudioSessionPort*
};

bool IsPhone() {
#if TARGET_OS_IPHONE
  char machine[64] = "";
  size_t size = sizeof machine;
  sysctlbyname("hw.machine", machine, &size, nullptr, 0);
  return strncmp(machine, "iPhone", 6) == 0;
#else
  return true;
#endif
}

std::vector<Port> Ports() {
  static const bool phone = IsPhone();
  std::vector<Port> all;
  if (phone) all.push_back({true, false, "Receiver", "", ""});
  all.push_back({true, false, "Speaker", "", ""});
  all.push_back({false, false, "MicrophoneBuiltIn", "", ""});
  auto add = [&](bool out, bool current, std::string type, std::string uid, std::string name) {
    for (Port& p : all) {
      if (p.out != out || p.type != type || (!p.uid.empty() && p.uid != uid)) continue;
      p.current |= current;
      return;
    }
    all.push_back({out, current, type, uid, name});
  };
  bool pretend = !gTest.ports.empty();
#if TARGET_OS_IPHONE
  AVAudioSession* s = AVAudioSession.sharedInstance;
  AVAudioSessionRouteDescription* route = s.currentRoute;
  auto addPort = [&](AVAudioSessionPortDescription* p, bool out, bool current) {
    add(out, current && !pretend, p.portType.UTF8String, p.UID.UTF8String ?: "", p.portName.UTF8String ?: "");
  };
  for (AVAudioSessionPortDescription* p in route.outputs) addPort(p, true, true);
  for (AVAudioSessionPortDescription* p in route.inputs) addPort(p, false, true);
  for (AVAudioSessionPortDescription* p in s.availableInputs) addPort(p, false, false);
#endif
  for (size_t i = 0; i < gTest.ports.size(); i++) {
    const auto& p = gTest.ports[i];
    bool bluetooth = p[0].compare(0, 9, "Bluetooth") == 0;
    add(p[0].compare(0, 10, "Microphone") != 0, i + 1 == gTest.ports.size(), p[0],
        !bluetooth ? "test" : p[0] == "BluetoothA2DPOutput" ? "00:11:22:33:44:55-tacl" : "00:11:22:33:44:55-tsco", p[1]);
  }
  // iOS shows a headset either as one for music or as one for calls, Android as both.
  std::vector<Port> headsets;
  for (const Port& p : all) if (p.type == "BluetoothA2DPOutput" || p.type == "BluetoothHFP") headsets.push_back(p);
  for (const Port& p : headsets) {
    std::string address = p.uid.substr(0, p.uid.find('-'));
    add(true, false, "BluetoothHFP", address + "-tsco", p.name);
    add(false, false, "BluetoothHFP", address + "-tsco", p.name);
    add(true, false, "BluetoothA2DPOutput", address + "-tacl", p.name);
  }
  bool out = false, in = false;
  for (Port& p : all) (p.out ? out : in) |= p.current;
  Look l = WantedLook();
  for (Port& p : all) {
    if (!out && p.type == (l.voice && l.device != kSpeaker && phone ? "Receiver" : "Speaker")) p.current = true;
    if (!in && p.type == "MicrophoneBuiltIn") p.current = true;
  }
  return all;
}

int PortId(const Port& p) {
  if (p.type == "Receiver") return 1;
  if (p.type == "Speaker") return 2;
  if (p.type == "MicrophoneBuiltIn") return 3;
  static std::map<std::string, int> ids;
  std::lock_guard<std::mutex> g(gLock);
  int& id = ids[(p.out ? "o " : "i ") + p.type + " " + p.uid];
  if (id == 0) id = int(ids.size()) + 3;
  return id;
}

/// One a line: id, "out" or "in", whether it is in use, iOS's type, id and name of it, with tabs between.
std::string DeviceList() {
  std::string text;
  for (const Port& p : Ports()) {
    std::string name = p.name;
    std::replace_if(name.begin(), name.end(), [](char c) { return c == '\t' || c == '\n'; }, ' ');
    text += std::to_string(PortId(p)) + "\t" + (p.out ? "out" : "in") + "\t" + (p.current ? "1" : "0") + "\t" + p.type + "\t" + p.uid + "\t" + name + "\n";
  }
  return text;
}

/// The devices, or which is in use, may have changed.
void Devices(bool unplugged) {
  static std::string before;
  std::string now = DeviceList();
  if (now == before && !unplugged) return;
  before = now;
  int output = 0, input = 0;
  for (const Port& p : Ports()) if (p.current) (p.out ? output : input) = PortId(p);
  bool moved;
  {
    std::lock_guard<std::mutex> g(gLock);
    moved = output != gOutput || input != gInput;
    gOutput = output;
    gInput = input;
  }
  if (moved) Tell(ANDROPKG_AUDIO_ROUTE);
  TellJava(gHostDevices, jboolean(unplugged));
}

/// The headphones are gone: as on Android, the app hears of it before the speaker takes over.
void Unplugged() {
  Tell(ANDROPKG_AUDIO_LOST);
  Devices(true);
  Later(0.4, ^{
    {
      std::lock_guard<std::mutex> g(gLock);
      if (gInterrupted) return;
    }
    Tell(ANDROPKG_AUDIO_BACK);
  });
}

// ---- volume -------------------------------------------------------------------------------------------

bool PretendVolume() {
#if TARGET_OS_IPHONE
  static const bool pretend = [] {
    const char* v = getenv("ANDROPKG_TEST_VOLUME");
    if (v) gTest.volume = strtof(v, nullptr);
    return v != nullptr;
  }();
  return pretend;
#else
  return true;
#endif
}

float Volume() {
  if (PretendVolume()) return gTest.volume;
#if TARGET_OS_IPHONE
  return AVAudioSession.sharedInstance.outputVolume;
#else
  return 0;
#endif
}

void VolumeChanged() {
  static float told = -1;
  float now = Volume();
  if (std::exchange(told, now) != now) TellJava(gHostVolume, jdouble(now));
}

/// iOS lets an app change the volume through this slider only. In a window it also keeps iOS from showing the change.
void SetVolume(float volume, bool show) {
  if (PretendVolume()) {
    gTest.volume = volume;
    Log('I', "volume: %.2f%s", double(volume), show ? ", shown" : "");
    dispatch_async(Queue(), ^{ VolumeChanged(); });
    return;
  }
#if TARGET_OS_IPHONE
  dispatch_async(dispatch_get_main_queue(), ^{
    static MPVolumeView* view;
    static int uses;
    if (!view) {
      view = [[MPVolumeView alloc] initWithFrame:CGRectMake(-500, -500, 200, 40)];
      view.alpha = 0.01;
      view.userInteractionEnabled = NO;
    }
    if (show) {
      [view removeFromSuperview];
    } else if (!view.window) {
      for (UIScene* scene in UIApplication.sharedApplication.connectedScenes) {
        if (![scene isKindOfClass:UIWindowScene.class]) continue;
        [static_cast<UIWindowScene*>(scene).windows.firstObject addSubview:view];
        break;
      }
    }
    int use = ++uses;
    // (The slider is not ready at once.)
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 20 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
      for (UIView* v in view.subviews) {
        if (![v isKindOfClass:UISlider.class]) continue;
        static_cast<UISlider*>(v).value = volume;
        [static_cast<UISlider*>(v) sendActionsForControlEvents:UIControlEventTouchUpInside];
      }
    });
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
      if (use == uses) [view removeFromSuperview];
    });
  });
#endif
}

}  // namespace

#if TARGET_OS_IPHONE
@interface AndropkgVolumeObserver : NSObject
@end
@implementation AndropkgVolumeObserver
- (void)observeValueForKeyPath:(NSString*)path ofObject:(id)object change:(NSDictionary*)change context:(void*)context {
  dispatch_async(Queue(), ^{ VolumeChanged(); });
}
@end
#endif

namespace {

void Observe() {
#if TARGET_OS_IPHONE
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    NSNotificationCenter* center = NSNotificationCenter.defaultCenter;
    AVAudioSession* s = AVAudioSession.sharedInstance;
    [center addObserverForName:AVAudioSessionInterruptionNotification object:s queue:nil usingBlock:^(NSNotification* n) {
      bool began = [n.userInfo[AVAudioSessionInterruptionTypeKey] unsignedIntegerValue] == AVAudioSessionInterruptionTypeBegan;
      bool resume = ([n.userInfo[AVAudioSessionInterruptionOptionKey] unsignedIntegerValue] &
                     AVAudioSessionInterruptionOptionShouldResume) != 0;
      NSUInteger reason = 0;  // AVAudioSessionInterruptionReason
      if (@available(iOS 14.5, *)) reason = [n.userInfo[AVAudioSessionInterruptionReasonKey] unsignedIntegerValue];
      dispatch_async(Queue(), ^{
        if (!began) Over(resume);
        else if (reason == 1) gActive = false;  // (iOS had suspended the app, which is running again)
        else Interrupted();
      });
    }];
    // (Then the app pauses by itself: ACTION_AUDIO_BECOMING_NOISY.)
    if (@available(iOS 17.0, *)) [s setPrefersInterruptionOnRouteDisconnect:NO error:nil];
    [center addObserverForName:AVAudioSessionRouteChangeNotification object:s queue:nil usingBlock:^(NSNotification* n) {
      NSUInteger reason = [n.userInfo[AVAudioSessionRouteChangeReasonKey] unsignedIntegerValue];
      dispatch_async(Queue(), ^{
        if (reason == AVAudioSessionRouteChangeReasonOldDeviceUnavailable) Unplugged();
        else Devices(false);
      });
    }];
    [center addObserverForName:AVAudioSessionMediaServicesWereResetNotification object:s queue:nil usingBlock:^(NSNotification*) {
      Log('W', "session: iOS's audio services have started again; what played before does not");
    }];
    static AndropkgVolumeObserver* volume = [[AndropkgVolumeObserver alloc] init];
    [s addObserver:volume forKeyPath:@"outputVolume" options:NSKeyValueObservingOptionNew context:nullptr];
  });
#endif
}

jint SvcFocus(JNIEnv*, jclass, jint gain, jboolean waits) {
  int turn = 0;
  bool ok = SetFocus(gain, waits, &turn);
  return turn << 1 | ok;
}
void SvcLeaveFocus(JNIEnv*, jclass, jint gain) { LeaveFocus(gain); }

void SvcCommunication(JNIEnv*, jclass, jint mode, jint device) {
  OnQueue([&] {
    {
      std::lock_guard<std::mutex> g(gLock);
      gMode = mode;
      gDevice = device;
    }
    if (gActive || AnyStarted()) Apply();
    Devices(false);
  });
}

jstring SvcDevices(JNIEnv* env, jclass) {
  std::string list;
  OnQueue([&] { list = DeviceList(); });
  return env->NewStringUTF(list.c_str());
}
jfloat SvcVolume(JNIEnv*, jclass) { return Volume(); }
void SvcSetVolume(JNIEnv*, jclass, jfloat volume, jboolean show) { SetVolume(volume, show); }
/// Any sound at all, the app's or another's.
jboolean SvcPlays(JNIEnv*, jclass) {
  {
    std::lock_guard<std::mutex> g(gLock);
    for (Member* m : gMembers) if (m->started && !m->records && !gInterrupted) return true;
  }
  return OthersPlay();
}
void SvcMuteMicrophone(JNIEnv*, jclass, jboolean on) { gMuted = on; }
void SvcTest(JNIEnv* env, jclass, jstring command) {
  const char* s = env->GetStringUTFChars(command, nullptr);
  andropkg_test_audio(s);
  env->ReleaseStringUTFChars(command, s);
}

}  // namespace

// ---- the members' side --------------------------------------------------------------------------------

EXPORT void* andropkg_audio_join(int records, andropkg_audio_fn fn, void* ctx) {
  Observe();
  auto* m = new Member{records != 0, false, fn, ctx};
  std::lock_guard<std::mutex> g(gLock);
  gMembers.push_back(m);
  return m;
}

EXPORT int andropkg_audio_start(void* member) {
  if (!member) return 1;
  {
    std::lock_guard<std::mutex> g(gLock);
    static_cast<Member*>(member)->started = true;
  }
  bool ok = false;
  OnQueue([&] {
    ok = Apply();
    if (ok) {
      Back(false);  // (It was another app's sound, beside which iOS lets this one play.)
    } else {
      Lost();
      Retry();
    }
  });
  return ok;
}

EXPORT void andropkg_audio_stop(void* member) {
  if (!member) return;
  bool last = true, records = static_cast<Member*>(member)->records;
  {
    std::lock_guard<std::mutex> g(gLock);
    static_cast<Member*>(member)->started = false;
    for (Member* m : gMembers) last &= !m->started;
    if (!records && !(last && gOwed)) return;
  }
  // (Soon: a recorder may well start again at once.)
  Later(records ? 0.05 : 0.3, ^{
    if (records && gActive && !(WantedLook() == gLook)) Apply();
    Release();
  });
}

EXPORT void andropkg_audio_leave(void* member) {
  if (!member) return;
  andropkg_audio_stop(member);
  bool telling;
  {
    std::lock_guard<std::mutex> g(gLock);
    gMembers.erase(std::remove(gMembers.begin(), gMembers.end(), member), gMembers.end());
    telling = gTelling;
  }
  if (telling) OnQueue([] {});
  delete static_cast<Member*>(member);
}

EXPORT int andropkg_audio_output(void) {
  std::lock_guard<std::mutex> g(gLock);
  return gOutput;
}
EXPORT int andropkg_audio_input(void) {
  std::lock_guard<std::mutex> g(gLock);
  return gInput;
}
EXPORT int andropkg_audio_latency(void) {
  // (It may settle only some time after another device has come.)
  uint64_t now = clock_gettime_nsec_np(CLOCK_UPTIME_RAW), before = gLatencyAt;
  if (now - before > NSEC_PER_SEC && gLatencyAt.compare_exchange_strong(before, now)) dispatch_async(Queue(), ^{ MeasureLatency(); });
  return gLatency;
}
EXPORT int andropkg_microphone_muted(void) { return gMuted; }

EXPORT void andropkg_audio_now_playing(int on) {
  dispatch_async(Queue(), ^{
    {
      std::lock_guard<std::mutex> g(gLock);
      if (std::exchange(gNowPlaying, on != 0) == (on != 0) || gInterrupted) return;
    }
    if (gActive && AnyStarted()) Apply();
  });
}

EXPORT void andropkg_audio_returned(void) {
#if TARGET_OS_IPHONE
  dispatch_async(Queue(), ^{
    bool interrupted;
    {
      std::lock_guard<std::mutex> g(gLock);
      interrupted = gInterrupted;
    }
    if (interrupted) {
      // iOS has not said that it is over; if it still does, it also says whether the app is to go on.
      Later(1.5, ^{ Back(false); });
    } else if (!AnyStarted()) {
      gActive = false;  // (maybe: iOS ends the session of an app that it suspends)
    } else if (Apply(true)) {
      Tell(ANDROPKG_AUDIO_BACK);
    }
  });
#endif
}

//   interrupt | call          another app takes the sound; a call, during which iOS gives it to nobody else
//   over | stays              it is over; it is over, but not for the app to go on
//   plug TYPE NAME | unplug   (iOS's port types: Headphones, MicrophoneWired, BluetoothA2DPOutput, BluetoothHFP, ...)
//   volume V                  the phone's buttons
//   others on|off             other apps play
EXPORT void andropkg_test_audio(const char* command) {
  std::string all(command), op = all.substr(0, all.find(' '));
  std::string arg = op.size() < all.size() ? all.substr(op.size() + 1) : "";
  OnQueue([&] {
    if (op == "interrupt" || op == "call") {
      gTest.refuses = op == "call";
      Interrupted();
    } else if (op == "over" || op == "stays") {
      gTest.refuses = false;
      Over(op == "over");
    } else if (op == "refuse") {
      gTest.refuses = arg != "off";
    } else if (op == "plug") {
      size_t space = arg.find(' ');
      gTest.ports.push_back({arg.substr(0, space), space == std::string::npos ? "" : arg.substr(space + 1)});
      Devices(false);
    } else if (op == "unplug") {
      gTest.ports.clear();
      Unplugged();
    } else if (op == "volume") {
      gTest.volume = strtof(arg.c_str(), nullptr);
      VolumeChanged();
    } else if (op == "others") {
      gTest.others = arg == "on";
    } else {
      Log('W', "test: audio %s?", all.c_str());
    }
  });
}

void andropkg_audio_records(JNIEnv* env, bool on, int session, int source, int rate, int channels, int encoding) {
  if (!gService) return;
  env->CallStaticVoidMethod(gService, gHostRecords, jboolean(on), session, source, rate, channels, encoding);
  if (env->ExceptionCheck()) env->ExceptionClear();
}

void andropkg_bind_audio(JNIEnv* env, jclass c) {
#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kMethods[] = {
      M("nativeFocus", "(IZ)I", SvcFocus),
      M("nativeLeaveFocus", "(I)V", SvcLeaveFocus),
      M("nativeCommunication", "(II)V", SvcCommunication),
      M("nativeDevices", "()Ljava/lang/String;", SvcDevices),
      M("nativeVolume", "()F", SvcVolume),
      M("nativeSetVolume", "(FZ)V", SvcSetVolume),
      M("nativePlays", "()Z", SvcPlays),
      M("nativeMuteMicrophone", "(Z)V", SvcMuteMicrophone),
      M("nativeTest", "(Ljava/lang/String;)V", SvcTest),
  };
#undef M
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  gHostInterrupted = env->GetStaticMethodID(c, "hostInterrupted", "(IZZ)V");
  gHostDevices = env->GetStaticMethodID(c, "hostDevices", "(Z)V");
  gHostVolume = env->GetStaticMethodID(c, "hostVolume", "(F)V");
  gHostRecords = env->GetStaticMethodID(c, "hostRecords", "(ZIIIII)V");
  env->GetJavaVM(&gVm);
  gService = static_cast<jclass>(env->NewGlobalRef(c));
  env->CallStaticVoidMethod(c, env->GetStaticMethodID(c, "hostReady", "()V"));
  if (env->ExceptionCheck()) env->ExceptionClear();
  dispatch_async(Queue(), ^{ Observe(); });  // (it takes iOS a while, and the first frame is not to wait)
}
