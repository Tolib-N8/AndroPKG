// andropkg host — see SignInBrowser.h. The user types a password into it: the bar always tells
// which site the page is from, and whether the connection is safe. Its cookies are its own (as a
// browser's on Android: not the WebViews' of the app), and stay for the next sign-in.
//
// (Google shows no sign-in page in browsers inside of apps. That is its decision: the browser says
// what it is.)
#import "SignInBrowser.h"

#include <dlfcn.h>
#import <WebKit/WebKit.h>

@interface AndropkgSignInBrowser () <WKNavigationDelegate, WKUIDelegate>
@end

@implementation AndropkgSignInBrowser {
  NSURL* _start;
  void (^_done)(NSString*);
  NSMutableArray<WKWebView*>* _pages;  // the page, and windows that it has opened
  UIProgressView* _progress;
  UILabel* _site;
}

- (instancetype)initWithURL:(NSURL*)url done:(void (^)(NSString*))done {
  self = [super initWithNibName:nil bundle:nil];
  _start = url;
  _done = [done copy];
  _pages = [NSMutableArray array];
  self.modalInPresentation = YES;  // (what was typed is not lost by a swipe)
  return self;
}

- (void)viewDidLoad {
  [super viewDidLoad];
  self.view.backgroundColor = UIColor.systemBackgroundColor;
  self.navigationItem.leftBarButtonItem = [[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemCancel
                                                                                        target:self action:@selector(close)];
  UIBarButtonItem* reload = [[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemRefresh
                                                                          target:self action:@selector(reload)];
  UIBarButtonItem* back = [[UIBarButtonItem alloc] initWithImage:[UIImage systemImageNamed:@"chevron.backward"]
                                                           style:UIBarButtonItemStylePlain target:self action:@selector(back)];
  back.accessibilityLabel = @"Назад";
  self.navigationItem.rightBarButtonItems = @[ reload, back ];
  _site = [UILabel new];
  _site.font = [UIFont preferredFontForTextStyle:UIFontTextStyleHeadline];
  // The end of a site's name tells whose it is.
  _site.lineBreakMode = NSLineBreakByTruncatingHead;
  self.navigationItem.titleView = _site;
  _progress = [[UIProgressView alloc] initWithProgressViewStyle:UIProgressViewStyleBar];
  _progress.translatesAutoresizingMaskIntoConstraints = NO;
  [self.view addSubview:_progress];
  [NSLayoutConstraint activateConstraints:@[
    [_progress.topAnchor constraintEqualToAnchor:self.view.safeAreaLayoutGuide.topAnchor],
    [_progress.leadingAnchor constraintEqualToAnchor:self.view.leadingAnchor],
    [_progress.trailingAnchor constraintEqualToAnchor:self.view.trailingAnchor],
  ]];
  WKWebViewConfiguration* config = [WKWebViewConfiguration new];
  config.websiteDataStore =
      [WKWebsiteDataStore dataStoreForIdentifier:[[NSUUID alloc] initWithUUIDString:@"5B0E3B1C-6C0F-4B55-9C7E-0A6D3C1F2E77"]];
  [[self open:config] loadRequest:[NSURLRequest requestWithURL:_start]];
}

static NSArray<NSString*>* Watched() { return @[ @"estimatedProgress", @"URL", @"hasOnlySecureContent", @"canGoBack" ]; }

- (WKWebView*)open:(WKWebViewConfiguration*)config {
  WKWebView* page = [[WKWebView alloc] initWithFrame:self.view.bounds configuration:config];
  page.navigationDelegate = self;
  page.UIDelegate = self;
  page.allowsBackForwardNavigationGestures = YES;
  page.translatesAutoresizingMaskIntoConstraints = NO;
  [self.view insertSubview:page belowSubview:_progress];
  [NSLayoutConstraint activateConstraints:@[
    [page.topAnchor constraintEqualToAnchor:self.view.safeAreaLayoutGuide.topAnchor],
    [page.bottomAnchor constraintEqualToAnchor:self.view.bottomAnchor],
    [page.leadingAnchor constraintEqualToAnchor:self.view.leadingAnchor],
    [page.trailingAnchor constraintEqualToAnchor:self.view.trailingAnchor],
  ]];
  for (NSString* what in Watched()) [page addObserver:self forKeyPath:what options:0 context:nullptr];
  [_pages addObject:page];
  [self update];
  return page;
}
- (void)closeLast {
  WKWebView* page = _pages.lastObject;
  for (NSString* what in Watched()) [page removeObserver:self forKeyPath:what];
  page.navigationDelegate = nil;
  page.UIDelegate = nil;
  [page stopLoading];
  [page removeFromSuperview];
  [_pages removeLastObject];
}
- (void)dealloc {
  while (_pages.count) [self closeLast];
}

- (void)observeValueForKeyPath:(NSString*)path ofObject:(id)o change:(NSDictionary*)change context:(void*)context {
  if (o == _pages.lastObject) [self update];
}
- (void)update {
  WKWebView* page = _pages.lastObject;
  NSURL* url = page.URL ?: _start;
  BOOL safe = [url.scheme.lowercaseString isEqualToString:@"https"] && (page.hasOnlySecureContent || page.loading);
  NSTextAttachment* lock = [NSTextAttachment new];
  lock.image = [[UIImage systemImageNamed:safe ? @"lock.fill" : @"exclamationmark.triangle.fill"
                        withConfiguration:[UIImageSymbolConfiguration configurationWithTextStyle:UIFontTextStyleCaption1]]
      imageWithTintColor:safe ? UIColor.secondaryLabelColor : UIColor.systemRedColor];
  NSMutableAttributedString* text = [[NSAttributedString attributedStringWithAttachment:lock] mutableCopy];
  [text appendAttributedString:[[NSAttributedString alloc] initWithString:[@" " stringByAppendingString:url.host ?: @""]]];
  _site.attributedText = text;
  _site.accessibilityLabel = [NSString stringWithFormat:@"%@, %@", url.host ?: @"", safe ? @"защищённое соединение" : @"не защищено"];
  [_site sizeToFit];
  _progress.hidden = !page.loading;
  _progress.progress = float(page.estimatedProgress);
  self.navigationItem.rightBarButtonItems.lastObject.enabled = page.canGoBack || _pages.count > 1;
}

// ---- the end

- (void)finish:(NSString*)link {
  if (!_done) return;
  void (^done)(NSString*) = _done;
  _done = nil;
  done(link);  // (first: whoever waits for it may go with this screen)
  [self.presentingViewController dismissViewControllerAnimated:YES completion:nil];
}
- (void)close { [self finish:nil]; }
- (void)reload {
  WKWebView* page = _pages.lastObject;
  if (page.URL) [page reload];
  else [page loadRequest:[NSURLRequest requestWithURL:_start]];
}
- (void)back {
  if (_pages.lastObject.canGoBack) [_pages.lastObject goBack];
  else if (_pages.count > 1) [self closeLast], [self update];
}

// ---- where pages go

- (void)webView:(WKWebView*)page decidePolicyForNavigationAction:(WKNavigationAction*)action
                                                 decisionHandler:(void (^)(WKNavigationActionPolicy))decide {
  NSURL* url = action.request.URL;
  NSString* scheme = url.scheme.lowercaseString ?: @"";
  BOOL web = [scheme isEqualToString:@"https"] || [scheme isEqualToString:@"http"];
  BOOL inFrame = action.targetFrame && !action.targetFrame.mainFrame;
  if ((inFrame && web) || [@[ @"about", @"blob", @"data", @"javascript" ] containsObject:scheme]) {
    decide(WKNavigationActionPolicyAllow);
    return;
  }
  // The runtime knows the app's links; it is asked off the main thread, for which it may wait itself.
  NSString* link = url.absoluteString;
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    auto ask = reinterpret_cast<char* (*)(const char*)>(dlsym(RTLD_DEFAULT, "andropkg_sign_in_goes_to"));
    char* answer = ask ? ask(link.UTF8String) : nullptr;
    NSString* to = answer ? @(answer) : nil;
    free(answer);
    dispatch_async(dispatch_get_main_queue(), ^{
      decide(to ? WKNavigationActionPolicyCancel : WKNavigationActionPolicyAllow);
      if (!to) return;
      if ([to isEqualToString:@"app"]) {
        NSLog(@"andropkg: the sign-in returns to the app");
        [self finish:link];
      } else if (![to isEqualToString:@"none"]) {
        if (NSURL* other = [NSURL URLWithString:to]) [page loadRequest:[NSURLRequest requestWithURL:other]];
      } else if (action.navigationType == WKNavigationTypeLinkActivated) {  // (mail, a phone number, another app)
        [UIApplication.sharedApplication openURL:url options:@{} completionHandler:nil];
      }
    });
  });
}

