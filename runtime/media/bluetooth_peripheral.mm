// andropkg: being a Bluetooth Low Energy device oneself, on CBPeripheralManager (Java: the servers and
// the advertising of dev.andropkg.system.BluetoothImpl). iOS gives an app one advertisement, of
// services and a name (or an iBeacon), and does not say who connects: a phone or a computer (a
// "central") is known by what it asks for. Requests carry Android's numbers for what they are about.
//
// With the pretend radio a guest comes once something is advertised: it reads, writes and subscribes
// to all there is, and logs what it hears ("bluetooth guest: ...").
#include "bluetooth.h"

#include <TargetConditionals.h>

#include <vector>

#if TARGET_OS_IPHONE
#import <CoreLocation/CoreLocation.h>
#endif

using namespace andropkg_bluetooth;

extern "C" int __android_log_print(int priority, const char* tag, const char* format, ...);
#define ALOGI(...) __android_log_print(4, "andropkg", __VA_ARGS__)
#define ALOGW(...) __android_log_print(5, "andropkg", __VA_ARGS__)

namespace {
struct {
  jmethodID served;       // static void onServed(int handle, int status)
  jmethodID advertising;  // static void onAdvertising(int status)
  jmethodID request;      // static void onRequest(String id, int mtu, int request, int handle, int offset, byte[] value, int index, int count)
  jmethodID subscribed;   // static void onSubscribed(String id, int mtu, int handle, boolean on)
  jmethodID told;         // static void onTold(int status)
} gCall;

// BluetoothGatt.GATT_FAILURE; AdvertiseCallback.ADVERTISE_FAILED_*.
constexpr int kFailure = 257;
constexpr int kTooLarge = 1, kTooMany = 2, kInternalError = 4, kUnsupported = 5;
constexpr int kAttHeader = 3;  // of a notification, which a central's MTU counts
}  // namespace

@interface AndropkgOwnDevice : NSObject <CBPeripheralManagerDelegate>
@end

// (All on Queue.)
static AndropkgOwnDevice* g_own;
static CBPeripheralManager* g_manager;  // made at the first need: iOS asks the user then
static NSMutableArray<void (^)(bool)>* g_whenKnown;
static NSMutableDictionary<NSNumber*, CBMutableService*>* g_services;
static NSMutableDictionary<NSNumber*, CBMutableCharacteristic*>* g_characteristics;
static NSMutableDictionary<NSNumber*, CBATTRequest*>* g_requests;
static NSMutableDictionary<NSString*, CBCentral*>* g_centrals;
static NSMutableArray<NSArray*>* g_untold;  // [characteristic, value, central]: when iOS can take them
static int g_lastRequest;

static CBPeripheralManager* PretendManager(id<CBPeripheralManagerDelegate> delegate, dispatch_queue_t queue);

// `f` hears, on Queue, whether the radio is on: nothing can be added or advertised before.
static void WhenKnown(void (^f)(bool)) {
  dispatch_async(Queue(), ^{
    if (!g_manager) {
      g_own = [AndropkgOwnDevice new];
      g_whenKnown = [NSMutableArray array];
      g_services = [NSMutableDictionary dictionary];
      g_characteristics = [NSMutableDictionary dictionary];
      g_requests = [NSMutableDictionary dictionary];
      g_centrals = [NSMutableDictionary dictionary];
      g_untold = [NSMutableArray array];
      g_manager = Pretend() ? PretendManager(g_own, Queue())
                            : [[CBPeripheralManager alloc] initWithDelegate:g_own queue:Queue()
                                                                    options:@{CBPeripheralManagerOptionShowPowerAlertKey : @NO}];
    }
    if (g_whenKnown) {
      [g_whenKnown addObject:f];
    } else {
      f(g_manager.state == CBManagerStatePoweredOn);
    }
  });
}

template <typename T>
static int HandleOf(NSDictionary<NSNumber*, T>* all, T one) {
  for (NSNumber* h in all) if (all[h] == one) return h.intValue;
  return 0;
}

static void TellServed(int handle, int status) {
  WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.served, handle, status); });
}
static void TellAdvertising(int status) {
  WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.advertising, status); });
}
static int Mtu(CBCentral* c) { return int(c.maximumUpdateValueLength) + kAttHeader; }

