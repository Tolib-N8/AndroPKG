// andropkg: Bluetooth Low Energy on CoreBluetooth (Java: dev.andropkg.system.BluetoothImpl).
// iOS names devices by identifiers of its own instead of addresses, pairs by itself when a device
// wants it, and asks the user before an app's first use: nothing here touches CoreBluetooth
// before the Android app scans, connects or asks for its permission.
//
// On the Mac, and on a phone with ANDROPKG_TEST_BLUETOOTH set, two pretend devices are around
// ("off": the radio is off; "ask": the permission is asked for first; "denied": the user has said no).
#include "bluetooth.h"
#include "host_permissions.h"

#include <TargetConditionals.h>
#include <stdlib.h>
#include <string.h>

#include <atomic>
#include <string>
#include <vector>

using andropkg_permissions::kBluetooth;
using namespace andropkg_bluetooth;

namespace andropkg_bluetooth {

JavaVM* gVm;
jclass gClass;

bool Pretend() {
#if TARGET_OS_IPHONE
  static const bool pretend = getenv("ANDROPKG_TEST_BLUETOOTH") != nullptr;
  return pretend;
#else
  return true;
#endif
}
bool PretendIs(const char* what) {
  const char* v = getenv("ANDROPKG_TEST_BLUETOOTH");
  return v && !strcmp(v, what);
}
static std::atomic<bool> gPretendAsked, gPretendOn;
bool PretendRadio() { return !PretendIs("off") || gPretendOn; }

dispatch_queue_t Queue() {
  static dispatch_queue_t q = dispatch_queue_create("andropkg.bluetooth", DISPATCH_QUEUE_SERIAL);
  return q;
}

NSString* Str(JNIEnv* env, jstring s) {
  if (s == nullptr) return nil;
  const jchar* c = env->GetStringChars(s, nullptr);
  NSString* r = [NSString stringWithCharacters:reinterpret_cast<const unichar*>(c) length:NSUInteger(env->GetStringLength(s))];
  env->ReleaseStringChars(s, c);
  return r;
}
jstring JavaString(JNIEnv* env, NSString* s) {
  if (s == nil) return nullptr;
  std::vector<unichar> c(s.length + 1);
  [s getCharacters:c.data() range:NSMakeRange(0, s.length)];
  return env->NewString(reinterpret_cast<const jchar*>(c.data()), jsize(s.length));
}
jbyteArray JavaBytes(JNIEnv* env, NSData* d) {
  if (d == nil) return nullptr;
  jbyteArray a = env->NewByteArray(jsize(d.length));
  env->SetByteArrayRegion(a, 0, jsize(d.length), static_cast<const jbyte*>(d.bytes));
  return a;
}
NSData* Bytes(JNIEnv* env, jbyteArray a) {
  if (a == nullptr) return nil;
  NSMutableData* d = [NSMutableData dataWithLength:NSUInteger(env->GetArrayLength(a))];
  env->GetByteArrayRegion(a, 0, jsize(d.length), static_cast<jbyte*>(d.mutableBytes));
  return d;
}

NSString* LongUuid(CBUUID* u) {
  NSData* d = u.data;
  auto* b = static_cast<const uint8_t*>(d.bytes);
  if (d.length == 16) return [[NSUUID alloc] initWithUUIDBytes:b].UUIDString.lowercaseString;
  uint32_t v = 0;
  for (NSUInteger i = 0; i < d.length; i++) v = v << 8 | b[i];
  return [NSString stringWithFormat:@"%08x-0000-1000-8000-00805f9b34fb", v];
}
CBUUID* Uuid(NSString* s) {
  if ([s hasPrefix:@"0000"] && [s hasSuffix:@"-0000-1000-8000-00805f9b34fb"]) s = [s substringWithRange:NSMakeRange(4, 4)];
  return [CBUUID UUIDWithString:s];
}

}  // namespace andropkg_bluetooth

