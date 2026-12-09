// Derived from Sparkling (Copyright 2025 The Sparkling Authors, Apache License 2.0); modified for lynativekit.
// See README.md and NOTICE of the @lynativekit/input package for the license notice.

#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

@interface LNKInputColor : NSObject

+ (UIColor *)colorWithHexString:(NSString *)hexString;

+ (nullable UIColor *)colorWithCSSString:(nullable NSString *)cssString;

@end

NS_ASSUME_NONNULL_END
