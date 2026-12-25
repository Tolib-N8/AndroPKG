// andropkg: iOS's contacts for Android's provider of them (dev.andropkg.system.ContactsProvider).
//
// A contact crosses as JSON, with Android's numbers for the kinds of phones and addresses:
//   {"id", "display", "name": {"given", "middle", "family", "prefix", "suffix", "phoneticGiven",
//    "phoneticMiddle", "phoneticFamily"}, "nickname", "company", "title", "department",
//    "phones": [{"v", "t", "l"}], "emails", "urls", "relations", "ims" (with "service"), "dates",
//    "addresses" (with "street", "city", "region", "postcode", "country"), "photo": true}
// What is saved has only the parts that change.
//
// The Mac (tests) and ANDROPKG_TEST_CONTACTS have pretend people instead of the user's.
#include "contacts.h"
#include "attached_env.h"

#import <Contacts/Contacts.h>
#include <TargetConditionals.h>
#include <stdlib.h>

#include <atomic>
#include <vector>

#include "objc_log.h"

namespace {

JavaVM* gVm;
jclass gClass;       // dev.andropkg.system.ContactsProvider (global)
jmethodID gChanged;  // static void onChanged()
std::atomic<bool> gTestAsked;

const char* TestContacts() {
  const char* t = getenv("ANDROPKG_TEST_CONTACTS");
#if TARGET_OS_IPHONE
  return t;
#else
  return t ? t : "";
#endif
}

NSString* Str(JNIEnv* env, jstring s) {
  if (s == nullptr) return nil;
  const jchar* c = env->GetStringChars(s, nullptr);
  NSString* r = [NSString stringWithCharacters:reinterpret_cast<const unichar*>(c) length:env->GetStringLength(s)];
  env->ReleaseStringChars(s, c);
  return r;
}
jstring JavaString(JNIEnv* env, NSString* s) {
  if (s == nil) return nullptr;
  std::vector<unichar> c(s.length + 1);
  [s getCharacters:c.data() range:NSMakeRange(0, s.length)];
  return env->NewString(reinterpret_cast<const jchar*>(c.data()), static_cast<jsize>(s.length));
}
jbyteArray JavaBytes(JNIEnv* env, NSData* d) {
  if (d == nil) return nullptr;
  jbyteArray out = env->NewByteArray(jsize(d.length));
  env->SetByteArrayRegion(out, 0, jsize(d.length), static_cast<const jbyte*>(d.bytes));
  return out;
}
NSString* Json(id o) {
  NSData* d = [NSJSONSerialization dataWithJSONObject:o options:0 error:nil];
  return d ? [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] : nil;
}
NSDictionary* Parse(NSString* s) {
  NSData* d = [s dataUsingEncoding:NSUTF8StringEncoding];
  id o = d ? [NSJSONSerialization JSONObjectWithData:d options:0 error:nil] : nil;
  return [o isKindOfClass:NSDictionary.class] ? o : nil;
}

// ---- kinds ---------------------------------------------------------------------------------

struct Label { int type; NSString* label; };
constexpr int kCustom = 0;

// ContactsContract.CommonDataKinds.*.TYPE_*; the first of a type is the one that is written.
const std::vector<Label>& PhoneLabels() {
  static const std::vector<Label> l = {{2, CNLabelPhoneNumberMobile}, {2, CNLabelPhoneNumberiPhone}, {1, CNLabelHome}, {3, CNLabelWork},
                                       {4, CNLabelPhoneNumberWorkFax}, {5, CNLabelPhoneNumberHomeFax}, {6, CNLabelPhoneNumberPager},
                                       {12, CNLabelPhoneNumberMain}, {13, CNLabelPhoneNumberOtherFax}, {7, CNLabelOther}};
  return l;
}
const std::vector<Label>& EmailLabels() {
  static const std::vector<Label> l = {{1, CNLabelHome}, {2, CNLabelWork}, {3, CNLabelOther}};
  return l;  // (addresses, too)
}
const std::vector<Label>& UrlLabels() {
  static const std::vector<Label> l = {{1, CNLabelURLAddressHomePage}, {4, CNLabelHome}, {5, CNLabelWork}, {7, CNLabelOther}};
  return l;
}
const std::vector<Label>& DateLabels() {
  static const std::vector<Label> l = {{1, CNLabelDateAnniversary}, {2, CNLabelOther}};
  return l;
}
const std::vector<Label>& RelationLabels() {
  static const std::vector<Label> l = {{1, CNLabelContactRelationAssistant}, {2, CNLabelContactRelationBrother}, {3, CNLabelContactRelationChild},
                                       {5, CNLabelContactRelationFather}, {6, CNLabelContactRelationFriend}, {7, CNLabelContactRelationManager},
                                       {8, CNLabelContactRelationMother}, {9, CNLabelContactRelationParent}, {10, CNLabelContactRelationPartner},
                                       {13, CNLabelContactRelationSister}, {14, CNLabelContactRelationSpouse}};
  return l;
}

NSMutableDictionary* Kind(NSString* label, const std::vector<Label>& labels, int unlabelled) {
  if (label.length == 0) return [@{@"t" : @(unlabelled)} mutableCopy];
  for (const Label& l : labels) {
    if ([l.label isEqual:label]) return [@{@"t" : @(l.type)} mutableCopy];
  }
  return [@{@"t" : @(kCustom), @"l" : [CNLabeledValue localizedStringForLabel:label]} mutableCopy];
}
NSString* LabelOf(NSDictionary* v, const std::vector<Label>& labels) {
  const int type = [v[@"t"] intValue];
  if (type == kCustom) return v[@"l"] ?: CNLabelOther;
  for (const Label& l : labels) {
    if (l.type == type) return l.label;
  }
  return CNLabelOther;
}

// ---- a contact as JSON, and back -----------------------------------------------------------

NSString* DateString(NSDateComponents* d) {
  if (d == nil || d.month == NSDateComponentUndefined || d.day == NSDateComponentUndefined) return nil;
  if (d.year == NSDateComponentUndefined || d.year <= 1604) return [NSString stringWithFormat:@"--%02ld-%02ld", long(d.month), long(d.day)];
  return [NSString stringWithFormat:@"%04ld-%02ld-%02ld", long(d.year), long(d.month), long(d.day)];
}
NSDateComponents* DateOf(NSString* s) {
  NSDateComponents* d = [NSDateComponents new];
  int y, m, day;
  if (sscanf(s.UTF8String, "--%d-%d", &m, &day) == 2) {
  } else if (sscanf(s.UTF8String, "%d-%d-%d", &y, &m, &day) == 3) {
    d.year = y;
  } else {
    return nil;
  }
  d.month = m;
  d.day = day;
  return d;
}

NSArray<id<CNKeyDescriptor>>* Keys() {
  return @[
    [CNContactFormatter descriptorForRequiredKeysForStyle:CNContactFormatterStyleFullName], CNContactIdentifierKey, CNContactTypeKey,
    CNContactNamePrefixKey, CNContactGivenNameKey, CNContactMiddleNameKey, CNContactFamilyNameKey, CNContactNameSuffixKey,
    CNContactNicknameKey, CNContactOrganizationNameKey, CNContactDepartmentNameKey, CNContactJobTitleKey,
    CNContactPhoneticGivenNameKey, CNContactPhoneticMiddleNameKey, CNContactPhoneticFamilyNameKey, CNContactBirthdayKey,
    CNContactImageDataAvailableKey, CNContactPhoneNumbersKey, CNContactEmailAddressesKey, CNContactPostalAddressesKey,
    CNContactDatesKey, CNContactUrlAddressesKey, CNContactRelationsKey, CNContactInstantMessageAddressesKey
  ];
}

NSDictionary* Dictionary(CNContact* c) {
  NSMutableDictionary* o = [NSMutableDictionary new];
  auto put = [&](NSMutableDictionary* to, NSString* key, NSString* value) { if (value.length) to[key] = value; };
  // (One that the user picked may come without some of them.)
  auto get = [&](NSString* key) -> id { return [c isKeyAvailable:key] ? [c valueForKey:key] : nil; };
  o[@"id"] = c.identifier;
  NSMutableDictionary* name = [NSMutableDictionary new];
  put(name, @"prefix", get(CNContactNamePrefixKey));
  put(name, @"given", get(CNContactGivenNameKey));
  put(name, @"middle", get(CNContactMiddleNameKey));
  put(name, @"family", get(CNContactFamilyNameKey));
  put(name, @"suffix", get(CNContactNameSuffixKey));
  put(name, @"phoneticGiven", get(CNContactPhoneticGivenNameKey));
  put(name, @"phoneticMiddle", get(CNContactPhoneticMiddleNameKey));
  put(name, @"phoneticFamily", get(CNContactPhoneticFamilyNameKey));
  if (name.count) o[@"name"] = name;
  if ([c areKeysAvailable:@[ [CNContactFormatter descriptorForRequiredKeysForStyle:CNContactFormatterStyleFullName] ]]) {
    put(o, @"display", [CNContactFormatter stringFromContact:c style:CNContactFormatterStyleFullName]);
  }
  put(o, @"nickname", get(CNContactNicknameKey));
  put(o, @"company", get(CNContactOrganizationNameKey));
  put(o, @"title", get(CNContactJobTitleKey));
  put(o, @"department", get(CNContactDepartmentNameKey));
  auto list = [&](NSString* key, NSArray* values, const std::vector<Label>& labels, int unlabelled, bool (^fill)(NSMutableDictionary*, id)) {
    NSMutableArray* out = [NSMutableArray new];
    for (CNLabeledValue* v in values) {
      NSMutableDictionary* item = Kind(v.label, labels, unlabelled);
      if (fill(item, v.value)) [out addObject:item];
    }
    if (out.count) o[key] = out;
  };
  list(@"phones", get(CNContactPhoneNumbersKey), PhoneLabels(), 7, ^(NSMutableDictionary* i, id v) {
    i[@"v"] = static_cast<CNPhoneNumber*>(v).stringValue;
    return true;
  });
  list(@"emails", get(CNContactEmailAddressesKey), EmailLabels(), 3, ^(NSMutableDictionary* i, id v) { i[@"v"] = v; return true; });
  list(@"urls", get(CNContactUrlAddressesKey), UrlLabels(), 7, ^(NSMutableDictionary* i, id v) { i[@"v"] = v; return true; });
  list(@"addresses", get(CNContactPostalAddressesKey), EmailLabels(), 3, ^(NSMutableDictionary* i, id v) {
    auto* a = static_cast<CNPostalAddress*>(v);
    i[@"v"] = [CNPostalAddressFormatter stringFromPostalAddress:a style:CNPostalAddressFormatterStyleMailingAddress];
    if (a.street.length) i[@"street"] = a.street;
    if (a.city.length) i[@"city"] = a.city;
    if (a.state.length) i[@"region"] = a.state;
    if (a.postalCode.length) i[@"postcode"] = a.postalCode;
    if (a.country.length) i[@"country"] = a.country;
    return true;
  });
  list(@"relations", get(CNContactRelationsKey), RelationLabels(), 0, ^(NSMutableDictionary* i, id v) {
    i[@"v"] = static_cast<CNContactRelation*>(v).name;
    return true;
  });
  list(@"ims", get(CNContactInstantMessageAddressesKey), EmailLabels(), 3, ^(NSMutableDictionary* i, id v) {
    auto* m = static_cast<CNInstantMessageAddress*>(v);
    if (m.username.length == 0) return false;
    i[@"v"] = m.username;
    if (m.service.length) i[@"service"] = m.service;
    return true;
  });
  list(@"dates", get(CNContactDatesKey), DateLabels(), 2, ^(NSMutableDictionary* i, id v) {
    NSString* d = DateString(static_cast<NSDateComponents*>(v));
    if (d) i[@"v"] = d;
    return d != nil;
  });
  if (NSString* birthday = DateString(get(CNContactBirthdayKey))) {
    o[@"dates"] = [@[ @{@"t" : @3, @"v" : birthday} ] arrayByAddingObjectsFromArray:o[@"dates"] ?: @[]];
  }
  if ([get(CNContactImageDataAvailableKey) boolValue]) o[@"photo"] = @YES;
  return o;
}

// Those parts of `o` that there are.
void Fill(CNMutableContact* c, NSDictionary* o) {
  if (NSDictionary* n = o[@"name"]) {
    c.namePrefix = n[@"prefix"] ?: @"";
    c.givenName = n[@"given"] ?: @"";
    c.middleName = n[@"middle"] ?: @"";
    c.familyName = n[@"family"] ?: @"";
    c.nameSuffix = n[@"suffix"] ?: @"";
    c.phoneticGivenName = n[@"phoneticGiven"] ?: @"";
    c.phoneticMiddleName = n[@"phoneticMiddle"] ?: @"";
    c.phoneticFamilyName = n[@"phoneticFamily"] ?: @"";
  }
  if (o[@"nickname"]) c.nickname = o[@"nickname"];
  if (o[@"company"]) c.organizationName = o[@"company"];
  if (o[@"title"]) c.jobTitle = o[@"title"];
  if (o[@"department"]) c.departmentName = o[@"department"];
  if (NSString* image = o[@"image"]) {
    c.imageData = image.length ? [[NSData alloc] initWithBase64EncodedString:image options:0] : nil;
  }
  auto values = [&](NSString* key, const std::vector<Label>& labels, id (^make)(NSDictionary*)) -> NSArray* {
    if (![o[key] isKindOfClass:NSArray.class]) return nil;
    NSMutableArray* out = [NSMutableArray new];
    for (NSDictionary* v in o[key]) {
      if (id value = make(v)) [out addObject:[CNLabeledValue labeledValueWithLabel:LabelOf(v, labels) value:value]];
    }
    return out;
  };
  if (NSArray* a = values(@"phones", PhoneLabels(), ^id(NSDictionary* v) { return [CNPhoneNumber phoneNumberWithStringValue:v[@"v"] ?: @""]; })) c.phoneNumbers = a;
  if (NSArray* a = values(@"emails", EmailLabels(), ^id(NSDictionary* v) { return v[@"v"]; })) c.emailAddresses = a;
  if (NSArray* a = values(@"urls", UrlLabels(), ^id(NSDictionary* v) { return v[@"v"]; })) c.urlAddresses = a;
  if (NSArray* a = values(@"relations", RelationLabels(), ^id(NSDictionary* v) { return v[@"v"] ? [CNContactRelation contactRelationWithName:v[@"v"]] : nil; })) {
    c.contactRelations = a;
  }
  if (NSArray* a = values(@"addresses", EmailLabels(), ^id(NSDictionary* v) {
        CNMutablePostalAddress* p = [CNMutablePostalAddress new];
        p.street = v[@"street"] ?: (v[@"city"] ? @"" : v[@"v"] ?: @"");
        p.city = v[@"city"] ?: @"";
        p.state = v[@"region"] ?: @"";
        p.postalCode = v[@"postcode"] ?: @"";
        p.country = v[@"country"] ?: @"";
        return p;
      })) {
    c.postalAddresses = a;
  }
  if ([o[@"dates"] isKindOfClass:NSArray.class]) {
    NSMutableArray* dates = [NSMutableArray new];
    c.birthday = nil;
    for (NSDictionary* v in o[@"dates"]) {
      NSDateComponents* d = DateOf(v[@"v"] ?: @"");
      if (!d) continue;
      if ([v[@"t"] intValue] == 3) c.birthday = d;
      else [dates addObject:[CNLabeledValue labeledValueWithLabel:LabelOf(v, DateLabels()) value:d]];
    }
    c.dates = dates;
  }
}

// ---- the people ----------------------------------------------------------------------------

CNContactStore* Store() {
  static CNContactStore* store = [CNContactStore new];
  return store;
}
// Those that the user picked for the app (which may have no permission for all).
NSMutableDictionary<NSString*, CNContact*>* Picked() {
  static NSMutableDictionary* picked = [NSMutableDictionary new];
  return picked;
}

void TellChanged() {
  AttachedEnv env(gVm);
  if (env) env->CallStaticVoidMethod(gClass, gChanged);
}

// The pretend ones, in the order of their making.
NSMutableArray<NSMutableDictionary*>* TestPeople() {
  static NSMutableArray* people = [@[
    [@{@"id" : @"A1", @"display" : @"Ada Lovelace", @"name" : @{@"given" : @"Ada", @"family" : @"Lovelace"}, @"company" : @"Analytical Engines",
       @"title" : @"Programmer", @"phones" : @[ @{@"v" : @"+1 (415) 555-0101", @"t" : @2}, @{@"v" : @"+1 415 555 0102", @"t" : @3} ],
       @"emails" : @[ @{@"v" : @"ada@example.com", @"t" : @1} ], @"dates" : @[ @{@"v" : @"1815-12-10", @"t" : @3} ], @"photo" : @YES} mutableCopy],
    [@{@"id" : @"B2", @"display" : @"Юрий Алексеевич Гагарин", @"name" : @{@"given" : @"Юрий", @"middle" : @"Алексеевич", @"family" : @"Гагарин"},
       @"phones" : @[ @{@"v" : @"8 (916) 555-01-08", @"t" : @0, @"l" : @"Звёздный"} ],
       @"addresses" : @[ @{@"v" : @"Ленинский пр., 1\nМосква", @"t" : @1, @"street" : @"Ленинский пр., 1", @"city" : @"Москва"} ]} mutableCopy],
    [@{@"id" : @"C3", @"company" : @"Pizza Place", @"phones" : @[ @{@"v" : @"555-0199", @"t" : @12} ],
       @"urls" : @[ @{@"v" : @"https://pizza.example.com", @"t" : @1} ]} mutableCopy],
  ] mutableCopy];
  return people;
}
NSMutableDictionary* TestPerson(NSString* ident) {
  for (NSMutableDictionary* p in TestPeople()) if ([p[@"id"] isEqual:ident]) return p;
  return nil;
}
NSData* TestPhoto() {  // 8x8, red
  return [[NSData alloc] initWithBase64EncodedString:
      @"iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAAEUlEQVR42mP4z8CAFTEMLQkAKP8/wc53yE8AAAAASUVORK5CYII=" options:0];
}

// All that iOS lets the app see; null: nobody, without the user's permission.
jstring c_all(JNIEnv* env, jclass) {
  if (!andropkg_contacts_allowed()) return nullptr;
  if (TestContacts()) {
    @synchronized(TestPeople()) { return JavaString(env, Json(TestPeople())); }
  }
  NSMutableArray* all = [NSMutableArray new];
  CNContactFetchRequest* request = [[CNContactFetchRequest alloc] initWithKeysToFetch:Keys()];
  NSError* error = nil;
  if (![Store() enumerateContactsWithFetchRequest:request error:&error usingBlock:^(CNContact* c, BOOL*) { [all addObject:Dictionary(c)]; }]) {
    ALog(@"contacts: %@", error);
    return nullptr;
  }
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    [NSNotificationCenter.defaultCenter addObserverForName:CNContactStoreDidChangeNotification object:nil queue:[NSOperationQueue new]
                                                usingBlock:^(NSNotification*) { TellChanged(); }];
  });
  return JavaString(env, Json(all));
}

