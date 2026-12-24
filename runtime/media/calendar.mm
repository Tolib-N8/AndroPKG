// andropkg: iOS's calendars for Android's provider of them (dev.andropkg.system.CalendarProvider).
//
// They cross as JSON, with Android's numbers and times (milliseconds; whole days from midnight to
// midnight UTC):
//   a calendar  {"id", "title", "color", "account", "type", "writable", "default"}
//   an event    {"id", "calendar", "title", "notes", "location", "url", "start", "end", "allDay",
//                "zone", "rrule", "availability", "status", "reminders": [minutes before],
//                "organizer", "mine", "attendees": [{"name", "email", "status", "type",
//                "relationship", "me"}], "series", "original"}
// An event that repeats is there once, as its first occurrence; one of them that was changed is an
// event of its own, with the "series" it is of and the time ("original") that it had there. What is
// saved has only the parts that change.
//
// The Mac (tests) and ANDROPKG_TEST_CALENDAR have a pretend calendar instead of the user's.
#include "calendar.h"
#include "attached_env.h"

#import <EventKit/EventKit.h>
#import <CoreGraphics/CoreGraphics.h>
#include <TargetConditionals.h>
#include <stdlib.h>

#include <algorithm>
#include <atomic>
#include <vector>

namespace {

JavaVM* gVm;
jclass gClass;       // dev.andropkg.system.CalendarProvider (global)
jmethodID gChanged;  // static void onChanged()
std::atomic<bool> gTestAsked;

constexpr long long kDay = 86400000;

const char* TestCalendar() {
  const char* t = getenv("ANDROPKG_TEST_CALENDAR");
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
NSString* Json(id o) {
  NSData* d = o ? [NSJSONSerialization dataWithJSONObject:o options:0 error:nil] : nil;
  return d ? [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding] : nil;
}
NSDictionary* Parse(NSString* s) {
  NSData* d = [s dataUsingEncoding:NSUTF8StringEncoding];
  id o = d ? [NSJSONSerialization JSONObjectWithData:d options:0 error:nil] : nil;
  return [o isKindOfClass:NSDictionary.class] ? o : nil;
}

// ---- times ---------------------------------------------------------------------------------

NSCalendar* CalendarIn(NSTimeZone* zone) {
  NSCalendar* c = [[NSCalendar alloc] initWithCalendarIdentifier:NSCalendarIdentifierGregorian];
  c.timeZone = zone ?: NSTimeZone.localTimeZone;
  return c;
}
NSCalendar* Utc() {
  static NSCalendar* c = CalendarIn([NSTimeZone timeZoneForSecondsFromGMT:0]);
  return c;
}
long long Millis(NSDate* d) { return llround(d.timeIntervalSince1970 * 1000); }
NSDate* DateOf(long long ms) { return [NSDate dateWithTimeIntervalSince1970:ms / 1000.0]; }

// The same day (and time) of the calendar in another time zone.
NSDate* Same(NSDate* d, NSCalendar* from, NSCalendar* to) {
  const NSCalendarUnit all = NSCalendarUnitYear | NSCalendarUnitMonth | NSCalendarUnitDay | NSCalendarUnitHour | NSCalendarUnitMinute |
                             NSCalendarUnitSecond;
  return [to dateFromComponents:[from components:all fromDate:d]];
}
// iOS's whole days are the phone's, from its midnight to the last second of the last one.
long long DayStart(NSDate* d) {
  long long ms = Millis(Same(d, CalendarIn(nil), Utc()));
  return ms - (ms % kDay + kDay) % kDay;
}
long long DayEnd(NSDate* d) { return DayStart([d dateByAddingTimeInterval:-1]) + kDay; }
NSDate* LocalDay(long long ms) { return Same(DateOf(ms), Utc(), CalendarIn(nil)); }

// ---- rules of repetition (RFC 5545) --------------------------------------------------------

NSString* const kWeekdays[] = {@"SU", @"MO", @"TU", @"WE", @"TH", @"FR", @"SA"};  // EKWeekday, from 1

NSString* Stamp(NSDate* d) {
  NSDateComponents* c = [Utc() components:NSCalendarUnitYear | NSCalendarUnitMonth | NSCalendarUnitDay | NSCalendarUnitHour |
                                          NSCalendarUnitMinute | NSCalendarUnitSecond fromDate:d];
  return [NSString stringWithFormat:@"%04ld%02ld%02ldT%02ld%02ld%02ldZ", long(c.year), long(c.month), long(c.day), long(c.hour),
                                    long(c.minute), long(c.second)];
}
// "20261231", "20261231T100000" (in the zone), "20261231T100000Z"; a day is meant with its end.
NSDate* Stamped(NSString* s, NSTimeZone* zone) {
  int y, m, d, h = 23, min = 59, sec = 59;
  char z = 0;
  int n = sscanf(s.UTF8String, "%4d%2d%2dT%2d%2d%2d%c", &y, &m, &d, &h, &min, &sec, &z);
  if (n < 3) return nil;
  NSDateComponents* c = [NSDateComponents new];
  c.year = y; c.month = m; c.day = d; c.hour = h; c.minute = min; c.second = sec;
  return [(z == 'Z' ? Utc() : CalendarIn(zone)) dateFromComponents:c];
}

NSString* RuleString(EKRecurrenceRule* r) {
  NSArray* names = @[ @"DAILY", @"WEEKLY", @"MONTHLY", @"YEARLY" ];
  NSMutableArray* parts = [@[ [@"FREQ=" stringByAppendingString:names[r.frequency]] ] mutableCopy];
  if (r.recurrenceEnd.occurrenceCount) [parts addObject:[NSString stringWithFormat:@"COUNT=%lu", (unsigned long)r.recurrenceEnd.occurrenceCount]];
  else if (r.recurrenceEnd.endDate) [parts addObject:[@"UNTIL=" stringByAppendingString:Stamp(r.recurrenceEnd.endDate)]];
  if (r.interval > 1) [parts addObject:[NSString stringWithFormat:@"INTERVAL=%ld", (long)r.interval]];
  auto numbers = [&](NSString* name, NSArray<NSNumber*>* list) {
    if (list.count) [parts addObject:[NSString stringWithFormat:@"%@=%@", name, [list componentsJoinedByString:@","]]];
  };
  if (r.daysOfTheWeek.count) {
    NSMutableArray* days = [NSMutableArray new];
    for (EKRecurrenceDayOfWeek* d in r.daysOfTheWeek) {
      [days addObject:[NSString stringWithFormat:@"%@%@", d.weekNumber ? [@(d.weekNumber) stringValue] : @"", kWeekdays[d.dayOfTheWeek - 1]]];
    }
    [parts addObject:[@"BYDAY=" stringByAppendingString:[days componentsJoinedByString:@","]]];
  }
  numbers(@"BYMONTHDAY", r.daysOfTheMonth);
  numbers(@"BYMONTH", r.monthsOfTheYear);
  numbers(@"BYWEEKNO", r.weeksOfTheYear);
  numbers(@"BYYEARDAY", r.daysOfTheYear);
  numbers(@"BYSETPOS", r.setPositions);
  if (r.firstDayOfTheWeek) [parts addObject:[@"WKST=" stringByAppendingString:kWeekdays[r.firstDayOfTheWeek - 1]]];
  return [parts componentsJoinedByString:@";"];
}

// Null: iOS has none like it (several an hour or a day).
EKRecurrenceRule* RuleOf(NSString* s, NSTimeZone* zone) {
  NSMutableDictionary<NSString*, NSString*>* p = [NSMutableDictionary new];
  if ([s.uppercaseString hasPrefix:@"RRULE:"]) s = [s substringFromIndex:6];
  for (NSString* part in [s.uppercaseString componentsSeparatedByString:@";"]) {
    NSArray* kv = [part componentsSeparatedByString:@"="];
    if (kv.count == 2) p[[kv[0] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet]] = kv[1];
  }
  NSNumber* frequency = @{@"DAILY" : @(EKRecurrenceFrequencyDaily), @"WEEKLY" : @(EKRecurrenceFrequencyWeekly),
                          @"MONTHLY" : @(EKRecurrenceFrequencyMonthly), @"YEARLY" : @(EKRecurrenceFrequencyYearly)}[p[@"FREQ"] ?: @""];
  if (!frequency) return nil;
  auto numbers = [&](NSString* name) -> NSArray<NSNumber*>* {
    NSMutableArray* out = [NSMutableArray new];
    for (NSString* n in [p[name] componentsSeparatedByString:@","]) if (n.integerValue) [out addObject:@(n.integerValue)];
    return out.count ? out : nil;
  };
  NSMutableArray* days = [NSMutableArray new];
  for (NSString* d in [p[@"BYDAY"] componentsSeparatedByString:@","]) {
    if (d.length < 2) continue;
    NSString* name = [d substringFromIndex:d.length - 2];
    for (int i = 0; i < 7; i++) {
      if (![kWeekdays[i] isEqualToString:name]) continue;
      [days addObject:[EKRecurrenceDayOfWeek dayOfWeek:EKWeekday(i + 1) weekNumber:[d substringToIndex:d.length - 2].integerValue]];
    }
  }
  EKRecurrenceEnd* end = nil;
  if (p[@"COUNT"].integerValue > 0) end = [EKRecurrenceEnd recurrenceEndWithOccurrenceCount:p[@"COUNT"].integerValue];
  else if (NSDate* until = p[@"UNTIL"] ? Stamped(p[@"UNTIL"], zone) : nil) end = [EKRecurrenceEnd recurrenceEndWithEndDate:until];
  return [[EKRecurrenceRule alloc] initRecurrenceWithFrequency:EKRecurrenceFrequency(frequency.integerValue)
                                                      interval:MAX(1, p[@"INTERVAL"].integerValue)
                                                 daysOfTheWeek:days.count ? days : nil
                                                daysOfTheMonth:numbers(@"BYMONTHDAY")
                                               monthsOfTheYear:numbers(@"BYMONTH")
                                                weeksOfTheYear:numbers(@"BYWEEKNO")
                                                 daysOfTheYear:numbers(@"BYYEARDAY")
                                                  setPositions:numbers(@"BYSETPOS")
                                                           end:end];
}

// ---- an event as JSON, and back ------------------------------------------------------------

// The occurrences of a series have its id; those that were changed have more to it.
NSString* SeriesOf(NSString* ident) {
  NSRange rid = [ident rangeOfString:@"/RID="];
  return rid.location == NSNotFound ? ident : [ident substringToIndex:rid.location];
}

NSString* EmailOf(EKParticipant* p) {
  NSString* s = p.URL.absoluteString;
  return [s.lowercaseString hasPrefix:@"mailto:"] ? [s substringFromIndex:7].stringByRemovingPercentEncoding : s;
}
int StatusOf(EKParticipant* p) {  // Attendees.ATTENDEE_STATUS_*
  switch (p.participantStatus) {
    case EKParticipantStatusAccepted: return 1;
    case EKParticipantStatusDeclined: return 2;
    case EKParticipantStatusPending: return 3;
    case EKParticipantStatusTentative: return 4;
    default: return 0;
  }
}

NSDictionary* Dictionary(EKEvent* e) {
  NSMutableDictionary* o = [NSMutableDictionary new];
  o[@"id"] = e.eventIdentifier;
  o[@"calendar"] = e.calendar.calendarIdentifier;
  if (e.title.length) o[@"title"] = e.title;
  if (e.notes.length) o[@"notes"] = e.notes;
  if (e.location.length) o[@"location"] = e.location;
  if (e.URL) o[@"url"] = e.URL.absoluteString;
  o[@"start"] = @(e.allDay ? DayStart(e.startDate) : Millis(e.startDate));
  o[@"end"] = @(e.allDay ? DayEnd(e.endDate) : Millis(e.endDate));
  if (e.allDay) o[@"allDay"] = @YES;
  o[@"zone"] = e.allDay ? @"UTC" : (e.timeZone ?: NSTimeZone.localTimeZone).name;
  if (!e.isDetached && e.recurrenceRules.count) o[@"rrule"] = RuleString(e.recurrenceRules.firstObject);
  o[@"availability"] = @(e.availability == EKEventAvailabilityFree ? 1 : e.availability == EKEventAvailabilityTentative ? 2 : 0);
  o[@"status"] = @(e.status == EKEventStatusTentative ? 0 : e.status == EKEventStatusCanceled ? 2 : 1);
  NSMutableArray* reminders = [NSMutableArray new];
  for (EKAlarm* a in e.alarms) {
    NSTimeInterval before = a.absoluteDate ? [e.startDate timeIntervalSinceDate:a.absoluteDate] : -a.relativeOffset;
    [reminders addObject:@(llround(before / 60))];
  }
  if (reminders.count) o[@"reminders"] = reminders;
  if (e.organizer) {
    if (NSString* email = EmailOf(e.organizer)) o[@"organizer"] = email;
    o[@"mine"] = @(e.organizer.isCurrentUser);
  }
  NSMutableArray* attendees = [NSMutableArray new];
  for (EKParticipant* p in e.attendees) {
    NSMutableDictionary* a = [NSMutableDictionary new];
    if (p.name.length) a[@"name"] = p.name;
    if (NSString* email = EmailOf(p)) a[@"email"] = email;
    a[@"status"] = @(StatusOf(p));
    a[@"type"] = @(p.participantType == EKParticipantTypeResource || p.participantType == EKParticipantTypeRoom ? 3
                   : p.participantRole == EKParticipantRoleOptional ? 2 : 1);
    a[@"relationship"] = @([p.URL isEqual:e.organizer.URL] ? 2 : 1);
    if (p.isCurrentUser) a[@"me"] = @YES;
    [attendees addObject:a];
  }
  if (attendees.count) o[@"attendees"] = attendees;
  if (e.isDetached) {
    o[@"series"] = SeriesOf(e.eventIdentifier);
    o[@"original"] = @(e.allDay ? DayStart(e.occurrenceDate) : Millis(e.occurrenceDate));
  }
  return o;
}

NSArray<EKAlarm*>* Alarms(NSArray* reminders) {
  NSMutableArray* alarms = [NSMutableArray new];
  // (Reminders.MINUTES_DEFAULT, -1: a quarter of an hour, as calendars have it)
  for (NSNumber* m in reminders) [alarms addObject:[EKAlarm alarmWithRelativeOffset:-60.0 * (m.intValue < 0 ? 15 : m.intValue)]];
  return alarms;
}

// Those parts of `o` that there are; false if iOS has nothing like it.
bool Fill(EKEvent* e, NSDictionary* o, EKEventStore* store) {
  if (o[@"calendar"]) {
    EKCalendar* c = [store calendarWithIdentifier:o[@"calendar"]];
    if (!c) return false;
    e.calendar = c;
  }
  if (o[@"title"]) e.title = o[@"title"];
  if (o[@"notes"]) e.notes = o[@"notes"];
  if (o[@"location"]) e.location = o[@"location"];
  if (o[@"allDay"]) e.allDay = [o[@"allDay"] boolValue];
  if (o[@"zone"] && !e.allDay) e.timeZone = [NSTimeZone timeZoneWithName:o[@"zone"]] ?: NSTimeZone.localTimeZone;
  if (o[@"start"]) {
    const long long start = [o[@"start"] longLongValue], end = std::max([o[@"end"] longLongValue], start);
    e.startDate = e.allDay ? LocalDay(start) : DateOf(start);
    e.endDate = e.allDay ? [LocalDay(std::max(end, start + kDay)) dateByAddingTimeInterval:-1] : DateOf(end);
  }
  if (NSString* rule = o[@"rrule"]) {
    EKRecurrenceRule* r = rule.length ? RuleOf(rule, e.timeZone) : nil;
    if (rule.length && !r) return false;
    e.recurrenceRules = r ? @[ r ] : nil;
  }
  if (o[@"availability"] && e.calendar.supportedEventAvailabilities != EKCalendarEventAvailabilityNone) {
    const int a = [o[@"availability"] intValue];
    e.availability = a == 1 ? EKEventAvailabilityFree : a == 2 ? EKEventAvailabilityTentative : EKEventAvailabilityBusy;
  }
  if (o[@"reminders"]) e.alarms = Alarms(o[@"reminders"]);
  return true;
}

// ---- the user's calendars ------------------------------------------------------------------

EKEventStore* Store() {
  static EKEventStore* store = [EKEventStore new];
  return store;
}

void TellChanged() {
  AttachedEnv env(gVm);
  if (env) env->CallStaticVoidMethod(gClass, gChanged);
}

int Argb(CGColorRef color) {
  if (!color) return int(0xff3f51b5);
  CGColorSpaceRef rgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGColorRef c = CGColorCreateCopyByMatchingToColorSpace(rgb, kCGRenderingIntentDefault, color, nullptr);
  CGColorSpaceRelease(rgb);
  const CGFloat* v = c ? CGColorGetComponents(c) : nullptr;
  unsigned out = 0xff000000;
  for (int i = 0; v && i < 3; i++) out |= unsigned(lround(std::clamp(v[i], CGFloat(0), CGFloat(1)) * 255)) << (16 - 8 * i);
  CGColorRelease(c);
  return int(out);
}

NSDictionary* Dictionary(EKCalendar* c) {
  NSString* type = @"com.apple.caldav";
  switch (c.type) {
    case EKCalendarTypeLocal: type = @"LOCAL"; break;
    case EKCalendarTypeExchange: type = @"com.android.exchange"; break;
    case EKCalendarTypeSubscription: type = @"com.apple.subscribed"; break;
    case EKCalendarTypeBirthday: type = @"com.apple.birthdays"; break;
    default: break;
  }
  return @{@"id" : c.calendarIdentifier, @"title" : c.title ?: @"", @"color" : @(Argb(c.CGColor)), @"account" : c.source.title ?: @"iOS",
           @"type" : type, @"writable" : @(c.allowsContentModifications),
           @"default" : @([c.calendarIdentifier isEqual:Store().defaultCalendarForNewEvents.calendarIdentifier])};
}

// The first occurrence of a series, or the event with this id.
EKEvent* EventOf(NSString* ident) { return ident ? [Store() eventWithIdentifier:ident] : nil; }

// The one that begins then.
EKEvent* Occurrence(NSString* ident, long long begin) {
  EKEvent* first = EventOf(ident);
  if (!first) return nil;
  NSDate* at = first.allDay ? LocalDay(begin) : DateOf(begin);
  NSPredicate* around = [Store() predicateForEventsWithStartDate:[at dateByAddingTimeInterval:-1] endDate:[at dateByAddingTimeInterval:1]
                                                       calendars:@[ first.calendar ]];
  for (EKEvent* e in [Store() eventsMatchingPredicate:around]) {
    if ([SeriesOf(e.eventIdentifier) isEqual:SeriesOf(ident)] && fabs([e.startDate timeIntervalSinceDate:at]) < 1) return e;
  }
  return nil;
}

// ---- the pretend ones ----------------------------------------------------------------------

struct Pretend {
  NSMutableArray<NSMutableDictionary*>* calendars;
  NSMutableArray<NSMutableDictionary*>* events;  // ("skips": the occurrences that are not)
  int made = 0;
};
// (One lock for all of it: the calendars' array.)
Pretend& Test() {
  static Pretend* p = [] {
    auto* t = new Pretend;
    t->calendars = [@[
      [@{@"id" : @"home", @"title" : @"Home", @"color" : @(int(0xff1badf8)), @"account" : @"iCloud", @"type" : @"com.apple.caldav",
         @"writable" : @YES, @"default" : @YES} mutableCopy],
      [@{@"id" : @"days", @"title" : @"Holidays", @"color" : @(int(0xffff2968)), @"account" : @"Subscribed", @"type" : @"com.apple.subscribed",
         @"writable" : @NO, @"default" : @NO} mutableCopy],
    ] mutableCopy];
    // 2026-03-02 is a Monday.
    t->events = [@[
      [@{@"id" : @"E1", @"calendar" : @"home", @"title" : @"Dentist", @"notes" : @"Bring the card", @"location" : @"Main St 1",
         @"start" : @1772442000000, @"end" : @1772445600000, @"zone" : @"Europe/Berlin", @"availability" : @0, @"status" : @1,
         @"reminders" : @[ @30, @1440 ], @"organizer" : @"ada@example.com", @"mine" : @YES,
         @"attendees" : @[ @{@"name" : @"Ada", @"email" : @"ada@example.com", @"status" : @1, @"type" : @1, @"relationship" : @2, @"me" : @YES},
                           @{@"name" : @"Bob", @"email" : @"bob@example.com", @"status" : @3, @"type" : @2, @"relationship" : @1} ]} mutableCopy],
      [@{@"id" : @"E2", @"calendar" : @"home", @"title" : @"Стендап", @"start" : @1772445600000, @"end" : @1772446500000,
         @"zone" : @"UTC", @"rrule" : @"FREQ=WEEKLY;COUNT=6;BYDAY=MO,WE", @"availability" : @0, @"status" : @1} mutableCopy],
      [@{@"id" : @"E3", @"calendar" : @"days", @"title" : @"Spring", @"start" : @1772409600000, @"end" : @1772582400000, @"allDay" : @YES,
         @"zone" : @"UTC", @"availability" : @1, @"status" : @1} mutableCopy],
    ] mutableCopy];
    return t;
  }();
  return *p;
}
NSMutableDictionary* TestOne(NSArray* of, NSString* ident) {
  for (NSMutableDictionary* o in of) if ([o[@"id"] isEqual:ident]) return o;
  return nil;
}

// Daily, weekly (on some days), monthly and yearly ones; enough to test with.
std::vector<long long> TestTimes(NSDictionary* e, long long until) {
  const long long start = [e[@"start"] longLongValue];
  NSString* s = e[@"rrule"];
  EKRecurrenceRule* rule = s.length ? RuleOf(s, nil) : nil;
  if (!rule) return {start};
  std::vector<long long> out;
  NSCalendar* zone = CalendarIn([NSTimeZone timeZoneWithName:e[@"zone"] ?: @"UTC"]);
  NSDate* first = DateOf(start);
  const NSUInteger count = rule.recurrenceEnd.occurrenceCount;
  if (NSDate* end = rule.recurrenceEnd.endDate) until = std::min(until, Millis(end));
  const bool weekly = rule.frequency == EKRecurrenceFrequencyWeekly && rule.daysOfTheWeek.count;
  const NSCalendarUnit unit = rule.frequency == EKRecurrenceFrequencyDaily || weekly ? NSCalendarUnitDay
      : rule.frequency == EKRecurrenceFrequencyWeekly ? NSCalendarUnitWeekOfYear
      : rule.frequency == EKRecurrenceFrequencyMonthly ? NSCalendarUnitMonth : NSCalendarUnitYear;
  NSUInteger n = 0;
  for (NSInteger i = 0; i < 4000 && (!count || n < count); i += weekly ? 1 : rule.interval) {
    NSDate* d = [zone dateByAddingUnit:unit value:i toDate:first options:0];
    if (Millis(d) > until) break;
    if (weekly) {
      bool on = i / 7 % rule.interval == 0, day = false;
      for (EKRecurrenceDayOfWeek* w in rule.daysOfTheWeek) day |= w.dayOfTheWeek == [zone component:NSCalendarUnitWeekday fromDate:d];
      if (!on || !day) continue;
    }
    n++;
    if (![e[@"skips"] containsObject:@(Millis(d))]) out.push_back(Millis(d));
  }
  return out;
}

NSString* TestSave(NSDictionary* o) {
  Pretend& t = Test();
  NSMutableDictionary* e = o[@"id"] ? TestOne(t.events, o[@"id"]) : [NSMutableDictionary new];
  if (!e) return nil;
  NSString* calendar = o[@"calendar"] ?: e[@"calendar"];
  if (![TestOne(t.calendars, calendar)[@"writable"] boolValue]) return nil;
  NSString* rule = o[@"rrule"];
  if (rule.length && !RuleOf(rule, nil)) return nil;
  NSMutableDictionary* changed = [o mutableCopy];
  if (rule.length) changed[@"rrule"] = RuleString(RuleOf(rule, [NSTimeZone timeZoneWithName:o[@"zone"] ?: @"UTC"]));  // (as iOS has it)
  NSNumber* occurrence = o[@"occurrence"];
  [changed removeObjectsForKeys:@[ @"occurrence", @"following" ]];
  if (occurrence) {
    NSMutableDictionary* one = [e mutableCopy];
    const long long length = [e[@"end"] longLongValue] - [e[@"start"] longLongValue];
    [one removeObjectsForKeys:@[ @"rrule", @"skips" ]];
    one[@"start"] = occurrence;
    one[@"end"] = @(occurrence.longLongValue + length);
    [one addEntriesFromDictionary:changed];
    one[@"id"] = [NSString stringWithFormat:@"%@/RID=%lld", e[@"id"], occurrence.longLongValue / 1000 - 978307200];
    one[@"series"] = e[@"id"];
    one[@"original"] = occurrence;
    e[@"skips"] = [e[@"skips"] ?: @[] arrayByAddingObject:occurrence];
    [t.events addObject:one];
    return one[@"id"];
  }
  [e addEntriesFromDictionary:changed];
  if (!e[@"id"]) {
    e[@"id"] = [NSString stringWithFormat:@"N%d", ++t.made];
    e[@"status"] = @1;
    [t.events addObject:e];
  }
  return e[@"id"];
}

// ---- natives -------------------------------------------------------------------------------

jstring c_calendars(JNIEnv* env, jclass) {
  if (!andropkg_calendar_allowed()) return nullptr;
  if (TestCalendar()) {
    @synchronized(Test().calendars) { return JavaString(env, Json(Test().calendars)); }
  }
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    [NSNotificationCenter.defaultCenter addObserverForName:EKEventStoreChangedNotification object:nil queue:[NSOperationQueue new]
                                                usingBlock:^(NSNotification*) { TellChanged(); }];
  });
  NSMutableArray* all = [NSMutableArray new];
  for (EKCalendar* c in [Store() calendarsForEntityType:EKEntityTypeEvent]) [all addObject:Dictionary(c)];
  return JavaString(env, Json(all));
}

