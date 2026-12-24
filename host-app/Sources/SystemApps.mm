// andropkg host — iOS's screens in place of Android's system apps (dev.andropkg.system
// HostBridge, runtime/media/host_bridge.mm; SystemIntents.java decides which):
//
//   a photo or video from the gallery   PHPickerViewController
//   the camera app                      UIImagePickerController
//   a web page                          an iOS app with that link, else SFSafariViewController
//   a sign-in page                      ASWebAuthenticationSession, or AndropkgSignInBrowser
//   sharing                             UIActivityViewController
//   viewing a file                      QLPreviewController
//   the Storage Access Framework        UIDocumentPickerViewController
//   tel:, mailto:, maps, settings       openURL
//   a contact, picked or a new one      CNContactPickerViewController, CNContactViewController
//   an event, a new one or the user's   EKEventEditViewController, EKEventViewController
//   a document to print                 UIPrintInteractionController
//   the package installer, changes to
//   the media library                   UIAlertController
//
// Every request is answered exactly once: the Android activity that asked stays paused until then.
#include <dlfcn.h>
#import <AuthenticationServices/AuthenticationServices.h>
#import <ContactsUI/ContactsUI.h>
#import <EventKitUI/EventKitUI.h>
#import <PhotosUI/PhotosUI.h>
#import <QuickLook/QuickLook.h>
#import <SafariServices/SafariServices.h>
#import <UIKit/UIKit.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>
#import <objc/runtime.h>

#import "Launcher.h"
#import "Runtime.h"
#import "SignInBrowser.h"

// A request and what its screen needs. The screen holds it (Attach): however it goes away, the
// request is answered, with nothing (cancelled) if no answer was given before.
@interface AndropkgRequest : NSObject <PHPickerViewControllerDelegate, UIImagePickerControllerDelegate,
                                       UINavigationControllerDelegate, SFSafariViewControllerDelegate,
                                       ASWebAuthenticationPresentationContextProviding, QLPreviewControllerDataSource,
                                       QLPreviewControllerDelegate, UIDocumentPickerDelegate,
                                       CNContactPickerDelegate, CNContactViewControllerDelegate,
                                       EKEventEditViewDelegate, EKEventViewDelegate,
                                       UIPrintInteractionControllerDelegate>
@property(nonatomic) int requestId;
@property(nonatomic) BOOL answered;
@property(nonatomic, strong) NSURL* file;                         // the one previewed
@property(nonatomic, strong) ASWebAuthenticationSession* session;
@property(nonatomic) CGSize page;                                 // the printed document's, in points
@end

static UIWindow* HostWindow() {
  for (UIScene* sc in UIApplication.sharedApplication.connectedScenes) {
    if ([sc isKindOfClass:UIWindowScene.class]) return ((UIWindowScene*)sc).windows.firstObject;
  }
  return nil;
}

// Runs `show` with the view controller to present on, once no other screen is coming or going
// (an app may ask for the next one as soon as it has the last one's answer).
static void WhenIdle(void (^show)(UIViewController* top), int tries = 50) {
  UIViewController* top = HostWindow().rootViewController;
  while (top.presentedViewController && !top.presentedViewController.isBeingDismissed) top = top.presentedViewController;
  if (tries > 0 && (!top || top.presentedViewController || top.isBeingPresented)) {
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 100 * NSEC_PER_MSEC), dispatch_get_main_queue(),
                   ^{ WhenIdle(show, tries - 1); });
    return;
  }
  show(top);
}

// Tests on a device: ANDROPKG_TEST_DISMISS_MS closes each screen by itself after that long.
static void TestDismiss(NSString* what, void (^dismiss)(void)) {
  static const int ms = atoi(getenv("ANDROPKG_TEST_DISMISS_MS") ?: "0");
  if (ms <= 0) return;
  NSLog(@"andropkg: shown %@", what);
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, ms * NSEC_PER_MSEC), dispatch_get_main_queue(), dismiss);
}

