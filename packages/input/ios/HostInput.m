// Derived from Sparkling (Copyright 2025 The Sparkling Authors, Apache License 2.0); modified for lynativekit.
// See README.md and NOTICE of the @lynativekit/input package for the license notice.

#import "HostInput.h"
#import <Lynx/LynxComponentRegistry.h>
#import <Lynx/LynxPropsProcessor.h>
#import <Lynx/LynxUIOwner.h>
#import "HostInputColor.h"

static void LNKClearUndoManager(NSUndoManager *undoManager) {
  if (!undoManager) {
    return;
  }
  // Clearing the stack during undo / redo crashes inside UIKit, so it is deferred to the next main-loop turn.
  if (undoManager.isUndoing || undoManager.isRedoing) {
    dispatch_async(dispatch_get_main_queue(), ^{
      [undoManager removeAllActions];
    });
  } else {
    [undoManager removeAllActions];
  }
}

// LNKInput.nativeSecureTextEntry: off by default, so type="password" only changes the keyboard and the page draws its
// own mask over transparent text.
static BOOL gLNKNativeSecureTextEntry = NO;

static NSString *LNKTruncateToMaxLength(NSString *text, NSInteger maxLength) {
  if (!text || maxLength <= 0 || (NSInteger)text.length <= maxLength) {
    return text ?: @"";
  }
  NSUInteger limit = (NSUInteger)maxLength;
  NSRange composed = [text rangeOfComposedCharacterSequenceAtIndex:limit];
  if (composed.location < limit && NSMaxRange(composed) > limit) {
    limit = composed.location;
  }
  return [text substringToIndex:limit];
}

// input-filter semantics: every character matching the pattern is deleted (for example "[^0-9]" keeps digits only), as on Android.
static NSString *LNKRemoveRegexMatches(NSString *text, NSRegularExpression *regex) {
  if (!regex || text.length == 0) {
    return text ?: @"";
  }
  return [regex stringByReplacingMatchesInString:text options:0 range:NSMakeRange(0, text.length) withTemplate:@""];
}

// Filters one insertion; nil means accept as is. The whole text after the insertion is evaluated so anchored rules such as
// "^\\s" work; if a match would touch existing text outside the insertion, only the inserted part is filtered. range must be valid.
static NSString *LNKFilterInsertion(NSRegularExpression *regex, NSString *current, NSRange range, NSString *insert) {
  if (!regex || insert.length == 0) {
    return nil;
  }
  NSString *prefix = [current substringToIndex:range.location];
  NSString *suffix = [current substringFromIndex:NSMaxRange(range)];
  NSString *full = [[prefix stringByAppendingString:insert] stringByAppendingString:suffix];
  NSString *cleaned = LNKRemoveRegexMatches(full, regex);
  if ([cleaned isEqualToString:full]) {
    return nil;
  }
  if (cleaned.length >= prefix.length + suffix.length && [cleaned hasPrefix:prefix] && [cleaned hasSuffix:suffix]) {
    NSString *kept = [cleaned substringWithRange:NSMakeRange(prefix.length, cleaned.length - prefix.length - suffix.length)];
    return [kept isEqualToString:insert] ? nil : kept;
  }
  NSString *segment = LNKRemoveRegexMatches(insert, regex);
  return [segment isEqualToString:insert] ? nil : segment;
}

@interface LNKComposableTextView : UITextView
@property(nonatomic, copy, nullable) dispatch_block_t onUnmarkText;
@end

@implementation LNKComposableTextView

- (void)unmarkText {
  BOOL hadMarked = (self.markedTextRange != nil);
  [super unmarkText];
  if (hadMarked && self.markedTextRange == nil && self.onUnmarkText) {
    self.onUnmarkText();
  }
}

@end

@implementation LNKTextField

- (UIEditingInteractionConfiguration)editingInteractionConfiguration API_AVAILABLE(ios(13.0)) {
  return UIEditingInteractionConfigurationNone;
}

- (void)setPadding:(UIEdgeInsets)padding {
  _padding = padding;
  [self setNeedsLayout];
}

- (void)unmarkText {
  BOOL hadMarked = (self.markedTextRange != nil);
  [super unmarkText];
  if (hadMarked && self.markedTextRange == nil && self.onUnmarkText) {
    self.onUnmarkText();
  }
}