// {"events": [...], "instances": [id, begin, end, ...]}: what there is between the two times.
jstring c_events(JNIEnv* env, jclass, jlong from, jlong to) {
  if (!andropkg_calendar_allowed()) return nullptr;
  NSMutableArray *events = [NSMutableArray new], *instances = [NSMutableArray new];
  if (TestCalendar()) {
    @synchronized(Test().calendars) {
      for (NSDictionary* e in Test().events) {
        const long long length = [e[@"end"] longLongValue] - [e[@"start"] longLongValue];
        bool any = false;
        for (long long begin : TestTimes(e, to)) {
          if (begin > to || begin + length < from) continue;
          any = true;
          [instances addObjectsFromArray:@[ e[@"id"], @(begin), @(begin + length) ]];
        }
        if (any) [events addObject:e];
      }
      return JavaString(env, Json(@{@"events" : events, @"instances" : instances}));
    }
  }
  NSMutableSet* seen = [NSMutableSet new];
  constexpr long long kSpan = 3 * 365 * kDay;  // (iOS looks at four years at most)
  for (long long begin = from; begin < to; begin += kSpan) {
    @autoreleasepool {
      NSPredicate* p = [Store() predicateForEventsWithStartDate:DateOf(begin) endDate:DateOf(std::min<long long>(begin + kSpan, to)) calendars:nil];
      for (EKEvent* e in [Store() eventsMatchingPredicate:p]) {
        NSString* ident = e.eventIdentifier;
        if (!ident) continue;
        [instances addObjectsFromArray:@[ ident, @(e.allDay ? DayStart(e.startDate) : Millis(e.startDate)),
                                          @(e.allDay ? DayEnd(e.endDate) : Millis(e.endDate)) ]];
        if ([seen containsObject:ident]) continue;
        [seen addObject:ident];
        // (Of a series, the first one stands for all.)
        [events addObject:Dictionary(e.hasRecurrenceRules && !e.isDetached ? EventOf(ident) ?: e : e)];
      }
    }
  }
  return JavaString(env, Json(@{@"events" : events, @"instances" : instances}));
}

