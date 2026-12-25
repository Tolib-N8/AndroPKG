// android.webkit.WebView on WKWebView: natives of dev.andropkg.system.webview.WkWebView.
//
// The web content is a real WKWebView in the WebView's rectangle: below the display's picture (see
// graphics/web_layers.h), or above it, clipped like the view. WebKit draws it and gets its touches
// and keyboard directly, as Chromium's own view would on a device.
// (On the Mac, where the tests run, in a window that is never on a screen.) The Java side
// implements WebViewProvider and reports the view's place; this file drives WebKit and tells Java
// what happens, in order (onEvent). What WebKit needs an answer to (may the page go there? a
// dialog, a call of a JavaScript interface) is a question with a number, which Java answers when
// it can: the main thread never waits for the app.
//
// WebKit is used on the main thread only. The app's UI thread may wait for the main thread
// (OnMain), so never the other way around.
#import "webview_internal.h"

#import <dlfcn.h>
#import <objc/message.h>
#import <objc/runtime.h>

#include <string>
#include <vector>

#include "../graphics/web_layers.h"
#include "../media/objc_log.h"

using namespace andropkg_web;

#if TARGET_OS_IPHONE
typedef UIView APView;
typedef UIImage APImage;
#else
typedef NSImage APImage;
@interface APView : NSView
@end
@implementation APView
- (BOOL)isFlipped { return YES; }
@end
#endif

#if TARGET_OS_IPHONE
// Paper that no printer has told of.
@interface AndropkgPaper : UIPrintPageRenderer {
 @public
  CGRect whole, inside;
}
@end
@implementation AndropkgPaper
- (CGRect)paperRect { return whole; }
- (CGRect)printableRect { return inside; }
@end
#endif

// WebKit's own methods, used where they are there.
@interface NSObject (AndropkgWebKitPrivate)
- (void)_loadAlternateHTMLString:(NSString*)html baseURL:(NSURL*)base forUnreachableURL:(NSURL*)url;
- (void)_removeAllItems;
- (BOOL)_isRedirect;
- (BOOL)_isUserInitiated;
@end

namespace andropkg_web {

JavaVM* gVm = nullptr;

ScopedEnv::ScopedEnv() {
  if (gVm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    JavaVMAttachArgs args = {JNI_VERSION_1_6, const_cast<char*>("WebKit"), nullptr};
    if (NSThread.isMainThread) gVm->AttachCurrentThreadAsDaemon(&env, &args);
    else attached = gVm->AttachCurrentThread(&env, &args) == JNI_OK;
  }
  env->PushLocalFrame(32);
}
ScopedEnv::~ScopedEnv() {
  env->PopLocalFrame(nullptr);
  if (attached) gVm->DetachCurrentThread();
}

NSString* NS(JNIEnv* env, jstring s) {
  if (s == nullptr) return nil;
  const jchar* c = env->GetStringChars(s, nullptr);
  NSString* r = [NSString stringWithCharacters:c length:env->GetStringLength(s)];
  env->ReleaseStringChars(s, c);
  return r;
}
jstring J(JNIEnv* env, NSString* s) {
  if (s == nil) return nullptr;
  std::u16string c(s.length, 0);
  [s getCharacters:reinterpret_cast<unichar*>(c.data()) range:NSMakeRange(0, c.size())];
  return env->NewString(reinterpret_cast<const jchar*>(c.data()), static_cast<jsize>(c.size()));
}
jbyteArray Bytes(JNIEnv* env, NSData* d) {
  if (d == nil) return nullptr;
  jbyteArray a = env->NewByteArray(static_cast<jsize>(d.length));
  if (a) env->SetByteArrayRegion(a, 0, static_cast<jsize>(d.length), static_cast<const jbyte*>(d.bytes));
  return a;
}
NSData* Data(JNIEnv* env, jbyteArray a) {
  if (a == nullptr) return nil;
  NSMutableData* d = [NSMutableData dataWithLength:env->GetArrayLength(a)];
  env->GetByteArrayRegion(a, 0, static_cast<jsize>(d.length), static_cast<jbyte*>(d.mutableBytes));
  return d;
}
jobjectArray Strings(JNIEnv* env, NSArray* all) {
  jclass string = env->FindClass("java/lang/String");
  jobjectArray a = env->NewObjectArray(static_cast<jsize>(all.count), string, nullptr);
  jsize i = 0;
  for (id s in all) {
    jstring j = [s isKindOfClass:NSString.class] ? J(env, s) : nullptr;
    env->SetObjectArrayElement(a, i++, j);
    if (j) env->DeleteLocalRef(j);
  }
  env->DeleteLocalRef(string);
  return a;
}
NSDictionary<NSString*, NSString*>* Headers(JNIEnv* env, jobjectArray a) {
  NSMutableDictionary<NSString*, NSString*>* r = [NSMutableDictionary dictionary];
  for (jsize i = 0; a && i + 1 < env->GetArrayLength(a); i += 2) {
    auto k = static_cast<jstring>(env->GetObjectArrayElement(a, i));
    auto v = static_cast<jstring>(env->GetObjectArrayElement(a, i + 1));
    if (k && v) r[NS(env, k)] = NS(env, v);
    env->DeleteLocalRef(k);
    env->DeleteLocalRef(v);
  }
  return r;
}
NSArray<NSString*>* Flat(NSDictionary* headers) {
  NSMutableArray<NSString*>* flat = [NSMutableArray array];
  for (NSString* k in headers) [flat addObjectsFromArray:@[ k, [headers[k] description] ]];
  return flat;
}

void Check(JNIEnv* env) {
  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
}

void OnMain(dispatch_block_t b) {
  if (NSThread.isMainThread) b();
  else dispatch_sync(dispatch_get_main_queue(), b);
}

}  // namespace andropkg_web

namespace {

jmethodID gOnEvent;  // void onEvent(int kind, long n, String[] args)
const void* const kViewKey = &kViewKey;

id OrNull(id o) { return o ?: NSNull.null; }

bool Flag(id o, SEL s) {
  return [o respondsToSelector:s] && reinterpret_cast<BOOL (*)(id, SEL)>(objc_msgSend)(o, s);
}

// Settings of WebKit's without a public name.
void Set(id o, id value, NSString* key) {
  @try {
    [o setValue:value forKey:key];
  } @catch (NSException*) {
  }
}

// The view that web content is put into.
APView* RootView() {
#if TARGET_OS_IPHONE
  for (UIScene* s in UIApplication.sharedApplication.connectedScenes) {
    if (![s isKindOfClass:UIWindowScene.class]) continue;
    for (UIWindow* w in ((UIWindowScene*)s).windows) {
      if (w.rootViewController.view) return w.rootViewController.view;
    }
  }
  return nil;
#else
  static APView* root;
  static NSWindow* window;
  if (!window) {
    [NSApplication sharedApplication];
    [NSApp setActivationPolicy:NSApplicationActivationPolicyProhibited];
    // Far from any screen, but "shown": pages in hidden windows don't animate or lay out.
    window = [[NSWindow alloc] initWithContentRect:NSMakeRect(-20000, -20000, 411, 914)
                                         styleMask:NSWindowStyleMaskBorderless
                                           backing:NSBackingStoreBuffered
                                             defer:NO];
    root = [[APView alloc] initWithFrame:NSMakeRect(0, 0, 411, 914)];
    window.contentView = root;
    [window orderBack:nil];
  }
  return root;
#endif
}

}  // namespace

// Answers to a question: a code (-1: the view is gone, 0: no, 1: yes) and up to two strings.
typedef void (^APAnswer)(int code, NSString* a, NSString* b);

