#import <UIKit/UIKit.h>
#import <Lynx/LynxUI.h>

NS_ASSUME_NONNULL_BEGIN

/// `<qr-camera active="true" torch="false"/>` 实时相机扫码预览视图（AVCaptureSession + AVCaptureMetadataOutput）
@interface LNKScanCameraUI : LynxUI<UIView *>
@property (class, nonatomic, copy, nullable) void (^onCodeDetected)(NSString *text);
+ (BOOL)canFlash;
+ (BOOL)setFlash:(BOOL)enabled;
@end

NS_ASSUME_NONNULL_END
