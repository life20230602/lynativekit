#import "ScanCameraUI.h"
#import <AVFoundation/AVFoundation.h>
#import <Lynx/LynxPropsProcessor.h>

static void (^sOnQrCodeDetected)(NSString *text) = nil;
static __weak LNKScanCameraUI *sActiveInstance = nil;

@interface LNKScanPreviewHostView : UIView
@property (nonatomic, strong, readonly) AVCaptureVideoPreviewLayer *previewLayer;
@property (nonatomic, copy, nullable) void (^onWindowChanged)(BOOL attached);
@end

@implementation LNKScanPreviewHostView
+ (Class)layerClass {
  return [AVCaptureVideoPreviewLayer class];
}
- (AVCaptureVideoPreviewLayer *)previewLayer {
  return (AVCaptureVideoPreviewLayer *)self.layer;
}
- (void)didMoveToWindow {
  [super didMoveToWindow];
  if (self.onWindowChanged) {
    self.onWindowChanged(self.window != nil);
  }
}
@end

@interface LNKScanCameraUI () <AVCaptureMetadataOutputObjectsDelegate>
@end

@implementation LNKScanCameraUI {
  dispatch_queue_t _sessionQueue;
  AVCaptureSession *_session;
  BOOL _configured;
  BOOL _activeProp;
  BOOL _torchProp;
  BOOL _attached;
  BOOL _foreground;
  NSString *_lastText;
  CFAbsoluteTime _lastEmitAt;
}

+ (void (^)(NSString *))onCodeDetected {
  return sOnQrCodeDetected;
}

+ (void)setOnQrCodeDetected:(void (^)(NSString *))onCodeDetected {
  sOnQrCodeDetected = [onCodeDetected copy];
}

+ (BOOL)canFlash {
  AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithMediaType:AVMediaTypeVideo];
  return device != nil && device.hasTorch;
}

+ (BOOL)setFlash:(BOOL)enabled {
  AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithMediaType:AVMediaTypeVideo];
  if (!device || !device.hasTorch) return NO;
  LNKScanCameraUI *current = sActiveInstance;
  if (current) {
    [current applyTorch:enabled];
    return YES;
  }
  NSError *error = nil;
  if ([device lockForConfiguration:&error]) {
    AVCaptureTorchMode target = enabled ? AVCaptureTorchModeOn : AVCaptureTorchModeOff;
    if ([device isTorchModeSupported:target]) {
      device.torchMode = target;
    }
    [device unlockForConfiguration];
    return YES;
  }
  return NO;
}

- (instancetype)init {
  if (self = [super init]) {
    _sessionQueue = dispatch_queue_create("io.lynativekit.scan.camera", DISPATCH_QUEUE_SERIAL);
    _activeProp = YES;
    _torchProp = NO;
    _foreground = YES;
    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(handleWillResignActive) name:UIApplicationWillResignActiveNotification object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(handleDidBecomeActive) name:UIApplicationDidBecomeActiveNotification object:nil];
  }
  return self;
}

- (UIView *)createView {
  LNKScanPreviewHostView *view = [[LNKScanPreviewHostView alloc] initWithFrame:CGRectZero];
  view.backgroundColor = [UIColor blackColor];
  view.clipsToBounds = YES;
  view.previewLayer.videoGravity = AVLayerVideoGravityResizeAspectFill;
  __weak typeof(self) weakSelf = self;
  view.onWindowChanged = ^(BOOL attached) {
    __strong typeof(weakSelf) strongSelf = weakSelf;
    if (!strongSelf) return;
    strongSelf->_attached = attached;
    if (attached) sActiveInstance = strongSelf;
    [strongSelf syncSession];
  };
  return view;
}

LYNX_PROP_SETTER("active", setActive, BOOL) {
  _activeProp = value;
  [self syncSession];
}

LYNX_PROP_SETTER("torch", setTorch, BOOL) {
  _torchProp = value;
  [self applyTorch:value];
}

- (void)handleWillResignActive {
  _foreground = NO;
  [self syncSession];
}

- (void)handleDidBecomeActive {
  _foreground = YES;
  [self syncSession];
}

- (void)applyTorch:(BOOL)enabled {
  _torchProp = enabled;
  dispatch_async(_sessionQueue, ^{
    AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithMediaType:AVMediaTypeVideo];
    if (!device || !device.hasTorch) return;
    NSError *error = nil;
    if ([device lockForConfiguration:&error]) {
      AVCaptureTorchMode target = (enabled && self->_session.isRunning) ? AVCaptureTorchModeOn : AVCaptureTorchModeOff;
      if ([device isTorchModeSupported:target]) {
        device.torchMode = target;
      }
      [device unlockForConfiguration];
    }
  });
}