// WkWebView.nativeSettings' flags.
enum {
  kJavaScript = 1, kWindowsWithoutGesture = 2, kMultipleWindows = 4, kImages = 8, kPinch = 16, kDark = 32,
  kFileFromFile = 64, kFullscreen = 128, kDownloads = 256,
};
// Where a page's view is: not shown; above the display's picture; below it.
enum Place { kHidden, kAbove, kBelow };
// Whose navigation it is.
enum Load { kByPage, kByApp, kErrorPage };

@interface APWebView : NSObject <WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler> {
 @public
  jobject peer;  // global ref to the Java WkWebView; null: none yet (a window that a page has opened)
  NSMutableArray<dispatch_block_t>* early;  // events before there is one
  APView* clip;
  WKWebView* web;
  NSMutableDictionary<NSNumber*, APAnswer>* questions;
  jlong lastQuestion;
  Load next, now;        // the next main navigation's, and the current one's
  bool gestured;         // the next one is a link in the page after all (a new window in this view)
  int settings;
  double scale;          // points per display pixel
  NSURLRequest* request;  // the main frame's last
  NSString* title;        // as told
  bool showsError;        // what is there now is the error page
  NSMutableArray<dispatch_block_t>* waiting;  // an error page is on its way: what comes after it
  NSURLRequest* after;    // to load once files are assumed to be readable (loadFile)
  bool filesAssumed, retried;
  int place, placed;      // kHidden...; counted
  jlong window;           // below: where the window shows it, as told last (@synchronized)
  andropkg_graphics::WebRect seen;
  std::vector<andropkg_graphics::WebRect> covers;
  dispatch_block_t finish;  // the page has loaded; told once its scripts have run and its title is known
  NSMutableDictionary<NSString*, WKFrameInfo*>* frames;  // those in the page that have sent messages (Messages.java)
  bool gone;
}
@end

// Those there are.
static NSHashTable<APWebView*>* gAll;

@implementation APWebView

- (void)send:(int)event n:(jlong)n args:(NSArray*)args {
  if (gone) return;
  // (what comes only after the page that has finished: the next one, or the end)
  if (finish && (event == kStarted || event == kCommitted || event == kError || event == kCrashed || event == kClose)) {
    dispatch_block_t f = finish;
    finish = nil;
    f();
  }
  if (peer == nullptr) {
    if (!early) early = [NSMutableArray array];
    [early addObject:^{ [self send:event n:n args:args]; }];
    return;
  }
  ScopedEnv env;
  env->CallVoidMethod(peer, gOnEvent, event, n, Strings(env.env, args));
  Check(env.env);
}

- (void)ask:(int)event args:(NSArray*)args answer:(APAnswer)answer {
  if (gone) return answer(-1, nil, nil);
  if (!questions) questions = [NSMutableDictionary dictionary];
  jlong id = ++lastQuestion;
  questions[@(id)] = answer;
  [self send:event n:id args:args];
}

- (void)make:(WKWebViewConfiguration*)config {
  next = now = kByPage;
  scale = scale ?: 1;
  settings = kJavaScript | kImages;
  // (Weakly: the controller keeps its handlers.)
  [config.userContentController addScriptMessageHandler:self name:@"andropkg"];
  web = [[WKWebView alloc] initWithFrame:CGRectMake(0, 0, 1, 1) configuration:config];
  objc_setAssociatedObject(web, kViewKey, self, OBJC_ASSOCIATION_ASSIGN);
  web.navigationDelegate = self;
  web.UIDelegate = self;
  if (@available(iOS 16.4, macOS 13.3, *)) web.inspectable = YES;
  for (NSString* k in @[ @"estimatedProgress", @"title", @"URL" ]) {
    [web addObserver:self forKeyPath:k options:NSKeyValueObservingOptionNew context:nullptr];
  }
  clip = [[APView alloc] initWithFrame:CGRectZero];
  clip.clipsToBounds = YES;
  clip.hidden = YES;
#if TARGET_OS_IPHONE
  web.opaque = NO;
  web.backgroundColor = UIColor.whiteColor;
  web.scrollView.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;  // (the window's insets are Android's)
  [web.scrollView addObserver:self forKeyPath:@"contentOffset" options:NSKeyValueObservingOptionNew context:nullptr];
#else
  SEL occlusion = NSSelectorFromString(@"_setWindowOcclusionDetectionEnabled:");
  if ([web respondsToSelector:occlusion]) reinterpret_cast<void (*)(id, SEL, BOOL)>(objc_msgSend)(web, occlusion, NO);
#endif
  [clip addSubview:web];
  [RootView() addSubview:clip];
  if (!gAll) gAll = [NSHashTable weakObjectsHashTable];
  [gAll addObject:self];
}

// The view goes to its place. What the window shows instead of a page comes with the window's
// next picture: until then the page stays.
- (void)goTo:(int)to {
  int ticket = ++placed, was = place;
  place = to;
  if (to == kHidden) {
    APView* view = clip;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
      if (self->placed != ticket) return;
      view.hidden = YES;
      andropkg_graphics::SetWeb((__bridge void*)view, 0, {}, {});
      if (self->gone) [view removeFromSuperview];
    });
    return;
  }
  if (to == kAbove) andropkg_graphics::SetWeb((__bridge void*)clip, 0, {}, {});
  if (to == kBelow) [self tellWindow];  // (again: it may just have been hidden)
#if TARGET_OS_IPHONE
  if (was != to) {
    using HostPlace = void (*)(void* view, void* web, bool below);
    static const auto place = reinterpret_cast<HostPlace>(dlsym(RTLD_DEFAULT, "andropkg_host_web_view"));
    if (place) {
      place((__bridge void*)clip, (__bridge void*)web, to == kBelow);
    } else {
      [clip.superview bringSubviewToFront:clip];
    }
  }
#endif
  clip.hidden = NO;
}

- (void)tellWindow {
  @synchronized(self) {
    andropkg_graphics::SetWeb((__bridge void*)clip, window, seen, covers);
  }
}

// The touches that are down on the page are the app's: the page gets them cancelled.
- (void)untouch {
#if TARGET_OS_IPHONE
  NSMutableArray<UIView*>* views = [NSMutableArray arrayWithObject:web.scrollView];
  [views addObjectsFromArray:web.scrollView.subviews];
  for (UIView* view in views) {
    for (UIGestureRecognizer* g in view.gestureRecognizers) {
      if (!g.enabled) continue;
      g.enabled = NO;
      g.enabled = YES;
    }
  }
#endif
  if (getenv("ANDROPKG_TEST_SCRIPT")) ALog(@"touches kept from the page");
}

// iOS shows a page from a file only if WebKit's process may read it, which it can't: the handler
// does (and what is in an APK is no file at all). WebKit doesn't look where a page of the app's
// own, with an address there, has been: this one, which is refused as soon as WebKit has made a
// note of it. Then `r` is loaded.
- (void)loadFile:(NSURLRequest*)r {
  after = nil;
#if TARGET_OS_IPHONE
  if (!filesAssumed) {
    filesAssumed = true;
    after = r;
    [web loadHTMLString:@"" baseURL:[NSURL URLWithString:@"file:///"]];
    return;
  }
#endif
  next = kByApp;
  [web loadRequest:r];
}

- (void)unmake {
  gone = true;
  for (NSString* k in @[ @"estimatedProgress", @"title", @"URL" ]) [web removeObserver:self forKeyPath:k];
#if TARGET_OS_IPHONE
  [web.scrollView removeObserver:self forKeyPath:@"contentOffset"];
#endif
  [web.configuration.userContentController removeScriptMessageHandlerForName:@"andropkg"];
  [web.configuration.userContentController removeAllUserScripts];
  [web stopLoading];
  web.navigationDelegate = nil;
  web.UIDelegate = nil;
  objc_setAssociatedObject(web, kViewKey, nil, OBJC_ASSOCIATION_ASSIGN);
  [self goTo:kHidden];
  // WebKit insists on an answer to everything it has asked.
  NSDictionary<NSNumber*, APAnswer>* open = questions;
  questions = nil;
  for (NSNumber* id in open) open[id](-1, nil, nil);
}