static void Attach(AndropkgRequest* request, UIViewController* screen) {
  static char key;
  objc_setAssociatedObject(screen, &key, request, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
}

static void Present(AndropkgRequest* request, UIViewController* screen) {
  Attach(request, screen);
  WhenIdle(^(UIViewController* top) {
    // (An iPad shows some of them as popovers, which must point somewhere.)
    screen.popoverPresentationController.sourceView = top.view;
    screen.popoverPresentationController.sourceRect = CGRectMake(CGRectGetMidX(top.view.bounds), CGRectGetMidY(top.view.bounds), 0, 0);
    screen.popoverPresentationController.permittedArrowDirections = 0;
    [top presentViewController:screen animated:YES completion:^{
      __weak UIViewController* weak = screen;
      TestDismiss(NSStringFromClass(screen.class), ^{ [weak.presentingViewController dismissViewControllerAnimated:YES completion:nil]; });
    }];
  });
}

@implementation AndropkgRequest

- (void)answer:(NSArray<NSString*>*)strings {
  if (self.answered) return;
  self.answered = YES;
  // (libandroid_runtime's, which the app loads at run time.)
  auto picked = Runtime<void (*)(int, const char* const*, int)>("andropkg_media_picked");
  if (!picked) return;
  NSUInteger n = strings.count;
  const char** c = static_cast<const char**>(calloc(n + 1, sizeof(char*)));
  for (NSUInteger i = 0; i < n; i++) c[i] = strings[i].UTF8String;
  picked(self.requestId, c, static_cast<int>(n));
  free(c);
}

- (void)dealloc {
  [self answer:nil];
}

// ---- photos ----
// Chosen images are written as JPEG into shared storage (so any Android app can decode them,
// not HEIC); the runtime makes content:// URIs of the paths.

- (void)picker:(PHPickerViewController*)picker didFinishPicking:(NSArray<PHPickerResult*>*)results {
  [picker dismissViewControllerAnimated:YES completion:nil];
  if (results.count == 0) {
    [self answer:nil];
    return;
  }
  NSString* storage = @(getenv("ANDROPKG_STORAGE_DIR") ?: "");
  NSString* dir = [storage stringByAppendingPathComponent:@"Pictures/andropkg"];
  [NSFileManager.defaultManager createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:nil];
  NSMutableArray<NSString*>* paths = [NSMutableArray array];
  NSLock* lock = [NSLock new];
  dispatch_group_t group = dispatch_group_create();
  for (PHPickerResult* r in results) {
    NSItemProvider* ip = r.itemProvider;
    NSString* base = [NSString stringWithFormat:@"IMG_%@", NSUUID.UUID.UUIDString];
    if ([ip canLoadObjectOfClass:UIImage.class]) {
      dispatch_group_enter(group);
      [ip loadObjectOfClass:UIImage.class completionHandler:^(id<NSItemProviderReading> obj, NSError* err) {
        UIImage* img = (UIImage*)obj;
        if (img) {
          NSData* jpeg = UIImageJPEGRepresentation(img, 0.9);
          NSString* path = [dir stringByAppendingPathComponent:[base stringByAppendingString:@".jpg"]];
          if ([jpeg writeToFile:path atomically:YES]) {
            [lock lock]; [paths addObject:path]; [lock unlock];
          }
        } else {
          NSLog(@"andropkg: picker image load failed: %@", err);
        }
        dispatch_group_leave(group);
      }];
    } else if ([ip hasItemConformingToTypeIdentifier:UTTypeMovie.identifier]) {
      dispatch_group_enter(group);
      [ip loadFileRepresentationForTypeIdentifier:UTTypeMovie.identifier
                               completionHandler:^(NSURL* url, NSError* err) {
        if (url) {
          NSString* path = [dir stringByAppendingPathComponent:[base stringByAppendingString:@".mp4"]];
          [NSFileManager.defaultManager removeItemAtPath:path error:nil];
          if ([NSFileManager.defaultManager copyItemAtPath:url.path toPath:path error:nil]) {
            [lock lock]; [paths addObject:path]; [lock unlock];
          }
        }
        dispatch_group_leave(group);
      }];
    }
  }
  dispatch_group_notify(group, dispatch_get_main_queue(), ^{ [self answer:paths]; });
}

// ---- the camera ----
// The file is a temporary one: the runtime moves it where the app wants it.

- (void)imagePickerController:(UIImagePickerController*)picker didFinishPickingMediaWithInfo:(NSDictionary<NSString*, id>*)info {
  NSString* base = [NSTemporaryDirectory() stringByAppendingPathComponent:NSUUID.UUID.UUIDString];
  NSString* path = nil;
  if (NSURL* movie = info[UIImagePickerControllerMediaURL]) {
    NSString* p = [base stringByAppendingString:@".mp4"];
    if ([NSFileManager.defaultManager moveItemAtPath:movie.path toPath:p error:nil]) path = p;
  } else if (UIImage* image = info[UIImagePickerControllerOriginalImage]) {
    NSString* p = [base stringByAppendingString:@".jpg"];
    if ([UIImageJPEGRepresentation(image, 0.92) writeToFile:p atomically:YES]) path = p;
  }
  [picker dismissViewControllerAnimated:YES completion:nil];
  [self answer:path ? @[ path ] : nil];
}
- (void)imagePickerControllerDidCancel:(UIImagePickerController*)picker {
  [picker dismissViewControllerAnimated:YES completion:nil];
  [self answer:nil];
}

// ---- contacts ----
// The runtime keeps the contact itself (contacts.mm): the app may read it without the permission for all.

- (void)picked:(CNContact*)contact value:(NSString*)value {
  if (auto keep = Runtime<void (*)(void*)>("andropkg_contact_picked")) keep((__bridge void*)contact);
  [self answer:value ? @[ contact.identifier, value ] : @[ contact.identifier ]];
}
- (void)contactPicker:(CNContactPickerViewController*)picker didSelectContact:(CNContact*)contact {
  [self picked:contact value:nil];
}
- (void)contactPicker:(CNContactPickerViewController*)picker didSelectContactProperty:(CNContactProperty*)property {
  id v = property.value;
  if ([v isKindOfClass:CNPhoneNumber.class]) v = [v stringValue];
  if ([v isKindOfClass:CNPostalAddress.class]) {
    v = [CNPostalAddressFormatter stringFromPostalAddress:v style:CNPostalAddressFormatterStyleMailingAddress];
  }
  [self picked:property.contact value:[v isKindOfClass:NSString.class] ? v : nil];
}
- (void)contactPickerDidCancel:(CNContactPickerViewController*)picker {
  [self answer:nil];
}

- (void)contactViewController:(CNContactViewController*)screen didCompleteWithContact:(CNContact*)contact {
  [screen.navigationController dismissViewControllerAnimated:YES completion:nil];
  if (contact) [self picked:contact value:nil];
  else [self answer:nil];
}

- (void)showContact:(CNContactViewController*)screen closable:(BOOL)closable {
  screen.delegate = self;
  UINavigationController* nav = [[UINavigationController alloc] initWithRootViewController:screen];
  __weak UINavigationController* weak = nav;
  UIAction* close = [UIAction actionWithHandler:^(UIAction*) { [weak dismissViewControllerAnimated:YES completion:nil]; }];
  if (closable) {
    screen.navigationItem.leftBarButtonItem = [[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemClose primaryAction:close];
  }
  Present(self, nav);
}

// ---- the calendar ----

- (void)eventEditViewController:(EKEventEditViewController*)screen didCompleteWithAction:(EKEventEditViewAction)action {
  NSString* ident = screen.event.eventIdentifier;
  [screen dismissViewControllerAnimated:YES completion:nil];
  [self answer:action == EKEventEditViewActionSaved ? @[ ident ?: @"" ] : nil];
}
- (void)eventViewController:(EKEventViewController*)screen didCompleteWithAction:(EKEventViewAction)action {
  [screen.navigationController dismissViewControllerAnimated:YES completion:nil];
}

// A new event needs no permission: iOS shows this screen outside of the app.
- (void)showEvent:(NSString*)json edit:(BOOL)edit {
  auto make = Runtime<void* (*)(const char*)>("andropkg_calendar_event");
  auto store = Runtime<void* (*)()>("andropkg_calendar_store");
  EKEvent* event = make && json ? CFBridgingRelease(make(json.UTF8String)) : nil;
  if (!event || !store) return;
  if (edit) {
    EKEventEditViewController* screen = [EKEventEditViewController new];
    screen.eventStore = (__bridge EKEventStore*)store();
    screen.event = event;
    screen.editViewDelegate = self;
    Present(self, screen);
  } else {
    EKEventViewController* screen = [EKEventViewController new];
    screen.event = event;
    screen.allowsEditing = YES;
    screen.delegate = self;
    Present(self, [[UINavigationController alloc] initWithRootViewController:screen]);
  }
}

// ---- printing ----

// The PDF was laid out for the paper that the app knows: the printer's closest to it.
- (UIPrintPaper*)printInteractionController:(UIPrintInteractionController*)controller choosePaper:(NSArray<UIPrintPaper*>*)papers {
  return [UIPrintPaper bestPaperForPageSize:self.page withPapersFromArray:papers];
}

- (void)print:(NSURL*)file info:(UIPrintInfo*)info {
  CGPDFDocumentRef pdf = CGPDFDocumentCreateWithURL((__bridge CFURLRef)file);
  if (CGPDFPageRef first = pdf ? CGPDFDocumentGetPage(pdf, 1) : nullptr) self.page = CGPDFPageGetBoxRect(first, kCGPDFMediaBox).size;
  CGPDFDocumentRelease(pdf);
  if (!UIPrintInteractionController.isPrintingAvailable || ![UIPrintInteractionController canPrintURL:file]) {
    NSLog(@"andropkg: iOS cannot print %@", file.lastPathComponent);
    [self answer:@[ @"unavailable" ]];
    return;
  }
  WhenIdle(^(UIViewController* top) {
    UIPrintInteractionController* screen = UIPrintInteractionController.sharedPrintController;
    screen.printInfo = info;
    screen.printingItem = file;
    screen.delegate = self;
    UIPrintInteractionCompletionHandler done = ^(UIPrintInteractionController* c, BOOL completed, NSError* error) {
      c.delegate = nil;
      c.printingItem = nil;
      [self answer:completed ? @[ @"printed" ] : error ? @[ error.localizedDescription ?: @"error" ] : nil];
    };
    BOOL shown = top.traitCollection.userInterfaceIdiom == UIUserInterfaceIdiomPad
        ? [screen presentFromRect:CGRectMake(CGRectGetMidX(top.view.bounds), CGRectGetMidY(top.view.bounds), 1, 1)
                           inView:top.view animated:YES completionHandler:done]
        : [screen presentAnimated:YES completionHandler:done];
    if (!shown) [self answer:@[ @"not shown" ]];
    else TestDismiss(@"print", ^{ [screen dismissAnimated:YES]; });
  });
}

// ---- web pages ----

- (void)safariViewControllerDidFinish:(SFSafariViewController*)controller {
  [self answer:nil];
}

- (void)browse:(NSURL*)url tab:(BOOL)tab {
  void (^safari)(void) = ^{
    if (![@[ @"http", @"https" ] containsObject:url.scheme.lowercaseString ?: @""]) return;  // (it would throw)
    SFSafariViewController* page = [[SFSafariViewController alloc] initWithURL:url];
    page.delegate = self;
    Present(self, page);
  };
  if (tab) {
    safari();
    return;
  }
  // A link of an iOS app opens there, as it would on Android.
  [UIApplication.sharedApplication openURL:url options:@{UIApplicationOpenURLOptionUniversalLinksOnly : @YES}
                         completionHandler:^(BOOL opened) {
                           if (opened) [self answer:nil];
                           else safari();
                         }];
}

- (ASPresentationAnchor)presentationAnchorForWebAuthenticationSession:(ASWebAuthenticationSession*)session {
  return HostWindow();
}

- (void)signIn:(NSURL*)url scheme:(NSString*)scheme {
  // (The session is kept by the request, the request by the block, until it is done.)
  self.session = [[ASWebAuthenticationSession alloc]
            initWithURL:url
               callback:[ASWebAuthenticationSessionCallback callbackWithCustomScheme:scheme]
      completionHandler:^(NSURL* callback, NSError* error) {
        if (error && error.code != ASWebAuthenticationSessionErrorCodeCanceledLogin) NSLog(@"andropkg: sign-in: %@", error);
        [self answer:callback ? @[ callback.absoluteString ] : nil];
        self.session = nil;
      }];
  self.session.presentationContextProvider = self;
  WhenIdle(^(UIViewController*) {
    if (![self.session start]) {
      [self answer:nil];
      self.session = nil;
      return;
    }
    TestDismiss(@"ASWebAuthenticationSession", ^{
      [self.session cancel];
      [self answer:nil];
      self.session = nil;
    });
  });
}

// ...and one that comes back through a web link of the app's.
- (void)signInWithWebLink:(NSURL*)url {
  // (The browser holds the request, the block does not.)
  __weak AndropkgRequest* weak = self;
  UINavigationController* screen = [[UINavigationController alloc]
      initWithRootViewController:[[AndropkgSignInBrowser alloc] initWithURL:url done:^(NSString* link) {
        [weak answer:link ? @[ link ] : nil];
      }]];
  Present(self, screen);
}

// ---- files ----

- (void)share:(NSArray*)items {
  UIActivityViewController* sheet = [[UIActivityViewController alloc] initWithActivityItems:items applicationActivities:nil];
  sheet.completionWithItemsHandler = ^(UIActivityType type, BOOL completed, NSArray*, NSError*) {
    // (Mail closed without sending: the sheet is still there.)
    if (completed || type == nil) [self answer:nil];
  };
  Present(self, sheet);
}

- (void)preview:(NSURL*)file {
  self.file = file;
  if (![QLPreviewController canPreviewItem:file]) {  // for another app, then
    [self share:@[ file ]];
    return;
  }
  QLPreviewController* preview = [QLPreviewController new];
  preview.dataSource = self;
  preview.delegate = self;
  Present(self, preview);
}
- (NSInteger)numberOfPreviewItemsInPreviewController:(QLPreviewController*)controller { return 1; }
- (id<QLPreviewItem>)previewController:(QLPreviewController*)controller previewItemAtIndex:(NSInteger)index {
  return self.file;
}
- (void)previewControllerDidDismiss:(QLPreviewController*)controller {
  [self answer:nil];
}

// The chosen documents stay where they are. The runtime gets their paths, open to this process
// from now on, and bookmarks to get at them after a relaunch: {path, bookmark, ...}.
- (void)documentPicker:(UIDocumentPickerViewController*)picker didPickDocumentsAtURLs:(NSArray<NSURL*>*)urls {
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
    NSMutableArray<NSString*>* answer = [NSMutableArray array];
    for (NSURL* url in urls) {
      [url startAccessingSecurityScopedResource];  // (NO for the app's own files)
      NSNumber* folder = nil;
      [url getResourceValue:&folder forKey:NSURLIsDirectoryKey error:nil];
      // Coordinated: a file in iCloud is downloaded first.
      NSError* error = nil;
      __block NSString* path = nil;
      [[NSFileCoordinator new]
          coordinateReadingItemAtURL:url
                             options:folder.boolValue ? NSFileCoordinatorReadingImmediatelyAvailableMetadataOnly : 0
                               error:&error
                          byAccessor:^(NSURL* now) { path = now.path; }];
      NSData* bookmark = [url bookmarkDataWithOptions:0 includingResourceValuesForKeys:nil relativeToURL:nil error:&error];
      if (error) NSLog(@"andropkg: document: %@", error);
      if (!path) continue;
      [answer addObject:path];
      [answer addObject:[bookmark base64EncodedStringWithOptions:0] ?: @""];
    }
    dispatch_async(dispatch_get_main_queue(), ^{ [self answer:answer]; });
  });
}
- (void)documentPickerWasCancelled:(UIDocumentPickerViewController*)picker {
  [self answer:nil];
}