- (void)syncSession {
  BOOL shouldRun = _activeProp && _attached && _foreground &&
    [AVCaptureDevice authorizationStatusForMediaType:AVMediaTypeVideo] == AVAuthorizationStatusAuthorized;
  LNKScanPreviewHostView *hostView = (LNKScanPreviewHostView *)self.view;
  dispatch_async(_sessionQueue, ^{
    if (!shouldRun) {
      if (self->_session.isRunning) {
        [self turnOffTorchInSessionQueue];
        [self->_session stopRunning];
      }
      return;
    }
    if (!self->_session) {
      self->_session = [[AVCaptureSession alloc] init];
      if ([self->_session canSetSessionPreset:AVCaptureSessionPresetHigh]) {
        self->_session.sessionPreset = AVCaptureSessionPresetHigh;
      }
    }
    if (!self->_configured) {
      AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithMediaType:AVMediaTypeVideo];
      if (!device) return;
      NSError *error = nil;
      AVCaptureDeviceInput *input = [AVCaptureDeviceInput deviceInputWithDevice:device error:&error];
      if (!input || error || ![self->_session canAddInput:input]) return;
      [self->_session beginConfiguration];
      [self->_session addInput:input];
      AVCaptureMetadataOutput *output = [[AVCaptureMetadataOutput alloc] init];
      if ([self->_session canAddOutput:output]) {
        [self->_session addOutput:output];
        [output setMetadataObjectsDelegate:self queue:dispatch_get_main_queue()];
        if ([output.availableMetadataObjectTypes containsObject:AVMetadataObjectTypeQRCode]) {
          output.metadataObjectTypes = @[AVMetadataObjectTypeQRCode];
        }
      }
      [self->_session commitConfiguration];
      self->_configured = YES;
      dispatch_async(dispatch_get_main_queue(), ^{
        hostView.previewLayer.session = self->_session;
      });
    }
    if (!self->_session.isRunning) {
      [self->_session startRunning];
    }
    if (self->_torchProp) {
      AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithMediaType:AVMediaTypeVideo];
      if (device && device.hasTorch && [device lockForConfiguration:nil]) {
        if ([device isTorchModeSupported:AVCaptureTorchModeOn]) device.torchMode = AVCaptureTorchModeOn;
        [device unlockForConfiguration];
      }
    }
  });
}

- (void)turnOffTorchInSessionQueue {
  AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithMediaType:AVMediaTypeVideo];
  if (device && device.hasTorch && device.torchMode != AVCaptureTorchModeOff) {
    if ([device lockForConfiguration:nil]) {
      if ([device isTorchModeSupported:AVCaptureTorchModeOff]) device.torchMode = AVCaptureTorchModeOff;
      [device unlockForConfiguration];
    }
  }
}

- (void)captureOutput:(AVCaptureOutput *)output
didOutputMetadataObjects:(NSArray<__kindof AVMetadataObject *> *)metadataObjects
       fromConnection:(AVCaptureConnection *)connection {
  for (AVMetadataObject *obj in metadataObjects) {
    if (![obj isKindOfClass:[AVMetadataMachineReadableCodeObject class]]) continue;
    AVMetadataMachineReadableCodeObject *readable = (AVMetadataMachineReadableCodeObject *)obj;
    if (![readable.type isEqualToString:AVMetadataObjectTypeQRCode]) continue;
    NSString *text = readable.stringValue;
    if (text.length == 0) continue;
    CFAbsoluteTime now = CFAbsoluteTimeGetCurrent();
    if ([_lastText isEqualToString:text] && (now - _lastEmitAt) < 0.9) return;
    _lastText = [text copy];
    _lastEmitAt = now;
    void (^callback)(NSString *) = sOnQrCodeDetected;
    if (callback) callback(text);
    return;
  }
}

- (void)dealloc {
  [[NSNotificationCenter defaultCenter] removeObserver:self];
  if (sActiveInstance == self) sActiveInstance = nil;
  AVCaptureSession *session = _session;
  if (session && _sessionQueue) {
    dispatch_async(_sessionQueue, ^{
      AVCaptureDevice *device = [AVCaptureDevice defaultDeviceWithMediaType:AVMediaTypeVideo];
      if (device && device.hasTorch && [device lockForConfiguration:nil]) {
        if ([device isTorchModeSupported:AVCaptureTorchModeOff]) device.torchMode = AVCaptureTorchModeOff;
        [device unlockForConfiguration];
      }
      if (session.isRunning) [session stopRunning];
    });
  }
}

@end
