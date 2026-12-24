// andropkg — what the pages of a WebView load through the app: files in its APK
// (file:///android_asset/), content: URIs, and what WebViewClient.shouldInterceptRequest answers.
// WebKit asks a WKURLSchemeHandler, Java (WebContent) answers with natives here; requests that the
// app does not answer go to the network from here. Also CookieManager and WebStorage, on WebKit's
// data store.
//
// WebKit keeps http, https and file for itself, unless +handlesURLScheme: says otherwise. Views get
// handlers for them only for pages of the app's own (WkWebView.java decides), as requests to the
// network then lose what only WebKit's own loader does (HTTP/3, streaming, service workers).
#import "webview_internal.h"

#import <CommonCrypto/CommonDigest.h>
#import <objc/runtime.h>

using namespace andropkg_web;

namespace {

jclass gView;           // WkWebView
jmethodID gStoreName;  // static String storeName()
jmethodID gOnRequest;  // void onRequest(long task, String url, String method, String[] headers, String page's url, boolean the page itself)

}  // namespace

// WebKit's own, for a redirect in answer to a task (without it, the page has the first address).
@interface NSObject (AndropkgSchemeTask)
- (void)_didPerformRedirection:(NSURLResponse*)response newRequest:(NSURLRequest*)request;
@end

@interface AndropkgWebTask : NSObject {
 @public
  jlong number;
  WKWebView* web;
  id<WKURLSchemeTask> task;
  NSURLRequest* request;
  NSURLSessionDataTask* net;
  bool page;  // the main document
}
@end
@implementation AndropkgWebTask
@end

static NSMutableDictionary<NSNumber*, AndropkgWebTask*>* g_tasks;  // (on the main thread)
static jlong g_number;

static void Ask(AndropkgWebTask* t) {  // Java, which answers on threads of its own
  ScopedEnv env;
  jobject view = PeerOf(t->web, env.env);
  if (view == nullptr) return;
  env->CallVoidMethod(view, gOnRequest, t->number, J(env.env, t->request.URL.absoluteString), J(env.env, t->request.HTTPMethod),
                      Strings(env.env, Flat(t->request.allHTTPHeaderFields)), J(env.env, t->request.mainDocumentURL.absoluteString),
                      jboolean(t->page));
  Check(env.env);
}

@interface AndropkgContentHandler : NSObject <WKURLSchemeHandler>
@end
@implementation AndropkgContentHandler
- (void)webView:(WKWebView*)web startURLSchemeTask:(id<WKURLSchemeTask>)task {
  if (!g_tasks) g_tasks = [NSMutableDictionary dictionary];
  AndropkgWebTask* t = [AndropkgWebTask new];
  t->number = ++g_number;
  t->task = task;
  t->request = task.request;
  t->web = web;
  t->page = [[task.request valueForHTTPHeaderField:@"Sec-Fetch-Dest"] isEqualToString:@"document"] ||
            [task.request.URL isEqual:task.request.mainDocumentURL];
  g_tasks[@(t->number)] = t;
  Ask(t);
}
- (void)webView:(WKWebView*)web stopURLSchemeTask:(id<WKURLSchemeTask>)task {
  for (NSNumber* n in g_tasks.allKeys) {
    if (g_tasks[n]->task != task) continue;
    [g_tasks[n]->net cancel];
    [g_tasks removeObjectForKey:n];
  }
}
@end

// ---- cookies