- (void)observeValueForKeyPath:(NSString*)path ofObject:(id)o change:(NSDictionary*)c context:(void*)ctx {
  if ([path isEqualToString:@"estimatedProgress"]) {
    if (now != kErrorPage) [self send:kProgress n:static_cast<jlong>(web.estimatedProgress * 100) args:@[]];
  } else if ([path isEqualToString:@"title"]) {
    [self titled];
  } else if ([path isEqualToString:@"URL"]) {
    if (now != kErrorPage && web.URL) [self send:kUrl n:0 args:@[ web.URL.absoluteString ]];
#if TARGET_OS_IPHONE
  } else if ([path isEqualToString:@"contentOffset"]) {
    CGPoint p = web.scrollView.contentOffset;
    [self scrolled:CGPointMake(p.x / scale, p.y / scale)];
#endif
  }
}

- (void)titled {
  NSString* t = web.title;
  if (now == kErrorPage || showsError || t.length == 0 || [t isEqualToString:title]) return;
  title = t;
  [self send:kTitle n:0 args:@[ t ]];
}

- (void)scrolled:(CGPoint)p {  // (display pixels)
  auto x = static_cast<uint32_t>(MAX(0, lround(p.x))), y = static_cast<uint32_t>(MAX(0, lround(p.y)));
  [self send:kScroll n:static_cast<jlong>(x) << 32 | y args:@[]];
}

// From the scripts that run in every page (PageScripts.java): [kind, string...].
- (void)userContentController:(WKUserContentController*)c didReceiveScriptMessage:(WKScriptMessage*)m {
  if (![m.body isKindOfClass:NSArray.class]) return;
  NSArray* a = m.body;
  if (a.count == 3 && [a[0] isEqual:@"scroll"]) {
#if !TARGET_OS_IPHONE  // (no scroll view to ask there)
    if (m.frameInfo.isMainFrame) [self scrolled:CGPointMake([a[1] doubleValue] / scale, [a[2] doubleValue] / scale)];
#endif
    return;
  }
  NSMutableArray* args = [NSMutableArray array];
  for (id o in m.body) [args addObject:[o description]];
  if (a.count == 6 && ([a[0] isEqual:@"port"] || [a[0] isEqual:@"message"])) {
    // Who says so, which the page itself could lie about. Answers go to the same frame.
    WKSecurityOrigin* o = m.frameInfo.securityOrigin;
    NSString* origin = o.protocol.length == 0 ? @"null" : [NSString stringWithFormat:@"%@://%@", o.protocol, o.host];
    if (o.port != 0) origin = [origin stringByAppendingFormat:@":%ld", (long)o.port];
    NSString* frame = m.frameInfo.isMainFrame ? @"" : [NSString stringWithFormat:@"%@ %@", origin, args[1]];
    if (!frames) frames = [NSMutableDictionary dictionary];
    if (frame.length != 0) frames[frame] = m.frameInfo;
    [args addObjectsFromArray:@[ frame, origin ]];
  }
  [self send:kPage n:m.frameInfo.isMainFrame args:args];
}

// ---- navigation

- (void)webView:(WKWebView*)w decidePolicyForNavigationAction:(WKNavigationAction*)a
                       preferences:(WKWebpagePreferences*)page
                   decisionHandler:(void (^)(WKNavigationActionPolicy, WKWebpagePreferences*))decide {
  // (Allowed "without trying an app link": iOS would open another app for some sites' pages.)
  auto allow = static_cast<WKNavigationActionPolicy>(WKNavigationActionPolicyAllow + 2);
  NSURL* url = a.request.URL;
  page.allowsContentJavaScript = (settings & kJavaScript) != 0;
  if (a.targetFrame == nil) return decide(WKNavigationActionPolicyAllow, page);  // a new window: asked for next
  if ([url.absoluteString isEqualToString:@"file:///"]) {  // (loadFile)
    decide(WKNavigationActionPolicyCancel, page);
    dispatch_async(dispatch_get_main_queue(), ^{
      if (self->after) [self loadFile:self->after];
    });
    return;
  }
  bool main = a.targetFrame.isMainFrame, redirect = Flag(a, @selector(_isRedirect));
  bool history = a.navigationType == WKNavigationTypeBackForward || a.navigationType == WKNavigationTypeReload;
  bool gesture = a.navigationType == WKNavigationTypeLinkActivated || Flag(a, @selector(_isUserInitiated));
  if (main && !redirect) {
    now = a.navigationType == WKNavigationTypeOther ? next : kByPage;
    next = kByPage;
    gesture |= gestured;
    gestured = false;
  }
  if (main) request = a.request;
  if (a.shouldPerformDownload) {
    [self send:kDownload n:0 args:@[ url.absoluteString ?: @"", @"", @"" ]];
    return decide(WKNavigationActionPolicyCancel, page);
  }
  NSString* scheme = url.scheme.lowercaseString ?: @"";
  bool loadable = [@[ @"http", @"https", @"about", @"data", @"file", @"blob", @"content" ] containsObject:scheme];
  if ((main && now == kErrorPage) || (loadable && (!main || history))) return decide(allow, page);
  int flags = (main ? 1 : 0) | (gesture ? 2 : 0) | (redirect ? 4 : 0) | (now == kByApp ? 8 : 0);
  NSArray* args = @[ url.absoluteString ?: @"", a.request.HTTPMethod ?: @"GET", @(flags).stringValue ];
  [self ask:kNavigate args:[args arrayByAddingObjectsFromArray:Flat(a.request.allHTTPHeaderFields)]
      answer:^(int code, NSString*, NSString*) { decide(code == 1 ? allow : WKNavigationActionPolicyCancel, page); }];
}

- (void)webView:(WKWebView*)w decidePolicyForNavigationResponse:(WKNavigationResponse*)r
    decisionHandler:(void (^)(WKNavigationResponsePolicy))decide {
  NSURLResponse* response = r.response;
  NSString *url = response.URL.absoluteString ?: @"", *mime = response.MIMEType ?: @"", *disposition = @"";
  if ([response isKindOfClass:NSHTTPURLResponse.class]) {
    auto* http = (NSHTTPURLResponse*)response;
    disposition = [http valueForHTTPHeaderField:@"Content-Disposition"] ?: @"";
    // (WebKit guesses a type from the name of a download.)
    NSString* type = [[http valueForHTTPHeaderField:@"Content-Type"] componentsSeparatedByString:@";"].firstObject;
    if (type.length && disposition.length) mime = [type stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if (http.statusCode >= 400) {
      NSArray* args = @[ url, r.forMainFrame ? @"1" : @"0", mime, OrNull(response.textEncodingName) ];
      [self send:kHttpError n:http.statusCode args:[args arrayByAddingObjectsFromArray:Flat(http.allHeaderFields)]];
    }
  }
  // (Android's WebView shows no PDFs. Here they are, unless the app wants to have them.)
  bool pdf = [mime isEqualToString:@"application/pdf"] && (settings & kDownloads);
  if (!r.canShowMIMEType || pdf || [disposition.lowercaseString hasPrefix:@"attachment"]) {
    [self send:kDownload n:MAX(0, response.expectedContentLength) args:@[ url, disposition, mime ]];
    return decide(WKNavigationResponsePolicyCancel);
  }
  decide(WKNavigationResponsePolicyAllow);
}

// WebKit loses a load that is asked for while an error page is on its way: that comes after it.
- (void)load:(dispatch_block_t)how {
  if (waiting) [waiting addObject:how];
  else how();
}
- (void)errorPageComes {
  if (waiting) return;
  NSMutableArray* mine = waiting = [NSMutableArray array];
  __weak APWebView* me = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
    APWebView* v = me;
    if (v && v->waiting == mine) [v errorPageCame];
  });
}
- (void)errorPageCame {
  NSArray<dispatch_block_t>* then = waiting;
  waiting = nil;
  for (dispatch_block_t how in then) if (!gone) how();
}