- (void)pickDocuments:(UIDocumentPickerViewController*)picker {
  picker.delegate = self;
  Present(self, picker);
}
@end

// Shared text; a mail's subject.
@interface AndropkgSharedText : NSObject <UIActivityItemSource>
@property(nonatomic, strong) id item;  // NSString, or NSURL for a link by itself
@property(nonatomic, copy) NSString* subject;
@end
@implementation AndropkgSharedText
- (id)activityViewControllerPlaceholderItem:(UIActivityViewController*)c { return self.item; }
- (id)activityViewController:(UIActivityViewController*)c itemForActivityType:(UIActivityType)type { return self.item; }
- (NSString*)activityViewController:(UIActivityViewController*)c subjectForActivityType:(UIActivityType)type {
  return self.subject ?: @"";
}
@end

static AndropkgRequest* Request(int requestId) {
  AndropkgRequest* r = [AndropkgRequest new];
  r.requestId = requestId;
  return r;
}

// Android's MIME types as the types Files filters by; all files where one is unknown to iOS.
static NSArray<UTType*>* ContentTypes(NSArray<NSString*>* mimeTypes) {
  NSMutableArray<UTType*>* types = [NSMutableArray array];
  NSDictionary<NSString*, UTType*>* wild = @{@"image/*" : UTTypeImage, @"video/*" : UTTypeMovie,
                                             @"audio/*" : UTTypeAudio, @"text/*" : UTTypeText};
  for (NSString* mime in mimeTypes) {
    UTType* t = wild[mime] ?: [UTType typeWithMIMEType:mime];
    if (!t || t.isDynamic) return @[ UTTypeItem ];
    [types addObject:t];
  }
  return types.count ? types : @[ UTTypeItem ];
}