static int NewRequest(CBATTRequest* r) {
  g_requests[@(++g_lastRequest)] = r;
  return g_lastRequest;
}
static void TellRequest(CBATTRequest* r, int number, NSData* value, int index, int count) {
  CBCentral* c = r.central;
  NSString* ident = c.identifier.UUIDString;
  g_centrals[ident] = c;
  int handle = HandleOf(g_characteristics, static_cast<CBMutableCharacteristic*>(r.characteristic));
  WithEnv([&](JNIEnv* env) {
    env->CallStaticVoidMethod(gClass, gCall.request, JavaString(env, ident), Mtu(c), number, handle, int(r.offset), JavaBytes(env, value), index, count);
  });
}

static void SendUntold() {
  while (g_untold.count) {
    NSArray* n = g_untold[0];
    if (![g_manager updateValue:n[1] forCharacteristic:n[0] onSubscribedCentrals:@[ n[2] ]]) return;  // (full: it says when not)
    [g_untold removeObjectAtIndex:0];
    WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.told, 0); });
  }
}

@implementation AndropkgOwnDevice
- (void)peripheralManagerDidUpdateState:(CBPeripheralManager*)manager {
  if (manager.state == CBManagerStateUnknown || manager.state == CBManagerStateResetting) return;
  NSArray<void (^)(bool)>* waiting = g_whenKnown;
  g_whenKnown = nil;
  for (void (^f)(bool) in waiting) f(manager.state == CBManagerStatePoweredOn);
}
- (void)peripheralManager:(CBPeripheralManager*)manager didAddService:(CBService*)s error:(NSError*)error {
  int handle = HandleOf(g_services, static_cast<CBMutableService*>(s));
  if (error) ALOGW("bluetooth: service %s: %s", s.UUID.UUIDString.UTF8String, error.localizedDescription.UTF8String);
  TellServed(handle, error ? kFailure : 0);
}
- (void)peripheralManagerDidStartAdvertising:(CBPeripheralManager*)manager error:(NSError*)error {
  int status = 0;
  if (error) {
    ALOGW("bluetooth: advertising: %s", error.localizedDescription.UTF8String);
    bool ours = [error.domain isEqualToString:CBErrorDomain];
    status = ours && error.code == CBErrorOutOfSpace ? kTooLarge
           : ours && error.code == CBErrorConnectionLimitReached ? kTooMany
           : ours && error.code == CBErrorOperationNotSupported ? kUnsupported : kInternalError;
  }
  TellAdvertising(status);
}
- (void)peripheralManager:(CBPeripheralManager*)manager didReceiveReadRequest:(CBATTRequest*)r {
  TellRequest(r, NewRequest(r), nil, 0, 1);
}
// Several at once are one long write: they are answered together, through the first.
- (void)peripheralManager:(CBPeripheralManager*)manager didReceiveWriteRequests:(NSArray<CBATTRequest*>*)all {
  int number = NewRequest(all.firstObject);
  for (NSUInteger i = 0; i < all.count; i++) TellRequest(all[i], number, all[i].value ?: [NSData data], int(i), int(all.count));
}
- (void)subscribed:(CBCentral*)c to:(CBCharacteristic*)what on:(BOOL)on {
  NSString* ident = c.identifier.UUIDString;
  g_centrals[ident] = c;
  int handle = HandleOf(g_characteristics, static_cast<CBMutableCharacteristic*>(what));
  WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.subscribed, JavaString(env, ident), Mtu(c), handle, jboolean(on)); });
}
- (void)peripheralManager:(CBPeripheralManager*)manager central:(CBCentral*)c didSubscribeToCharacteristic:(CBCharacteristic*)what {
  [self subscribed:c to:what on:YES];
}
- (void)peripheralManager:(CBPeripheralManager*)manager central:(CBCentral*)c didUnsubscribeFromCharacteristic:(CBCharacteristic*)what {
  [self subscribed:c to:what on:NO];
}
- (void)peripheralManagerIsReadyToUpdateSubscribers:(CBPeripheralManager*)manager {
  SendUntold();
}
@end

// ---- BluetoothImpl's natives