jstring c_event(JNIEnv* env, jclass, jstring jid) {
  if (!andropkg_calendar_allowed()) return nullptr;
  if (TestCalendar()) {
    @synchronized(Test().calendars) { return JavaString(env, Json(TestOne(Test().events, Str(env, jid)))); }
  }
  EKEvent* e = EventOf(Str(env, jid));
  return e ? JavaString(env, Json(Dictionary(e))) : nullptr;
}

// A new event; changes to the one with the "id"; with "occurrence", to the one of a series that
// begins then ("following": and to those after it). The id of what was saved, or null.
jstring c_save(JNIEnv* env, jclass, jstring jjson) {
  NSDictionary* o = Parse(Str(env, jjson));
  if (!o || !andropkg_calendar_allowed()) return nullptr;
  if (TestCalendar()) {
    @synchronized(Test().calendars) { return JavaString(env, TestSave(o)); }
  }
  EKEvent* e = !o[@"id"] ? [EKEvent eventWithEventStore:Store()]
      : o[@"occurrence"] ? Occurrence(o[@"id"], [o[@"occurrence"] longLongValue]) : EventOf(o[@"id"]);
  NSError* error = nil;
  if (!e || !Fill(e, o, Store())) {
    NSLog(@"andropkg: calendar: nothing like that event");
    [e reset];
    return nullptr;
  }
  if (!e.calendar) e.calendar = Store().defaultCalendarForNewEvents;
  const bool one = o[@"occurrence"] && !o[@"following"];
  if (![Store() saveEvent:e span:one || e.isDetached ? EKSpanThisEvent : EKSpanFutureEvents commit:YES error:&error]) {
    NSLog(@"andropkg: calendar: not saved: %@", error);
    [e reset];
    return nullptr;
  }
  return JavaString(env, e.eventIdentifier);
}

