// andropkg: the permissions that are iOS's to give: camera, microphone, location, notifications, Bluetooth, speech,
// contacts, calendars
// (host_permissions.mm; Java: dev.andropkg.system.HostPermissions).
#pragma once
#include <jni.h>

/// Binds the services' natives once their classes can be loaded (audio_track.mm).
extern "C" void andropkg_media_bind_services(JNIEnv* env);

namespace andropkg_permissions {

enum Kind { kCamera = 0, kMicrophone = 1, kLocation = 2, kPreciseLocation = 3, kNotifications = 4, kBluetooth = 5, kSpeech = 6, kContacts = 7,
            kCalendar = 8, kKinds = 9 };

/// The Mac, or ANDROPKG_TEST_CAMERA / ANDROPKG_TEST_MIC: a test device instead of the real one.
bool UseTest(Kind kind);
bool Allowed(Kind kind);
/// The same; if iOS has not asked the user yet, it does now (false until they agree). For apps
/// that never ask: those from before Android 6.
bool AllowedOrAsk(Kind kind);
/// The user has answered (tells Java).
void Answered(Kind kind);

}  // namespace andropkg_permissions

void andropkg_bind_permissions(JNIEnv* env, jclass c);

// device.mm; asking ends in Answered.
bool andropkg_location_allowed(bool precise);
void andropkg_location_ask(andropkg_permissions::Kind kind);
// notifications.mm, likewise.
bool andropkg_notifications_allowed();
bool andropkg_notifications_denied();
void andropkg_notifications_ask();
// bluetooth.mm, likewise.
bool andropkg_bluetooth_allowed();
bool andropkg_bluetooth_denied();
void andropkg_bluetooth_ask();
// speech.mm, likewise.
bool andropkg_speech_allowed();
void andropkg_speech_ask();
// contacts.mm, likewise.
bool andropkg_contacts_allowed();
void andropkg_contacts_ask();
// calendar.mm, likewise.
bool andropkg_calendar_allowed();
void andropkg_calendar_ask();
