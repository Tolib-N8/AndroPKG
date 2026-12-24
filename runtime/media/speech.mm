// andropkg: iOS's voices and its speech recognition, for Android's (dev.andropkg.system.Speech).
//
// A voice does not play what it says: AVSpeechSynthesizer writes it into buffers, which Android's
// TextToSpeechService plays, mixes and puts into files as it does with any engine. The recognizer
// (SFSpeechRecognizer) hears what Java reads from the microphone.
//
// Tests: ANDROPKG_TEST_SPEECH="hello world" is what the recognizer understands, a word every half a
// second of sound (the Mac's own would ask the user); "" is silence, "ask" as for the microphone.
#include "speech.h"
#include "attached_env.h"

#import <AVFoundation/AVFoundation.h>
#import <Speech/Speech.h>
#include <TargetConditionals.h>

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

namespace {

JavaVM* gVm;
jclass gClass;     // dev.andropkg.system.Speech (global)
jmethodID gHeard;  // static void onHeard(long session, String[] texts, float[] confidences, boolean last, int error)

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

// ---- voices --------------------------------------------------------------------------------

struct Word { int frame, start, end; };  // where in the sound the words [start, end) of the text begin

struct Saying {
  std::mutex lock;
  std::condition_variable changed;
  std::vector<int16_t> pcm;  // mono
  size_t read = 0;
  std::deque<Word> words;
  int rate = 0;
  bool ended = false, stopped = false;
};

}  // namespace

// Fills a Saying until the voice is done with it, or it is stopped.
@interface AndropkgVoice : NSObject <AVSpeechSynthesizerDelegate>
@end
@implementation AndropkgVoice {
  AVSpeechSynthesizer* _synthesizer;
  std::shared_ptr<Saying> _saying;
  AndropkgVoice* _self;  // (nobody else keeps it)
}
- (void)say:(AVSpeechUtterance*)utterance into:(std::shared_ptr<Saying>)saying {
  _saying = saying;
  _self = self;
  _synthesizer = [AVSpeechSynthesizer new];
  _synthesizer.delegate = self;
  __weak AndropkgVoice* weak = self;
  [_synthesizer writeUtterance:utterance
              toBufferCallback:^(AVAudioBuffer* buffer) { [weak heard:static_cast<AVAudioPCMBuffer*>(buffer)]; }
              toMarkerCallback:^(NSArray<AVSpeechSynthesisMarker*>* marks) { [weak marks:marks]; }];
}
- (void)heard:(AVAudioPCMBuffer*)buffer {
  if (![buffer isKindOfClass:AVAudioPCMBuffer.class]) return;
  const AVAudioFrameCount n = buffer.frameLength;
  if (n == 0) return [self end];  // (how some versions of iOS end)
  std::vector<int16_t> pcm(n);
  const auto step = buffer.stride;
  if (auto* f = buffer.floatChannelData) {
    for (AVAudioFrameCount i = 0; i < n; i++) pcm[i] = int16_t(std::clamp(f[0][i * step], -1.f, 1.f) * 32767);
  } else if (auto* s = buffer.int16ChannelData) {
    for (AVAudioFrameCount i = 0; i < n; i++) pcm[i] = s[0][i * step];
  } else if (auto* l = buffer.int32ChannelData) {
    for (AVAudioFrameCount i = 0; i < n; i++) pcm[i] = int16_t(l[0][i * step] >> 16);
  }
  std::lock_guard<std::mutex> g(_saying->lock);
  _saying->rate = int(buffer.format.sampleRate);
  if (!_saying->stopped) _saying->pcm.insert(_saying->pcm.end(), pcm.begin(), pcm.end());
  _saying->changed.notify_all();
}
- (void)marks:(NSArray<AVSpeechSynthesisMarker*>*)marks {
  std::lock_guard<std::mutex> g(_saying->lock);
  for (AVSpeechSynthesisMarker* m in marks) {
    if (m.mark != AVSpeechSynthesisMarkerMarkWord) continue;
    const NSRange r = m.textRange;  // (its place is in bytes of the voice's own samples, floats)
    _saying->words.push_back({int(m.byteSampleOffset / sizeof(float)), int(r.location), int(NSMaxRange(r))});
  }
}
- (void)end {
  {
    std::lock_guard<std::mutex> g(_saying->lock);
    _saying->ended = true;
    _saying->changed.notify_all();
  }
  AndropkgVoice* me = std::exchange(_self, nil);  // (not while it calls)
  if (me) dispatch_async(dispatch_get_main_queue(), ^{ (void)me; });
}
- (void)speechSynthesizer:(AVSpeechSynthesizer*)s didFinishSpeechUtterance:(AVSpeechUtterance*)u { [self end]; }
- (void)speechSynthesizer:(AVSpeechSynthesizer*)s didCancelSpeechUtterance:(AVSpeechUtterance*)u { [self end]; }
@end