namespace {

// `what`: for each characteristic (0) and descriptor (1) of the last one: kind, handle, Android's
// properties and permissions.
void p_serve(JNIEnv* env, jclass, jint handle, jstring uuid, jboolean primary, jintArray included, jintArray what, jobjectArray uuids,
             jobjectArray values) {
  std::vector<jint> in(size_t(env->GetArrayLength(included))), w(size_t(env->GetArrayLength(what)));
  env->GetIntArrayRegion(included, 0, jsize(in.size()), in.data());
  env->GetIntArrayRegion(what, 0, jsize(w.size()), w.data());
  CBMutableService* s = [[CBMutableService alloc] initWithType:Uuid(Str(env, uuid)) primary:primary];
  NSMutableArray<CBMutableCharacteristic*>* all = [NSMutableArray array];
  NSMutableDictionary<NSNumber*, CBMutableCharacteristic*>* numbered = [NSMutableDictionary dictionary];
  NSMutableArray<CBMutableDescriptor*>* descriptors = nil;
  for (jsize i = 0; i < env->GetArrayLength(uuids); i++) {
    auto u = static_cast<jstring>(env->GetObjectArrayElement(uuids, i));
    auto v = static_cast<jbyteArray>(env->GetObjectArrayElement(values, i));
    CBUUID* type = Uuid(Str(env, u));
    NSData* value = Bytes(env, v);
    env->DeleteLocalRef(u);
    env->DeleteLocalRef(v);
    const jint *a = &w[size_t(i) * 4], is = a[2], may = a[3];
    if (a[0] == 0) {
      int permissions = 0;
      if (may & 0x01) permissions |= CBAttributePermissionsReadable;
      if (may & 0x06) permissions |= CBAttributePermissionsReadEncryptionRequired;
      if (may & 0x10) permissions |= CBAttributePermissionsWriteable;
      if (may & 0x1E0) permissions |= CBAttributePermissionsWriteEncryptionRequired;
      // (The low bits are the same; broadcasting and "extended" are not for apps here.)
      auto properties = CBCharacteristicProperties(is & 0x7E);
      CBMutableCharacteristic* c = [[CBMutableCharacteristic alloc] initWithType:type properties:properties value:nil
                                                                     permissions:CBAttributePermissions(permissions)];
      c.descriptors = descriptors = [NSMutableArray array];
      [all addObject:c];
      numbered[@(a[1])] = c;
    } else if ([type isEqual:[CBUUID UUIDWithString:CBUUIDCharacteristicUserDescriptionString]]) {
      NSString* text = [[NSString alloc] initWithData:value ?: [NSData data] encoding:NSUTF8StringEncoding];
      [descriptors addObject:[[CBMutableDescriptor alloc] initWithType:type value:text ?: @""]];
    } else if ([type isEqual:[CBUUID UUIDWithString:CBUUIDCharacteristicFormatString]] && value.length == 7) {
      [descriptors addObject:[[CBMutableDescriptor alloc] initWithType:type value:value]];
    } else if (![type isEqual:[CBUUID UUIDWithString:CBUUIDClientCharacteristicConfigurationString]]) {  // (iOS adds that itself)
      ALOGW("bluetooth: descriptor %s is not possible on iOS", type.UUIDString.UTF8String);
    }
  }
  for (CBMutableCharacteristic* c in all) if (c.descriptors) c.descriptors = [c.descriptors copy];
  s.characteristics = all;
  WhenKnown(^(bool on) {
    if (!on) return TellServed(handle, kFailure);
    NSMutableArray<CBMutableService*>* includes = [NSMutableArray array];
    for (jint i : in) if (g_services[@(i)]) [includes addObject:g_services[@(i)]];
    s.includedServices = includes;
    g_services[@(handle)] = s;
    [g_characteristics addEntriesFromDictionary:numbered];
    @try {
      [g_manager addService:s];
    } @catch (NSException* e) {  // ("the specified UUID is not allowed", ...)
      ALOGW("bluetooth: service %s: %s", s.UUID.UUIDString.UTF8String, e.reason.UTF8String);
      [g_services removeObjectForKey:@(handle)];
      TellServed(handle, kFailure);
    }
  });
}

void p_stopServing(JNIEnv*, jclass, jint handle) {
  WhenKnown(^(bool on) {
    CBMutableService* s = g_services[@(handle)];
    if (!s) return;
    [g_services removeObjectForKey:@(handle)];
    for (CBCharacteristic* c in s.characteristics) {
      [g_characteristics removeObjectForKey:@(HandleOf(g_characteristics, static_cast<CBMutableCharacteristic*>(c)))];
    }
    if (on) [g_manager removeService:s];
  });
}

// `beacon`: what follows 0x02 0x15 in an iBeacon's data, or null.
void p_advertise(JNIEnv* env, jclass, jstring jname, jobjectArray services, jbyteArray jbeacon) {
  NSString* name = Str(env, jname);
  NSData* beacon = Bytes(env, jbeacon);
  NSMutableArray<CBUUID*>* uuids = [NSMutableArray array];
  for (jsize i = 0; i < env->GetArrayLength(services); i++) {
    auto s = static_cast<jstring>(env->GetObjectArrayElement(services, i));
    [uuids addObject:Uuid(Str(env, s))];
    env->DeleteLocalRef(s);
  }
  WhenKnown(^(bool on) {
    if (!on) return TellAdvertising(kInternalError);
    NSMutableDictionary<NSString*, id>* ad = [NSMutableDictionary dictionary];
#if TARGET_OS_IPHONE
    if (beacon.length == 21) {
      auto* b = static_cast<const uint8_t*>(beacon.bytes);
      CLBeaconRegion* region = [[CLBeaconRegion alloc] initWithUUID:[[NSUUID alloc] initWithUUIDBytes:b]
                                                              major:CLBeaconMajorValue(b[16] << 8 | b[17])
                                                              minor:CLBeaconMinorValue(b[18] << 8 | b[19])
                                                         identifier:@"andropkg"];
      ad = [region peripheralDataWithMeasuredPower:@(int8_t(b[20]))];
    }
#endif
    if (name) ad[CBAdvertisementDataLocalNameKey] = name;
    if (uuids.count) ad[CBAdvertisementDataServiceUUIDsKey] = uuids;
    if (g_manager.isAdvertising) [g_manager stopAdvertising];
    [g_manager startAdvertising:ad];
  });
}
void p_stopAdvertising(JNIEnv*, jclass) {
  WhenKnown(^(bool on) {
    if (on) [g_manager stopAdvertising];
  });
}

void p_respond(JNIEnv* env, jclass, jint request, jint status, jbyteArray jvalue) {
  NSData* value = Bytes(env, jvalue);
  dispatch_async(Queue(), ^{
    CBATTRequest* r = g_requests[@(request)];
    if (!r) return;
    [g_requests removeObjectForKey:@(request)];
    if (value) r.value = value;
    // (Android's codes up to 0xFF are the protocol's.)
    [g_manager respondToRequest:r withResult:CBATTError(status >= 0 && status <= 0xFF ? status : CBATTErrorUnlikelyError)];
  });
}

void p_tell(JNIEnv* env, jclass, jstring who, jint handle, jbyteArray jvalue) {
  NSString* ident = Str(env, who);
  NSData* value = Bytes(env, jvalue);
  dispatch_async(Queue(), ^{
    CBCentral* central = g_centrals[ident];
    CBMutableCharacteristic* c = g_characteristics[@(handle)];
    if (!central || !c) {
      WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.told, kFailure); });
      return;
    }
    [g_untold addObject:@[ c, value, central ]];
    if (g_untold.count == 1) SendUntold();
  });
}

}  // namespace