// PackageInstallerScreen's questions; `yes` is what the first button does besides answering.
static void Ask(AndropkgRequest* r, NSString* title, NSString* text, NSString* yes, UIAlertActionStyle style, NSString* no,
                void (^then)(void) = nil) {
  UIAlertController* a = [UIAlertController alertControllerWithTitle:title message:text
                                                      preferredStyle:UIAlertControllerStyleAlert];
  if (yes) {
    [a addAction:[UIAlertAction actionWithTitle:yes style:style handler:^(UIAlertAction*) {
      [r answer:@[ @"yes" ]];
      if (then) then();
    }]];
  }
  [a addAction:[UIAlertAction actionWithTitle:no style:UIAlertActionStyleCancel handler:^(UIAlertAction*) { [r answer:nil]; }]];
  Present(r, a);
}

// MediaRequests' question: "Разрешить «X» удалить эти 3 фото?"
static void AskAboutMedia(AndropkgRequest* r, NSDictionary<NSString*, NSArray<NSString*>*>* args) {
  NSString* what = args[@"what"].firstObject ?: @"";
  NSString* kind = args[@"kind"].firstObject;
  NSInteger n = args[@"count"].firstObject.integerValue;
  // "это фото", "3 файла", "5 файлов", "21 файл" (accusative)
  NSArray<NSString*>* words = @{
    @"image" : @[ @"это фото", @"фото", @"фото", @"фото" ],
    @"video" : @[ @"это видео", @"видео", @"видео", @"видео" ],
    @"audio" : @[ @"эту аудиозапись", @"аудиозапись", @"аудиозаписи", @"аудиозаписей" ],
  }[kind ?: @""] ?: @[ @"этот файл", @"файл", @"файла", @"файлов" ];
  BOOL teen = n % 100 / 10 == 1;
  int form = !teen && n % 10 == 1 ? 1 : !teen && n % 10 >= 2 && n % 10 <= 4 ? 2 : 3;
  NSString* items = n == 1 ? words[0] : [NSString stringWithFormat:@"%ld %@", (long)n, words[form]];
  NSString* format = @{
    @"write" : @"изменить %@",
    @"trash" : @"переместить %@ в корзину",
    @"restore" : @"восстановить %@ из корзины",
    @"favorite" : @"добавить %@ в избранное",
    @"not-favorite" : @"убрать %@ из избранного",
    @"delete" : @"удалить %@",
  }[what] ?: @"изменить %@";
  NSString* act = [format stringByReplacingOccurrencesOfString:@"%@" withString:items];
  BOOL removes = [what isEqualToString:@"delete"];
  Ask(r, [NSString stringWithFormat:@"Разрешить «%@» %@?", args[@"app"].firstObject ?: @"приложению", act],
      removes ? @"Это нельзя отменить." : nil, removes ? @"Удалить" : @"Разрешить",
      removes ? UIAlertActionStyleDestructive : UIAlertActionStyleDefault, @"Не разрешать");
}

