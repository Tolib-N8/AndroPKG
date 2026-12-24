// andropkg host — the phone's network (PhoneNetwork.mm).
#import <Foundation/Foundation.h>

/// Calls `changed` with the network, now and whenever it is another one (on a queue of its own):
/// "net=wifi,if=en0,ip=192.168.1.5/24,gw=192.168.1.1,dns=192.168.1.1" or "net=none".
void AndropkgWatchNetwork(void (^changed)(NSString* net));