- (CGRect)textRectForBounds:(CGRect)bounds {
  CGFloat x = self.padding.left;
  CGFloat y = self.padding.top;
  CGFloat width = MAX(0, bounds.size.width - self.padding.left - self.padding.right);
  CGFloat height = MAX(0, bounds.size.height - self.padding.top - self.padding.bottom);

  return CGRectMake(x, y, width, height);
}

- (CGRect)editingRectForBounds:(CGRect)bounds {
  return [self textRectForBounds:bounds];
}
@end

@interface LynxUI (LNKInputStyle)
- (void)setFontSize:(CGFloat)value requestReset:(BOOL)requestReset;
- (void)setCaretColor:(NSString *)value requestReset:(BOOL)requestReset;
@end

static UIFont *LNKInputFont(CGFloat size, NSUInteger weight) {
  CGFloat point = size > 0 ? size : 14;
  UIFontWeight fontWeight = UIFontWeightRegular;
  switch (weight) {
    case 1:
    case 8:
    case 9:
    case 10: fontWeight = UIFontWeightBold; break;
    case 2: fontWeight = UIFontWeightUltraLight; break;
    case 3: fontWeight = UIFontWeightThin; break;
    case 4: fontWeight = UIFontWeightLight; break;
    case 6: fontWeight = UIFontWeightMedium; break;
    case 7: fontWeight = UIFontWeightSemibold; break;
    default: break;
  }
  return [UIFont systemFontOfSize:point weight:fontWeight];
}

@implementation LNKInput {
  UIColor *_textColor;
  UIColor *_caretColor;
  UIColor *_placeholderColor;
  CGFloat _fontSize;
  NSUInteger _fontWeight;
  CGFloat _placeholderFontSize;
  NSUInteger _placeholderFontWeight;
  NSInteger _maxLength;
  BOOL _wasComposing;
  NSString *_inputType;
  NSString *_inputFilterPattern;
  NSRegularExpression *_inputFilterRegex;
  BOOL _disabled;
  BOOL _defaultValueApplied;
}

+ (BOOL)nativeSecureTextEntry {
  return gLNKNativeSecureTextEntry;
}

+ (void)setNativeSecureTextEntry:(BOOL)nativeSecureTextEntry {
  gLNKNativeSecureTextEntry = nativeSecureTextEntry;
}