namespace {

using SayingRef = std::shared_ptr<Saying>;
SayingRef& Ref(jlong h) { return *reinterpret_cast<SayingRef*>(h); }

// "identifier\tname\tlanguage\tquality (1 to 3)"
jobjectArray s_voices(JNIEnv* env, jclass) {
  NSArray<AVSpeechSynthesisVoice*>* all = AVSpeechSynthesisVoice.speechVoices;
  jclass string = env->FindClass("java/lang/String");
  jobjectArray out = env->NewObjectArray(jsize(all.count), string, nullptr);
  jsize i = 0;
  for (AVSpeechSynthesisVoice* v in all) {
    jstring s = JavaString(env, [NSString stringWithFormat:@"%@\t%@\t%@\t%ld", v.identifier, v.name, v.language, long(v.quality)]);
    env->SetObjectArrayElement(out, i++, s);
    env->DeleteLocalRef(s);
  }
  return out;
}
// The voice that iOS itself takes for a language ("en-US"); null: none.
jstring s_default(JNIEnv* env, jclass, jstring language) {
  AVSpeechSynthesisVoice* v = [AVSpeechSynthesisVoice voiceWithLanguage:Str(env, language)];
  return v ? JavaString(env, v.identifier) : nullptr;
}

// iOS's rate (0 to 1, a half is normal) for a speed: measured, the same for each of its compact voices.
float RateFor(float speed) {
  static constexpr float kSpeeds[][2] = {{0.56, 0},   {0.67, 0.1}, {0.72, 0.2}, {0.83, 0.3},  {0.91, 0.4}, {1, 0.5},
                                         {1.3, 0.55}, {1.6, 0.6},  {2.1, 0.7},  {2.8, 0.8}, {3.5, 0.9},  {4, 1}};
  const float* before = kSpeeds[0];
  if (speed <= before[0]) return before[1];
  for (const auto& at : kSpeeds) {
    if (speed <= at[0]) return before == at ? at[1] : before[1] + (at[1] - before[1]) * (speed - before[0]) / (at[0] - before[0]);
    before = at;
  }
  return 1;
}

jlong s_say(JNIEnv* env, jclass, jstring text, jstring voice, jfloat speed, jfloat pitch) {
  AVSpeechUtterance* u = [AVSpeechUtterance speechUtteranceWithString:Str(env, text)];
  if (voice) u.voice = [AVSpeechSynthesisVoice voiceWithIdentifier:Str(env, voice)];
  u.rate = RateFor(speed);
  u.pitchMultiplier = std::clamp(pitch, 0.5f, 2.f);
  auto saying = std::make_shared<Saying>();
  dispatch_async(dispatch_get_main_queue(), ^{ [[AndropkgVoice new] say:u into:saying]; });
  return reinterpret_cast<jlong>(new SayingRef(saying));
}
// Its sample rate, once it speaks; 0: there is nothing to hear.
jint s_rate(JNIEnv*, jclass, jlong h) {
  auto s = Ref(h);
  std::unique_lock<std::mutex> g(s->lock);
  s->changed.wait_for(g, std::chrono::seconds(20), [&] { return !s->pcm.empty() || s->ended || s->stopped; });
  return s->stopped || s->pcm.empty() ? 0 : s->rate;
}
// The next samples as bytes; 0: that was all.
jint s_read(JNIEnv* env, jclass, jlong h, jbyteArray out) {
  auto s = Ref(h);
  std::unique_lock<std::mutex> g(s->lock);
  s->changed.wait_for(g, std::chrono::seconds(20), [&] { return s->read < s->pcm.size() || s->ended || s->stopped; });
  if (s->stopped) return 0;
  const size_t n = std::min(s->pcm.size() - s->read, size_t(env->GetArrayLength(out)) / 2);
  env->SetByteArrayRegion(out, 0, jsize(n * 2), reinterpret_cast<const jbyte*>(s->pcm.data() + s->read));
  s->read += n;
  return jint(n * 2);
}
// {frame, start, end} of the next word that has been read; null: none yet.
jintArray s_word(JNIEnv* env, jclass, jlong h) {
  auto s = Ref(h);
  std::lock_guard<std::mutex> g(s->lock);
  if (s->words.empty() || (size_t(s->words.front().frame) > s->read && !s->ended)) return nullptr;
  jint w[] = {s->words.front().frame, s->words.front().start, s->words.front().end};
  s->words.pop_front();
  jintArray out = env->NewIntArray(3);
  env->SetIntArrayRegion(out, 0, 3, w);
  return out;
}
void s_stop(JNIEnv*, jclass, jlong h) {
  auto s = Ref(h);
  std::lock_guard<std::mutex> g(s->lock);
  s->stopped = true;
  s->changed.notify_all();
}
void s_close(JNIEnv* env, jclass c, jlong h) {
  s_stop(env, c, h);
  delete &Ref(h);
}

// ---- the recognizer ------------------------------------------------------------------------

const char* TestSpeech() {
  const char* t = getenv("ANDROPKG_TEST_SPEECH");
#if TARGET_OS_IPHONE
  return t;
#else
  return t ? t : "";
#endif
}
std::atomic<bool> gTestAsked;

// SpeechRecognizer's errors.
enum Error { kNone = 0, kNetwork = 2, kServer = 4, kNoMatch = 7, kNoLanguage = 12 };

void Heard(jlong session, NSArray<NSString*>* texts, const std::vector<float>& confidences, bool last, int error) {
  AttachedEnv env(gVm);
  if (!env) return;
  jclass string = env->FindClass("java/lang/String");
  jobjectArray jtexts = env->NewObjectArray(jsize(texts.count), string, nullptr);
  for (NSUInteger i = 0; i < texts.count; i++) {
    jstring s = JavaString(env.get(), texts[i]);
    env->SetObjectArrayElement(jtexts, jsize(i), s);
    env->DeleteLocalRef(s);
  }
  jfloatArray jconfidences = env->NewFloatArray(jsize(confidences.size()));
  env->SetFloatArrayRegion(jconfidences, 0, jsize(confidences.size()), confidences.data());
  env->CallStaticVoidMethod(gClass, gHeard, session, jtexts, jconfidences, jboolean(last), jint(error));
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
  for (jobject o : {jobject(string), jobject(jtexts), jobject(jconfidences)}) env->DeleteLocalRef(o);
}

int ErrorOf(NSError* e) {
  if ([e.domain isEqual:NSURLErrorDomain]) return kNetwork;
  // 203: "Retry" or nothing heard; 1110: "No speech detected".
  if ([e.domain isEqual:@"kAFAssistantErrorDomain"] && (e.code == 203 || e.code == 1110)) return kNoMatch;
  if ([e.domain isEqual:@"kLSRErrorDomain"] && e.code == 102) return kNoLanguage;  // (its assets are not there)
  return kServer;
}

}  // namespace