namespace {

struct {
  jmethodID state;       // static void onState(int state)
  jmethodID found;       // static void onFound(String id, String name, int rssi, byte[] record, boolean connectable)
  jmethodID connection;  // static void onConnection(String id, boolean connected, int status)
  jmethodID services;    // static void onServices(String id, int status, int[] what, String[] uuids)
  jmethodID value;       // static void onValue(String id, int handle, int status, byte[] value, boolean notified)
  jmethodID written;     // static void onWritten(String id, int handle, int status)
  jmethodID rssi;        // static void onRssi(String id, int rssi, int status)
  jmethodID changed;     // static void onServicesChanged(String id)
} gCall;

// BluetoothAdapter.STATE_*; BluetoothGatt.GATT_* and what Android's stack says beyond them.
constexpr int kOff = 10, kOn = 12;
constexpr int kGattSuccess = 0, kGattTimeout = 8, kGattPeerEnded = 0x13, kGattLocalHost = 0x16, kGattError = 0x85;
constexpr int kGattInvalidHandle = 1;

// ATT's errors are Android's status codes; CoreBluetooth's own are not.
int Status(NSError* e) {
  if (e == nil) return kGattSuccess;
  if ([e.domain isEqualToString:CBATTErrorDomain]) return int(e.code);
  if ([e.domain isEqualToString:CBErrorDomain]) {
    if (e.code == CBErrorConnectionTimeout) return kGattTimeout;
    if (e.code == CBErrorPeripheralDisconnected) return kGattPeerEnded;
  }
  return kGattError;
}

// ---- an advertisement, as it was in the air: iOS tells its fields, Android apps want the bytes

void Field(NSMutableData* d, uint8_t type, NSData* v) {
  NSUInteger n = MIN(v.length, NSUInteger(254));
  uint8_t head[2] = {uint8_t(n + 1), type};
  [d appendBytes:head length:2];
  [d appendBytes:v.bytes length:n];
}
NSData* Reversed(NSData* v) {
  NSMutableData* r = [NSMutableData dataWithLength:v.length];
  auto *from = static_cast<const uint8_t*>(v.bytes);
  auto *to = static_cast<uint8_t*>(r.mutableBytes);
  for (NSUInteger i = 0; i < v.length; i++) to[i] = from[v.length - 1 - i];
  return r;
}
void Uuids(NSMutableData* d, NSArray<CBUUID*>* uuids, uint8_t t16, uint8_t t32, uint8_t t128) {
  for (NSUInteger length : {2, 4, 16}) {
    NSMutableData* all = [NSMutableData data];
    for (CBUUID* u in uuids) {
      if (u.data.length == length) [all appendData:Reversed(u.data)];
    }
    if (all.length) Field(d, length == 2 ? t16 : length == 4 ? t32 : t128, all);
  }
}
NSData* Record(NSDictionary<NSString*, id>* ad) {
  NSMutableData* d = [NSMutableData data];
  uint8_t flags = 0x06;  // discoverable, no classic Bluetooth
  Field(d, 0x01, [NSData dataWithBytes:&flags length:1]);
  NSArray<CBUUID*>* services = ad[CBAdvertisementDataServiceUUIDsKey] ?: @[];
  Uuids(d, [services arrayByAddingObjectsFromArray:ad[CBAdvertisementDataOverflowServiceUUIDsKey] ?: @[]], 0x03, 0x05, 0x07);
  Uuids(d, ad[CBAdvertisementDataSolicitedServiceUUIDsKey], 0x14, 0x1F, 0x15);
  if (NSNumber* power = ad[CBAdvertisementDataTxPowerLevelKey]) {
    int8_t p = power.charValue;
    Field(d, 0x0A, [NSData dataWithBytes:&p length:1]);
  }
  NSDictionary<CBUUID*, NSData*>* data = ad[CBAdvertisementDataServiceDataKey];
  for (CBUUID* u in data) {
    NSMutableData* v = [Reversed(u.data) mutableCopy];
    [v appendData:data[u]];
    Field(d, u.data.length == 2 ? 0x16 : u.data.length == 4 ? 0x20 : 0x21, v);
  }
  if (NSData* made = ad[CBAdvertisementDataManufacturerDataKey]) Field(d, 0xFF, made);
  if (NSString* name = ad[CBAdvertisementDataLocalNameKey]) Field(d, 0x09, [name dataUsingEncoding:NSUTF8StringEncoding]);
  if (d.length < 62) d.length = 62;  // an advertisement and a scan response, as Android has them
  return d;
}

}  // namespace

// ---- a device around

@interface AndropkgPeer : NSObject
@end
@implementation AndropkgPeer {
 @public
  CBPeripheral* p;
  NSString* ident;
  // What Android calls a handle, for characteristics and descriptors. A NSNumber (its
  // characteristic's handle) stands for the "client characteristic configuration", which iOS
  // keeps for itself: written to switch notifications on and off.
  NSMutableDictionary<NSNumber*, id>* attributes;
  NSMapTable<id, NSNumber*>* handles;
  NSMutableDictionary<NSNumber*, NSNumber*>* configuration;  // characteristic -> that descriptor
  NSMutableSet<NSNumber*>* subscribed;
  NSCountedSet<NSNumber*>* reading;   // reads under way (their answers look like notifications)
  NSMutableArray<NSArray*>* unsent;   // [handle, data]: without response, when iOS can take them
  int outstanding;                    // answers that the discovery still waits for
}
@end

@interface AndropkgBluetooth : NSObject <CBCentralManagerDelegate, CBPeripheralDelegate>
@end

static AndropkgBluetooth* g_bluetooth;                // (on Queue)
static CBCentralManager* g_central;                   // (likewise; made at the first need)
static NSMutableDictionary<NSString*, AndropkgPeer*>* g_peers;
static NSArray<CBUUID*>* g_scan;                      // the services looked for; empty: all; nil: no scan
static bool g_duplicates;
static std::atomic<int> g_state{0};                   // CBManagerState, once known
static NSMutableOrderedSet<NSString*>* g_connects;    // wanted before the radio was on
static void Connect(NSString* ident);
static dispatch_semaphore_t g_known;                  // signalled when it first is

static CBCentralManager* PretendCentral(id<CBCentralManagerDelegate> delegate, dispatch_queue_t queue);

static CBCentralManager* Central() {  // (on Queue)
  if (g_central) return g_central;
  g_bluetooth = [AndropkgBluetooth new];
  if (Pretend()) {
    g_central = PretendCentral(g_bluetooth, Queue());
  } else {
    // (An alert that Bluetooth is off comes when the app wants it on: askPower.)
    g_central = [[CBCentralManager alloc] initWithDelegate:g_bluetooth queue:Queue() options:@{CBCentralManagerOptionShowPowerAlertKey : @NO}];
  }
  return g_central;
}

static AndropkgPeer* Peer(CBPeripheral* p) {  // (on Queue)
  NSString* ident = p.identifier.UUIDString;
  AndropkgPeer* peer = g_peers[ident];
  if (peer && peer->p == p) return peer;
  if (!peer) {
    peer = [AndropkgPeer new];
    peer->ident = ident;
    g_peers[ident] = peer;
  }
  peer->p = p;
  p.delegate = g_bluetooth;
  return peer;
}

static void Forget(AndropkgPeer* peer) {  // what was true of a connection that is over
  peer->attributes = nil;
  peer->handles = nil;
  peer->configuration = nil;
  peer->subscribed = [NSMutableSet set];
  peer->reading = [NSCountedSet set];
  peer->unsent = [NSMutableArray array];
  peer->outstanding = 0;
}