- (void)webView:(WKWebView*)page didFailProvisionalNavigation:(WKNavigation*)n withError:(NSError*)error {
  if (error.code == NSURLErrorCancelled || [error.domain isEqualToString:@"WebKitErrorDomain"]) return;  // (went elsewhere)
  NSLog(@"andropkg: sign-in page: %@", error);
  UIAlertController* a = [UIAlertController alertControllerWithTitle:@"Страница не открылась" message:error.localizedDescription
                                                      preferredStyle:UIAlertControllerStyleAlert];
  [a addAction:[UIAlertAction actionWithTitle:@"Повторить" style:UIAlertActionStyleDefault handler:^(UIAlertAction*) {
    NSURL* failed = error.userInfo[NSURLErrorFailingURLErrorKey] ?: self->_start;
    [page loadRequest:[NSURLRequest requestWithURL:failed]];
  }]];
  [a addAction:[UIAlertAction actionWithTitle:@"OK" style:UIAlertActionStyleCancel handler:nil]];
  if (!self.presentedViewController) [self presentViewController:a animated:YES completion:nil];
}
- (void)webViewWebContentProcessDidTerminate:(WKWebView*)page { [page reload]; }

// ---- windows and questions of pages

- (WKWebView*)webView:(WKWebView*)page createWebViewWithConfiguration:(WKWebViewConfiguration*)config
                 forNavigationAction:(WKNavigationAction*)action windowFeatures:(WKWindowFeatures*)features {
  return [self open:config];
}
- (void)webViewDidClose:(WKWebView*)page {
  if (page == _pages.lastObject && _pages.count > 1) [self closeLast], [self update];
}