void andropkg_bind_bluetooth_peripheral(JNIEnv* env, jclass c) {
#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kMethods[] = {
      M("serve", "(ILjava/lang/String;Z[I[I[Ljava/lang/String;[[B)V", p_serve),
      M("stopServing", "(I)V", p_stopServing),
      M("advertise", "(Ljava/lang/String;[Ljava/lang/String;[B)V", p_advertise),
      M("stopAdvertising", "()V", p_stopAdvertising),
      M("respond", "(II[B)V", p_respond),
      M("tell", "(Ljava/lang/String;I[B)V", p_tell),
  };
#undef M
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  gCall.served = env->GetStaticMethodID(c, "onServed", "(II)V");
  gCall.advertising = env->GetStaticMethodID(c, "onAdvertising", "(I)V");
  gCall.request = env->GetStaticMethodID(c, "onRequest", "(Ljava/lang/String;IIII[BII)V");
  gCall.subscribed = env->GetStaticMethodID(c, "onSubscribed", "(Ljava/lang/String;IIZ)V");
  gCall.told = env->GetStaticMethodID(c, "onTold", "(I)V");
}

// ---- the pretend radio, and its guest

@interface AndropkgPretendGuest : NSObject  // a CBCentral
@end
@implementation AndropkgPretendGuest
- (NSUUID*)identifier { return [[NSUUID alloc] initWithUUIDString:@"3E7B0C11-52AF-4D7E-8B1C-9F6A5D4C3B2A"]; }
- (NSUInteger)maximumUpdateValueLength { return 20; }
@end

