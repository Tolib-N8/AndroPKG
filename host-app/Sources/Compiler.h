// andropkg host — machine code for the apps installed on this iPhone (Compiler.mm).
#pragma once
#import <Foundation/Foundation.h>

// Whether the app (an APK, or a split package's directory) is to be compiled before it opens: it has no
// machine code, or that of another version of the app or of AndroPkg, or it is compiled in part and other
// parts of it have run since. NO without a certificate to sign the code.
BOOL AndropkgNeedsCompiling(NSString* apk);
// Compiles and signs it: some seconds, not on the main thread, and before the VM starts. `progress` gets
// 0 to 1, on the main thread. An app that cannot be compiled is interpreted, as without a certificate.
void AndropkgCompile(NSString* apk, void (^progress)(float));
// Before an app starts: machine code that does not belong to it, or to this AndroPkg, is removed. If the app
// is compiled in part, the runtime is told to record what else runs (ANDROPKG_RAN).
void AndropkgUseCode(NSString* apk);
// The app is being removed.
void AndropkgRemoveCode(NSString* apk);