// The error page's own events: they can still come after the app has asked for the next page (and
// `now` is that). An error page (_loadAlternateHTMLString) is the one load without a navigation.
- (bool)ofErrorPage:(WKNavigation*)n { return now == kErrorPage || !n; }

- (void)webView:(WKWebView*)w didStartProvisionalNavigation:(WKNavigation*)n {
  if (![self ofErrorPage:n]) [self send:kStarted n:0 args:@[ OrNull(w.URL.absoluteString) ]];
}
- (void)webView:(WKWebView*)w didCommitNavigation:(WKNavigation*)n {
  showsError = [self ofErrorPage:n];
  title = nil;
  retried = false;
  frames = nil;
  if (!showsError) [self send:kCommitted n:0 args:@[ OrNull(w.URL.absoluteString) ]];
}
- (void)webView:(WKWebView*)w didFinishNavigation:(WKNavigation*)n {
  if ([self ofErrorPage:n]) return [self errorPageCame];
  NSArray* args = @[ OrNull(w.URL.absoluteString) ];
  [self titled];
  // WebKit can say so while the document is still "interactive", before its module scripts have run;
  // on Android the load event has been by then. The title is there first, too (WebKit tells it later).
  __weak APWebView* me = self;
  dispatch_block_t told = finish = ^{ [me send:kFinished n:0 args:args]; };
  NSString* complete = @"if (document.readyState !== 'complete')"
                        "  await new Promise(done => {"
                        "    addEventListener('load', () => setTimeout(done, 0), {once: true});"
                        "    setTimeout(done, 3000);"
                        "  });"
                        "return document.title;";
  [w callAsyncJavaScript:complete arguments:nil inFrame:nil inContentWorld:WKContentWorld.defaultClientWorld
       completionHandler:^(id t, NSError*) {
    APWebView* v = me;
    if (!v || v->finish != told) return;
    v->finish = nil;
    if (!v->title && [t isKindOfClass:NSString.class] && [t length]) {
      v->title = t;
      [v send:kTitle n:0 args:@[ t ]];
    }
    told();
  }];
}
// (WebKit's own delegate; 0: another anchor, 1 and 2: history.pushState and replaceState, 3: popped.)
- (void)_webView:(WKWebView*)w navigation:(WKNavigation*)n didSameDocumentNavigation:(NSInteger)type {
  [self send:kSameDocument n:type args:@[ OrNull(w.URL.absoluteString) ]];
}

- (void)fail:(NSError*)e {
  if (now == kErrorPage || e.code == NSURLErrorCancelled) return;
  if ([e.domain isEqualToString:@"WebKitErrorDomain"] && (e.code == 102 || e.code == 204)) return;  // cancelled above, a plug-in's
  if (e.code == 0 && request.URL.isFileURL && !retried) {  // another process of WebKit's, after a website
    retried = true;
    filesAssumed = false;
    return [self loadFile:request];
  }
  NSString* url = e.userInfo[NSURLErrorFailingURLStringErrorKey] ?: [e.userInfo[NSURLErrorFailingURLErrorKey] absoluteString];
  NSArray* args = @[ OrNull(url ?: request.URL.absoluteString), OrNull(e.localizedDescription), @"1" ];
  id trust = e.userInfo[NSURLErrorFailingURLPeerTrustErrorKey];
  if (trust == nil) return [self send:kError n:e.code args:args];
  // Another certificate than expected: the app may accept it.
  SecTrustRef t = (__bridge SecTrustRef)trust;
  CFArrayRef chain = SecTrustCopyCertificateChain(t);
  NSData* leaf = chain && CFArrayGetCount(chain) ? CFBridgingRelease(SecCertificateCopyData(
                     (SecCertificateRef)CFArrayGetValueAtIndex(chain, 0))) : nil;
  if (chain) CFRelease(chain);
  CFErrorRef why = nullptr;
  SecTrustEvaluateWithError(t, &why);
  long reason = why ? CFErrorGetCode(why) : 0;
  if (why) CFRelease(why);
  // SslError: not yet valid 0, expired 1, another host's 2, untrusted 3
  int kind = reason == errSecCertificateExpired ? 1 : reason == errSecHostNameMismatch ? 2 : reason == errSecCertificateNotValidYet ? 0 : 3;
  NSURLRequest* again = request;
  NSString* host = [NSURL URLWithString:url ?: @""].host ?: @"";
  [self ask:kSsl args:@[ args[0], [leaf base64EncodedStringWithOptions:0] ?: @"", @(kind).stringValue ]
      answer:^(int code, NSString*, NSString*) {
        if (code < 0) return;
        if (code == 0 || !leaf) return [self send:kFinished n:0 args:@[ args[0] ]];
        [APWebView accept:leaf of:host];
        self->next = kByApp;
        [self->web loadRequest:again];
      }];
}
- (void)webView:(WKWebView*)w didFailProvisionalNavigation:(WKNavigation*)n withError:(NSError*)e { [self fail:e]; }
- (void)webView:(WKWebView*)w didFailNavigation:(WKNavigation*)n withError:(NSError*)e { [self fail:e]; }
- (void)webViewWebContentProcessDidTerminate:(WKWebView*)w { [self send:kCrashed n:0 args:@[]]; }

+ (NSMutableSet<NSString*>*)accepted {
  static NSMutableSet<NSString*>* all;
  if (!all) all = [NSMutableSet set];
  return all;
}
+ (NSString*)key:(NSData*)certificate of:(NSString*)host {
  return [NSString stringWithFormat:@"%@ %@", host.lowercaseString, [certificate base64EncodedStringWithOptions:0]];
}
+ (void)accept:(NSData*)certificate of:(NSString*)host { [self.accepted addObject:[self key:certificate of:host]]; }

- (void)webView:(WKWebView*)w didReceiveAuthenticationChallenge:(NSURLAuthenticationChallenge*)c
    completionHandler:(void (^)(NSURLSessionAuthChallengeDisposition, NSURLCredential*))answer {
  Challenge(w, c, answer);
}

// ---- dialogs, windows, permissions

- (void)webView:(WKWebView*)w runJavaScriptTextInputPanelWithPrompt:(NSString*)prompt defaultText:(NSString*)text
    initiatedByFrame:(WKFrameInfo*)frame completionHandler:(void (^)(NSString*))done {
  static NSString* const kBridge = @"andropkg-bridge:";
  if ([prompt hasPrefix:kBridge]) {  // a call of an object of addJavascriptInterface: the page waits
    return [self ask:kJsCall args:@[ [prompt substringFromIndex:kBridge.length] ]
              answer:^(int, NSString* a, NSString*) { done(a); }];
  }
  [self ask:kPrompt args:@[ OrNull(frame.request.URL.absoluteString), prompt ?: @"", text ?: @"" ]
      answer:^(int code, NSString* a, NSString*) { done(code == 1 ? a ?: @"" : nil); }];
}
- (void)webView:(WKWebView*)w runJavaScriptAlertPanelWithMessage:(NSString*)message initiatedByFrame:(WKFrameInfo*)frame
    completionHandler:(void (^)(void))done {
  [self ask:kAlert args:@[ OrNull(frame.request.URL.absoluteString), message ?: @"" ]
      answer:^(int, NSString*, NSString*) { done(); }];
}
- (void)webView:(WKWebView*)w runJavaScriptConfirmPanelWithMessage:(NSString*)message initiatedByFrame:(WKFrameInfo*)frame
    completionHandler:(void (^)(BOOL))done {
  [self ask:kConfirm args:@[ OrNull(frame.request.URL.absoluteString), message ?: @"" ]
      answer:^(int code, NSString*, NSString*) { done(code == 1); }];
}
- (void)_webView:(WKWebView*)w runBeforeUnloadConfirmPanelWithMessage:(NSString*)message initiatedByFrame:(WKFrameInfo*)frame
    completionHandler:(void (^)(BOOL))done {
  [self ask:kUnload args:@[ OrNull(frame.request.URL.absoluteString), message ?: @"" ]
      answer:^(int code, NSString*, NSString*) { done(code != 0); }];
}