// An event with all its occurrences, or (begin >= 0) the one that begins then.
jboolean c_remove(JNIEnv* env, jclass, jstring jid, jlong begin) {
  NSString* ident = Str(env, jid);
  if (!andropkg_calendar_allowed()) return JNI_FALSE;
  if (TestCalendar()) {
    @synchronized(Test().calendars) {
      NSMutableDictionary* e = TestOne(Test().events, ident);
      if (!e || ![TestOne(Test().calendars, e[@"calendar"])[@"writable"] boolValue]) return JNI_FALSE;
      if (begin >= 0 && e[@"rrule"]) {
        e[@"skips"] = [e[@"skips"] ?: @[] arrayByAddingObject:@(static_cast<long long>(begin))];
        return JNI_TRUE;
      }
      for (NSDictionary* one in [Test().events copy]) if ([one[@"series"] isEqual:ident]) [Test().events removeObject:TestOne(Test().events, one[@"id"])];
      [Test().events removeObject:e];
      return JNI_TRUE;
    }
  }
  EKEvent* e = begin >= 0 ? Occurrence(ident, begin) : EventOf(ident);
  NSError* error = nil;
  if (e && [Store() removeEvent:e span:begin >= 0 || e.isDetached ? EKSpanThisEvent : EKSpanFutureEvents commit:YES error:&error]) return JNI_TRUE;
  NSLog(@"andropkg: calendar: not removed: %@", error);
  return JNI_FALSE;
}