// `done` hears YES for the first button (with the text, if there is a field); always once.
- (void)ask:(NSString*)message from:(WKFrameInfo*)frame field:(NSString*)text two:(BOOL)two done:(void (^)(BOOL, NSString*))done {
  if (self.presentedViewController || !self.view.window) return done(NO, nil);
  UIAlertController* a = [UIAlertController alertControllerWithTitle:frame.securityOrigin.host message:message
                                                      preferredStyle:UIAlertControllerStyleAlert];
  if (text) [a addTextFieldWithConfigurationHandler:^(UITextField* f) { f.text = text; }];
  __weak UIAlertController* weak = a;
  if (two) [a addAction:[UIAlertAction actionWithTitle:@"Отмена" style:UIAlertActionStyleCancel handler:^(UIAlertAction*) { done(NO, nil); }]];
  [a addAction:[UIAlertAction actionWithTitle:@"OK" style:UIAlertActionStyleDefault handler:^(UIAlertAction*) {
    done(YES, weak.textFields.firstObject.text);
  }]];
  [self presentViewController:a animated:YES completion:nil];
}
- (void)webView:(WKWebView*)page runJavaScriptAlertPanelWithMessage:(NSString*)message initiatedByFrame:(WKFrameInfo*)frame
    completionHandler:(void (^)(void))done {
  [self ask:message from:frame field:nil two:NO done:^(BOOL, NSString*) { done(); }];
}
- (void)webView:(WKWebView*)page runJavaScriptConfirmPanelWithMessage:(NSString*)message initiatedByFrame:(WKFrameInfo*)frame
    completionHandler:(void (^)(BOOL))done {
  [self ask:message from:frame field:nil two:YES done:^(BOOL yes, NSString*) { done(yes); }];
}
- (void)webView:(WKWebView*)page runJavaScriptTextInputPanelWithPrompt:(NSString*)message defaultText:(NSString*)text
    initiatedByFrame:(WKFrameInfo*)frame completionHandler:(void (^)(NSString*))done {
  [self ask:message from:frame field:text ?: @"" two:YES done:^(BOOL yes, NSString* typed) { done(yes ? typed : nil); }];
}
@end