jstring c_picked(JNIEnv* env, jclass, jstring jid) {
  NSString* ident = Str(env, jid);
  if (TestContacts()) {
    NSDictionary* p = TestPerson(ident);
    return p ? JavaString(env, Json(p)) : nullptr;
  }
  @synchronized(Picked()) {
    CNContact* c = Picked()[ident];
    return c ? JavaString(env, Json(Dictionary(c))) : nullptr;
  }
}

CNContact* Person(NSString* ident, NSArray* keys) {
  CNContact* c = [Store() unifiedContactWithIdentifier:ident keysToFetch:keys error:nil];
  if (c) return c;
  @synchronized(Picked()) { return Picked()[ident]; }
}

jbyteArray c_photo(JNIEnv* env, jclass, jstring jid, jboolean full) {
  NSString* ident = Str(env, jid);
  if (TestContacts()) {
    NSDictionary* p = TestPerson(ident);
    if (![p[@"photo"] boolValue]) return nullptr;
    return JavaBytes(env, p[@"image"] ? [[NSData alloc] initWithBase64EncodedString:p[@"image"] options:0] : TestPhoto());
  }
  NSString* key = full ? CNContactImageDataKey : CNContactThumbnailImageDataKey;
  CNContact* c = Person(ident, @[ key ]);
  if (c == nil || ![c isKeyAvailable:key]) return nullptr;
  return JavaBytes(env, full ? c.imageData : c.thumbnailImageData);
}