@interface AndropkgPretendRequest : NSObject  // a CBATTRequest
@property(nonatomic) CBCentral* central;
@property(nonatomic) CBCharacteristic* characteristic;
@property(nonatomic) NSUInteger offset;
@property(nonatomic, copy) NSData* value;
@property(nonatomic, copy) void (^done)(CBATTError, NSData*);
@end
@implementation AndropkgPretendRequest
@end

@interface AndropkgPretendManager : NSObject
@end
@implementation AndropkgPretendManager {
 @public
  dispatch_queue_t queue;
  __weak id<CBPeripheralManagerDelegate> delegate;
  NSMutableArray<CBMutableService*>* services;
  NSDictionary* advertisement;
  AndropkgPretendGuest* guest;
  NSMutableArray<void (^)(void)>* steps;  // what the guest has still to do
  CBCharacteristic* subscribed;
  int heard;   // notifications, by the guest
  int offers;  // values given to updateValue
}
- (CBManagerState)state { return PretendRadio() ? CBManagerStatePoweredOn : CBManagerStatePoweredOff; }
- (BOOL)isAdvertising { return advertisement != nil; }
- (void)later:(int)ms do:(void (^)(id<CBPeripheralManagerDelegate> d, CBPeripheralManager* me))f {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, int64_t(ms) * int64_t(NSEC_PER_MSEC)), queue, ^{ f(self->delegate, (CBPeripheralManager*)self); });
}
- (void)addService:(CBMutableService*)s {
  [services addObject:s];
  [self later:5 do:^(id<CBPeripheralManagerDelegate> d, CBPeripheralManager* me) { [d peripheralManager:me didAddService:s error:nil]; }];
}
- (void)removeService:(CBMutableService*)s { [services removeObject:s]; }
- (void)startAdvertising:(NSDictionary*)ad {
  advertisement = ad;
  NSArray<CBUUID*>* uuids = ad[CBAdvertisementDataServiceUUIDsKey];
  ALOGI("bluetooth guest: sees \"%s\" %s", [ad[CBAdvertisementDataLocalNameKey] ?: @"" UTF8String],
        [[uuids valueForKey:@"UUIDString"] componentsJoinedByString:@" "].UTF8String ?: "");
  [self later:5 do:^(id<CBPeripheralManagerDelegate> d, CBPeripheralManager* me) { [d peripheralManagerDidStartAdvertising:me error:nil]; }];
  [self later:100 do:^(id<CBPeripheralManagerDelegate> d, CBPeripheralManager* me) { [self visit]; }];
}
- (void)stopAdvertising { advertisement = nil; }