static void ShowRequest(int requestId, NSString* kind, NSDictionary<NSString*, NSArray<NSString*>*>* args) {
  AndropkgRequest* r = Request(requestId);
  NSString* link = args[@"url"].firstObject;
  NSURL* url = link ? [NSURL URLWithString:link] : nil;
  if ([kind isEqualToString:@"browse"] && url) {
    [r browse:url tab:args[@"tab"] != nil];
  } else if ([kind isEqualToString:@"auth"] && url) {
    [r signIn:url scheme:args[@"scheme"].firstObject];
  } else if ([kind isEqualToString:@"signin"] && url) {
    [r signInWithWebLink:url];
  } else if ([kind isEqualToString:@"open"] && url) {
    if ([url.scheme isEqualToString:@"app-settings"]) url = [NSURL URLWithString:UIApplicationOpenSettingsURLString];
    [UIApplication.sharedApplication openURL:url options:@{} completionHandler:^(BOOL opened) {
      if (!opened) NSLog(@"andropkg: no iOS app for a %@ link", url.scheme);
      [r answer:nil];
    }];
  } else if ([kind isEqualToString:@"share"]) {
    NSMutableArray* items = [NSMutableArray array];
    for (NSString* f in args[@"file"]) [items addObject:[NSURL fileURLWithPath:f]];
    if (NSString* text = args[@"text"].firstObject) {
      AndropkgSharedText* t = [AndropkgSharedText new];
      BOOL web = ([text hasPrefix:@"https://"] || [text hasPrefix:@"http://"]) &&
                 [text rangeOfCharacterFromSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].location == NSNotFound;
      t.item = (web ? [NSURL URLWithString:text] : nil) ?: text;
      t.subject = args[@"subject"].firstObject;
      [items addObject:t];
    }
    if (items.count) [r share:items];
  } else if ([kind isEqualToString:@"preview"] && args[@"file"]) {
    [r preview:[NSURL fileURLWithPath:args[@"file"].firstObject]];
  } else if ([kind isEqualToString:@"open-documents"]) {
    UIDocumentPickerViewController* picker =
        [[UIDocumentPickerViewController alloc] initForOpeningContentTypes:ContentTypes(args[@"type"]) asCopy:NO];
    picker.allowsMultipleSelection = args[@"multiple"] != nil;
    [r pickDocuments:picker];
  } else if ([kind isEqualToString:@"open-tree"]) {
    [r pickDocuments:[[UIDocumentPickerViewController alloc] initForOpeningContentTypes:@[ UTTypeFolder ] asCopy:NO]];
  } else if ([kind isEqualToString:@"create-document"]) {
    // An empty file, moved where the user wants it; the app then writes to it there.
    NSString* dir = [NSTemporaryDirectory() stringByAppendingPathComponent:NSUUID.UUID.UUIDString];
    NSString* file = [dir stringByAppendingPathComponent:args[@"name"].firstObject ?: @"file"];
    [NSFileManager.defaultManager createDirectoryAtPath:dir withIntermediateDirectories:YES attributes:nil error:nil];
    [NSFileManager.defaultManager createFileAtPath:file contents:NSData.data attributes:nil];
    [r pickDocuments:[[UIDocumentPickerViewController alloc] initForExportingURLs:@[ [NSURL fileURLWithPath:file] ] asCopy:NO]];
  } else if ([kind isEqualToString:@"print"] && args[@"file"]) {
    UIPrintInfo* info = [UIPrintInfo printInfo];
    info.jobName = args[@"name"].firstObject ?: @"";
    NSString *output = args[@"output"].firstObject, *duplex = args[@"duplex"].firstObject;
    info.outputType = [output isEqualToString:@"gray"] ? UIPrintInfoOutputGrayscale
        : [output isEqualToString:@"photo"] ? UIPrintInfoOutputPhoto : UIPrintInfoOutputGeneral;
    info.duplex = [duplex isEqualToString:@"long"] ? UIPrintInfoDuplexLongEdge
        : [duplex isEqualToString:@"short"] ? UIPrintInfoDuplexShortEdge : UIPrintInfoDuplexNone;
    info.orientation = args[@"landscape"] ? UIPrintInfoOrientationLandscape : UIPrintInfoOrientationPortrait;
    [r print:[NSURL fileURLWithPath:args[@"file"].firstObject] info:info];
  } else if ([kind isEqualToString:@"pick-contact"]) {
    CNContactPickerViewController* picker = [CNContactPickerViewController new];
    NSString* key = @{@"phones" : CNContactPhoneNumbersKey, @"emails" : CNContactEmailAddressesKey,
                      @"addresses" : CNContactPostalAddressesKey}[args[@"what"].firstObject ?: @""];
    if (key) {  // one of the contact's, unless it has only one
      picker.displayedPropertyKeys = @[ key ];
      picker.predicateForEnablingContact = [NSPredicate predicateWithFormat:@"%K.@count > 0", key];
      picker.predicateForSelectionOfContact = [NSPredicate predicateWithFormat:@"%K.@count == 1", key];
      picker.predicateForSelectionOfProperty = [NSPredicate predicateWithValue:YES];
    }
    picker.delegate = r;
    Present(r, picker);
  } else if ([kind isEqualToString:@"new-contact"]) {
    CNMutableContact* contact = nil;
    if (NSString* json = args[@"json"].firstObject) {
      if (auto make = Runtime<void* (*)(const char*)>("andropkg_contact_from_json")) contact = CFBridgingRelease(make(json.UTF8String));
    }
    if (args[@"existing"] && contact) {
      CNContactViewController* screen = [CNContactViewController viewControllerForUnknownContact:contact];
      screen.contactStore = [CNContactStore new];
      screen.allowsActions = YES;
      [r showContact:screen closable:YES];
    } else {
      CNContactViewController* screen = [CNContactViewController viewControllerForNewContact:contact];
      [r showContact:screen closable:NO];  // (it has a Cancel button)
    }
  } else if ([kind isEqualToString:@"show-contact"] && args[@"id"]) {
    CNContactStore* store = [CNContactStore new];
    CNContact* contact = [store unifiedContactWithIdentifier:args[@"id"].firstObject
                                                 keysToFetch:@[ CNContactViewController.descriptorForRequiredKeys ] error:nil];
    if (contact) {
      CNContactViewController* screen = [CNContactViewController viewControllerForContact:contact];
      screen.contactStore = store;
      screen.allowsEditing = YES;
      [r showContact:screen closable:YES];
    }
  } else if ([kind isEqualToString:@"new-event"] || [kind isEqualToString:@"show-event"]) {
    [r showEvent:args[@"json"].firstObject edit:args[@"edit"] != nil || [kind isEqualToString:@"new-event"]];
  } else if ([kind isEqualToString:@"media"]) {
    AskAboutMedia(r, args);
  } else if ([kind isEqualToString:@"install"]) {
    BOOL update = args[@"update"] != nil;
    NSString* version = args[@"version"].firstObject;
    Ask(r, args[@"label"].firstObject ?: @"APK",
        [NSString stringWithFormat:@"%@%@", update ? @"Обновить это приложение?" : @"Установить это приложение?",
                                   version ? [@"\nВерсия " stringByAppendingString:version] : @""],
        update ? @"Обновить" : @"Установить", UIAlertActionStyleDefault, @"Отмена");
  } else if ([kind isEqualToString:@"installed"]) {
    NSString* path = args[@"path"].firstObject;
    Ask(r, [NSString stringWithFormat:@"«%@» установлено", args[@"label"].firstObject],
        @"Оно в списке приложений AndroPkg. Чтобы открыть его сейчас, AndroPkg закроет текущее приложение и свернётся: "
        @"откройте AndroPkg снова.",
        @"Открыть", UIAlertActionStyleDefault, @"Готово", ^{ AndropkgRelaunchInto(path); });
  } else if ([kind isEqualToString:@"install-failed"]) {
    NSDictionary* why = @{@"damaged" : @"Это не APK, или файл повреждён.",
                          @"older" : @"Уже установлена более новая версия.",
                          @"space" : @"Файл не удалось сохранить: возможно, не хватает места."};
    Ask(r, [NSString stringWithFormat:@"«%@» не установлено", args[@"label"].firstObject ?: @"Приложение"],
        why[args[@"why"].firstObject ?: @""], nil, UIAlertActionStyleDefault, @"OK");
  } else if ([kind isEqualToString:@"uninstall"]) {
    Ask(r, [NSString stringWithFormat:@"Удалить «%@»?", args[@"label"].firstObject], nil, @"Удалить",
        UIAlertActionStyleDestructive, @"Отмена");
  } else {
    NSLog(@"andropkg: request %@: nothing to show", kind);
  }
  // (Whatever was not shown is answered when `r` goes.)
}