jbyteArray c_vcard(JNIEnv* env, jclass, jstring jid) {
  NSString* ident = Str(env, jid);
  if (TestContacts()) {
    NSDictionary* p = TestPerson(ident);
    if (!p) return nullptr;
    CNMutableContact* c = [CNMutableContact new];
    Fill(c, p);
    return JavaBytes(env, [CNContactVCardSerialization dataWithContacts:@[ c ] error:nil]);
  }
  CNContact* c = Person(ident, @[ CNContactVCardSerialization.descriptorForRequiredKeys ]);
  @try {
    return c ? JavaBytes(env, [CNContactVCardSerialization dataWithContacts:@[ c ] error:nil]) : nullptr;
  } @catch (NSException* e) {
    return nullptr;  // (a picked one has not all of it)
  }
}

// A new contact, or changes to the one with its id: its id, or null.
jstring c_save(JNIEnv* env, jclass, jstring jjson) {
  NSDictionary* o = Parse(Str(env, jjson));
  if (!o || !andropkg_contacts_allowed()) return nullptr;
  NSString* ident = o[@"id"];
  if (TestContacts()) {
    @synchronized(TestPeople()) {
      NSMutableDictionary* p = ident ? TestPerson(ident) : [NSMutableDictionary new];
      if (!p) return nullptr;
      [p addEntriesFromDictionary:o];
      if (o[@"image"]) p[@"photo"] = @([o[@"image"] length] > 0);
      if (!ident) {
        static int made = 0;
        p[@"id"] = [NSString stringWithFormat:@"N%d", ++made];
        [TestPeople() addObject:p];
      }
      if (NSDictionary* n = o[@"name"]) {
        NSMutableArray* parts = [NSMutableArray new];
        for (NSString* k in @[ @"given", @"middle", @"family" ]) if (n[k]) [parts addObject:n[k]];
        p[@"display"] = [parts componentsJoinedByString:@" "];
      }
      return JavaString(env, p[@"id"]);
    }
  }
  CNMutableContact* c = ident ? [[Store() unifiedContactWithIdentifier:ident keysToFetch:Keys() error:nil] mutableCopy] : [CNMutableContact new];
  if (!c) return nullptr;
  Fill(c, o);
  CNSaveRequest* request = [CNSaveRequest new];
  if (ident) [request updateContact:c];
  else [request addContact:c toContainerWithIdentifier:nil];
  NSError* error = nil;
  if (![Store() executeSaveRequest:request error:&error]) {
    ALog(@"contacts: not saved: %@", error);
    return nullptr;
  }
  return JavaString(env, c.identifier);
}