namespace {

bool Matches(NSHTTPCookie* c, NSURL* url) {
  NSString* host = url.host.lowercaseString ?: @"";
  NSString* domain = c.domain.lowercaseString;
  bool hostOk = [domain hasPrefix:@"."] ? ([host hasSuffix:domain] || [host isEqualToString:[domain substringFromIndex:1]])
                                         : [host isEqualToString:domain];
  NSString* path = url.path.length ? url.path : @"/";
  bool pathOk = [path hasPrefix:c.path ?: @"/"];
  bool secureOk = !c.isSecure || [url.scheme.lowercaseString isEqualToString:@"https"] || [host isEqualToString:@"localhost"];
  bool fresh = c.expiresDate == nil || c.expiresDate.timeIntervalSinceNow > 0;
  return hostOk && pathOk && secureOk && fresh;
}

bool gThirdParty;  // CookieManager.setAcceptThirdPartyCookies

// (The last two labels of the names: enough here, where "yes" only sends what WebKit has kept.)
NSString* Site(NSURL* url) {
  NSArray<NSString*>* labels = [url.host.lowercaseString componentsSeparatedByString:@"."];
  if (labels.count <= 2 || labels.lastObject.intValue > 0) return url.host.lowercaseString;
  return [[labels subarrayWithRange:NSMakeRange(labels.count - 2, 2)] componentsJoinedByString:@"."];
}

// The Cookie header for `url`, in the page `page` (nil: asked for by itself).
NSString* CookieHeader(NSArray<NSHTTPCookie*>* all, NSURL* url, NSURL* page) {
  bool foreign = page.host && url.host && ![Site(page) isEqualToString:Site(url)];
  if (foreign && !gThirdParty) return nil;
  NSMutableArray<NSHTTPCookie*>* mine = [NSMutableArray array];
  for (NSHTTPCookie* c in all) {
    if (Matches(c, url) && !(foreign && c.sameSitePolicy)) [mine addObject:c];
  }
  // (Longer paths first, as browsers send them.)
  [mine sortWithOptions:NSSortStable usingComparator:^(NSHTTPCookie* a, NSHTTPCookie* b) {
    return a.path.length == b.path.length ? NSOrderedSame : a.path.length > b.path.length ? NSOrderedAscending : NSOrderedDescending;
  }];
  NSMutableArray<NSString*>* parts = [NSMutableArray array];
  for (NSHTTPCookie* c in mine) [parts addObject:[NSString stringWithFormat:@"%@=%@", c.name, c.value]];
  return parts.count ? [parts componentsJoinedByString:@"; "] : nil;
}

void SaveCookies(NSArray<NSHTTPCookie*>* cookies, dispatch_block_t done) {  // (on the main thread)
  if (cookies.count == 0) return done();
  __block NSUInteger left = cookies.count;
  for (NSHTTPCookie* c in cookies) {
    [DataStore().httpCookieStore setCookie:c completionHandler:^{
      if (--left == 0) done();
    }];
  }
}
NSArray<NSHTTPCookie*>* CookiesOf(NSURLResponse* r) {
  if (![r isKindOfClass:NSHTTPURLResponse.class]) return @[];
  return [NSHTTPCookie cookiesWithResponseHeaderFields:((NSHTTPURLResponse*)r).allHeaderFields forURL:r.URL];
}

}  // namespace

// ---- the network, for requests that the app does not answer itself

