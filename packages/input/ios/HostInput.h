// Derived from Sparkling (Copyright 2025 The Sparkling Authors, Apache License 2.0); modified for lynativekit.
// See README.md and NOTICE of the @lynativekit/input package for the license notice.

#import <Lynx/LynxUI.h>

@interface LNKTextField : UITextField

@property(nonatomic, assign) UIEdgeInsets padding;
@property(nonatomic, copy, nullable) dispatch_block_t onUnmarkText;

@end

@interface LNKInput : LynxUI <LNKTextField *> <UITextFieldDelegate>

/// When YES, type="password" turns on the native secureTextEntry. Default NO: the text is not masked natively and the
/// page draws its own mask over a transparent text layer. Set before inputs are created.
@property(class, nonatomic, assign) BOOL nativeSecureTextEntry;

@end

@interface LNKTextArea : LynxUI <UITextView *> <UITextViewDelegate>

@end
