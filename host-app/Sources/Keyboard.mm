// andropkg host — iOS's keyboard as the Android app's input method. A text view that nobody sees
// holds the text around the cursor of the Android editor: iOS edits it as any other, with
// autocorrection, dictation, marked text, codes from messages; the runtime gets what it holds after
// each change, and gives it another text when the app has done something of its own
// (runtime/graphics/ime.cc, dev.andropkg.system.HostIme). All of it on the main thread.
#import "Keyboard.h"

#include <dlfcn.h>

#include <string>

#import "InputDevices.h"

template <typename F>
static F Runtime(const char* name) {
  return reinterpret_cast<F>(dlsym(RTLD_DEFAULT, name));
}
static void Covers(int height) {
  if (auto f = Runtime<void (*)(int)>("andropkg_ime_covers")) f(height);
}
static void Enter() {
  if (auto f = Runtime<void (*)()>("andropkg_ime_enter")) f();
}

static __weak UIView* g_view;
static __weak UIViewController* g_otherwise;
static CGFloat (^g_pixels)(CGFloat height);
static UIView<UITextInput>* g_input;  // one of the two below
static bool g_active;                 // the Android app wants the keyboard
static bool g_setting;                // the text changes because the app says so
static bool g_newline;                // the return key writes a new line
static int g_version;                 // of the text the app gave last
static NSString* g_editor;            // what kind of keyboard it is now

// The text view holds something else than before, maybe.
static void Changed(id<UITextInput> v) {
  if (g_setting || v != g_input) return;
  UITextPosition* start = v.beginningOfDocument;
  NSString* text = [v textInRange:[v textRangeFromPosition:start toPosition:v.endOfDocument]] ?: @"";
  if ([text containsString:@"\uFFFC"]) return;  // (dictation keeps a place for what is still to come)
  auto at = [&](UITextPosition* p) { return p ? int([v offsetFromPosition:start toPosition:p]) : -1; };
  UITextRange *selected = v.selectedTextRange, *marked = v.markedTextRange;
  static auto update = Runtime<void (*)(int, const char16_t*, int, int, int, int, int)>("andropkg_ime_update");
  if (!update || !selected) return;
  std::u16string s(text.length, 0);
  [text getCharacters:reinterpret_cast<unichar*>(s.data()) range:NSMakeRange(0, text.length)];
  update(g_version, s.data(), int(s.size()), at(selected.start), at(selected.end), at(marked.start), at(marked.end));
}

// Backspace with nothing before the cursor: the text view would do nothing, an Android app might.
static void Backspace(id<UITextInput> v) {
  if (v.markedTextRange || !v.selectedTextRange.empty) return;
  if ([v comparePosition:v.selectedTextRange.start toPosition:v.beginningOfDocument] != NSOrderedSame) return;
  if (auto f = Runtime<void (*)()>("andropkg_ime_delete_backward")) f();
}

// Of both text views: nothing of them is to be seen; the keys that write are theirs.
#define ANDROPKG_TEXT_INPUT                                                                            \
  -(void)deleteBackward {                                                                              \
    Backspace(self);                                                                                   \
    [super deleteBackward];                                                                            \
  }                                                                                                    \
  -(BOOL)canPerformAction : (SEL)action withSender : (id)sender {                                      \
    return NO;                                                                                         \
  }                                                                                                    \
  -(void)pressesBegan : (NSSet<UIPress*>*)presses withEvent : (UIPressesEvent*)e {                     \
    presses = AndropkgSendPresses(presses, YES, YES);                                                  \
    if (presses.count) [super pressesBegan:presses withEvent:e];                                       \
  }                                                                                                    \
  -(void)pressesEnded : (NSSet<UIPress*>*)presses withEvent : (UIPressesEvent*)e {                     \
    presses = AndropkgSendPresses(presses, NO, YES);                                                   \
    if (presses.count) [super pressesEnded:presses withEvent:e];                                       \
  }                                                                                                    \
  -(void)pressesCancelled : (NSSet<UIPress*>*)presses withEvent : (UIPressesEvent*)e {                 \
    presses = AndropkgSendPresses(presses, NO, YES);                                                   \
    if (presses.count) [super pressesCancelled:presses withEvent:e];                                   \
  }

@interface AndropkgTextView : UITextView
@end
@implementation AndropkgTextView
ANDROPKG_TEXT_INPUT
@end

// Passwords: iOS shows its own keyboard, and nothing else sees them.
@interface AndropkgSecretField : UITextField
@end
@implementation AndropkgSecretField
ANDROPKG_TEXT_INPUT
@end

