// andropkg host — keyboards, mice, trackpads, Apple Pencil and game controllers for the Android
// app (InputDevices.mm).
#pragma once
#import <UIKit/UIKit.h>

// " kbd=1 mouse=0": whether there is a keyboard, a mouse or trackpad (HostSettings.java).
NSString* AndropkgInputSettings(void);
// Follows what comes and goes; `changed` is called when AndropkgInputSettings changes.
void AndropkgWatchInputDevices(void (^changed)(void));
// Keys of a hardware keyboard go to the Android app. Returns those that iOS is to have: all that
// write text, while `typing` into an Android text field (in the user's layout, with dead keys).
NSSet<UIPress*>* AndropkgSendPresses(NSSet<UIPress*>* presses, BOOL down, BOOL typing);
// A touch by a mouse or trackpad's pointer, or a pencil, at `p` (display pixels); action as in
// MotionEvent. NO: it is a finger's.
BOOL AndropkgSendPointer(UITouch* touch, UIEvent* event, int action, CGPoint p);
// The pointer over the view and its wheel; `pixels` turns a point of the view into display pixels.
void AndropkgFollowPointer(UIView* view, CGPoint (^pixels)(CGPoint p));