static void TellConnection(AndropkgPeer* peer, bool connected, int status) {
  WithEnv([&](JNIEnv* env) {
    env->CallStaticVoidMethod(gClass, gCall.connection, JavaString(env, peer->ident), jboolean(connected), status);
  });
}
static void TellValue(AndropkgPeer* peer, NSNumber* handle, int status, NSData* value, bool notified) {
  WithEnv([&](JNIEnv* env) {
    env->CallStaticVoidMethod(gClass, gCall.value, JavaString(env, peer->ident), handle.intValue, status,
                              JavaBytes(env, value ?: [NSData data]), jboolean(notified));
  });
}
static void TellWritten(AndropkgPeer* peer, NSNumber* handle, int status) {
  WithEnv([&](JNIEnv* env) {
    env->CallStaticVoidMethod(gClass, gCall.written, JavaString(env, peer->ident), handle.intValue, status);
  });
}

static void SendUnsent(AndropkgPeer* peer) {
  while (peer->unsent.count && peer->p.canSendWriteWithoutResponse) {
    NSNumber* handle = peer->unsent[0][0];
    NSData* data = peer->unsent[0][1];
    [peer->unsent removeObjectAtIndex:0];
    CBCharacteristic* c = peer->attributes[handle];
    if (c) [peer->p writeValue:data forCharacteristic:c type:CBCharacteristicWriteWithoutResponse];
    TellWritten(peer, handle, c ? kGattSuccess : kGattInvalidHandle);
  }
}

// All of them have answered: number everything as a device would, and tell. For each service its
// first number is its own; then for each characteristic a declaration, its value, its descriptors.
static void TellServices(AndropkgPeer* peer) {
  static CBUUID* kConfiguration = [CBUUID UUIDWithString:@"2902"];
  peer->attributes = [NSMutableDictionary dictionary];
  peer->handles = [NSMapTable mapTableWithKeyOptions:NSPointerFunctionsObjectPointerPersonality valueOptions:NSPointerFunctionsStrongMemory];
  peer->configuration = [NSMutableDictionary dictionary];
  std::vector<jint> what;  // kind (0 service, 1 characteristic, 2 descriptor, 3 included), handle, properties
  std::vector<NSString*> uuids;
  int next = 1;
  auto add = [&](int kind, int handle, int more, CBUUID* uuid) {
    what.insert(what.end(), {kind, handle, more});
    uuids.push_back(LongUuid(uuid));
  };
  NSMapTable<CBService*, NSNumber*>* of = [NSMapTable strongToStrongObjectsMapTable];
  for (CBService* s in peer->p.services) {
    [of setObject:@(next) forKey:s];
    next += 1 + int(s.includedServices.count);
    for (CBCharacteristic* c in s.characteristics) next += 2 + int(c.descriptors.count) + 1;
  }
  for (CBService* s in peer->p.services) {
    int h = [of objectForKey:s].intValue;
    add(0, h++, s.isPrimary ? 0 : 1, s.UUID);
    for (CBService* in in s.includedServices) {
      NSNumber* there = [of objectForKey:in];
      h++;
      if (there) add(3, there.intValue, in.isPrimary ? 0 : 1, in.UUID);
    }
    for (CBCharacteristic* c in s.characteristics) {
      NSNumber* handle = @(h + 1);
      h += 2;
      add(1, handle.intValue, int(c.properties & 0xFF), c.UUID);
      peer->attributes[handle] = c;
      [peer->handles setObject:handle forKey:c];
      bool configurable = c.properties & (CBCharacteristicPropertyNotify | CBCharacteristicPropertyIndicate |
                                          CBCharacteristicPropertyNotifyEncryptionRequired | CBCharacteristicPropertyIndicateEncryptionRequired);
      for (CBDescriptor* d in c.descriptors) {
        if (configurable && [d.UUID isEqual:kConfiguration]) continue;  // (its number is the last one)
        peer->attributes[@(h)] = d;
        [peer->handles setObject:@(h) forKey:d];
        add(2, h++, 0, d.UUID);
      }
      if (configurable) {
        peer->attributes[@(h)] = handle;
        peer->configuration[handle] = @(h);
        add(2, h++, 0, kConfiguration);
      }
    }
  }
  WithEnv([&](JNIEnv* env) {
    jintArray w = env->NewIntArray(jsize(what.size()));
    env->SetIntArrayRegion(w, 0, jsize(what.size()), what.data());
    jobjectArray u = env->NewObjectArray(jsize(uuids.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < uuids.size(); i++) {
      jstring s = JavaString(env, uuids[i]);
      env->SetObjectArrayElement(u, jsize(i), s);
      env->DeleteLocalRef(s);
    }
    env->CallStaticVoidMethod(gClass, gCall.services, JavaString(env, peer->ident), kGattSuccess, w, u);
  });
}

@implementation AndropkgBluetooth
- (void)centralManagerDidUpdateState:(CBCentralManager*)central {
  int state = int(central.state);
  g_state = state;
  if (state == CBManagerStateUnknown || state == CBManagerStateResetting) return;
  dispatch_semaphore_signal(g_known);
  andropkg_permissions::Answered(kBluetooth);
  bool on = state == CBManagerStatePoweredOn;
  if (on && g_scan) {
    [central scanForPeripheralsWithServices:g_scan.count ? g_scan : nil
                                    options:@{CBCentralManagerScanOptionAllowDuplicatesKey : @(g_duplicates)}];
  }
  if (on) {
    NSArray<NSString*>* waiting = g_connects.array;
    g_connects = nil;
    for (NSString* ident in waiting) Connect(ident);
  }
  if (!on) {  // iOS does not say that they are gone
    for (AndropkgPeer* peer in g_peers.allValues) {
      if (peer->attributes || peer->p.state == CBPeripheralStateConnected) {
        Forget(peer);
        TellConnection(peer, false, kGattLocalHost);
      }
    }
  }
  int android = on || state == CBManagerStateUnauthorized ? kOn : kOff;
  WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.state, android); });
}
- (void)centralManager:(CBCentralManager*)central
    didDiscoverPeripheral:(CBPeripheral*)p
        advertisementData:(NSDictionary<NSString*, id>*)ad
                     RSSI:(NSNumber*)rssi {
  AndropkgPeer* peer = Peer(p);
  int strength = rssi.intValue == 127 ? -127 : rssi.intValue;  // (127: not known)
  NSString* name = ad[CBAdvertisementDataLocalNameKey] ?: p.name;
  WithEnv([&](JNIEnv* env) {
    env->CallStaticVoidMethod(gClass, gCall.found, JavaString(env, peer->ident), JavaString(env, name), strength, JavaBytes(env, Record(ad)),
                              jboolean([ad[CBAdvertisementDataIsConnectable] boolValue]));
  });
}
- (void)centralManager:(CBCentralManager*)central didConnectPeripheral:(CBPeripheral*)p {
  AndropkgPeer* peer = Peer(p);
  Forget(peer);
  TellConnection(peer, true, kGattSuccess);
}
- (void)centralManager:(CBCentralManager*)central didFailToConnectPeripheral:(CBPeripheral*)p error:(NSError*)error {
  TellConnection(Peer(p), false, kGattError);
}
- (void)centralManager:(CBCentralManager*)central didDisconnectPeripheral:(CBPeripheral*)p error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  Forget(peer);
  TellConnection(peer, false, Status(error));
}