jboolean c_delete(JNIEnv* env, jclass, jstring jid) {
  NSString* ident = Str(env, jid);
  if (!andropkg_contacts_allowed()) return JNI_FALSE;
  if (TestContacts()) {
    @synchronized(TestPeople()) {
      NSDictionary* p = TestPerson(ident);
      if (p) [TestPeople() removeObject:const_cast<NSMutableDictionary*>(static_cast<const NSMutableDictionary*>(p))];
      return p != nil;
    }
  }
  CNMutableContact* c = [[Store() unifiedContactWithIdentifier:ident keysToFetch:@[ CNContactIdentifierKey ] error:nil] mutableCopy];
  if (!c) return JNI_FALSE;
  CNSaveRequest* request = [CNSaveRequest new];
  [request deleteContact:c];
  return [Store() executeSaveRequest:request error:nil];
}

}  // namespace

/// The host's screens (SystemApps.mm): the user picked, made or changed this CNContact.
extern "C" __attribute__((visibility("default"))) void andropkg_contact_picked(void* contact) {
  CNContact* c = (__bridge CNContact*)contact;
  @synchronized(Picked()) { Picked()[c.identifier] = c; }
}
/// A CNMutableContact (retained) with what the JSON says.
extern "C" __attribute__((visibility("default"))) void* andropkg_contact_from_json(const char* json) {
  CNMutableContact* c = [CNMutableContact new];
  Fill(c, Parse(@(json)));
  return const_cast<void*>(CFBridgingRetain(c));
}