// A new calendar, or a new name and color for the one with the "id".
jstring c_saveCalendar(JNIEnv* env, jclass, jstring jjson) {
  NSDictionary* o = Parse(Str(env, jjson));
  if (!o || !andropkg_calendar_allowed()) return nullptr;
  if (TestCalendar()) {
    @synchronized(Test().calendars) {
      NSMutableDictionary* c = o[@"id"] ? TestOne(Test().calendars, o[@"id"]) : [NSMutableDictionary new];
      if (!c) return nullptr;
      [c addEntriesFromDictionary:o];
      if (!c[@"id"]) {
        [c addEntriesFromDictionary:@{@"id" : [NSString stringWithFormat:@"C%d", ++Test().made], @"account" : @"iPhone", @"type" : @"LOCAL",
                                      @"writable" : @YES, @"default" : @NO}];
        [Test().calendars addObject:c];
      }
      return JavaString(env, c[@"id"]);
    }
  }
  EKCalendar* c = o[@"id"] ? [Store() calendarWithIdentifier:o[@"id"]] : [EKCalendar calendarForEntityType:EKEntityTypeEvent eventStore:Store()];
  if (!c) return nullptr;
  if (o[@"title"]) c.title = o[@"title"];
  if (o[@"color"]) {
    const unsigned v = unsigned([o[@"color"] intValue]);
    const CGFloat parts[] = {(v >> 16 & 255) / 255.0, (v >> 8 & 255) / 255.0, (v & 255) / 255.0, 1};
    CGColorSpaceRef rgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGColorRef color = CGColorCreate(rgb, parts);
    c.CGColor = color;
    CGColorRelease(color);
    CGColorSpaceRelease(rgb);
  }
  NSMutableArray<EKSource*>* sources = [NSMutableArray new];
  if (o[@"id"]) {
    [sources addObject:c.source];
  } else {  // where the user's new events go, else on the phone
    if (EKSource* s = Store().defaultCalendarForNewEvents.source) [sources addObject:s];
    for (EKSource* s in Store().sources) if (s.sourceType == EKSourceTypeLocal) [sources addObject:s];
  }
  NSError* error = nil;
  for (EKSource* s in sources) {
    if (!o[@"id"]) c.source = s;
    if ([Store() saveCalendar:c commit:YES error:&error]) return JavaString(env, c.calendarIdentifier);
  }
  NSLog(@"andropkg: calendar: no new calendar: %@", error);
  return nullptr;
}