@interface AndropkgWebNetwork : NSObject <NSURLSessionDataDelegate>
@end
@implementation AndropkgWebNetwork
static NSURLSession* Session() {
  static NSURLSession* session;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    NSURLSessionConfiguration* c = NSURLSessionConfiguration.defaultSessionConfiguration;
    c.HTTPCookieStorage = nil;  // WebKit's are used
    c.HTTPShouldSetCookies = NO;
    session = [NSURLSession sessionWithConfiguration:c delegate:[AndropkgWebNetwork new] delegateQueue:NSOperationQueue.mainQueue];
  });
  return session;
}
static AndropkgWebTask* TaskOf(NSURLSessionTask* net) {
  for (AndropkgWebTask* t in g_tasks.allValues) if (t->net == net) return t;
  return nil;
}
- (void)URLSession:(NSURLSession*)s task:(NSURLSessionTask*)net willPerformHTTPRedirection:(NSHTTPURLResponse*)response
        newRequest:(NSURLRequest*)request completionHandler:(void (^)(NSURLRequest*))go {
  AndropkgWebTask* t = TaskOf(net);
  if (!t) return go(nil);
  SaveCookies(CookiesOf(response), ^{
    if (g_tasks[@(t->number)] != t) return go(nil);
    if (t->page && [t->task respondsToSelector:@selector(_didPerformRedirection:newRequest:)]) {
      // The page has another address now, which may be one that the app answers.
      t->net = nil;
      go(nil);
      NSMutableURLRequest* next = [request mutableCopy];
      [next setValue:nil forHTTPHeaderField:@"Cookie"];
      t->request = next;
      [(NSObject*)t->task _didPerformRedirection:response newRequest:next];
      if (g_tasks[@(t->number)] == t) Ask(t);  // (the app may have taken the navigation over)
      return;
    }
    [DataStore().httpCookieStore getAllCookies:^(NSArray<NSHTTPCookie*>* all) {
      NSMutableURLRequest* next = [request mutableCopy];
      [next setValue:CookieHeader(all, next.URL, t->request.mainDocumentURL) forHTTPHeaderField:@"Cookie"];
      go(next);
    }];
  });
}
- (void)URLSession:(NSURLSession*)s dataTask:(NSURLSessionDataTask*)net didReceiveResponse:(NSURLResponse*)response
    completionHandler:(void (^)(NSURLSessionResponseDisposition))go {
  AndropkgWebTask* t = TaskOf(net);
  if (!t) return go(NSURLSessionResponseCancel);
  SaveCookies(CookiesOf(response), ^{
    if (g_tasks[@(t->number)] != t) return go(NSURLSessionResponseCancel);
    NSURLResponse* r = response;
    if ([response isKindOfClass:NSHTTPURLResponse.class]) {
      auto* http = (NSHTTPURLResponse*)response;
      if (http.statusCode >= 400 && !t->page) {  // (the page's own is told of when WebKit has it)
        NSArray* args = @[ response.URL.absoluteString, @"0", response.MIMEType ?: @"", response.textEncodingName ?: NSNull.null ];
        Send(t->web, kHttpError, http.statusCode, [args arrayByAddingObjectsFromArray:Flat(http.allHeaderFields)]);
      }
      NSMutableDictionary<NSString*, NSString*>* headers = [http.allHeaderFields mutableCopy];
      for (NSString* name in http.allHeaderFields) {  // the data comes unpacked
        if ([@[ @"content-encoding", @"content-length" ] containsObject:name.lowercaseString] &&
            http.allHeaderFields[@"Content-Encoding"]) {
          headers[name] = nil;
        }
      }
      r = [[NSHTTPURLResponse alloc] initWithURL:t->request.URL statusCode:http.statusCode HTTPVersion:@"HTTP/1.1" headerFields:headers];
    }
    [t->task didReceiveResponse:r];
    go(NSURLSessionResponseAllow);
  });
}
- (void)URLSession:(NSURLSession*)s task:(NSURLSessionTask*)net didReceiveChallenge:(NSURLAuthenticationChallenge*)c
    completionHandler:(void (^)(NSURLSessionAuthChallengeDisposition, NSURLCredential*))answer {
  Challenge(TaskOf(net) ? TaskOf(net)->web : nil, c, answer);
}
- (void)URLSession:(NSURLSession*)s dataTask:(NSURLSessionDataTask*)net didReceiveData:(NSData*)data {
  if (AndropkgWebTask* t = TaskOf(net)) [t->task didReceiveData:data];
}
- (void)URLSession:(NSURLSession*)s task:(NSURLSessionTask*)net didCompleteWithError:(NSError*)error {
  AndropkgWebTask* t = TaskOf(net);
  if (!t) return;
  [g_tasks removeObjectForKey:@(t->number)];
  if (!error) return [t->task didFinish];
  if (!t->page) Send(t->web, kError, error.code, @[ t->request.URL.absoluteString, error.localizedDescription ?: @"", @"0" ]);
  [t->task didFailWithError:error];
}
@end

