// andropkg host — iOS's keyboard as the Android app's input method (Keyboard.mm).
#pragma once
#import <UIKit/UIKit.h>

// The keyboard types into the Android app shown in `view`. `pixels` turns a height in the view into
// display pixels; `otherwise` is the first responder while there is no keyboard.
void AndropkgSetUpKeyboard(UIView* view, CGFloat (^pixels)(CGFloat height), UIViewController* otherwise);
