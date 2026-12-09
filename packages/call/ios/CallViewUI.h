// Video slot for voice / video calls: <agora-video local/> or <agora-video uid=…/>.
#import <UIKit/UIKit.h>
#import <Lynx/LynxUI.h>

NS_ASSUME_NONNULL_BEGIN

/// <agora-video local/> or <agora-video uid=…/>: a video slot. It only reports itself and its position; the Swift
/// RtcWebHost moves its single WKWebView (Agora Web SDK over WebRTC) into the remote slot (remote full size,
/// local picture-in-picture at the local slot's position) or into the local slot when there is no remote one.
/// `bind` is any changing token (e.g. session:uid) so a slot binds again later. Same behaviour as Android CallVideoView.
@interface LNKCallViewUI : LynxUI<UIView *>
@property (nonatomic, readonly) BOOL isLocalSlot;
/// Remote uid (uint32); 0 for none.
@property (nonatomic, readonly) uint32_t remoteUid;
/// The native host view the WKWebView is placed into.
@property (nonatomic, readonly) UIView *slotView;
@end

/// Registry of mounted slots, read by the Swift RtcWebHost (keeps this file free of the Swift header).
@interface LNKCallSlots : NSObject
/// Called on the main thread whenever a slot binds, unbinds, moves to/from a window or changes its frame.
@property (class, nonatomic, copy, nullable) void (^onChange)(void);
/// Bound slots (local, or remote with uid > 0) in binding order, oldest first. Main thread only.
+ (NSArray<LNKCallViewUI *> *)bound;
@end

NS_ASSUME_NONNULL_END