@interface AndropkgEars : NSObject
@property SFSpeechRecognizer* recognizer;
@property SFSpeechAudioBufferRecognitionRequest* request;
@property SFSpeechRecognitionTask* task;
@property AVAudioFormat* format;
@property NSArray<NSString*>* test;  // the words of a test
@property NSUInteger frames, told;
@end
@implementation AndropkgEars
@end

namespace {

AndropkgEars* Ears(jlong h) { return (__bridge AndropkgEars*)reinterpret_cast<void*>(h); }

jobjectArray s_languages(JNIEnv* env, jclass) {
  NSMutableArray<NSString*>* tags = [NSMutableArray new];
  if (TestSpeech()) {
    [tags addObjectsFromArray:@[@"en-US", @"ru-RU"]];
  } else {
    for (NSLocale* l in SFSpeechRecognizer.supportedLocales) [tags addObject:l.languageIdentifier];
  }
  [tags sortUsingSelector:@selector(compare:)];
  jclass string = env->FindClass("java/lang/String");
  jobjectArray out = env->NewObjectArray(jsize(tags.count), string, nullptr);
  for (NSUInteger i = 0; i < tags.count; i++) {
    jstring s = JavaString(env, tags[i]);
    env->SetObjectArrayElement(out, jsize(i), s);
    env->DeleteLocalRef(s);
  }
  return out;
}

// Listens in a language to mono samples of 16 bits; 0: not in this one, or not now.
jlong s_listen(JNIEnv* env, jclass, jstring language, jint rate, jboolean partial, jboolean offline, jobjectArray hints) {
  AndropkgEars* ears = [AndropkgEars new];
  if (const char* t = TestSpeech()) {
    ears.test = [@(t) componentsSeparatedByString:@" "];
    if (!*t) ears.test = @[];
    ears.told = partial ? 0 : NSNotFound;
    ears.format = [[AVAudioFormat alloc] initWithCommonFormat:AVAudioPCMFormatInt16 sampleRate:rate channels:1 interleaved:NO];
    return reinterpret_cast<jlong>(CFBridgingRetain(ears));
  }
  ears.recognizer = [[SFSpeechRecognizer alloc] initWithLocale:[NSLocale localeWithLocaleIdentifier:Str(env, language)]];
  if (!ears.recognizer.available) return 0;
  ears.recognizer.queue = [NSOperationQueue new];
  ears.recognizer.queue.maxConcurrentOperationCount = 1;
  ears.format = [[AVAudioFormat alloc] initWithCommonFormat:AVAudioPCMFormatInt16 sampleRate:rate channels:1 interleaved:NO];
  SFSpeechAudioBufferRecognitionRequest* request = [SFSpeechAudioBufferRecognitionRequest new];
  request.shouldReportPartialResults = partial;
  request.requiresOnDeviceRecognition = offline && ears.recognizer.supportsOnDeviceRecognition;
  request.addsPunctuation = NO;
  if (hints) {
    NSMutableArray<NSString*>* words = [NSMutableArray new];
    for (jsize i = 0; i < std::min(env->GetArrayLength(hints), jsize(100)); i++) {
      auto s = static_cast<jstring>(env->GetObjectArrayElement(hints, i));
      if (s) [words addObject:Str(env, s)];
      env->DeleteLocalRef(s);
    }
    request.contextualStrings = words;
  }
  ears.request = request;
  jlong session = reinterpret_cast<jlong>(CFBridgingRetain(ears));
  ears.task = [ears.recognizer recognitionTaskWithRequest:request resultHandler:^(SFSpeechRecognitionResult* r, NSError* e) {
    if (e) return Heard(session, @[], {}, true, ErrorOf(e));
    NSMutableArray<NSString*>* texts = [NSMutableArray new];
    std::vector<float> confidences;
    for (SFTranscription* t in r.transcriptions) {
      float sum = 0;
      for (SFTranscriptionSegment* s in t.segments) sum += s.confidence;
      [texts addObject:t.formattedString];
      confidences.push_back(t.segments.count ? sum / t.segments.count : 0);
    }
    Heard(session, texts, confidences, r.final, kNone);
  }];
  return session;
}
void s_feed(JNIEnv* env, jclass, jlong h, jbyteArray pcm, jint bytes) {
  AndropkgEars* ears = Ears(h);
  const AVAudioFrameCount n = AVAudioFrameCount(bytes / 2);
  if (n == 0) return;
  if (ears.test) {
    ears.frames += n;
    const NSUInteger words = std::min<NSUInteger>(ears.test.count, NSUInteger(ears.frames / (ears.format.sampleRate / 2)));
    if (ears.told == NSNotFound || words <= ears.told) return;
    ears.told = words;
    Heard(h, @[[[ears.test subarrayWithRange:NSMakeRange(0, words)] componentsJoinedByString:@" "]], {0}, false, kNone);
    return;
  }
  AVAudioPCMBuffer* b = [[AVAudioPCMBuffer alloc] initWithPCMFormat:ears.format frameCapacity:n];
  b.frameLength = n;
  env->GetByteArrayRegion(pcm, 0, jsize(n * 2), reinterpret_cast<jbyte*>(b.int16ChannelData[0]));
  [ears.request appendAudioPCMBuffer:b];
}
// That was all there is to hear: the last result comes.
void s_heardAll(JNIEnv*, jclass, jlong h) {
  AndropkgEars* ears = Ears(h);
  if (!ears.test) return [ears.request endAudio];
  NSString* all = [ears.test componentsJoinedByString:@" "];
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_DEFAULT, 0), ^{
    if (all.length == 0) return Heard(h, @[], {}, true, kNoMatch);
    Heard(h, @[all, all.uppercaseString], {0.9f, 0.4f}, true, kNone);
  });
}
void s_deaf(JNIEnv*, jclass, jlong h) {  // (nothing is heard from it any more)
  AndropkgEars* ears = CFBridgingRelease(reinterpret_cast<void*>(h));
  [ears.task cancel];
}

}  // namespace