jboolean c_removeCalendar(JNIEnv* env, jclass, jstring jid) {
  NSString* ident = Str(env, jid);
  if (!andropkg_calendar_allowed()) return JNI_FALSE;
  if (TestCalendar()) {
    @synchronized(Test().calendars) {
      NSMutableDictionary* c = TestOne(Test().calendars, ident);
      if (!c) return JNI_FALSE;
      for (NSMutableDictionary* e in [Test().events copy]) if ([e[@"calendar"] isEqual:ident]) [Test().events removeObject:e];
      [Test().calendars removeObject:c];
      return JNI_TRUE;
    }
  }
  EKCalendar* c = [Store() calendarWithIdentifier:ident];
  return c && [Store() removeCalendar:c commit:YES error:nil];
}

}  // namespace

/// The host's screens (SystemApps.mm). An EKEvent (retained): a new one with what the JSON says, or
/// the one with its "id" (the occurrence that begins at "occurrence"); null if there is none.
extern "C" __attribute__((visibility("default"))) void* andropkg_calendar_event(const char* json) {
  NSDictionary* o = Parse(@(json));
  EKEvent* e = nil;
  if (o[@"id"]) {
    e = o[@"occurrence"] ? Occurrence(o[@"id"], [o[@"occurrence"] longLongValue]) : nil;
    if (!e) e = EventOf(o[@"id"]);
  } else {
    e = [EKEvent eventWithEventStore:Store()];
    Fill(e, o, Store());
  }
  return e ? const_cast<void*>(CFBridgingRetain(e)) : nullptr;
}
/// The EKEventStore they are of.
extern "C" __attribute__((visibility("default"))) void* andropkg_calendar_store() { return (__bridge void*)Store(); }