// ---- its services

- (void)answered:(AndropkgPeer*)peer {
  if (peer->outstanding > 0 && --peer->outstanding == 0) TellServices(peer);
}
- (void)peripheral:(CBPeripheral*)p didDiscoverServices:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  if (error) {
    int status = Status(error);
    WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.services, JavaString(env, peer->ident), status, nullptr, nullptr); });
    return;
  }
  peer->outstanding = 1;
  for (CBService* s in p.services) {
    peer->outstanding += 2;
    [p discoverIncludedServices:nil forService:s];
    [p discoverCharacteristics:nil forService:s];
  }
  [self answered:peer];
}
- (void)peripheral:(CBPeripheral*)p didDiscoverIncludedServicesForService:(CBService*)service error:(NSError*)error {
  [self answered:Peer(p)];
}
- (void)peripheral:(CBPeripheral*)p didDiscoverCharacteristicsForService:(CBService*)service error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  for (CBCharacteristic* c in service.characteristics) {
    peer->outstanding++;
    [p discoverDescriptorsForCharacteristic:c];
  }
  [self answered:peer];
}
- (void)peripheral:(CBPeripheral*)p didDiscoverDescriptorsForCharacteristic:(CBCharacteristic*)c error:(NSError*)error {
  [self answered:Peer(p)];
}
- (void)peripheral:(CBPeripheral*)p didModifyServices:(NSArray<CBService*>*)gone {
  AndropkgPeer* peer = Peer(p);
  WithEnv([&](JNIEnv* env) { env->CallStaticVoidMethod(gClass, gCall.changed, JavaString(env, peer->ident)); });
}

// ---- values

- (void)peripheral:(CBPeripheral*)p didUpdateValueForCharacteristic:(CBCharacteristic*)c error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  NSNumber* handle = [peer->handles objectForKey:c];
  if (!handle) return;
  bool read = [peer->reading countForObject:handle] > 0;
  if (read) [peer->reading removeObject:handle];
  if (!read && error) return;
  TellValue(peer, handle, Status(error), error ? nil : c.value, !read);
}
- (void)peripheral:(CBPeripheral*)p didUpdateValueForDescriptor:(CBDescriptor*)d error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  NSNumber* handle = [peer->handles objectForKey:d];
  if (!handle) return;
  NSData* value = nil;  // iOS has made something of it already
  if ([d.value isKindOfClass:NSData.class]) {
    value = d.value;
  } else if ([d.value isKindOfClass:NSString.class]) {
    value = [d.value dataUsingEncoding:NSUTF8StringEncoding];
  } else if ([d.value isKindOfClass:NSNumber.class]) {
    uint16_t v = [d.value unsignedShortValue];
    value = [NSData dataWithBytes:&v length:2];
  }
  TellValue(peer, handle, Status(error), value, false);
}
- (void)peripheral:(CBPeripheral*)p didWriteValueForCharacteristic:(CBCharacteristic*)c error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  if (NSNumber* handle = [peer->handles objectForKey:c]) TellWritten(peer, handle, Status(error));
}
- (void)peripheral:(CBPeripheral*)p didWriteValueForDescriptor:(CBDescriptor*)d error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  if (NSNumber* handle = [peer->handles objectForKey:d]) TellWritten(peer, handle, Status(error));
}
- (void)peripheral:(CBPeripheral*)p didUpdateNotificationStateForCharacteristic:(CBCharacteristic*)c error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  NSNumber* handle = [peer->handles objectForKey:c];
  NSNumber* configuration = handle ? peer->configuration[handle] : nil;
  if (!configuration) return;
  if (error) [peer->subscribed removeObject:handle];
  TellWritten(peer, configuration, Status(error));
}
- (void)peripheralIsReadyToSendWriteWithoutResponse:(CBPeripheral*)p {
  SendUnsent(Peer(p));
}
- (void)peripheral:(CBPeripheral*)p didReadRSSI:(NSNumber*)rssi error:(NSError*)error {
  AndropkgPeer* peer = Peer(p);
  WithEnv([&](JNIEnv* env) {
    env->CallStaticVoidMethod(gClass, gCall.rssi, JavaString(env, peer->ident), rssi.intValue, Status(error));
  });
}
@end

