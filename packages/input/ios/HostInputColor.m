// Derived from Sparkling (Copyright 2025 The Sparkling Authors, Apache License 2.0); modified for lynativekit.
// See README.md and NOTICE of the @lynativekit/input package for the license notice.

#import "HostInputColor.h"

@implementation LNKInputColor

static BOOL LNKScanComponent(NSString *raw, double scale, CGFloat *outValue) {
  NSString *token = [raw stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
  if (token.length == 0) {
    return NO;
  }
  BOOL isPercent = [token hasSuffix:@"%"];
  if (isPercent) {
    token = [[token substringToIndex:token.length - 1]
        stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if (token.length == 0) {
      return NO;
    }
  }
  NSScanner *scanner = [NSScanner scannerWithString:token];
  double number = 0.0;
  if (![scanner scanDouble:&number] || !scanner.isAtEnd) {
    return NO;
  }
  double normalized = isPercent ? (number / 100.0) : (number / scale);
  if (normalized < 0.0) normalized = 0.0;
  if (normalized > 1.0) normalized = 1.0;
  *outValue = (CGFloat)normalized;
  return YES;
}

+ (nullable UIColor *)colorWithCSSString:(nullable NSString *)cssString
{
  if (!cssString || ![cssString isKindOfClass:[NSString class]]) {
    return nil;
  }
  NSString *trimmed = [cssString stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
  if (trimmed.length == 0) {
    return nil;
  }
  NSString *lower = [trimmed lowercaseString];
  if ([lower isEqualToString:@"transparent"]) {
    return [UIColor clearColor];
  }
  if ([lower isEqualToString:@"black"]) return [UIColor blackColor];
  if ([lower isEqualToString:@"white"]) return [UIColor whiteColor];
  if ([lower isEqualToString:@"red"]) return [UIColor redColor];
  if ([lower isEqualToString:@"green"]) return [UIColor colorWithRed:0.0 green:128.0 / 255.0 blue:0.0 alpha:1.0];
  if ([lower isEqualToString:@"blue"]) return [UIColor blueColor];

  if (([lower hasPrefix:@"rgb("] || [lower hasPrefix:@"rgba("]) && [lower hasSuffix:@")"]) {
    NSRange openParen = [lower rangeOfString:@"("];
    NSString *inner = [lower substringWithRange:NSMakeRange(openParen.location + 1, lower.length - openParen.location - 2)];
    NSArray<NSString *> *rgbTokens = nil;
    NSString *alphaToken = nil;
    if ([inner containsString:@","]) {
      NSArray<NSString *> *parts = [inner componentsSeparatedByString:@","];
      if (parts.count != 3 && parts.count != 4) {
        return nil;
      }
      rgbTokens = @[ parts[0], parts[1], parts[2] ];
      if (parts.count == 4) {
        alphaToken = parts[3];
      }
    } else {
      NSArray<NSString *> *slashParts = [inner componentsSeparatedByString:@"/"];
      if (slashParts.count > 2) {
        return nil;
      }
      NSMutableArray<NSString *> *spaceTokens = [NSMutableArray array];
      for (NSString *piece in [slashParts[0] componentsSeparatedByCharactersInSet:[NSCharacterSet whitespaceCharacterSet]]) {
        if (piece.length > 0) {
          [spaceTokens addObject:piece];
        }
      }
      if (spaceTokens.count == 3) {
        rgbTokens = spaceTokens;
        if (slashParts.count == 2) {
          alphaToken = slashParts[1];
        }
      } else if (spaceTokens.count == 4 && slashParts.count == 1) {
        rgbTokens = @[ spaceTokens[0], spaceTokens[1], spaceTokens[2] ];
        alphaToken = spaceTokens[3];
      } else {
        return nil;
      }
    }
    CGFloat red = 0.0, green = 0.0, blue = 0.0, alpha = 1.0;
    if (!LNKScanComponent(rgbTokens[0], 255.0, &red) ||
        !LNKScanComponent(rgbTokens[1], 255.0, &green) ||
        !LNKScanComponent(rgbTokens[2], 255.0, &blue)) {
      return nil;
    }
    if (alphaToken != nil && !LNKScanComponent(alphaToken, 1.0, &alpha)) {
      return nil;
    }
    if (alpha <= 0.0) {
      return [UIColor clearColor];
    }
    return [UIColor colorWithRed:red green:green blue:blue alpha:alpha];
  }

  NSString *hex = [lower hasPrefix:@"#"] ? [lower substringFromIndex:1] : lower;
  if (hex.length != 3 && hex.length != 4 && hex.length != 6 && hex.length != 8) {
    return nil;
  }
  NSCharacterSet *nonHex = [[NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"] invertedSet];
  if ([hex rangeOfCharacterFromSet:nonHex].location != NSNotFound) {
    return nil;
  }

  unsigned int hexValue = 0;
  NSScanner *scanner = [NSScanner scannerWithString:hex];
  if (![scanner scanHexInt:&hexValue] || !scanner.isAtEnd) {
    return nil;
  }

  CGFloat red = 0.0, green = 0.0, blue = 0.0, alpha = 1.0;
  if (hex.length == 3) {
    red = (((hexValue >> 8) & 0xF) * 17) / 255.0;
    green = (((hexValue >> 4) & 0xF) * 17) / 255.0;
    blue = ((hexValue & 0xF) * 17) / 255.0;
  } else if (hex.length == 4) {
    red = (((hexValue >> 12) & 0xF) * 17) / 255.0;
    green = (((hexValue >> 8) & 0xF) * 17) / 255.0;
    blue = (((hexValue >> 4) & 0xF) * 17) / 255.0;
    alpha = ((hexValue & 0xF) * 17) / 255.0;
  } else if (hex.length == 6) {
    red = ((hexValue >> 16) & 0xFF) / 255.0;
    green = ((hexValue >> 8) & 0xFF) / 255.0;
    blue = (hexValue & 0xFF) / 255.0;
  } else {
    red = ((hexValue >> 24) & 0xFF) / 255.0;
    green = ((hexValue >> 16) & 0xFF) / 255.0;
    blue = ((hexValue >> 8) & 0xFF) / 255.0;
    alpha = (hexValue & 0xFF) / 255.0;
  }

  if (alpha <= 0.0) {
    return [UIColor clearColor];
  }
  return [UIColor colorWithRed:red green:green blue:blue alpha:alpha];
}

+ (UIColor *)colorWithHexString:(NSString *)hexString
{
  return [self colorWithCSSString:hexString] ?: [UIColor clearColor];
}

@end