bool andropkg_calendar_allowed() {
  if (const char* t = TestCalendar()) return strcmp(t, "ask") != 0 || gTestAsked;
  EKAuthorizationStatus s = [EKEventStore authorizationStatusForEntityType:EKEntityTypeEvent];
  if (@available(macOS 14, *)) return s == EKAuthorizationStatusFullAccess;
  return false;
}
void andropkg_calendar_ask() {
  if (TestCalendar()) {
    gTestAsked = true;
    andropkg_permissions::Answered(andropkg_permissions::kCalendar);
    return;
  }
  if (@available(macOS 14, *)) {
    [Store() requestFullAccessToEventsWithCompletion:^(BOOL, NSError*) {
      [Store() reset];  // (what it had before knows of nothing)
      andropkg_permissions::Answered(andropkg_permissions::kCalendar);
    }];
  }
}

void andropkg_bind_calendar(JNIEnv* env, jclass c) {
#define M(name, sig, fn) {const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn)}
  static const JNINativeMethod kMethods[] = {
      M("calendars", "()Ljava/lang/String;", c_calendars),
      M("events", "(JJ)Ljava/lang/String;", c_events),
      M("event", "(Ljava/lang/String;)Ljava/lang/String;", c_event),
      M("save", "(Ljava/lang/String;)Ljava/lang/String;", c_save),
      M("remove", "(Ljava/lang/String;J)Z", c_remove),
      M("saveCalendar", "(Ljava/lang/String;)Ljava/lang/String;", c_saveCalendar),
      M("removeCalendar", "(Ljava/lang/String;)Z", c_removeCalendar),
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
