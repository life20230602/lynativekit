# @lynativekit/input

Native `<input>` and `<textarea>` elements for Lynx that add `blur`, `setValue`, a password type and transparent caret support.

## Platform support

| Feature | Android (minSdk 24) | iOS (15.0) |
|---|---|---|
| `<input>` | ✓ | ✓ |
| `<textarea>` | — | ✓ |
| `focus`, `blur`, `setValue` | ✓ | ✓ |
| `setSelectionRange` | ✓ | `<input>` only |
| `type="password"` | Masked text | Keyboard type only by default. Masked when `LNKInput.nativeSecureTextEntry` is `YES`. |
| Transparent caret | ✓ | ✓ |

On iOS, `type="password"` keeps `secureTextEntry` off by default, so you can draw your own mask over a transparent text layer. Set `LNKInput.nativeSecureTextEntry = YES` (Swift: `LNKInput.nativeSecureTextEntry = true`) before inputs are created to use the native secure text entry instead.

## Installation

```sh
npm install @lynativekit/input
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/input/android` as the Gradle project `:lynativekit-input`, and add `pod 'LynativeKitInput', :path => '../node_modules/@lynativekit/input'`.

The Android library uses kapt, so the host build must be able to resolve `org.jetbrains.kotlin.kapt`.

## Setup

### Android

Add the element to the LynxView. It replaces the built-in `input` element.

```kotlin
LynxViewBuilder().addBehaviors(InputPlugin.behaviors())
```

Pass another name to `InputPlugin.behaviors(elementName)` to register it under a different tag.

### iOS

Register the element classes on the `LynxConfig`:

```swift
config.registerUI(LNKInput.self, withName: "input")
config.registerUI(LNKTextArea.self, withName: "textarea")
```

## Usage

```tsx
import { Input, imeCloserId } from '@lynativekit/input';

// Render one hidden input that stays mounted, used to close the keyboard.
<input id={imeCloserId()} style={{ position: 'absolute', width: '1px', height: '1px', opacity: 0 }} />

<input id="code" type="number" maxlength={6} style={{ caretColor: 'transparent' }} bindinput={onInput} />

await Input.setValue('#code', '1234', 4);
await Input.closeKeyboard();
```

Closing the keyboard through a permanently mounted input works even when the focused input is unmounted in the same frame.

## API

Each function calls a UI method of the element matched by `selector` and resolves `true` on success.

| Function | Description |
|---|---|
| `blur(selector)` | Drops focus and hides the keyboard. |
| `focus(selector)` | Focuses the element and shows the keyboard. |
| `setValue(selector, value, cursor?)` | Replaces the text. `cursor` places the caret; the default is the end. |
| `setSelectionRange(selector, start, end?)` | Selects `[start, end)`. `end` defaults to `start`. |
| `closeKeyboard()` | Calls `blur` on the element with id `imeCloserId()`. |
| `imeCloserId()` | Id of the keyboard-closing input. Code `node.imeCloser`, default `host-ime-closer`. |

`INPUT_ELEMENT` (`'input'`) and `TEXTAREA_ELEMENT` (`'textarea'`) are the default element names.

### Attributes

| Attribute | Description |
|---|---|
| `value`, `placeholder`, `placeholder-color` | Text, placeholder and placeholder color |
| `type` | `text`, `password`, `number`, `digit`, `tel`, `email` |
| `maxlength`, `input-filter` | Length limit and character filter |
| `confirm-type` | Return key type |
| `disabled`, `readonly` | Interaction state. `readonly` is Android only. |
| `text-color`, `font-weight` | Text style |

The caret color comes from the CSS property `caret-color`. The native caret is off when `caret-color` is `transparent`, an `rgba()` color with alpha 0, or `#RRGGBBAA` ending in `00`, and when no caret color is set and the text color is fully transparent. Use this for input layers that draw their own caret, such as code boxes.

## Events

| Event | `detail` |
|---|---|
| `bindinput` | `{ value }`. iOS also sends `isComposing`. |
| `bindblur` | Android: none. iOS: `{ value }`. |
| `bindconfirm` | `{ value }` |

## Native module

None. Elements: `input`; `textarea` on iOS.

## License

MIT, except the files listed in [NOTICE](NOTICE):

- `android/src/main/java/io/lynativekit/input/HostInputView.kt` is derived from the Lynx input element. Copyright 2025 The Lynx Authors.
- `ios/HostInput.h`, `ios/HostInput.m`, `ios/HostInputColor.h` and `ios/HostInputColor.m` are derived from Sparkling. Copyright 2025 The Sparkling Authors.

These files keep their original copyright headers, state that they were modified, and remain under the [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0).