bool andropkg_contacts_allowed() {
  if (const char* t = TestContacts()) return strcmp(t, "ask") != 0 || gTestAsked;
  CNAuthorizationStatus s = [CNContactStore authorizationStatusForEntityType:CNEntityTypeContacts];
#if TARGET_OS_IPHONE
  if (@available(iOS 18, *)) {
    if (s == CNAuthorizationStatusLimited) return true;  // (the ones that the user chose)
  }
#endif
  return s == CNAuthorizationStatusAuthorized;
}
void andropkg_contacts_ask() {
  if (TestContacts()) {
    gTestAsked = true;
    andropkg_permissions::Answered(andropkg_permissions::kContacts);
    return;
  }
  [Store() requestAccessForEntityType:CNEntityTypeContacts completionHandler:^(BOOL, NSError*) {
    andropkg_permissions::Answered(andropkg_permissions::kContacts);
  }];
}

void andropkg_bind_contacts(JNIEnv* env, jclass c) {
#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kMethods[] = {
      M("all", "()Ljava/lang/String;", c_all),
      M("picked", "(Ljava/lang/String;)Ljava/lang/String;", c_picked),
      M("photo", "(Ljava/lang/String;Z)[B", c_photo),
      M("vcard", "(Ljava/lang/String;)[B", c_vcard),
      M("save", "(Ljava/lang/String;)Ljava/lang/String;", c_save),
      M("remove", "(Ljava/lang/String;)Z", c_delete),
  };
#undef M
  env->GetJavaVM(&gVm);
  if (env->RegisterNatives(c, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return;
  }
  gChanged = env->GetStaticMethodID(c, "onChanged", "()V");
  gClass = static_cast<jclass>(env->NewGlobalRef(c));
}