// ---- the pretend devices: they answer as CBCentralManager and CBPeripheral do

@interface AndropkgPretendPeripheral : NSObject {
 @public
  dispatch_queue_t queue;
  __weak id delegate;
  NSUUID* identifier;
  NSString* name;
  CBPeripheralState state;
  NSArray<CBMutableService*>* all;
  NSArray<CBMutableService*>* services;
  NSMutableSet<CBCharacteristic*>* notifying;
  int beats;
  void (^drop)(NSError*);  // the device ends the connection
}
@end

static CBUUID* U(NSString* s) { return [CBUUID UUIDWithString:s]; }
static NSData* D(std::initializer_list<uint8_t> b) { return [NSData dataWithBytes:b.begin() length:b.size()]; }

@implementation AndropkgPretendPeripheral
- (instancetype)initOn:(dispatch_queue_t)q {
  self = [super init];
  queue = q;
  identifier = [[NSUUID alloc] initWithUUIDString:@"6B1D0A52-7C5E-4E0B-9A43-2F1C5D7E8A90"];
  name = @"Pulse 7";
  notifying = [NSMutableSet set];
  auto characteristic = [](NSString* uuid, CBCharacteristicProperties is, NSData* value) {
    CBMutableCharacteristic* c = [[CBMutableCharacteristic alloc] initWithType:U(uuid) properties:is value:nil
                                                                   permissions:CBAttributePermissionsReadable | CBAttributePermissionsWriteable];
    c.value = value;
    return c;
  };
  CBMutableService* heart = [[CBMutableService alloc] initWithType:U(@"180D") primary:YES];
  CBMutableCharacteristic* rate = characteristic(@"2A37", CBCharacteristicPropertyNotify, nil);
  rate.descriptors = @[ [[CBMutableDescriptor alloc] initWithType:U(CBUUIDCharacteristicUserDescriptionString) value:@"Пульс"] ];
  heart.characteristics = @[ rate, characteristic(@"2A38", CBCharacteristicPropertyRead, D({1})), characteristic(@"2A39", CBCharacteristicPropertyWrite, nil) ];
  CBMutableService* battery = [[CBMutableService alloc] initWithType:U(@"180F") primary:YES];
  battery.characteristics = @[ characteristic(@"2A19", CBCharacteristicProperties(CBCharacteristicPropertyRead | CBCharacteristicPropertyNotify), D({87})) ];
  CBMutableService* serial = [[CBMutableService alloc] initWithType:U(@"6E400001-B5A3-F393-E0A9-E50E24DCCA9E") primary:YES];
  serial.characteristics = @[
    characteristic(@"6E400002-B5A3-F393-E0A9-E50E24DCCA9E", CBCharacteristicProperties(CBCharacteristicPropertyWrite | CBCharacteristicPropertyWriteWithoutResponse), nil),
    characteristic(@"6E400003-B5A3-F393-E0A9-E50E24DCCA9E", CBCharacteristicPropertyIndicate, nil),
    characteristic(@"6E400004-B5A3-F393-E0A9-E50E24DCCA9E", CBCharacteristicPropertyRead, nil),  // wants pairing
  ];
  serial.includedServices = @[ battery ];
  all = @[ heart, battery, serial ];
  return self;
}
- (NSUUID*)identifier { return identifier; }
- (NSString*)name { return name; }
- (CBPeripheralState)state { return state; }
- (NSArray*)services { return services; }
- (void)setDelegate:(id)d { delegate = d; }
- (BOOL)canSendWriteWithoutResponse { return YES; }
- (NSUInteger)maximumWriteValueLengthForType:(CBCharacteristicWriteType)type { return 182; }
- (void)later:(void (^)(id d, CBPeripheral* me))f {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_MSEC), queue, ^{
    if (self->state == CBPeripheralStateConnected) f(self->delegate, (CBPeripheral*)self);
  });
}
- (void)discoverServices:(NSArray*)which {
  [self later:^(id d, CBPeripheral* me) {
    self->services = self->all;
    [d peripheral:me didDiscoverServices:nil];
  }];
}
- (void)discoverIncludedServices:(NSArray*)which forService:(CBService*)s {
  [self later:^(id d, CBPeripheral* me) { [d peripheral:me didDiscoverIncludedServicesForService:s error:nil]; }];
}
- (void)discoverCharacteristics:(NSArray*)which forService:(CBService*)s {
  [self later:^(id d, CBPeripheral* me) { [d peripheral:me didDiscoverCharacteristicsForService:s error:nil]; }];
}
- (void)discoverDescriptorsForCharacteristic:(CBCharacteristic*)c {
  [self later:^(id d, CBPeripheral* me) { [d peripheral:me didDiscoverDescriptorsForCharacteristic:c error:nil]; }];
}
- (void)readValueForCharacteristic:(CBCharacteristic*)c {
  [self later:^(id d, CBPeripheral* me) {
    NSError* e = c.value ? nil : [NSError errorWithDomain:CBATTErrorDomain code:CBATTErrorInsufficientAuthentication userInfo:nil];
    [d peripheral:me didUpdateValueForCharacteristic:c error:e];
  }];
}
- (void)readValueForDescriptor:(CBDescriptor*)c {
  [self later:^(id d, CBPeripheral* me) { [d peripheral:me didUpdateValueForDescriptor:c error:nil]; }];
}
- (void)writeValue:(NSData*)v forCharacteristic:(CBMutableCharacteristic*)c type:(CBCharacteristicWriteType)type {
  [self later:^(id d, CBPeripheral* me) {
    if (type == CBCharacteristicWriteWithResponse) [d peripheral:me didWriteValueForCharacteristic:c error:nil];
    if ([v isEqual:D({0xFF})]) self->drop([NSError errorWithDomain:CBErrorDomain code:CBErrorPeripheralDisconnected userInfo:nil]);
    CBMutableCharacteristic* out = (CBMutableCharacteristic*)self->all[2].characteristics[1];
    if (c != self->all[2].characteristics[0] || ![self->notifying containsObject:out]) return;
    NSString* s = [[NSString alloc] initWithData:v encoding:NSUTF8StringEncoding];
    out.value = [s.uppercaseString dataUsingEncoding:NSUTF8StringEncoding];  // it answers
    [d peripheral:me didUpdateValueForCharacteristic:out error:nil];
  }];
}
- (void)writeValue:(NSData*)v forDescriptor:(CBDescriptor*)c {
  [self later:^(id d, CBPeripheral* me) { [d peripheral:me didWriteValueForDescriptor:c error:nil]; }];
}
- (void)setNotifyValue:(BOOL)on forCharacteristic:(CBMutableCharacteristic*)c {
  [self later:^(id d, CBPeripheral* me) {
    if (on) [self->notifying addObject:c]; else [self->notifying removeObject:c];
    [d peripheral:me didUpdateNotificationStateForCharacteristic:c error:nil];
    if (on && c == self->all[0].characteristics[0]) [self beat];
  }];
}
- (void)beat {
  [self later:^(id d, CBPeripheral* me) {
    CBMutableCharacteristic* c = (CBMutableCharacteristic*)self->all[0].characteristics[0];
    if (![self->notifying containsObject:c]) return;
    c.value = D({0, uint8_t(60 + self->beats++ % 5)});
    [d peripheral:me didUpdateValueForCharacteristic:c error:nil];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), self->queue, ^{ [self beat]; });
  }];
}
- (void)readRSSI {
  [self later:^(id d, CBPeripheral* me) { [d peripheral:me didReadRSSI:@(-48) error:nil]; }];
}
@end