// ---- WebContent's natives: answers, from any thread

namespace {

// Runs `f` with the task, on the main thread; false if WebKit no longer wants it.
bool WithTask(jlong number, void (^f)(AndropkgWebTask* t)) {
  __block bool there = false;
  OnMain(^{
    AndropkgWebTask* t = g_tasks[@(number)];
    if (!t) return;
    there = true;
    f(t);
  });
  return there;
}

// nativeRespond(task, status, mime, encoding, length or -1, headers)
jboolean wc_respond(JNIEnv* env, jclass, jlong number, jint status, jstring jmime, jstring jencoding, jlong length,
                    jobjectArray jheaders) {
  NSString *mime = NS(env, jmime) ?: @"application/octet-stream", *encoding = NS(env, jencoding);
  NSMutableDictionary<NSString*, NSString*>* headers = [Headers(env, jheaders) mutableCopy];
  return WithTask(number, ^(AndropkgWebTask* t) {
    NSURL* url = t->request.URL;
    NSURLResponse* r;
    // (WebKit keeps no cookies of a handler's answers.)
    SaveCookies([NSHTTPCookie cookiesWithResponseHeaderFields:headers forURL:url], ^{});
    if ([url.scheme.lowercaseString hasPrefix:@"http"]) {
      bool typed = false;
      for (NSString* name in headers) typed |= [name.lowercaseString isEqualToString:@"content-type"];
      if (!typed) headers[@"Content-Type"] = encoding.length ? [NSString stringWithFormat:@"%@; charset=%@", mime, encoding] : mime;
      if (length >= 0) headers[@"Content-Length"] = @(length).stringValue;
      r = [[NSHTTPURLResponse alloc] initWithURL:url statusCode:status HTTPVersion:@"HTTP/1.1" headerFields:headers];
    } else {  // (WebKit takes no HTTP answer for a file)
      r = [[NSURLResponse alloc] initWithURL:url MIMEType:mime expectedContentLength:length textEncodingName:encoding];
    }
    [t->task didReceiveResponse:r];
  });
}
jboolean wc_data(JNIEnv* env, jclass, jlong number, jbyteArray jdata, jint n) {
  NSMutableData* data = [NSMutableData dataWithLength:n];
  env->GetByteArrayRegion(jdata, 0, n, static_cast<jbyte*>(data.mutableBytes));
  return WithTask(number, ^(AndropkgWebTask* t) { [t->task didReceiveData:data]; });
}
// nativeFinish(task, NSURLError code or 0)
void wc_finish(JNIEnv*, jclass, jlong number, jint error) {
  WithTask(number, ^(AndropkgWebTask* t) {
    [g_tasks removeObjectForKey:@(number)];
    if (error == 0) return [t->task didFinish];
    [t->task didFailWithError:[NSError errorWithDomain:NSURLErrorDomain code:error
                                              userInfo:@{NSURLErrorFailingURLErrorKey : t->request.URL,
                                                         NSURLErrorFailingURLStringErrorKey : t->request.URL.absoluteString}]];
  });
}
void wc_network(JNIEnv*, jclass, jlong number) {
  WithTask(number, ^(AndropkgWebTask* t) {
    [DataStore().httpCookieStore getAllCookies:^(NSArray<NSHTTPCookie*>* all) {
      if (g_tasks[@(number)] != t) return;
      NSMutableURLRequest* r = [t->request mutableCopy];
      [r setValue:CookieHeader(all, r.URL, t->page ? nil : r.mainDocumentURL) forHTTPHeaderField:@"Cookie"];
      t->net = [Session() dataTaskWithRequest:r];
      [t->net resume];
    }];
  });
}

// ---- CookieManager

// Waits for WebKit's store, which answers on the main thread (not if that is where the caller is).
void Wait(void (^start)(dispatch_block_t done)) {
  dispatch_semaphore_t s = dispatch_semaphore_create(0);
  dispatch_async(dispatch_get_main_queue(), ^{ start(^{ dispatch_semaphore_signal(s); }); });
  if (!NSThread.isMainThread) dispatch_semaphore_wait(s, dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC));
}

