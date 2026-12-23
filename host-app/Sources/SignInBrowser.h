// andropkg host — a browser for sign-in pages that return to the app through a web link (an
// https App Link). iOS gives such links only to apps that the website names, so Safari would go
// on to the website instead of coming back.
#import <UIKit/UIKit.h>

// Shows `url`; `done` gets the link that is the app's, or nil when the user closes the browser.
@interface AndropkgSignInBrowser : UIViewController
- (instancetype)initWithURL:(NSURL*)url done:(void (^)(NSString* link))done;
@end