@interface AndropkgPretendCentral : NSObject
@end
@implementation AndropkgPretendCentral {
 @public
  dispatch_queue_t queue;
  __weak id<CBCentralManagerDelegate> delegate;
  AndropkgPretendPeripheral *pulse, *beacon;
  int scan;
}
- (CBManagerState)state { return PretendRadio() ? CBManagerStatePoweredOn : CBManagerStatePoweredOff; }
- (void)scanForPeripheralsWithServices:(NSArray<CBUUID*>*)which options:(NSDictionary*)options {
  int round = ++scan;
  [self advertise:round to:which again:[options[CBCentralManagerScanOptionAllowDuplicatesKey] boolValue]];
}
- (void)advertise:(int)round to:(NSArray<CBUUID*>*)which again:(BOOL)again {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 20 * NSEC_PER_MSEC), queue, ^{
    if (self->scan != round) return;
    CBCentralManager* me = (CBCentralManager*)self;
    if (!which || [which containsObject:U(@"180D")]) {
      NSDictionary* ad = @{
        CBAdvertisementDataLocalNameKey : @"Pulse 7",
        CBAdvertisementDataServiceUUIDsKey : @[ U(@"180D"), U(@"6E400001-B5A3-F393-E0A9-E50E24DCCA9E") ],
        CBAdvertisementDataServiceDataKey : @{U(@"180F") : D({87})},
        CBAdvertisementDataManufacturerDataKey : D({0x34, 0x12, 1, 2, 3}),
        CBAdvertisementDataTxPowerLevelKey : @(-4),
        CBAdvertisementDataIsConnectable : @YES,
      };
      [self->delegate centralManager:me didDiscoverPeripheral:(CBPeripheral*)self->pulse advertisementData:ad RSSI:@(-50)];
    }
    if (!which) {
      NSDictionary* ad = @{CBAdvertisementDataManufacturerDataKey : D({0x99, 0x04, 5, 6}), CBAdvertisementDataIsConnectable : @NO};
      [self->delegate centralManager:me didDiscoverPeripheral:(CBPeripheral*)self->beacon advertisementData:ad RSSI:@(-80)];
    }
    if (again) [self advertise:round to:which again:YES];
  });
}
- (void)stopScan { scan++; }
- (NSArray*)retrievePeripheralsWithIdentifiers:(NSArray<NSUUID*>*)ids { return [ids containsObject:pulse->identifier] ? @[ pulse ] : @[]; }
- (void)connectPeripheral:(CBPeripheral*)p options:(NSDictionary*)options {
  auto* fake = (AndropkgPretendPeripheral*)(id)p;
  if (fake != pulse) return;  // the beacon never answers
  fake->state = CBPeripheralStateConnecting;
  __weak AndropkgPretendCentral* weak = self;
  __weak AndropkgPretendPeripheral* weakFake = fake;
  fake->drop = ^(NSError* e) { [weak ended:weakFake error:e]; };
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 20 * NSEC_PER_MSEC), queue, ^{
    if (fake->state != CBPeripheralStateConnecting) return;
    fake->state = CBPeripheralStateConnected;
    [self->delegate centralManager:(CBCentralManager*)self didConnectPeripheral:p];
  });
}
- (void)cancelPeripheralConnection:(CBPeripheral*)p {
  dispatch_async(queue, ^{ [self ended:(AndropkgPretendPeripheral*)(id)p error:nil]; });
}
- (void)ended:(AndropkgPretendPeripheral*)fake error:(NSError*)e {
  if (!fake || fake->state == CBPeripheralStateDisconnected) return;
  fake->state = CBPeripheralStateDisconnected;
  fake->services = nil;
  [fake->notifying removeAllObjects];
  [delegate centralManager:(CBCentralManager*)self didDisconnectPeripheral:(CBPeripheral*)fake error:e];
}
@end