jboolean ck_set(JNIEnv* env, jclass, jstring jurl, jstring jvalue) {
  NSString *u = NS(env, jurl) ?: @"", *value = NS(env, jvalue);
  if (![u containsString:@"://"]) u = [@"http://" stringByAppendingString:u];  // (a bare domain: apps do that)
  NSURL* url = [NSURL URLWithString:u];
  if (!url || !value) return JNI_FALSE;
  NSArray<NSHTTPCookie*>* cookies = [NSHTTPCookie cookiesWithResponseHeaderFields:@{@"Set-Cookie" : value} forURL:url];
  Wait(^(dispatch_block_t done) { SaveCookies(cookies, done); });
  return cookies.count > 0;
}

jstring ck_get(JNIEnv* env, jclass, jstring jurl) {
  NSString* u = NS(env, jurl) ?: @"";
  if (![u containsString:@"://"]) u = [@"http://" stringByAppendingString:u];
  NSURL* url = [NSURL URLWithString:u];
  if (!url || NSThread.isMainThread) return nullptr;
  __block NSString* header = nil;
  Wait(^(dispatch_block_t done) {
    [DataStore().httpCookieStore getAllCookies:^(NSArray<NSHTTPCookie*>* all) {
      header = CookieHeader(all, url, nil);
      done();
    }];
  });
  return J(env, header);
}

jboolean ck_any(JNIEnv*, jclass) {
  __block jboolean any = JNI_FALSE;
  Wait(^(dispatch_block_t done) {
    [DataStore().httpCookieStore getAllCookies:^(NSArray<NSHTTPCookie*>* all) {
      any = all.count > 0;
      done();
    }];
  });
  return any;
}

// nativeRemoveCookies(session only): whether there were any.
jboolean ck_remove(JNIEnv*, jclass, jboolean session) {
  __block jboolean any = JNI_FALSE;
  Wait(^(dispatch_block_t done) {
    WKHTTPCookieStore* store = DataStore().httpCookieStore;
    [store getAllCookies:^(NSArray<NSHTTPCookie*>* all) {
      NSMutableArray<NSHTTPCookie*>* gone = [NSMutableArray array];
      for (NSHTTPCookie* c in all) if (!session || c.sessionOnly) [gone addObject:c];
      any = gone.count > 0;
      if (!any) return done();
      __block NSUInteger left = gone.count;
      for (NSHTTPCookie* c in gone) {
        [store deleteCookie:c completionHandler:^{
          if (--left == 0) done();
        }];
      }
    }];
  });
  return any;
}

// Cookies at all, and other sites' in a page.
void ck_policy(JNIEnv*, jclass, jboolean accept, jboolean others) {
  dispatch_async(dispatch_get_main_queue(), ^{
    gThirdParty = others;
    [DataStore().httpCookieStore setCookiePolicy:accept ? WKCookiePolicyAllow : WKCookiePolicyDisallow completionHandler:nil];
  });
}

// nativeClear(1: caches, 2: what pages have stored)
void st_clear(JNIEnv*, jclass, jint what) {
  NSMutableSet<NSString*>* types = [NSMutableSet set];
  if (what & 1) {
    [types addObjectsFromArray:@[ WKWebsiteDataTypeDiskCache, WKWebsiteDataTypeMemoryCache, WKWebsiteDataTypeFetchCache ]];
  }
  if (what & 2) {
    [types addObjectsFromArray:@[ WKWebsiteDataTypeLocalStorage, WKWebsiteDataTypeSessionStorage, WKWebsiteDataTypeIndexedDBDatabases,
                                  WKWebsiteDataTypeServiceWorkerRegistrations ]];
  }
  Wait(^(dispatch_block_t done) { [DataStore() removeDataOfTypes:types modifiedSince:NSDate.distantPast completionHandler:done]; });
}