@interface AndropkgKeyboard : NSObject <UITextViewDelegate, UITextFieldDelegate>
@end
@implementation AndropkgKeyboard {
 @public
  AndropkgTextView* text;
  AndropkgSecretField* secret;
  UIToolbar* bar;  // over number pads, which have no return key
}
- (void)textViewDidChange:(UITextView*)v {
  Changed(v);
}
- (void)textViewDidChangeSelection:(UITextView*)v {
  Changed(v);
}
- (BOOL)textView:(UITextView*)v shouldChangeTextInRange:(NSRange)range replacementText:(NSString*)s {
  if (![s isEqualToString:@"\n"] || g_newline || g_setting) return YES;
  Enter();
  return NO;
}
- (void)textViewDidEndEditing:(UITextView*)v {
  [self ended];
}
- (void)fieldChanged {
  Changed(secret);
}
- (void)textFieldDidChangeSelection:(UITextField*)f {
  Changed(static_cast<id<UITextInput>>(f));
}
- (BOOL)textFieldShouldReturn:(UITextField*)f {
  Enter();
  return NO;
}
- (void)textFieldDidEndEditing:(UITextField*)f {
  [self ended];
}
- (void)action {
  Enter();
}
- (void)away {
  g_active = false;
  Covers(-1);
  [g_otherwise becomeFirstResponder];
}
// The keyboard's own key to put it away (iPad). (An alert, another app in front: iOS brings it back.)
- (void)ended {
  dispatch_async(dispatch_get_main_queue(), ^{
    bool ours = g_view.window.isKeyWindow && !g_otherwise.presentedViewController &&
                UIApplication.sharedApplication.applicationState == UIApplicationStateActive;
    if (g_active && ours && !g_input.isFirstResponder) [self away];
  });
}
- (void)keyboardMoves:(NSNotification*)n {
  UIView* view = g_view;
  if (!view || g_otherwise.presentedViewController) return;  // (an alert's text field)
  CGRect to = [n.userInfo[UIKeyboardFrameEndUserInfoKey] CGRectValue];
  UIScreen* screen = [n.object isKindOfClass:UIScreen.class] ? n.object : view.window.screen;
  if (!screen) return;
  to = [view convertRect:to fromCoordinateSpace:screen.coordinateSpace];
  CGFloat height = view.bounds.size.height - CGRectGetMinY(to);
  bool docked = height > 0 && CGRectGetMaxY(to) >= view.bounds.size.height - 1 && to.size.width >= view.bounds.size.width - 1;
  if ([n.name isEqualToString:UIKeyboardWillHideNotification]) docked = false;
  Covers(docked ? int(lround(g_pixels(height))) : 0);
}
@end

static AndropkgKeyboard* g_keyboard;

void AndropkgSetUpKeyboard(UIView* view, CGFloat (^pixels)(CGFloat height), UIViewController* otherwise) {
  g_view = view;
  g_pixels = pixels;
  g_otherwise = otherwise;
  AndropkgKeyboard* k = g_keyboard = [AndropkgKeyboard new];
  CGRect nowhere = CGRectMake(-2000, 100, 320, 200);
  k->text = [[AndropkgTextView alloc] initWithFrame:nowhere];
  k->text.delegate = k;
  k->secret = [[AndropkgSecretField alloc] initWithFrame:nowhere];
  k->secret.delegate = k;
  k->secret.secureTextEntry = YES;
  [k->secret addTarget:k action:@selector(fieldChanged) forControlEvents:UIControlEventEditingChanged];
  for (UIView* v in @[ k->text, k->secret ]) {
    v.accessibilityElementsHidden = YES;
    [view addSubview:v];
  }
  k->bar = [[UIToolbar alloc] initWithFrame:CGRectMake(0, 0, 320, 44)];
  g_input = k->text;
  for (NSNotificationName name in @[ UIKeyboardWillChangeFrameNotification, UIKeyboardWillHideNotification ]) {
    [NSNotificationCenter.defaultCenter addObserver:k selector:@selector(keyboardMoves:) name:name object:nil];
  }
}