static CBCentralManager* PretendCentral(id<CBCentralManagerDelegate> delegate, dispatch_queue_t queue) {
  AndropkgPretendCentral* c = [AndropkgPretendCentral new];
  c->queue = queue;
  c->delegate = delegate;
  c->pulse = [[AndropkgPretendPeripheral alloc] initOn:queue];
  c->beacon = [[AndropkgPretendPeripheral alloc] initOn:queue];
  c->beacon->identifier = [[NSUUID alloc] initWithUUIDString:@"0D3C9F10-1111-4B7A-8C55-A0B1C2D3E4F5"];
  c->beacon->name = nil;
  dispatch_async(queue, ^{ [delegate centralManagerDidUpdateState:(CBCentralManager*)c]; });
  return (CBCentralManager*)c;
}

// ---- the permission (host_permissions.mm)

bool andropkg_bluetooth_allowed() {
  if (Pretend()) return !PretendIs("denied") && (!PretendIs("ask") || gPretendAsked);
  return CBManager.authorization == CBManagerAuthorizationAllowedAlways;
}
bool andropkg_bluetooth_denied() {
  if (Pretend()) return PretendIs("denied");
  auto is = CBManager.authorization;
  return is == CBManagerAuthorizationDenied || is == CBManagerAuthorizationRestricted;
}
void andropkg_bluetooth_ask() {
  gPretendAsked = true;
  if (!Pretend() && CBManager.authorization != CBManagerAuthorizationNotDetermined) {
    andropkg_permissions::Answered(kBluetooth);
    return;
  }
  dispatch_async(Queue(), ^{
    bool made = g_central != nil;
    Central();  // iOS asks now, and tells centralManagerDidUpdateState
    if (made) andropkg_permissions::Answered(kBluetooth);
  });
}

static void Connect(NSString* ident) {  // (on Queue)
  AndropkgPeer* peer = g_peers[ident];
  if (!peer) {  // known from an earlier launch
    NSUUID* u = [[NSUUID alloc] initWithUUIDString:ident];
    CBPeripheral* p = u ? [g_central retrievePeripheralsWithIdentifiers:@[ u ]].firstObject : nil;
    if (p) peer = Peer(p);
  }
  if (!peer) {
    peer = [AndropkgPeer new];
    peer->ident = ident;
    TellConnection(peer, false, kGattError);
    return;
  }
  [g_central connectPeripheral:peer->p options:nil];
}

// ---- BluetoothImpl's natives

namespace {

jint b_state(JNIEnv*, jclass) {
  // (Not a reason to have iOS ask the user: an app that only looks hears that it is on.)
  if (!andropkg_bluetooth_allowed()) return kOn;
  dispatch_async(Queue(), ^{ Central(); });
  if (g_state <= int(CBManagerStateResetting)) {
    dispatch_semaphore_wait(g_known, dispatch_time(DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC));
    dispatch_semaphore_signal(g_known);
  }
  int s = g_state;
  return s == CBManagerStatePoweredOff || s == CBManagerStateUnsupported ? kOff : kOn;
}

void b_askPower(JNIEnv*, jclass) {
  if (Pretend()) {  // the user turns it on, after a while
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 300 * NSEC_PER_MSEC), Queue(), ^{
      gPretendOn = true;
      [g_bluetooth centralManagerDidUpdateState:Central()];
      andropkg_bluetooth_pretend_on();
    });
    return;
  }
  dispatch_async(Queue(), ^{
    static CBCentralManager* asks;  // iOS shows its own alert, with a way to the settings
    asks = [[CBCentralManager alloc] initWithDelegate:nil queue:Queue() options:@{CBCentralManagerOptionShowPowerAlertKey : @YES}];
  });
}

void b_scan(JNIEnv* env, jclass, jobjectArray services, jboolean duplicates) {
  NSMutableArray<CBUUID*>* which = [NSMutableArray array];
  for (jsize i = 0; services && i < env->GetArrayLength(services); i++) {
    auto s = static_cast<jstring>(env->GetObjectArrayElement(services, i));
    if (CBUUID* u = U(Str(env, s))) [which addObject:u];
    env->DeleteLocalRef(s);
  }
  dispatch_async(Queue(), ^{
    CBCentralManager* central = Central();
    g_scan = which;
    g_duplicates = duplicates;
    if (central.state != CBManagerStatePoweredOn || (Pretend() && g_state == 0)) return;  // once it is
    [central scanForPeripheralsWithServices:which.count ? which : nil options:@{CBCentralManagerScanOptionAllowDuplicatesKey : @(BOOL(duplicates))}];
  });
}
void b_stopScan(JNIEnv*, jclass) {
  dispatch_async(Queue(), ^{
    g_scan = nil;
    if (g_central.state == CBManagerStatePoweredOn) [g_central stopScan];
  });
}

void OnPeer(JNIEnv* env, jstring who, void (^f)(AndropkgPeer*)) {
  NSString* ident = Str(env, who);
  dispatch_async(Queue(), ^{
    if (AndropkgPeer* peer = g_peers[ident]) f(peer);
  });
}

