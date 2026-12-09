#import "CallViewUI.h"
#import <Lynx/LynxPropsProcessor.h>

static void (^sSlotsChanged)(void) = nil;
static NSHashTable<LNKCallViewUI *> *sSlots = nil;
static NSUInteger sNextOrder = 1;
static BOOL sNotifyPending = NO;

/// Coalesce change notifications into one call on the next main-queue turn.
static void LNKCallSlotsNotify(void) {
  dispatch_block_t schedule = ^{
    if (sNotifyPending) return;
    sNotifyPending = YES;
    dispatch_async(dispatch_get_main_queue(), ^{
      sNotifyPending = NO;
      void (^block)(void) = sSlotsChanged;
      if (block) block();
    });
  };
  if ([NSThread isMainThread]) schedule(); else dispatch_async(dispatch_get_main_queue(), schedule);
}

/// Host view of a slot: reports window moves and size changes. Clear, no touches of its own (the call page
/// handles taps on its Lynx views; the WKWebView inside never takes touches either).
@interface LNKCallSlotHostView : UIView
@end

@implementation LNKCallSlotHostView
- (void)didMoveToWindow {
  [super didMoveToWindow];
  LNKCallSlotsNotify();
}
- (void)layoutSubviews {
  [super layoutSubviews];
  LNKCallSlotsNotify();
}
@end

@interface LNKCallViewUI ()
- (NSUInteger)slotOrder;
@end

@implementation LNKCallViewUI {
  BOOL _local;
  uint32_t _uid;
  NSUInteger _order;
}

- (UIView *)createView {
  LNKCallSlotHostView *view = [LNKCallSlotHostView new];
  view.clipsToBounds = YES;
  view.backgroundColor = UIColor.clearColor;
  view.opaque = NO;
  return view;
}

- (BOOL)isLocalSlot { return _local; }
- (uint32_t)remoteUid { return _uid; }
- (UIView *)slotView { return self.view; }

LYNX_PROP_SETTER("local", setLocal, BOOL) {
  if (_local == value) return;
  _local = value;
  [self bindSlot];
}
LYNX_PROP_SETTER("uid", setUid, NSNumber *) {
  uint32_t next = value.unsignedIntValue;
  if (_uid == next) return;
  _uid = next;
  [self bindSlot];
}
LYNX_PROP_SETTER("bind", setBind, NSString *) { [self bindSlot]; }

- (void)bindSlot {
  if (!sSlots) sSlots = [NSHashTable weakObjectsHashTable];
  if (!_local && _uid == 0) {
    [sSlots removeObject:self];
  } else if (![sSlots containsObject:self]) {
    _order = sNextOrder++;
    [sSlots addObject:self];
  }
  LNKCallSlotsNotify();
}

- (void)frameDidChange {
  [super frameDidChange];
  LNKCallSlotsNotify();
}

- (NSUInteger)slotOrder { return _order; }

// The weak table drops this slot by itself; only tell the host to look again.
- (void)dealloc { LNKCallSlotsNotify(); }
@end

@implementation LNKCallSlots
+ (void (^)(void))onChange { return sSlotsChanged; }
+ (void)setOnChange:(void (^)(void))onChange { sSlotsChanged = [onChange copy]; }

+ (NSArray<LNKCallViewUI *> *)bound {
  NSArray<LNKCallViewUI *> *all = sSlots.allObjects ?: @[];
  return [all sortedArrayUsingComparator:^NSComparisonResult(LNKCallViewUI *a, LNKCallViewUI *b) {
    NSUInteger x = [a slotOrder], y = [b slotOrder];
    return x < y ? NSOrderedAscending : x > y ? NSOrderedDescending : NSOrderedSame;
  }];
}
@end