// window.open, target=_blank: another WebView if the app wants to have such windows.
- (WKWebView*)webView:(WKWebView*)w createWebViewWithConfiguration:(WKWebViewConfiguration*)c
    forNavigationAction:(WKNavigationAction*)a windowFeatures:(WKWindowFeatures*)f {
  bool gesture = a.navigationType == WKNavigationTypeLinkActivated || Flag(a, @selector(_isUserInitiated));
  if (!(settings & kMultipleWindows)) {
    if (a.request.URL.absoluteString.length == 0) return nil;
    gestured = gesture;
    next = kByPage;
    [w loadRequest:a.request];
    return nil;
  }
  c.userContentController = [WKUserContentController new];  // (the opener's objects aren't the window's)
  APWebView* window = [APWebView new];
  window->scale = scale;
  [window make:c];
  window->settings = settings;
  auto handle = reinterpret_cast<jlong>((__bridge_retained void*)window);
  [self send:kWindow n:handle args:@[ OrNull(a.request.URL.absoluteString), gesture ? @"1" : @"0" ]];
  return window->web;
}
- (void)webViewDidClose:(WKWebView*)w { [self send:kClose n:0 args:@[]]; }

static NSString* Origin(WKSecurityOrigin* o) {
  NSString* port = o.port ? [NSString stringWithFormat:@":%ld", (long)o.port] : @"";
  return [NSString stringWithFormat:@"%@://%@%@/", o.protocol, o.host, port];
}
- (void)webView:(WKWebView*)w requestMediaCapturePermissionForOrigin:(WKSecurityOrigin*)origin
    initiatedByFrame:(WKFrameInfo*)frame type:(WKMediaCaptureType)type
     decisionHandler:(void (^)(WKPermissionDecision))decide {
  [self ask:kPermission args:@[ Origin(origin), type != WKMediaCaptureTypeMicrophone ? @"1" : @"0", type != WKMediaCaptureTypeCamera ? @"1" : @"0" ]
      answer:^(int code, NSString*, NSString*) { decide(code == 1 ? WKPermissionDecisionGrant : WKPermissionDecisionDeny); }];
}
- (void)_webView:(WKWebView*)w requestGeolocationPermissionForOrigin:(WKSecurityOrigin*)origin
    initiatedByFrame:(WKFrameInfo*)frame decisionHandler:(void (^)(WKPermissionDecision))decide {
  [self ask:kLocation args:@[ Origin(origin) ]
      answer:^(int code, NSString*, NSString*) { decide(code == 1 ? WKPermissionDecisionGrant : WKPermissionDecisionDeny); }];
}

@end

namespace andropkg_web {

static APWebView* Of(WKWebView* web) { return web ? objc_getAssociatedObject(web, kViewKey) : nil; }

jobject PeerOf(WKWebView* web, JNIEnv* env) {
  APWebView* v = Of(web);
  return v && v->peer && !v->gone ? env->NewLocalRef(v->peer) : nullptr;
}
void Send(WKWebView* web, int event, jlong n, NSArray* args) { [Of(web) send:event n:n args:args]; }

void Challenge(WKWebView* web, NSURLAuthenticationChallenge* c,
               void (^answer)(NSURLSessionAuthChallengeDisposition, NSURLCredential*)) {
  NSURLProtectionSpace* space = c.protectionSpace;
  NSString* method = space.authenticationMethod;
  APWebView* v = Of(web);
  if ([method isEqualToString:NSURLAuthenticationMethodServerTrust] && space.serverTrust && APWebView.accepted.count) {
    CFArrayRef chain = SecTrustCopyCertificateChain(space.serverTrust);
    NSData* leaf = chain && CFArrayGetCount(chain) ? CFBridgingRelease(SecCertificateCopyData(
                       (SecCertificateRef)CFArrayGetValueAtIndex(chain, 0))) : nil;
    if (chain) CFRelease(chain);
    if (leaf && [APWebView.accepted containsObject:[APWebView key:leaf of:space.host]]) {
      return answer(NSURLSessionAuthChallengeUseCredential, [NSURLCredential credentialForTrust:space.serverTrust]);
    }
  }
  bool password = [@[ NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest, NSURLAuthenticationMethodNTLM ]
      containsObject:method];
  if (!v || !password || space.isProxy) return answer(NSURLSessionAuthChallengePerformDefaultHandling, nil);
  [v ask:kAuth args:@[ space.host ?: @"", space.realm ?: @"", c.previousFailureCount == 0 ? @"1" : @"0" ]
      answer:^(int code, NSString* user, NSString* pass) {
        if (code != 1) return answer(NSURLSessionAuthChallengePerformDefaultHandling, nil);  // the server's own page
        answer(NSURLSessionAuthChallengeUseCredential,
               [NSURLCredential credentialWithUser:user ?: @"" password:pass ?: @"" persistence:NSURLCredentialPersistenceForSession]);
      }];
}

}  // namespace andropkg_web

