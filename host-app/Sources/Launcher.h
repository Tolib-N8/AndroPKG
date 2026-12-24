// andropkg host — the launcher (Launcher.mm).
#pragma once
#import <UIKit/UIKit.h>

// The list of Android apps and APK import; `open` gets the chosen APK (a path).
UIViewController* AndropkgLauncherController(void (^open)(NSString* apkPath));
// Copies an APK (a file the app was asked to open, or one picked) into the installed apps.
BOOL AndropkgImportApk(NSURL* url, NSString** error);
// Where the runtime writes an app's name and icon the first time it runs (created).
NSString* AndropkgMetaDir(NSString* name);
// Posted after an import: the launcher reloads.
extern NSString* const AndropkgAppsChanged;
// A small, draggable button over a running app: back to the launcher (ends the app; the host
// restarts into the launcher when opened again).
void AndropkgAddHomeButton(UIView* root);
// Posted when the screen has been turned with the app: the button finds its place again.
extern NSString* const AndropkgScreenTurned;
// A .p12 opened in AndroPkg: the launcher asks for its password and imports it.
void AndropkgCertificateOpened(NSURL* url);
// andropkg://certificate?cert=…&password=…, from the store that signed AndroPkg (SideStore, AltStore),
// if the launcher has asked it. NO: another address.
BOOL AndropkgCertificateGiven(NSURL* url);
// Where the app's native libraries are when converted on the device (may not exist).
NSString* AndropkgDeviceNativeDir(NSString* name);
// Takes AndroPkg to the home screen and ends it (the Android app is paused and stopped first).
void AndropkgSuspendAndExit(void);
// Posted with an app's path (one whose notification was opened): the launcher starts it.
extern NSString* const AndropkgOpenApp;
// Ends this app; AndroPkg opens the one at `path` the next time.
void AndropkgRelaunchInto(NSString* path);
// Asks the user, then ends this app; AndroPkg opens the one at `path` the next time.
extern "C" void andropkg_host_open_app(const char* path);
// NSUserDefaults key: the app (path) the launcher opens on its next start.
extern NSString* const AndropkgOpenNextKey;