- (void)respondToRequest:(CBATTRequest*)r withResult:(CBATTError)result {
  auto* own = (AndropkgPretendRequest*)(id)r;
  if (own.done) own.done(result, own.value);
}
- (void)ask:(CBCharacteristic*)c offset:(NSUInteger)offset value:(NSData*)value then:(void (^)(CBATTError, NSData*))done {
  AndropkgPretendRequest* r = [AndropkgPretendRequest new];
  r.central = (CBCentral*)guest;
  r.characteristic = c;
  r.offset = offset;
  r.value = value;
  r.done = done;
  if (value) [delegate peripheralManager:(CBPeripheralManager*)self didReceiveWriteRequests:@[ (CBATTRequest*)r ]];
  else [delegate peripheralManager:(CBPeripheralManager*)self didReceiveReadRequest:(CBATTRequest*)r];
}
- (BOOL)updateValue:(NSData*)value forCharacteristic:(CBMutableCharacteristic*)c onSubscribedCentrals:(NSArray<CBCentral*>*)centrals {
  if (++offers % 2 == 0) {  // no room for it now
    [self later:5 do:^(id<CBPeripheralManagerDelegate> d, CBPeripheralManager* me) { [d peripheralManagerIsReadyToUpdateSubscribers:me]; }];
    return NO;
  }
  if (c != subscribed) return YES;
  ALOGI("bluetooth guest: %s says %s", c.UUID.UUIDString.UTF8String, [self text:value]);
  if (++heard == 3) {
    [self later:5 do:^(id<CBPeripheralManagerDelegate> d, CBPeripheralManager* me) {
      self->subscribed = nil;
      [d peripheralManager:me central:(CBCentral*)self->guest didUnsubscribeFromCharacteristic:c];
      [self next];
    }];
  }
  return YES;
}
- (const char*)text:(NSData*)d {
  NSString* s = [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding];
  return (s && [s rangeOfCharacterFromSet:NSCharacterSet.controlCharacterSet].location == NSNotFound ? s : d.description).UTF8String;
}
- (void)next {
  if (!steps.count) {
    ALOGI("bluetooth guest: leaves");
    steps = nil;
    return;
  }
  void (^step)(void) = steps[0];
  [steps removeObjectAtIndex:0];
  step();
}
// A long value comes in pieces, for as long as they are full.
- (void)read:(CBCharacteristic*)c so:(NSMutableData*)far {
  [self ask:c offset:far.length value:nil then:^(CBATTError e, NSData* piece) {
    NSUInteger most = [self->guest maximumUpdateValueLength] + kAttHeader - 1;
    [far appendData:[piece subdataWithRange:NSMakeRange(0, MIN(most, piece.length))]];
    if (e == CBATTErrorSuccess && piece.length >= most) return [self read:c so:far];
    ALOGI("bluetooth guest: %s is %s (%d)", c.UUID.UUIDString.UTF8String, [self text:far], int(e));
    [self next];
  }];
}
- (void)visit {
  if (!advertisement || steps || !services.count) return;
  ALOGI("bluetooth guest: comes");
  steps = [NSMutableArray array];
  __weak AndropkgPretendManager* weak = self;
  for (CBMutableService* s in services) {
    for (CBCharacteristic* c in s.characteristics) {
      NSString* uuid = c.UUID.UUIDString;
      if (c.properties & CBCharacteristicPropertyRead) [steps addObject:^{ [weak read:c so:[NSMutableData data]]; }];
      if (c.properties & CBCharacteristicPropertyWriteWithoutResponse) {
        [steps addObject:^{
          [weak ask:c offset:0 value:[@"quiet" dataUsingEncoding:NSUTF8StringEncoding] then:nil];
          [weak next];
        }];
      }
      if (c.properties & CBCharacteristicPropertyWrite) {
        [steps addObject:^{
          [weak ask:c offset:0 value:[@"hello" dataUsingEncoding:NSUTF8StringEncoding] then:^(CBATTError e, NSData*) {
            ALOGI("bluetooth guest: wrote %s (%d)", uuid.UTF8String, int(e));
            [weak next];
          }];
        }];
        [steps addObject:^{ [weak writeLong:c]; }];
      }
      if (c.properties & (CBCharacteristicPropertyNotify | CBCharacteristicPropertyIndicate)) {
        [steps addObject:^{
          AndropkgPretendManager* me = weak;
          me->subscribed = c;
          me->heard = 0;
          [me->delegate peripheralManager:(CBPeripheralManager*)me central:(CBCentral*)me->guest didSubscribeToCharacteristic:c];
        }];
      }
    }
  }
  [self next];
}
- (void)writeLong:(CBCharacteristic*)c {
  NSData* all = [@"a value that is too long for one packet of the guest" dataUsingEncoding:NSUTF8StringEncoding];
  NSMutableArray* parts = [NSMutableArray array];
  for (NSUInteger at = 0; at < all.length; at += 18) {
    AndropkgPretendRequest* r = [AndropkgPretendRequest new];
    r.central = (CBCentral*)guest;
    r.characteristic = c;
    r.offset = at;
    r.value = [all subdataWithRange:NSMakeRange(at, MIN(NSUInteger(18), all.length - at))];
    r.done = ^(CBATTError e, NSData*) {
      ALOGI("bluetooth guest: wrote %s at length (%d)", c.UUID.UUIDString.UTF8String, int(e));
      [self next];
    };
    [parts addObject:r];
  }
  [delegate peripheralManager:(CBPeripheralManager*)self didReceiveWriteRequests:parts];
}
@end

static CBPeripheralManager* PretendManager(id<CBPeripheralManagerDelegate> delegate, dispatch_queue_t queue) {
  AndropkgPretendManager* m = [AndropkgPretendManager new];
  m->queue = queue;
  m->delegate = delegate;
  m->services = [NSMutableArray array];
  m->guest = [AndropkgPretendGuest new];
  dispatch_async(queue, ^{ [delegate peripheralManagerDidUpdateState:(CBPeripheralManager*)m]; });
  return (CBPeripheralManager*)m;
}

void andropkg_bluetooth_pretend_on() {
  if (g_manager) [g_own peripheralManagerDidUpdateState:g_manager];
}