void b_connect(JNIEnv* env, jclass, jstring who) {
  NSString* ident = Str(env, who);
  dispatch_async(Queue(), ^{
    Central();
    if (g_state == CBManagerStatePoweredOn) return Connect(ident);
    if (!g_connects) g_connects = [NSMutableOrderedSet orderedSet];
    [g_connects addObject:ident];
  });
}
void b_disconnect(JNIEnv* env, jclass, jstring who) {
  NSString* ident = Str(env, who);
  dispatch_async(Queue(), ^{ [g_connects removeObject:ident]; });
  OnPeer(env, who, ^(AndropkgPeer* peer) {
    if (peer->p.state != CBPeripheralStateDisconnected) [g_central cancelPeripheralConnection:peer->p];
  });
}
void b_discover(JNIEnv* env, jclass, jstring who) {
  OnPeer(env, who, ^(AndropkgPeer* peer) { [peer->p discoverServices:nil]; });
}

void b_read(JNIEnv* env, jclass, jstring who, jint h) {
  OnPeer(env, who, ^(AndropkgPeer* peer) {
    NSNumber* handle = @(h);
    id a = peer->attributes[handle];
    if ([a isKindOfClass:CBCharacteristic.class]) {
      [peer->reading addObject:handle];
      [peer->p readValueForCharacteristic:a];
    } else if ([a isKindOfClass:CBDescriptor.class]) {
      [peer->p readValueForDescriptor:a];
    } else if ([a isKindOfClass:NSNumber.class]) {
      CBCharacteristic* c = peer->attributes[a];
      bool indicates = !(c.properties & (CBCharacteristicPropertyNotify | CBCharacteristicPropertyNotifyEncryptionRequired));
      uint8_t v[2] = {uint8_t([peer->subscribed containsObject:a] ? (indicates ? 2 : 1) : 0), 0};
      TellValue(peer, handle, kGattSuccess, [NSData dataWithBytes:v length:2], false);
    } else {
      TellValue(peer, handle, kGattInvalidHandle, nil, false);
    }
  });
}
void b_write(JNIEnv* env, jclass, jstring who, jint h, jbyteArray value, jboolean response) {
  NSData* data = Bytes(env, value);
  OnPeer(env, who, ^(AndropkgPeer* peer) {
    NSNumber* handle = @(h);
    id a = peer->attributes[handle];
    if ([a isKindOfClass:CBCharacteristic.class]) {
      if (response) {
        [peer->p writeValue:data forCharacteristic:a type:CBCharacteristicWriteWithResponse];
      } else {
        [peer->unsent addObject:@[ handle, data ]];
        SendUnsent(peer);
      }
    } else if ([a isKindOfClass:CBDescriptor.class]) {
      [peer->p writeValue:data forDescriptor:a];
    } else if ([a isKindOfClass:NSNumber.class]) {
      bool on = data.length > 0 && (static_cast<const uint8_t*>(data.bytes)[0] & 3) != 0;
      if (on == [peer->subscribed containsObject:a]) return TellWritten(peer, handle, kGattSuccess);
      if (on) [peer->subscribed addObject:a]; else [peer->subscribed removeObject:a];
      [peer->p setNotifyValue:on forCharacteristic:peer->attributes[a]];
    } else {
      TellWritten(peer, handle, kGattInvalidHandle);
    }
  });
}
void b_rssi(JNIEnv* env, jclass, jstring who) {
  OnPeer(env, who, ^(AndropkgPeer* peer) { [peer->p readRSSI]; });
}
jint b_mtu(JNIEnv* env, jclass, jstring who) {
  NSString* ident = Str(env, who);
  __block int mtu = 23;
  dispatch_sync(Queue(), ^{
    AndropkgPeer* peer = g_peers[ident];
    if (peer) mtu = int([peer->p maximumWriteValueLengthForType:CBCharacteristicWriteWithoutResponse]) + 3;
  });
  return mtu;
}

}  // namespace

void andropkg_bind_bluetooth(JNIEnv* env, jclass c) {
#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kMethods[] = {
      M("state", "()I", b_state),
      M("askPower", "()V", b_askPower),
      M("scan", "([Ljava/lang/String;Z)V", b_scan),
      M("stopScan", "()V", b_stopScan),
      M("connect", "(Ljava/lang/String;)V", b_connect),
      M("disconnect", "(Ljava/lang/String;)V", b_disconnect),
      M("discover", "(Ljava/lang/String;)V", b_discover),
      M("read", "(Ljava/lang/String;I)V", b_read),
      M("write", "(Ljava/lang/String;I[BZ)V", b_write),
      M("rssi", "(Ljava/lang/String;)V", b_rssi),
      M("mtu", "(Ljava/lang/String;)I", b_mtu),
  };
#undef M
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  andropkg_bind_bluetooth_peripheral(env, c);
  gCall.state = env->GetStaticMethodID(c, "onState", "(I)V");
  gCall.found = env->GetStaticMethodID(c, "onFound", "(Ljava/lang/String;Ljava/lang/String;I[BZ)V");
  gCall.connection = env->GetStaticMethodID(c, "onConnection", "(Ljava/lang/String;ZI)V");
  gCall.services = env->GetStaticMethodID(c, "onServices", "(Ljava/lang/String;I[I[Ljava/lang/String;)V");
  gCall.value = env->GetStaticMethodID(c, "onValue", "(Ljava/lang/String;II[BZ)V");
  gCall.written = env->GetStaticMethodID(c, "onWritten", "(Ljava/lang/String;II)V");
  gCall.rssi = env->GetStaticMethodID(c, "onRssi", "(Ljava/lang/String;II)V");
  gCall.changed = env->GetStaticMethodID(c, "onServicesChanged", "(Ljava/lang/String;)V");
  g_peers = [NSMutableDictionary dictionary];
  g_known = dispatch_semaphore_create(0);
  env->GetJavaVM(&gVm);
  gClass = static_cast<jclass>(env->NewGlobalRef(c));
}