BOOL (*gHandles)(id, SEL, NSString*);
BOOL Handles(id c, SEL s, NSString* scheme) {
  return ![@[ @"http", @"https", @"file" ] containsObject:scheme.lowercaseString] && gHandles(c, s, scheme);
}

}  // namespace

namespace andropkg_web {

WKWebsiteDataStore* DataStore() {
  static WKWebsiteDataStore* store;
  if (store) return store;
#if TARGET_OS_IPHONE
  store = WKWebsiteDataStore.defaultDataStore;
  if (!NSBundle.mainBundle.infoDictionary[@"AndroPkgAPK"] && gStoreName) {
    // Not one converted app, but many in one: each has its own cookies and storage.
    ScopedEnv env;
    NSString* name = NS(env.env, static_cast<jstring>(env->CallStaticObjectMethod(gView, gStoreName)));
    Check(env.env);
    unsigned char hash[CC_SHA256_DIGEST_LENGTH];
    NSData* bytes = [name dataUsingEncoding:NSUTF8StringEncoding];
    if (bytes.length) {
      CC_SHA256(bytes.bytes, static_cast<CC_LONG>(bytes.length), hash);
      store = [WKWebsiteDataStore dataStoreForIdentifier:[[NSUUID alloc] initWithUUIDBytes:hash]];
    }
  }
#else  // (the Mac runs tests only)
  store = WKWebsiteDataStore.nonPersistentDataStore;
#endif
  return store;
}

id<WKURLSchemeHandler> ContentHandler() {
  static AndropkgContentHandler* handler = [AndropkgContentHandler new];
  return handler;
}

void AllowOwnSchemes() {
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    Method m = class_getClassMethod(WKWebView.class, @selector(handlesURLScheme:));
    gHandles = reinterpret_cast<BOOL (*)(id, SEL, NSString*)>(method_getImplementation(m));
    method_setImplementation(m, reinterpret_cast<IMP>(Handles));
  });
}

bool RegisterContent(JNIEnv* env, jclass view) {
  gOnRequest = env->GetMethodID(view, "onRequest", "(JLjava/lang/String;Ljava/lang/String;[Ljava/lang/String;Ljava/lang/String;Z)V");
  gStoreName = env->GetStaticMethodID(view, "storeName", "()Ljava/lang/String;");
  if (gOnRequest == nullptr || gStoreName == nullptr) return false;
  gView = static_cast<jclass>(env->NewGlobalRef(view));
#define M(name, sig, fn) \
  { const_cast<char*>(name), const_cast<char*>(sig), reinterpret_cast<void*>(fn) }
  const JNINativeMethod kMethods[] = {
      M("nativeRespond", "(JILjava/lang/String;Ljava/lang/String;J[Ljava/lang/String;)Z", wc_respond),
      M("nativeData", "(J[BI)Z", wc_data),
      M("nativeFinish", "(JI)V", wc_finish),
      M("nativeNetwork", "(J)V", wc_network),
      M("nativeSetCookie", "(Ljava/lang/String;Ljava/lang/String;)Z", ck_set),
      M("nativeGetCookie", "(Ljava/lang/String;)Ljava/lang/String;", ck_get),
      M("nativeHasCookies", "()Z", ck_any),
      M("nativeRemoveCookies", "(Z)Z", ck_remove),
      M("nativeCookiePolicy", "(ZZ)V", ck_policy),
      M("nativeClear", "(I)V", st_clear),
  };
#undef M
  return env->RegisterNatives(view, kMethods, sizeof kMethods / sizeof *kMethods) == JNI_OK;
}

}  // namespace andropkg_web
