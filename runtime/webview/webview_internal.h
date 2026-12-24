// andropkg — shared by wkwebview.mm (the view) and web_content.mm (what pages load through the
// app, cookies): JNI helpers. WebKit is used on the main thread only, which stays attached.
#pragma once

#include <jni.h>

#include <TargetConditionals.h>

#if TARGET_OS_IPHONE
#import <UIKit/UIKit.h>
#else
#import <Cocoa/Cocoa.h>
#endif
#import <WebKit/WebKit.h>

namespace andropkg_web {

extern JavaVM* gVm;

// A JNIEnv for one call, with a frame for its local references. The main thread stays attached;
// GCD's worker threads come and go (one that exits while attached aborts the VM).
struct ScopedEnv {
  JNIEnv* env = nullptr;
  bool attached = false;
  ScopedEnv();
  ~ScopedEnv();
  JNIEnv* operator->() const { return env; }
};

NSString* NS(JNIEnv* env, jstring s);
jstring J(JNIEnv* env, NSString* s);  // nil: null
jbyteArray Bytes(JNIEnv* env, NSData* d);
NSData* Data(JNIEnv* env, jbyteArray a);
// {name, value, name, value...}
NSDictionary<NSString*, NSString*>* Headers(JNIEnv* env, jobjectArray a);
jobjectArray Strings(JNIEnv* env, NSArray* all);  // (NSNull: null)
NSArray<NSString*>* Flat(NSDictionary* headers);
void Check(JNIEnv* env);  // describes and clears an exception
void OnMain(dispatch_block_t b);

// ---- wkwebview.mm

// WkWebView.onEvent's kinds (the same numbers there).
enum Event {
  kStarted = 1, kCommitted, kFinished, kProgress, kTitle, kUrl, kError, kHttpError, kDownload, kSameDocument,
  kWindow, kClose, kCrashed, kScroll, kPage, kEvaluated, kFound,
  // Questions: answered with nativeAnswer(id, code, a, b).
  kNavigate, kJsCall, kAlert, kConfirm, kPrompt, kUnload, kAuth, kSsl, kPermission, kLocation,
};

// The Java peer of a web view (a new local reference), or null.
jobject PeerOf(WKWebView* web, JNIEnv* env);
// Tells the view's Java peer.
void Send(WKWebView* web, int event, jlong n, NSArray* args);
// HTTP authentication and certificates: asks the app where Android does.
void Challenge(WKWebView* web, NSURLAuthenticationChallenge* c,
               void (^answer)(NSURLSessionAuthChallengeDisposition, NSURLCredential*));

// ---- web_content.mm

WKWebsiteDataStore* DataStore();

// Answers the page's requests of the schemes that it is registered for, through the view's Java
// peer (WkWebView.onRequest).
id<WKURLSchemeHandler> ContentHandler();

// Has WebKit leave http, https and file to handlers where they are registered.
void AllowOwnSchemes();

bool RegisterContent(JNIEnv* env, jclass view);

}  // namespace andropkg_web