- (void)dealloc {
  [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (UITextField *)createView {
  LNKTextField *textField = [[LNKTextField alloc] init];
  textField.autoresizesSubviews = NO;
  textField.clipsToBounds = YES;
  textField.delegate = self;
  // type="password" keeps secureTextEntry off unless LNKInput.nativeSecureTextEntry is YES (see applyKeyboardType).
  textField.secureTextEntry = NO;
  _fontSize = 14;
  _maxLength = NSIntegerMax;
  _inputType = @"text";
  textField.font = LNKInputFont(_fontSize, 0);
  __weak typeof(self) weakSelf = self;
  textField.onUnmarkText = ^{
    __strong typeof(weakSelf) strongSelf = weakSelf;
    [strongSelf handleInputUnmarkText];
  };
  [[NSNotificationCenter defaultCenter] addObserver:self
                                           selector:@selector(textFieldDidChange:)
                                               name:UITextFieldTextDidChangeNotification
                                             object:textField];

  return textField;
}

- (void)layoutDidFinished {
  self.view.padding = self.padding;
}

// Text written by the element itself goes through input-filter and maxlength (as Android setText goes through InputFilter).
- (NSString *)sanitizedText:(NSString *)text {
  NSString *next = LNKRemoveRegexMatches(text ?: @"", _inputFilterRegex);
  if (_maxLength > 0 && _maxLength < NSIntegerMax && (NSInteger)next.length > _maxLength) {
    next = LNKTruncateToMaxLength(next, _maxLength);
  }
  return next;
}

LYNX_PROP_SETTER("value", setValue, NSString *) {
  NSString *next = [self sanitizedText:(requestReset ? @"" : (value ?: @""))];
  BOOL changed = ![next isEqualToString:(self.view.text ?: @"")];
  self.view.text = next;
  if (changed) {
    LNKClearUndoManager(self.view.undoManager);
  }
  _wasComposing = (self.view.markedTextRange != nil);
}

// Lynx 4.0 default-value: written once, only while the input is empty; never overwrites existing text.
LYNX_PROP_SETTER("default-value", setDefaultValue, NSString *) {
  if (requestReset || _defaultValueApplied || ![value isKindOfClass:[NSString class]] || value.length == 0) {
    return;
  }
  _defaultValueApplied = YES;
  if ((self.view.text ?: @"").length > 0) {
    return;
  }
  NSString *next = [self sanitizedText:value];
  self.view.text = next;
  LNKClearUndoManager(self.view.undoManager);
  _wasComposing = (self.view.markedTextRange != nil);
}

LYNX_PROP_SETTER("maxlength", setMaxLength, NSInteger) {
  // undefined / 0 / negative values must not lock the input: non-positive or reset means no limit.
  _maxLength = (!requestReset && value > 0) ? value : NSIntegerMax;
}

// Lynx input types: text / number / digit / tel / email / password.
// password switches the keyboard and input traits; the text is masked natively only when LNKInput.nativeSecureTextEntry is YES.
- (void)applyKeyboardType {
  UITextField *field = self.view;
  NSString *type = _inputType ?: @"text";
  UIKeyboardType keyboard = UIKeyboardTypeDefault;
  BOOL plain = NO;
  if ([type isEqualToString:@"number"]) {
    keyboard = UIKeyboardTypeNumberPad;
  } else if ([type isEqualToString:@"digit"]) {
    keyboard = UIKeyboardTypeDecimalPad;
  } else if ([type isEqualToString:@"tel"]) {
    keyboard = UIKeyboardTypePhonePad;
  } else if ([type isEqualToString:@"email"]) {
    keyboard = UIKeyboardTypeASCIICapable;
  } else if ([type isEqualToString:@"password"]) {
    keyboard = [_inputFilterPattern isEqualToString:@"[^0-9]"] ? UIKeyboardTypeNumberPad : UIKeyboardTypeASCIICapable;
  } else {
    plain = YES;
  }
  UITextAutocapitalizationType capitalization = plain ? UITextAutocapitalizationTypeSentences : UITextAutocapitalizationTypeNone;
  UITextAutocorrectionType correction = plain ? UITextAutocorrectionTypeDefault : UITextAutocorrectionTypeNo;
  UITextSpellCheckingType spelling = plain ? UITextSpellCheckingTypeDefault : UITextSpellCheckingTypeNo;
  UITextSmartQuotesType quotes = plain ? UITextSmartQuotesTypeDefault : UITextSmartQuotesTypeNo;
  UITextSmartDashesType dashes = plain ? UITextSmartDashesTypeDefault : UITextSmartDashesTypeNo;
  BOOL secure = gLNKNativeSecureTextEntry && [type isEqualToString:@"password"];
  BOOL changed = field.secureTextEntry != secure || field.keyboardType != keyboard || field.autocapitalizationType != capitalization ||
                 field.autocorrectionType != correction || field.spellCheckingType != spelling ||
                 field.smartQuotesType != quotes || field.smartDashesType != dashes;
  if (!changed) {
    return;
  }
  field.secureTextEntry = secure;
  field.keyboardType = keyboard;
  field.autocapitalizationType = capitalization;
  field.autocorrectionType = correction;
  field.spellCheckingType = spelling;
  field.smartQuotesType = quotes;
  field.smartDashesType = dashes;
  // Switching while focused (for example showing / hiding a password) refreshes the keyboard without losing focus.
  if ([field isFirstResponder]) {
    [field reloadInputViews];
  }
}

LYNX_PROP_SETTER("type", setType, NSString *) {
  NSString *raw = (!requestReset && [value isKindOfClass:[NSString class]])
    ? [[value stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]] lowercaseString]
    : @"";
  NSArray<NSString *> *known = @[ @"number", @"digit", @"tel", @"email", @"password" ];
  _inputType = [known containsObject:raw] ? raw : @"text";
  [self applyKeyboardType];
}

LYNX_PROP_SETTER("confirm-type", setConfirmType, NSString *) {
  NSString *raw = (!requestReset && [value isKindOfClass:[NSString class]]) ? [value lowercaseString] : @"";
  UIReturnKeyType next = UIReturnKeyDefault;
  if ([raw isEqualToString:@"send"]) {
    next = UIReturnKeySend;
  } else if ([raw isEqualToString:@"search"]) {
    next = UIReturnKeySearch;
  } else if ([raw isEqualToString:@"go"]) {
    next = UIReturnKeyGo;
  } else if ([raw isEqualToString:@"done"]) {
    next = UIReturnKeyDone;
  } else if ([raw isEqualToString:@"next"]) {
    next = UIReturnKeyNext;
  }
  if (self.view.returnKeyType == next) {
    return;
  }
  self.view.returnKeyType = next;
  if ([self.view isFirstResponder]) {
    [self.view reloadInputViews];
  }
}

LYNX_PROP_SETTER("disabled", setDisabled, BOOL) {
  _disabled = requestReset ? NO : value;
  self.view.enabled = !_disabled;
}

LYNX_PROP_SETTER("input-filter", setInputFilter, NSString *) {
  NSString *pattern = (!requestReset && [value isKindOfClass:[NSString class]] && value.length > 0) ? value : nil;
  if ((pattern == nil && _inputFilterPattern == nil) || [pattern isEqualToString:_inputFilterPattern]) {
    return;
  }
  _inputFilterPattern = [pattern copy];
  NSError *error = nil;
  // An invalid pattern is ignored (nil regex means no filter); never throws.
  _inputFilterRegex = pattern ? [NSRegularExpression regularExpressionWithPattern:pattern options:0 error:&error] : nil;
  if (error) {
    _inputFilterRegex = nil;
  }
  // input-filter takes part in choosing the password keyboard (numeric password), so refresh the keyboard.
  [self applyKeyboardType];
  // Existing text is re-run through the new rules; not while composing, so the IME is not interrupted.
  if (self.view.markedTextRange == nil) {
    NSString *current = self.view.text ?: @"";
    NSString *next = [self sanitizedText:current];
    if (![next isEqualToString:current]) {
      self.view.text = next;
      LNKClearUndoManager(self.view.undoManager);
    }
  }
}

static BOOL LNKIsCaretResetString(NSString *value) {
  if (!value || ![value isKindOfClass:[NSString class]]) {
    return YES;
  }
  NSString *trimmed = [value stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
  if (trimmed.length == 0) {
    return YES;
  }
  return [trimmed caseInsensitiveCompare:@"auto"] == NSOrderedSame ||
         [trimmed caseInsensitiveCompare:@"initial"] == NSOrderedSame ||
         [trimmed caseInsensitiveCompare:@"unset"] == NSOrderedSame ||
         [trimmed caseInsensitiveCompare:@"inherit"] == NSOrderedSame;
}

- (void)applyCaretStyle {
  if (_caretColor != nil) {
    self.view.tintColor = CGColorGetAlpha(_caretColor.CGColor) <= 0.0 ? [UIColor clearColor] : _caretColor;
    return;
  }
  if (_textColor != nil && CGColorGetAlpha(_textColor.CGColor) <= 0.0) {
    self.view.tintColor = [UIColor clearColor];
    return;
  }
  self.view.tintColor = nil;
}

- (void)applyFieldStyle {
  if (_fontSize <= 0) _fontSize = 14;
  self.view.font = LNKInputFont(_fontSize, _fontWeight);
  if (_textColor) self.view.textColor = _textColor;
  [self applyCaretStyle];
  UIColor *hint = _placeholderColor;
  if (!hint && _textColor && CGColorGetAlpha(_textColor.CGColor) > 0.01) hint = [_textColor colorWithAlphaComponent:0.62];
  if (!hint) return;
  CGFloat hintSize = _placeholderFontSize > 0 ? _placeholderFontSize : _fontSize;
  NSUInteger hintWeight = _placeholderFontSize > 0 ? _placeholderFontWeight : _fontWeight;
  self.view.attributedPlaceholder = [[NSAttributedString alloc] initWithString:self.view.placeholder ?: @""
    attributes:@{ NSForegroundColorAttributeName: hint, NSFontAttributeName: LNKInputFont(hintSize, hintWeight) }];
}

LYNX_PROP_SETTER("placeholder", setPlaceholder, NSString *) {
  self.view.placeholder = value;
  [self applyFieldStyle];
}

LYNX_PROP_SETTER("text-color", setTextColor, NSString *) {
  _textColor = requestReset ? nil : [LNKInputColor colorWithCSSString:value];
  [self applyFieldStyle];
}

LYNX_PROP_SETTER("color", setCssColor, UIColor *) {
  _textColor = requestReset ? nil : value;
  [self applyFieldStyle];
}

LYNX_PROP_SETTER("-x-placeholder-color", setXPlaceholderColor, UIColor *) {
  _placeholderColor = requestReset ? nil : value;
  [self applyFieldStyle];
}

LYNX_PROP_SETTER("placeholder-color", setPlaceholderColor, UIColor *) {
  _placeholderColor = requestReset ? nil : value;
  [self applyFieldStyle];
}

LYNX_PROP_SETTER("font-weight", setFontWeight, NSUInteger) {
  _fontWeight = requestReset ? 0 : value;
  [self applyFieldStyle];
}

LYNX_PROP_SETTER("-x-placeholder-font-size", setXPlaceholderFontSize, CGFloat) {
  _placeholderFontSize = requestReset ? 0 : value;
  [self applyFieldStyle];
}

LYNX_PROP_SETTER("-x-placeholder-font-weight", setXPlaceholderFontWeight, NSUInteger) {
  _placeholderFontWeight = requestReset ? 0 : value;
  [self applyFieldStyle];
}

- (void)setFontSize:(CGFloat)value requestReset:(BOOL)requestReset {
  [super setFontSize:value requestReset:requestReset];
  _fontSize = requestReset || value <= 0 ? 14 : value;
  [self applyFieldStyle];
}

- (void)setCaretColor:(NSString *)value requestReset:(BOOL)requestReset {
  [super setCaretColor:value requestReset:requestReset];
  if (requestReset || LNKIsCaretResetString(value)) {
    _caretColor = nil;
    [self applyCaretStyle];
    return;
  }
  UIColor *parsed = [LNKInputColor colorWithCSSString:value];
  if (!parsed) {
    return;
  }
  _caretColor = CGColorGetAlpha(parsed.CGColor) <= 0.0 ? [UIColor clearColor] : parsed;
  [self applyCaretStyle];
}

- (BOOL)textField:(UITextField *)textField shouldChangeCharactersInRange:(NSRange)range replacementString:(NSString *)string {
  NSString *current = textField.text ?: @"";
  if (range.location > current.length || range.length > current.length - range.location) {
    LNKClearUndoManager(textField.undoManager);
    return NO;
  }
  if (textField.markedTextRange != nil) {
    return YES;
  }
  // input-filter: outside composition, invalid characters are removed from the insertion; when the text must change, it is written by hand, the caret placed and the input event sent.
  NSString *filtered = LNKFilterInsertion(_inputFilterRegex, current, range, string ?: @"");
  if (filtered != nil) {
    if (filtered.length == 0 && range.length == 0) {
      return NO;
    }
    NSUInteger nextLength = current.length - range.length + filtered.length;
    if (_maxLength > 0 && _maxLength < NSIntegerMax && filtered.length > 0 && nextLength > (NSUInteger)_maxLength) {
      return NO;
    }
    NSString *next = [current stringByReplacingCharactersInRange:range withString:filtered];
    textField.text = next;
    LNKClearUndoManager(textField.undoManager);
    UITextPosition *caret = [textField positionFromPosition:textField.beginningOfDocument
                                                     offset:(NSInteger)(range.location + filtered.length)];
    if (caret) {
      textField.selectedTextRange = [textField textRangeFromPosition:caret toPosition:caret];
    }
    _wasComposing = NO;
    [self emitEvent:@"input"
             detail:@{
               @"value" : next,
               @"isComposing" : @NO,
             }];
    return NO;
  }
  if (_maxLength > 0 && _maxLength < NSIntegerMax && string.length > 0) {
    NSUInteger nextLength = current.length - range.length + string.length;
    if (nextLength > (NSUInteger)_maxLength) {
      if (textField.undoManager.groupingLevel > 0) {
        LNKClearUndoManager(textField.undoManager);
      }
      return NO;
    }
  }
  return YES;
}

- (void)handleInputUnmarkText {
  if (!_wasComposing || self.view.markedTextRange != nil) {
    return;
  }
  NSString *current = self.view.text ?: @"";
  // Text committed from composition skipped shouldChange filtering, so input-filter and maxlength are applied here.
  NSString *sanitized = [self sanitizedText:current];
  if (![sanitized isEqualToString:current]) {
    current = sanitized;
    self.view.text = current;
    LNKClearUndoManager(self.view.undoManager);
  }
  _wasComposing = NO;
  [self emitEvent:@"input"
           detail:@{
             @"value" : current,
             @"isComposing" : @NO,
           }];
}

- (void)textFieldDidChange:(NSNotification *)notification {
  BOOL isComposing = (self.view.markedTextRange != nil);
  NSString *current = [self.view text] ?: @"";
  if (!isComposing && _wasComposing && _inputFilterRegex) {
    // Composition just ended: the composed text bypassed shouldChange filtering, so re-run the filter once.
    NSString *filtered = LNKRemoveRegexMatches(current, _inputFilterRegex);
    if (![filtered isEqualToString:current]) {
      current = filtered;
      self.view.text = current;
      LNKClearUndoManager(self.view.undoManager);
    }
  }
  if (!isComposing && _maxLength > 0 && _maxLength < NSIntegerMax && (NSInteger)current.length > _maxLength) {
    current = LNKTruncateToMaxLength(current, _maxLength);
    self.view.text = current;
    LNKClearUndoManager(self.view.undoManager);
  }
  _wasComposing = isComposing;
  [self emitEvent:@"input"
           detail:@{
             @"value" : current,
             @"isComposing" : isComposing ? @YES : @NO,
           }];
}

LYNX_UI_METHOD(setValue) {
  id raw = params[@"value"];
  NSString *value = [self sanitizedText:([raw isKindOfClass:[NSString class]] ? raw : @"")];
  BOOL changed = ![value isEqualToString:(self.view.text ?: @"")];
  self.view.text = value;
  if (changed) {
    LNKClearUndoManager(self.view.undoManager);
  }
  _wasComposing = (self.view.markedTextRange != nil);
  id cursorRaw = params[@"cursor"];
  if ([cursorRaw isKindOfClass:[NSNumber class]]) {
    NSInteger offset = MAX(0, MIN([cursorRaw integerValue], (NSInteger)value.length));
    UITextPosition *pos = [self.view positionFromPosition:self.view.beginningOfDocument offset:offset];
    if (pos) {
      self.view.selectedTextRange = [self.view textRangeFromPosition:pos toPosition:pos];
    }
  }
  callback(kUIMethodSuccess, nil);
}

LYNX_UI_METHOD(blur) {
  [self.view resignFirstResponder];
  callback(kUIMethodSuccess, nil);
}

LYNX_UI_METHOD(focus) {
  if (_disabled) {
    callback(kUIMethodUnknown, @"fail to focus");
    return;
  }
  if ([self.view becomeFirstResponder]) {
    callback(kUIMethodSuccess, nil);
  } else {
    callback(kUIMethodUnknown, @"fail to focus");
  }
}

// Lynx setSelectionRange: reads selectionStart / selectionEnd and clamps them to [0, text length].
LYNX_UI_METHOD(setSelectionRange) {
  NSInteger length = (NSInteger)(self.view.text ?: @"").length;
  id startRaw = params[@"selectionStart"];
  id endRaw = params[@"selectionEnd"];
  NSInteger start = [startRaw isKindOfClass:[NSNumber class]] ? [startRaw integerValue] : length;
  NSInteger end = [endRaw isKindOfClass:[NSNumber class]] ? [endRaw integerValue] : start;
  start = MAX(0, MIN(start, length));
  end = MAX(0, MIN(end, length));
  UITextPosition *from = [self.view positionFromPosition:self.view.beginningOfDocument offset:MIN(start, end)];
  UITextPosition *to = [self.view positionFromPosition:self.view.beginningOfDocument offset:MAX(start, end)];
  if (from && to) {
    self.view.selectedTextRange = [self.view textRangeFromPosition:from toPosition:to];
  }
  callback(kUIMethodSuccess, nil);
}

- (BOOL)textFieldShouldBeginEditing:(UITextField *)textField {
  return !_disabled;
}

// Enter / keyboard action key: dispatch confirm (with value) and return NO; JS bindconfirm decides whether to submit or close the keyboard, focus is never dropped here.
- (BOOL)textFieldShouldReturn:(UITextField *)textField {
  [self emitEvent:@"confirm" detail:@{@"value" : textField.text ?: @""}];
  return NO;
}

- (void)textFieldDidEndEditing:(UITextField *)textField {
  _wasComposing = NO;
  [self emitEvent:@"blur" detail:@{@"value" : [self.view text] ?: @""}];
}

- (void)emitEvent:(NSString *)name detail:(NSDictionary *)detail {
  LynxCustomEvent *eventInfo = [[LynxDetailEvent alloc] initWithName:name
                                                          targetSign:[self sign]
                                                              detail:detail];
  [self.context.eventEmitter dispatchCustomEvent:eventInfo];
}

@end

@implementation LNKTextArea {
  UILabel *_placeholder;
  UIColor *_caretColor;
  NSInteger _maxLength;
  BOOL _disabled;
  BOOL _wasComposing;
}

- (UITextView *)createView {
  LNKComposableTextView *view = [[LNKComposableTextView alloc] init];
  view.delegate = self;
  view.backgroundColor = UIColor.clearColor;
  view.font = [UIFont systemFontOfSize:16];
  view.textColor = [UIColor colorWithRed:0x17 / 255.0 green:0x2b / 255.0 blue:0x4d / 255.0 alpha:1];
  view.textContainerInset = UIEdgeInsetsMake(10, 0, 10, 0);
  view.textContainer.lineFragmentPadding = 0;
  view.returnKeyType = UIReturnKeyDefault;
  _maxLength = 4096;
  _placeholder = [[UILabel alloc] init];
  _placeholder.textColor = [UIColor colorWithRed:0x6b / 255.0 green:0x7a / 255.0 blue:0x90 / 255.0 alpha:1];
  _placeholder.font = [UIFont systemFontOfSize:16];
  [view addSubview:_placeholder];
  __weak typeof(self) weakSelf = self;
  view.onUnmarkText = ^{
    __strong typeof(weakSelf) strongSelf = weakSelf;
    [strongSelf handleTextAreaUnmarkText];
  };
  return view;
}

- (void)layoutDidFinished {
  CGFloat width = MAX(self.view.bounds.size.width, 0);
  _placeholder.frame = CGRectMake(0, 10, width, 22);
  // Text written while the bounds are zero-sized is left alone; after layout only the placeholder visibility is synced.
  _placeholder.hidden = self.view.text.length > 0 || self.view.markedTextRange != nil;
}

- (void)setFontSize:(CGFloat)value requestReset:(BOOL)requestReset {
  [super setFontSize:value requestReset:requestReset];
  CGFloat size = requestReset || value <= 0 ? 16 : value;
  self.view.font = [UIFont systemFontOfSize:size];
  _placeholder.font = [UIFont systemFontOfSize:size];
}

- (void)setCaretColor:(NSString *)value requestReset:(BOOL)requestReset {
  [super setCaretColor:value requestReset:requestReset];
  if (requestReset || LNKIsCaretResetString(value)) {
    _caretColor = nil;
    self.view.tintColor = nil;
    return;
  }
  UIColor *parsed = [LNKInputColor colorWithCSSString:value];
  if (!parsed) {
    return;
  }
  _caretColor = CGColorGetAlpha(parsed.CGColor) <= 0.0 ? [UIColor clearColor] : parsed;
  self.view.tintColor = _caretColor;
}

LYNX_PROP_SETTER("placeholder", setTextAreaPlaceholder, NSString *) {
  _placeholder.text = value;
  _placeholder.hidden = self.view.text.length > 0 || self.view.markedTextRange != nil;
}

LYNX_PROP_SETTER("maxlength", setTextAreaMaxLength, NSInteger) {
  // undefined / 0 / negative values must not lock the text area: non-positive means no limit.
  _maxLength = (!requestReset && value > 0) ? value : 4096;
}

LYNX_PROP_SETTER("disabled", setTextAreaDisabled, BOOL) {
  _disabled = requestReset ? NO : value;
  self.view.editable = !_disabled;
}

LYNX_UI_METHOD(setValue) {
  id raw = params[@"value"];
  NSString *value = [raw isKindOfClass:[NSString class]] ? raw : @"";
  if (_maxLength > 0 && (NSInteger)value.length > _maxLength) {
    value = LNKTruncateToMaxLength(value, _maxLength);
  }
  BOOL changed = ![value isEqualToString:(self.view.text ?: @"")];
  self.view.text = value;
  if (changed) {
    LNKClearUndoManager(self.view.undoManager);
  }
  _wasComposing = (self.view.markedTextRange != nil);
  _placeholder.hidden = value.length > 0 || _wasComposing;
  id cursorRaw = params[@"cursor"];
  if ([cursorRaw isKindOfClass:[NSNumber class]]) {
    NSInteger offset = MAX(0, MIN([cursorRaw integerValue], (NSInteger)value.length));
    UITextPosition *pos = [self.view positionFromPosition:self.view.beginningOfDocument offset:offset];
    if (pos) {
      self.view.selectedTextRange = [self.view textRangeFromPosition:pos toPosition:pos];
    }
  }
  callback(kUIMethodSuccess, nil);
}

LYNX_UI_METHOD(blur) {
  [self.view resignFirstResponder];
  callback(kUIMethodSuccess, nil);
}

LYNX_UI_METHOD(focus) {
  if (_disabled || ![self.view becomeFirstResponder]) {
    callback(kUIMethodUnknown, @"fail to focus");
    return;
  }
  callback(kUIMethodSuccess, nil);
}

- (void)handleTextAreaUnmarkText {
  if (!_wasComposing || self.view.markedTextRange != nil) {
    return;
  }
  NSString *current = self.view.text ?: @"";
  if (_maxLength > 0 && (NSInteger)current.length > _maxLength) {
    current = LNKTruncateToMaxLength(current, _maxLength);
    self.view.text = current;
    LNKClearUndoManager(self.view.undoManager);
  }
  _wasComposing = NO;
  _placeholder.hidden = current.length > 0;
  [self emitTextAreaEvent:@"input"
                   detail:@{
                     @"value" : current,
                     @"isComposing" : @NO,
                   }];
}

- (void)textViewDidChange:(UITextView *)textView {
  BOOL isComposing = (textView.markedTextRange != nil);
  NSString *current = textView.text ?: @"";
  if (!isComposing && _maxLength > 0 && (NSInteger)current.length > _maxLength) {
    current = LNKTruncateToMaxLength(current, _maxLength);
    textView.text = current;
    LNKClearUndoManager(textView.undoManager);
  }
  _wasComposing = isComposing;
  _placeholder.hidden = current.length > 0 || isComposing;
  [self emitTextAreaEvent:@"input"
                   detail:@{
                     @"value" : current,
                     @"isComposing" : isComposing ? @YES : @NO,
                   }];
}

- (BOOL)textView:(UITextView *)textView shouldChangeTextInRange:(NSRange)range replacementText:(NSString *)text {
  if (_disabled) return NO;
  NSString *current = textView.text ?: @"";
  if (range.location > current.length || range.length > current.length - range.location) {
    LNKClearUndoManager(textView.undoManager);
    return NO;
  }
  if (textView.markedTextRange != nil) {
    return YES;
  }
  if (_maxLength > 0 && text.length > 0) {
    NSUInteger nextLength = current.length - range.length + text.length;
    if (nextLength > (NSUInteger)_maxLength) {
      if (textView.undoManager.groupingLevel > 0) {
        LNKClearUndoManager(textView.undoManager);
      }
      return NO;
    }
  }
  return YES;
}

- (void)emitTextAreaEvent:(NSString *)name detail:(NSDictionary *)detail {
  LynxCustomEvent *eventInfo = [[LynxDetailEvent alloc] initWithName:name
                                                          targetSign:[self sign]
                                                              detail:detail];
  [self.context.eventEmitter dispatchCustomEvent:eventInfo];
}

@end