namespace {

// (The page's view: the one that andropkg_web_at has given.)
extern "C" void andropkg_web_untouch(void* view) {
  dispatch_async(dispatch_get_main_queue(), ^{
    for (APWebView* v in gAll) {
      if ((__bridge void*)v->clip == view) [v untouch];
    }
  });
}

APWebView* Get(jlong h) { return (__bridge APWebView*)reinterpret_cast<void*>(h); }
void Later(dispatch_block_t b) { dispatch_async(dispatch_get_main_queue(), b); }

// nativeCreate(serves http, https and file itself, media needs a tap)
jlong wk_create(JNIEnv* env, jobject thiz, jboolean own, jboolean gesture) {
  APWebView* v = [APWebView new];
  v->peer = env->NewGlobalRef(thiz);
  OnMain(^{
    WKWebViewConfiguration* c = [WKWebViewConfiguration new];
    c.websiteDataStore = DataStore();
    c.mediaTypesRequiringUserActionForPlayback = gesture ? WKAudiovisualMediaTypeAll : WKAudiovisualMediaTypeNone;
#if TARGET_OS_IPHONE
    c.allowsInlineMediaPlayback = YES;
#endif
    id<WKURLSchemeHandler> handler = ContentHandler();
    [c setURLSchemeHandler:handler forURLScheme:@"content"];
    if (own) {
      AllowOwnSchemes();
      for (NSString* s in @[ @"http", @"https", @"file" ]) [c setURLSchemeHandler:handler forURLScheme:s];
      // A page from a file loads nothing else from files otherwise (WebContent.java limits it).
      Set(c, @YES, @"allowUniversalAccessFromFileURLs");
    }
    [v make:c];
  });
  return reinterpret_cast<jlong>((__bridge_retained void*)v);
}

// A window that a page has opened is this WebView's now.
void wk_adopt(JNIEnv* env, jobject thiz, jlong h) {
  APWebView* v = Get(h);
  jobject peer = env->NewGlobalRef(thiz);
  OnMain(^{
    v->peer = peer;
    NSArray<dispatch_block_t>* early = v->early;
    v->early = nil;
    for (dispatch_block_t event in early) event();
  });
}

void wk_destroy(JNIEnv* env, jclass, jlong h) {
  APWebView* v = (__bridge_transfer APWebView*)reinterpret_cast<void*>(h);
  __block jobject peer = nullptr;
  OnMain(^{
    [v unmake];
    peer = v->peer;
    v->peer = nullptr;
  });
  if (peer) env->DeleteGlobalRef(peer);
}

// Where the page is (Placement.java): `at` is {the view's rectangle, its visible part, the display's
// width} in display pixels, `covers` rectangles of views over it.
void wk_place(JNIEnv* env, jclass, jlong h, jint place, jintArray jat, jfloat alpha, jlong window, jintArray jcovers) {
  APWebView* v = Get(h);
  jint at[9];
  env->GetIntArrayRegion(jat, 0, 9, at);
  CGRect full = CGRectMake(at[0], at[1], at[2] - at[0], at[3] - at[1]), seen = CGRectMake(at[4], at[5], at[6] - at[4], at[7] - at[5]);
  CGFloat display = at[8];
  if (place == kBelow) {  // at once: the window is drawn with the hole next
    std::vector<andropkg_graphics::WebRect> covers(env->GetArrayLength(jcovers) / 4);
    static_assert(sizeof covers[0] == 4 * sizeof(jint));
    env->GetIntArrayRegion(jcovers, 0, static_cast<jsize>(covers.size() * 4), reinterpret_cast<jint*>(covers.data()));
    @synchronized(v) {
      v->window = window;
      v->seen = {at[4], at[5], at[6], at[7]};
      v->covers = std::move(covers);
    }
    [v tellWindow];
  }
  Later(^{
    APView* root = v->clip.superview;
    if (v->gone || !root || display <= 0) return;
    if (place != kHidden) {
      CGFloat s = v->scale = root.bounds.size.width / display;
      CGAffineTransform t = CGAffineTransformMakeScale(s, s);
      CGRect clip = place == kBelow ? full : seen;  // (below, the picture shows as much as there is to see)
      v->clip.frame = CGRectApplyAffineTransform(clip, t);
      v->web.frame = CGRectApplyAffineTransform(CGRectOffset(full, -clip.origin.x, -clip.origin.y), t);
#if TARGET_OS_IPHONE
      v->clip.alpha = alpha;
#endif
    }
    if (place != v->place || v->clip.hidden) [v goTo:place];
  });
}

// Whether the page itself sees the touch that its WebView is getting now.
jboolean wk_touched(JNIEnv*, jclass, jlong h) { return andropkg_graphics::WebTouched((__bridge void*)Get(h)->clip); }

void wk_untouch(JNIEnv*, jclass, jlong h) {
  APWebView* v = Get(h);
  Later(^{ [v untouch]; });
}

// What the page looks like now: w x h pixels (Color ints), or null.
jintArray wk_picture(JNIEnv* env, jclass, jlong h, jint w, jint hgt) {
  if (NSThread.isMainThread || w <= 0 || hgt <= 0) return nullptr;
  APWebView* v = Get(h);
  __block CGImageRef image = nullptr;
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  Later(^{
    if (v->gone) return (void)dispatch_semaphore_signal(done);
    [v->web takeSnapshotWithConfiguration:nil completionHandler:^(APImage* i, NSError*) {
#if TARGET_OS_IPHONE
      image = CGImageRetain(i.CGImage);
#else
      image = CGImageRetain([i CGImageForProposedRect:nullptr context:nil hints:nil]);
#endif
      dispatch_semaphore_signal(done);
    }];
  });
  if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC)) || !image) return nullptr;
  std::vector<jint> pixels(static_cast<size_t>(w) * hgt);
  CGColorSpaceRef srgb = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
  CGContextRef context = CGBitmapContextCreate(pixels.data(), w, hgt, 8, static_cast<size_t>(w) * 4, srgb,
                                               static_cast<uint32_t>(kCGImageAlphaPremultipliedFirst) | kCGBitmapByteOrder32Little);
  CGContextDrawImage(context, CGRectMake(0, 0, w, hgt), image);
  CGContextRelease(context);
  CGColorSpaceRelease(srgb);
  CGImageRelease(image);
  jintArray a = env->NewIntArray(static_cast<jsize>(pixels.size()));
  if (a) env->SetIntArrayRegion(a, 0, static_cast<jsize>(pixels.size()), pixels.data());
  return a;
}

// The page as a PDF for paper of `size` points with these margins (left, top, right, bottom).
#if TARGET_OS_IPHONE
void MakePdf(APWebView* v, CGSize size, CGRect inside, void (^done)(NSData*)) {
  AndropkgPaper* paper = [AndropkgPaper new];
  paper->whole = {CGPointZero, size};
  paper->inside = inside;
  [paper addPrintFormatter:v->web.viewPrintFormatter startingAtPageAtIndex:0];
  NSMutableData* pdf = [NSMutableData data];
  UIGraphicsBeginPDFContextToData(pdf, paper->whole, nil);
  NSInteger n = paper.numberOfPages;
  [paper prepareForDrawingPages:NSMakeRange(0, static_cast<NSUInteger>(n))];
  for (NSInteger i = 0; i < n; i++) {
    UIGraphicsBeginPDFPage();
    [paper drawPageAtIndex:i inRect:UIGraphicsGetPDFContextBounds()];
  }
  UIGraphicsEndPDFContext();
  done(n > 0 ? pdf : nil);
}
#else
// (WebKit's one long page, cut.)
void MakePdf(APWebView* v, CGSize size, CGRect inside, void (^done)(NSData*)) {
  [v->web createPDFWithConfiguration:[WKPDFConfiguration new] completionHandler:^(NSData* all, NSError*) {
    CGDataProviderRef from = all ? CGDataProviderCreateWithCFData((__bridge CFDataRef)all) : nullptr;
    CGPDFDocumentRef document = from ? CGPDFDocumentCreateWithProvider(from) : nullptr;
    CGPDFPageRef page = document ? CGPDFDocumentGetPage(document, 1) : nullptr;
    NSMutableData* pdf = [NSMutableData data];
    if (page) {
      CGSize is = CGPDFPageGetBoxRect(page, kCGPDFMediaBox).size;
      CGFloat scale = inside.size.width / is.width, high = is.height * scale;
      CGDataConsumerRef to = CGDataConsumerCreateWithCFData((__bridge CFMutableDataRef)pdf);
      CGRect paper = {CGPointZero, size};
      CGContextRef c = CGPDFContextCreate(to, &paper, nullptr);
      for (CGFloat y = 0; y < high; y += inside.size.height) {
        CGPDFContextBeginPage(c, nullptr);
        CGFloat bottom = size.height - CGRectGetMaxY(inside);
        CGContextClipToRect(c, CGRectMake(inside.origin.x, bottom, inside.size.width, inside.size.height));
        CGContextTranslateCTM(c, inside.origin.x, bottom + inside.size.height - high + y);
        CGContextScaleCTM(c, scale, scale);
        CGContextDrawPDFPage(c, page);
        CGPDFContextEndPage(c);
      }
      CGPDFContextClose(c);
      CGContextRelease(c);
      CGDataConsumerRelease(to);
    }
    CGPDFDocumentRelease(document);
    CGDataProviderRelease(from);
    done(page ? pdf : nil);
  }];
}
#endif