// ---- called by the runtime ----

#define HOST_EXPORT extern "C" __attribute__((visibility("default"), used))

// SystemIntents' request: `args` are "key=value".
HOST_EXPORT void andropkg_host_request(int requestId, const char* kind, const char* const* args, int count) {
  NSMutableDictionary<NSString*, NSMutableArray<NSString*>*>* parsed = [NSMutableDictionary dictionary];
  for (int i = 0; i < count; i++) {
    NSString* a = @(args[i]);
    NSRange eq = [a rangeOfString:@"="];
    if (eq.location == NSNotFound) continue;
    NSString* key = [a substringToIndex:eq.location];
    if (!parsed[key]) parsed[key] = [NSMutableArray array];
    [parsed[key] addObject:[a substringFromIndex:eq.location + 1]];
  }
  NSString* k = @(kind);
  dispatch_async(dispatch_get_main_queue(), ^{ ShowRequest(requestId, k, parsed); });
}

// Whether an iOS app opens links like this one (of LSApplicationQueriesSchemes; iOS tells of no others).
HOST_EXPORT bool andropkg_host_can_open(const char* link) {
  NSURL* url = [NSURL URLWithString:@(link)];
  if (!url) return false;
  if (NSThread.isMainThread) return [UIApplication.sharedApplication canOpenURL:url];
  __block BOOL can = NO;
  dispatch_semaphore_t done = dispatch_semaphore_create(0);
  dispatch_async(dispatch_get_main_queue(), ^{
    can = [UIApplication.sharedApplication canOpenURL:url];
    dispatch_semaphore_signal(done);
  });
  // (Not for long: the main thread may be waiting for the runtime.)
  return dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC)) == 0 && can;
}