bool andropkg_speech_allowed() {
  if (const char* t = TestSpeech()) return strcmp(t, "ask") != 0 || gTestAsked;
  return SFSpeechRecognizer.authorizationStatus == SFSpeechRecognizerAuthorizationStatusAuthorized;
}
void andropkg_speech_ask() {
  if (TestSpeech()) {
    gTestAsked = true;
    andropkg_permissions::Answered(andropkg_permissions::kSpeech);
    return;
  }
  [SFSpeechRecognizer requestAuthorization:^(SFSpeechRecognizerAuthorizationStatus) {
    andropkg_permissions::Answered(andropkg_permissions::kSpeech);
  }];
}

void andropkg_bind_speech(JNIEnv* env, jclass c) {
#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kMethods[] = {
      M("voices", "()[Ljava/lang/String;", s_voices),
      M("defaultVoice", "(Ljava/lang/String;)Ljava/lang/String;", s_default),
      M("say", "(Ljava/lang/String;Ljava/lang/String;FF)J", s_say),
      M("rate", "(J)I", s_rate),
      M("read", "(J[B)I", s_read),
      M("word", "(J)[I", s_word),
      M("stop", "(J)V", s_stop),
      M("close", "(J)V", s_close),
      M("languages", "()[Ljava/lang/String;", s_languages),
      M("listen", "(Ljava/lang/String;IZZ[Ljava/lang/String;)J", s_listen),
      M("feed", "(J[BI)V", s_feed),
      M("heardAll", "(J)V", s_heardAll),
      M("deaf", "(J)V", s_deaf),
  };
#undef M
  env->GetJavaVM(&gVm);
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  gHeard = env->GetStaticMethodID(c, "onHeard", "(J[Ljava/lang/String;[FZI)V");
  gClass = static_cast<jclass>(env->NewGlobalRef(c));
}