// nativePdf(width, height, left, top, right, bottom): waits for WebKit, so not on the UI thread; null if it cannot.
jbyteArray wk_pdf(JNIEnv* env, jclass, jlong h, jfloat w, jfloat hgt, jfloat left, jfloat top, jfloat right, jfloat bottom) {
  if (NSThread.isMainThread) return nullptr;
  APWebView* v = Get(h);
  CGRect inside = CGRectMake(left, top, w - left - right, hgt - top - bottom);
  if (inside.size.width < 1 || inside.size.height < 1) return nullptr;
  __block NSData* pdf = nil;
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  Later(^{
    if (v->gone) return (void)dispatch_semaphore_signal(done);
    MakePdf(v, CGSizeMake(w, hgt), inside, ^(NSData* made) {
      pdf = made;
      dispatch_semaphore_signal(done);
    });
  });
  dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 60 * NSEC_PER_SEC));
  if (!pdf) return nullptr;
  jbyteArray a = env->NewByteArray(static_cast<jsize>(pdf.length));
  if (a) env->SetByteArrayRegion(a, 0, static_cast<jsize>(pdf.length), static_cast<const jbyte*>(pdf.bytes));
  return a;
}

// nativeLoad(url, method, headers, body, cache mode)
void wk_load(JNIEnv* env, jclass, jlong h, jstring jurl, jstring jmethod, jobjectArray jheaders, jbyteArray jbody, jint cache) {
  APWebView* v = Get(h);
  NSURL* url = [NSURL URLWithString:NS(env, jurl) ?: @""];
  if (!url) return;
  NSMutableURLRequest* r = [NSMutableURLRequest requestWithURL:url];
  r.HTTPMethod = NS(env, jmethod);
  r.HTTPBody = Data(env, jbody);
  // WebSettings.LOAD_CACHE_ELSE_NETWORK, LOAD_NO_CACHE, LOAD_CACHE_ONLY
  if (cache == 1) r.cachePolicy = NSURLRequestReturnCacheDataElseLoad;
  if (cache == 2) r.cachePolicy = NSURLRequestReloadIgnoringLocalCacheData;
  if (cache == 3) r.cachePolicy = NSURLRequestReturnCacheDataDontLoad;
  NSDictionary<NSString*, NSString*>* headers = Headers(env, jheaders);
  for (NSString* k in headers) [r setValue:headers[k] forHTTPHeaderField:k];
  Later(^{
    [v load:^{
      if (url.isFileURL) return [v loadFile:r];
      v->after = nil;
      v->next = kByApp;
      [v->web loadRequest:r];
    }];
  });
}

// nativeLoadData(data, mime, encoding, base URL, error page)
void wk_loadData(JNIEnv* env, jclass, jlong h, jbyteArray jdata, jstring jmime, jstring jencoding, jstring jbase, jboolean error) {
  APWebView* v = Get(h);
  NSData* data = Data(env, jdata);
  NSString *mime = NS(env, jmime), *encoding = NS(env, jencoding);
  NSURL* base = [NSURL URLWithString:NS(env, jbase) ?: @"about:blank"] ?: [NSURL URLWithString:@"about:blank"];
  Later(^{
    [v load:^{
      v->after = nil;
      v->next = error ? kErrorPage : kByApp;
      if (error && [v->web respondsToSelector:@selector(_loadAlternateHTMLString:baseURL:forUnreachableURL:)]) {
        // (Asks for no permission.) Reloading it tries the address again.
        v->now = kErrorPage;
        v->next = kByPage;
        [v errorPageComes];
        [(NSObject*)v->web _loadAlternateHTMLString:[[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]
                                            baseURL:nil
                                  forUnreachableURL:base];
        return;
      }
      [v->web loadData:data MIMEType:mime characterEncodingName:encoding baseURL:base];
    }];
  });
}

void wk_evaluate(JNIEnv* env, jclass, jlong h, jstring jscript, jint callback) {
  APWebView* v = Get(h);
  NSString* script = NS(env, jscript) ?: @"";
  Later(^{
    [v->web evaluateJavaScript:script completionHandler:^(id result, NSError* error) {
      if (callback == 0) return;
      NSString* json = @"null";  // as Android: the JSON value of the result
      if (result && [NSJSONSerialization isValidJSONObject:@[ result ]]) {
        NSData* d = [NSJSONSerialization dataWithJSONObject:result options:NSJSONWritingFragmentsAllowed | NSJSONWritingWithoutEscapingSlashes error:nil];
        if (d) json = [[NSString alloc] initWithData:d encoding:NSUTF8StringEncoding];
      }
      [v send:kEvaluated n:callback args:@[ json ]];
    }];
  });
}

void wk_evaluateIn(JNIEnv* env, jclass, jlong h, jstring jframe, jstring jscript) {
  APWebView* v = Get(h);
  NSString *frame = NS(env, jframe), *script = NS(env, jscript);
  Later(^{
    WKFrameInfo* in = frame.length == 0 ? nil : v->frames[frame];
    if (frame.length != 0 && !in) return;  // (it was in the last page)
    [v->web evaluateJavaScript:script inFrame:in inContentWorld:WKContentWorld.pageWorld completionHandler:nil];
  });
}

// Scripts that run before every page's own.
void wk_setScripts(JNIEnv* env, jclass, jlong h, jobjectArray jscripts) {
  APWebView* v = Get(h);
  NSMutableArray<NSString*>* scripts = [NSMutableArray array];
  for (jsize i = 0; i < env->GetArrayLength(jscripts); i++) {
    auto s = static_cast<jstring>(env->GetObjectArrayElement(jscripts, i));
    [scripts addObject:NS(env, s) ?: @""];
    env->DeleteLocalRef(s);
  }
  Later(^{
    WKUserContentController* c = v->web.configuration.userContentController;
    [c removeAllUserScripts];
    for (NSString* s in scripts) {
      [c addUserScript:[[WKUserScript alloc] initWithSource:s injectionTime:WKUserScriptInjectionTimeAtDocumentStart forMainFrameOnly:NO]];
    }
  });
}

// WkWebView.command's numbers.
void wk_command(JNIEnv*, jclass, jlong h, jint command, jint n) {
  APWebView* v = Get(h);
  Later(^{
    WKWebView* w = v->web;
    switch (command) {
      case 0: {
        dispatch_block_t go = ^{
          if (WKBackForwardListItem* item = [w.backForwardList itemAtIndex:n]) [w goToBackForwardListItem:item];
        };
        [v load:go];
        break;
      }
      case 1: {
        dispatch_block_t again = ^{ [w reload]; };
        [v load:again];
        break;
      }
      case 2: [w stopLoading]; break;
#if TARGET_OS_IPHONE
      case 3: [w becomeFirstResponder]; break;
#endif
      case 4:
        if ([w.backForwardList respondsToSelector:@selector(_removeAllItems)]) [(NSObject*)w.backForwardList _removeAllItems];
        break;
      case 5: [w setAllMediaPlaybackSuspended:n != 0 completionHandler:nil]; break;
      default: break;
    }
  });
}

// How many pages back << 32 | how many forward.
jlong wk_steps(JNIEnv*, jclass, jlong h) {
  APWebView* v = Get(h);
  __block jlong r = 0;
  OnMain(^{
    WKBackForwardList* l = v->web.backForwardList;
    r = static_cast<jlong>(l.backList.count) << 32 | static_cast<jlong>(l.forwardList.count);
  });
  return r;
}

// {address, title, first address} of each page of the history.
jobjectArray wk_history(JNIEnv* env, jclass, jlong h) {
  APWebView* v = Get(h);
  NSMutableArray* all = [NSMutableArray array];
  OnMain(^{
    WKBackForwardList* l = v->web.backForwardList;
    NSMutableArray<WKBackForwardListItem*>* items = [l.backList mutableCopy];
    if (l.currentItem) [items addObject:l.currentItem];
    [items addObjectsFromArray:l.forwardList];
    for (WKBackForwardListItem* i in items) {
      [all addObjectsFromArray:@[ i.URL.absoluteString ?: @"", i.title ?: @"", i.initialURL.absoluteString ?: @"" ]];
    }
  });
  return Strings(env, all);
}

// The view's state, or (given one) back to it.
jbyteArray wk_state(JNIEnv* env, jclass, jlong h, jbyteArray jstate) {
  APWebView* v = Get(h);
  NSData* state = Data(env, jstate);
  __block NSData* now = nil;
  OnMain(^{
    if (state) {
      v->next = kByApp;
      v->web.interactionState = state;
      return;
    }
    id s = v->web.interactionState;
    if ([s isKindOfClass:NSData.class] && v->web.backForwardList.currentItem) now = s;
  });
  return Bytes(env, now);
}

// nativeSettings(flags, smallest font, text zoom %, user agent)
void wk_settings(JNIEnv* env, jclass, jlong h, jint flags, jint font, jint textZoom, jstring jagent) {
  APWebView* v = Get(h);
  NSString* agent = NS(env, jagent);
  Later(^{
    v->settings = flags;
    WKWebView* w = v->web;
    w.customUserAgent = agent;
    WKPreferences* p = w.configuration.preferences;
    p.minimumFontSize = font;
    p.javaScriptCanOpenWindowsAutomatically = (flags & kWindowsWithoutGesture) != 0;
    p.elementFullscreenEnabled = (flags & kFullscreen) != 0;
    Set(p, @((flags & kImages) != 0), @"loadsImagesAutomatically");
    Set(p, @((flags & kFileFromFile) != 0), @"allowFileAccessFromFileURLs");
#if TARGET_OS_IPHONE
    w.overrideUserInterfaceStyle = flags & kDark ? UIUserInterfaceStyleDark : UIUserInterfaceStyleLight;
    w.scrollView.bouncesZoom = (flags & kPinch) != 0;
#else
    w.appearance = [NSAppearance appearanceNamed:flags & kDark ? NSAppearanceNameDarkAqua : NSAppearanceNameAqua];
    w.allowsMagnification = (flags & kPinch) != 0;
    SEL zoom = NSSelectorFromString(@"_setTextZoomFactor:");  // (iOS: PageScripts.java)
    if ([w respondsToSelector:zoom]) reinterpret_cast<void (*)(id, SEL, double)>(objc_msgSend)(w, zoom, textZoom / 100.0);
#endif
  });
}

void wk_setBackground(JNIEnv*, jclass, jlong h, jint argb) {
#if TARGET_OS_IPHONE
  APWebView* v = Get(h);
  Later(^{
    UIColor* c = [UIColor colorWithRed:((argb >> 16) & 0xff) / 255.0 green:((argb >> 8) & 0xff) / 255.0
                                  blue:(argb & 0xff) / 255.0 alpha:((uint32_t)argb >> 24) / 255.0];
    v->web.backgroundColor = c;
    v->web.scrollView.backgroundColor = c;
  });
#endif
}

void wk_scrollTo(JNIEnv*, jclass, jlong h, jint x, jint y) {  // (display pixels)
  APWebView* v = Get(h);
  Later(^{
    double s = v->scale;
#if TARGET_OS_IPHONE
    UIScrollView* view = v->web.scrollView;
    CGFloat right = MAX(0, view.contentSize.width - view.bounds.size.width);
    CGFloat bottom = MAX(0, view.contentSize.height - view.bounds.size.height);
    view.contentOffset = CGPointMake(MIN(x * s, right), MIN(y * s, bottom));
#else
    [v->web evaluateJavaScript:[NSString stringWithFormat:@"window.scrollTo(%f,%f)", x * s, y * s] completionHandler:nil];
#endif
  });
}

// Zooms in or out by `factor`; the zoom then.
jfloat wk_zoom(JNIEnv*, jclass, jlong h, jfloat factor) {
  APWebView* v = Get(h);
  __block jfloat zoom = 1;
  OnMain(^{
#if TARGET_OS_IPHONE
    UIScrollView* view = v->web.scrollView;
    if (factor != 1) {
      [view setZoomScale:MIN(MAX(view.zoomScale * factor, view.minimumZoomScale), view.maximumZoomScale) animated:NO];
    }
    zoom = static_cast<jfloat>(view.zoomScale);
#else
    if (factor != 1) v->web.magnification *= factor;
    zoom = static_cast<jfloat>(v->web.magnification);
#endif
  });
  return zoom;
}

void wk_find(JNIEnv* env, jclass, jlong h, jstring jtext, jboolean forward) {
  APWebView* v = Get(h);
  NSString* text = NS(env, jtext) ?: @"";
  Later(^{
    WKFindConfiguration* c = [WKFindConfiguration new];
    c.backwards = !forward;
    c.wraps = YES;
    [v->web findString:text withConfiguration:c completionHandler:^(WKFindResult* r) {
      [v send:kFound n:r.matchFound args:@[]];
    }];
  });
}

void wk_answer(JNIEnv* env, jclass, jlong h, jlong id, jint code, jstring ja, jstring jb) {
  APWebView* v = Get(h);
  NSString *a = NS(env, ja), *b = NS(env, jb);
  Later(^{
    APAnswer answer = v->questions[@(id)];
    if (!answer) return;  // (answered when the view went)
    [v->questions removeObjectForKey:@(id)];
    answer(code, a, b);
  });
}

}  // namespace