HOST_EXPORT void andropkg_host_capture_media(int requestId, bool video) {
  dispatch_async(dispatch_get_main_queue(), ^{
    AndropkgRequest* r = Request(requestId);
    // (The Simulator has no camera: answered as cancelled.)
    if (![UIImagePickerController isSourceTypeAvailable:UIImagePickerControllerSourceTypeCamera]) return;
    UIImagePickerController* camera = [UIImagePickerController new];
    camera.sourceType = UIImagePickerControllerSourceTypeCamera;
    camera.mediaTypes = @[ video ? UTTypeMovie.identifier : UTTypeImage.identifier ];
    camera.videoQuality = UIImagePickerControllerQualityTypeHigh;
    camera.modalPresentationStyle = UIModalPresentationFullScreen;
    camera.delegate = r;
    Present(r, camera);
  });
}

HOST_EXPORT void andropkg_host_pick_media(int requestId, bool multiple, bool imagesOnly) {
  dispatch_async(dispatch_get_main_queue(), ^{
    PHPickerConfiguration* cfg = [[PHPickerConfiguration alloc] init];
    cfg.selectionLimit = multiple ? 0 : 1;
    cfg.filter = imagesOnly ? [PHPickerFilter imagesFilter]
                            : [PHPickerFilter anyFilterMatchingSubfilters:@[ PHPickerFilter.imagesFilter,
                                                                             PHPickerFilter.videosFilter ]];
    PHPickerViewController* picker = [[PHPickerViewController alloc] initWithConfiguration:cfg];
    AndropkgRequest* r = Request(requestId);
    picker.delegate = r;
    Present(r, picker);
  });
}