static UITextContentType ContentType(NSString* hint) {
  static NSDictionary<NSString*, UITextContentType>* types = @{  // android.view.View.AUTOFILL_HINT_*, androidx's HintConstants
    @"username" : UITextContentTypeUsername,
    @"newUsername" : UITextContentTypeUsername,
    @"password" : UITextContentTypePassword,
    @"passwordAuto" : UITextContentTypePassword,
    @"newPassword" : UITextContentTypeNewPassword,
    @"smsOTPCode" : UITextContentTypeOneTimeCode,
    @"emailOTPCode" : UITextContentTypeOneTimeCode,
    @"2faAppOTPCode" : UITextContentTypeOneTimeCode,
    @"emailAddress" : UITextContentTypeEmailAddress,
    @"phone" : UITextContentTypeTelephoneNumber,
    @"phoneNumber" : UITextContentTypeTelephoneNumber,
    @"name" : UITextContentTypeName,
    @"personName" : UITextContentTypeName,
    @"personGivenName" : UITextContentTypeGivenName,
    @"personFamilyName" : UITextContentTypeFamilyName,
    @"postalAddress" : UITextContentTypeFullStreetAddress,
    @"postalCode" : UITextContentTypePostalCode,
  };
  return types[hint];
}

// "kind=text corrects=1 caps=sentences action=next label=Next" (HostIme.describe)
static void Show(NSString* editor) {
  AndropkgKeyboard* k = g_keyboard;
  NSMutableDictionary<NSString*, NSString*>* is = [NSMutableDictionary dictionary];
  NSRange label = [editor rangeOfString:@" label="];
  if (label.location != NSNotFound) {
    is[@"label"] = [editor substringFromIndex:NSMaxRange(label)];
    editor = [editor substringToIndex:label.location];
  }
  for (NSString* pair in [editor componentsSeparatedByString:@" "]) {
    NSArray<NSString*>* p = [pair componentsSeparatedByString:@"="];
    if (p.count == 2) is[p[0]] = p[1];
  }
  NSString *kind = is[@"kind"], *action = is[@"action"];
  bool secret = is[@"secret"], corrects = is[@"corrects"];
  g_newline = [action isEqualToString:@"newline"];
  UIView<UITextInput>* input = secret ? k->secret : k->text;
  bool another = input != g_input;
  g_input = input;

  UIView<UITextInputTraits>* t = input;
  t.keyboardType = [kind isEqualToString:@"number"]    ? UIKeyboardTypeNumberPad
                   : [kind isEqualToString:@"decimal"] ? UIKeyboardTypeDecimalPad
                   : [kind isEqualToString:@"signed"]  ? UIKeyboardTypeNumbersAndPunctuation
                   : [kind isEqualToString:@"phone"]   ? UIKeyboardTypePhonePad
                   : [kind isEqualToString:@"url"]     ? UIKeyboardTypeURL
                   : [kind isEqualToString:@"email"]   ? UIKeyboardTypeEmailAddress
                   : [kind isEqualToString:@"ascii"]   ? UIKeyboardTypeASCIICapable
                                                       : UIKeyboardTypeDefault;
  t.returnKeyType = [action isEqualToString:@"go"]       ? UIReturnKeyGo
                    : [action isEqualToString:@"search"] ? UIReturnKeySearch
                    : [action isEqualToString:@"send"]   ? UIReturnKeySend
                    : [action isEqualToString:@"next"]   ? UIReturnKeyNext
                    : [action isEqualToString:@"done"]   ? UIReturnKeyDone
                                                         : UIReturnKeyDefault;
  NSString* caps = is[@"caps"];
  t.autocapitalizationType = [caps isEqualToString:@"sentences"]    ? UITextAutocapitalizationTypeSentences
                             : [caps isEqualToString:@"words"]      ? UITextAutocapitalizationTypeWords
                             : [caps isEqualToString:@"characters"] ? UITextAutocapitalizationTypeAllCharacters
                                                                    : UITextAutocapitalizationTypeNone;
  t.autocorrectionType = corrects ? UITextAutocorrectionTypeDefault : UITextAutocorrectionTypeNo;
  t.spellCheckingType = corrects ? UITextSpellCheckingTypeDefault : UITextSpellCheckingTypeNo;
  t.inlinePredictionType = UITextInlinePredictionTypeNo;  // (it would be in the text view only)
  // Android keyboards write what is typed.
  t.smartQuotesType = UITextSmartQuotesTypeNo;
  t.smartDashesType = UITextSmartDashesTypeNo;
  t.smartInsertDeleteType = UITextSmartInsertDeleteTypeNo;
  t.textContentType = is[@"content"] ? ContentType(is[@"content"]) : nil;

  UIView* over = nil;
  if (UIDevice.currentDevice.userInterfaceIdiom == UIUserInterfaceIdiomPhone && !is[@"secret"] &&
      (t.keyboardType == UIKeyboardTypeNumberPad || t.keyboardType == UIKeyboardTypeDecimalPad || t.keyboardType == UIKeyboardTypePhonePad)) {
    UIBarButtonItem* space = [[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemFlexibleSpace target:nil action:nil];
    UIBarButtonItem* does =
        is[@"label"] ? [[UIBarButtonItem alloc] initWithTitle:is[@"label"] style:UIBarButtonItemStyleDone target:k action:@selector(action)]
                     : [[UIBarButtonItem alloc] initWithBarButtonSystemItem:UIBarButtonSystemItemDone target:k action:@selector(away)];
    k->bar.items = @[ space, does ];
    over = k->bar;
  }
  k->text.inputAccessoryView = over;
  g_active = true;
  if (!input.isFirstResponder) {
    g_setting = true;  // (whatever it still holds)
    [input becomeFirstResponder];
    g_setting = false;
  } else if (another || ![editor isEqualToString:g_editor]) {
    [input reloadInputViews];
  }
  g_editor = editor;
}

/// (HostIme, any thread) An Android editor wants the keyboard, such a one; null: none does.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_keyboard(const char* editor) {
  NSString* s = editor ? @(editor) : nil;
  dispatch_async(dispatch_get_main_queue(), ^{
    NSLog(@"andropkg: keyboard %@", s ?: @"hidden");
    if (s) {
      Show(s);
    } else {
      g_active = false;
      [g_view endEditing:YES];  // (a web page's text field, too)
      [g_otherwise becomeFirstResponder];
    }
  });
}