extern "C" void andropkg_register_webview(JNIEnv* env, jclass cls) {
  if (gVm != nullptr || cls == nullptr) return;
  JavaVM* vm = nullptr;
  env->GetJavaVM(&vm);
#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
  const JNINativeMethod kMethods[] = {
      M("nativeCreate", "(ZZ)J", wk_create),
      M("nativeAdopt", "(J)V", wk_adopt),
      M("nativeDestroy", "(J)V", wk_destroy),
      M("nativePlace", "(JI[IFJ[I)V", wk_place),
      M("nativeTouched", "(J)Z", wk_touched),
      M("nativeUntouch", "(J)V", wk_untouch),
      M("nativePicture", "(JII)[I", wk_picture),
      M("nativePdf", "(JFFFFFF)[B", wk_pdf),
      M("nativeLoad", "(JLjava/lang/String;Ljava/lang/String;[Ljava/lang/String;[BI)V", wk_load),
      M("nativeLoadData", "(J[BLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Z)V", wk_loadData),
      M("nativeEvaluate", "(JLjava/lang/String;I)V", wk_evaluate),
      M("nativeEvaluateIn", "(JLjava/lang/String;Ljava/lang/String;)V", wk_evaluateIn),
      M("nativeSetScripts", "(J[Ljava/lang/String;)V", wk_setScripts),
      M("nativeCommand", "(JII)V", wk_command),
      M("nativeSteps", "(J)J", wk_steps),
      M("nativeHistory", "(J)[Ljava/lang/String;", wk_history),
      M("nativeState", "(J[B)[B", wk_state),
      M("nativeSettings", "(JIIILjava/lang/String;)V", wk_settings),
      M("nativeSetBackground", "(JI)V", wk_setBackground),
      M("nativeScrollTo", "(JII)V", wk_scrollTo),
      M("nativeZoom", "(JF)F", wk_zoom),
      M("nativeFind", "(JLjava/lang/String;Z)V", wk_find),
      M("nativeAnswer", "(JJILjava/lang/String;Ljava/lang/String;)V", wk_answer),
  };
#undef M
  gOnEvent = env->GetMethodID(cls, "onEvent", "(IJ[Ljava/lang/String;)V");
  if (gOnEvent == nullptr || env->RegisterNatives(cls, kMethods, sizeof kMethods / sizeof *kMethods) != JNI_OK ||
      !RegisterContent(env, cls)) {
    Check(env);
    return;
  }
  gVm = vm;
}
