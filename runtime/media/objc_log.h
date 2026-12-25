// andropkg: a line in Android's log, for Objective-C++ code. NSLog() writes to descriptor 2, which is the app's
// (runtime/compat/src/own_streams.cc): apps with Go's runtime would log it as their own.
#pragma once
#import <Foundation/Foundation.h>

extern "C" int __android_log_write(int priority, const char* tag, const char* text);

static inline void ALog(NSString* format, ...) NS_FORMAT_FUNCTION(1, 2);
static inline void ALog(NSString* format, ...) {
  va_list args;
  va_start(args, format);
  __android_log_write(4 /* INFO */, "andropkg", [[NSString alloc] initWithFormat:format arguments:args].UTF8String);
  va_end(args);
}