/// (HostIme, any thread) The text around the cursor, as the app has it.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_text(int version, const char16_t* text, int length,
                                                                               int start, int end) {
  NSString* s = [NSString stringWithCharacters:reinterpret_cast<const unichar*>(text) length:NSUInteger(length)];
  dispatch_async(dispatch_get_main_queue(), ^{
    UIView<UITextInput>* v = g_input;
    g_setting = true;
    UITextRange* all = [v textRangeFromPosition:v.beginningOfDocument toPosition:v.endOfDocument];
    if (![[v textInRange:all] ?: @"" isEqualToString:s] || v.markedTextRange) {
      static_cast<UITextView*>(v).text = s;  // (or the UITextField's)
      [v.undoManager removeAllActions];
    }
    UITextPosition* a = [v positionFromPosition:v.beginningOfDocument offset:start];
    UITextPosition* b = [v positionFromPosition:v.beginningOfDocument offset:end];
    if (a && b) v.selectedTextRange = [v textRangeFromPosition:a toPosition:b];
    g_setting = false;
    g_version = version;
  });
}

/// (The test script's "ime ...", see runtime/graphics/ime.cc) The user types, into the real text view.
extern "C" __attribute__((visibility("default"), used)) void andropkg_host_type(const char* command) {
  NSString* c = @(command);
  dispatch_async(dispatch_get_main_queue(), ^{
    UIView<UITextInput>* v = g_input;
    NSRange space = [c rangeOfString:@" "];
    NSString* op = space.location == NSNotFound ? c : [c substringToIndex:space.location];
    NSString* arg = space.location == NSNotFound ? @"" : [c substringFromIndex:NSMaxRange(space)];
    auto before = [&](NSInteger n) {
      UITextPosition* to = v.selectedTextRange.start;
      return [v textRangeFromPosition:[v positionFromPosition:to offset:-n] ?: v.beginningOfDocument toPosition:to];
    };
    if ([op isEqualToString:@"type"]) {
      [v insertText:arg];
    } else if ([op isEqualToString:@"enter"]) {
      if (g_newline) [v insertText:@"\n"]; else Enter();
    } else if ([op isEqualToString:@"back"]) {
      for (NSInteger i = arg.integerValue; i > 0; i -= 2) [v deleteBackward];  // (tests: 1, or a pair for an emoji)
    } else if ([op isEqualToString:@"correct"]) {
      NSRange comma = [arg rangeOfString:@","];
      [v replaceRange:before(arg.integerValue) withText:[arg substringFromIndex:NSMaxRange(comma)]];
    } else if ([op isEqualToString:@"mark"]) {
      [v setMarkedText:arg selectedRange:NSMakeRange(arg.length, 0)];
    } else if ([op isEqualToString:@"unmark"]) {
      [v unmarkText];
    } else if ([op isEqualToString:@"select"]) {
      NSArray<NSString*>* ends = [arg componentsSeparatedByString:@","];
      v.selectedTextRange = [v textRangeFromPosition:[v positionFromPosition:v.beginningOfDocument offset:ends[0].integerValue]
                                          toPosition:[v positionFromPosition:v.beginningOfDocument offset:ends[1].integerValue]];
    } else if ([op isEqualToString:@"away"]) {
      [g_keyboard away];
    }
  });
}
