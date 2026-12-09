# @lynativekit/scan

QR code scanning for Lynx apps: camera permission, a live `<qr-camera>` element, torch control and recognition of QR codes in album pictures.

Frames are analyzed on the device. No picture is stored or uploaded.

## Platform support

| | Android | iOS |
|---|---|---|
| Minimum version | minSdk 24 | iOS 15.0 |
| Live recognition | Camera2 + ZXing | AVFoundation metadata output |
| Album recognition | System picker, EXIF orientation, ZXing | PHPicker + Vision |

## Installation

```sh
npm install @lynativekit/scan
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/scan/android` as the Gradle project `:lynativekit-scan`, and add `pod 'LynativeKitScan', :path => '../node_modules/@lynativekit/scan'`.

The Android library uses kapt, so the host build must be able to resolve `org.jetbrains.kotlin.kapt`. It depends on `com.google.zxing:core:3.5.3` and `androidx.exifinterface`.

## Setup

### Android

1. Call `ScanPlugin.install()` in `Application.onCreate`, after Lynx is initialized.
2. Add the element to the LynxView: `LynxViewBuilder().addBehaviors(ScanPlugin.behaviors())`. Pass another element name to `behaviors(elementName)` if needed.

The library manifest declares `CAMERA` and the optional feature `android.hardware.camera`.

### iOS

1. Register `ScanModule` on the `LynxConfig`.
2. Register the element: `config.registerUI(LNKScanCameraUI.self, withName: "qr-camera")`.
3. Call `ScanModule.install()` once at start-up. It connects the camera element to the `scanCode` event.
4. Add `NSCameraUsageDescription` to Info.plist.

## Usage

```tsx
import { Scan } from '@lynativekit/scan';

let permission = await Scan.cameraPermission();
if (permission === 'explain') {
  // Explain why the camera is needed, then ask.
  permission = await Scan.requestCamera();
}

const unsubscribe = Scan.onScanCode(({ text }) => {
  console.log('scanned', text);
});

// <qr-camera active={permission === 'granted'} torch={false} style={{ width: '100%', height: '100%' }} />
```

## API

| Function | Returns | Description |
|---|---|---|
| `isAvailable()` | `boolean` | Whether the host registered the module. |
| `cameraPermission()` | `Promise<CameraPermission>` | Current camera permission. Never prompts. |
| `requestCamera()` | `Promise<CameraPermission>` | Prompts when possible and resolves with the resulting state. Never `'explain'`. |
| `canFlash()` | `Promise<boolean>` | Whether the device has a torch. |
| `setFlash(on)` | `Promise<boolean>` | Turns the torch on or off. Resolves whether it worked. |
| `openSettings()` | `Promise<boolean>` | Opens the app's system settings. |
| `pickQrFromAlbum()` | `Promise<AlbumQrResult>` | Lets the user pick a picture and decodes a QR code in it. |
| `onScanCode(listener)` | `Unsubscribe` | Subscribes to live recognition results. |

`CameraPermission`:

| Value | Meaning |
|---|---|
| `'granted'` | Camera access granted. |
| `'explain'` | Not asked yet. Show an explanation, then call `requestCamera()`. |
| `'denied'` | Denied. The app can ask again. |
| `'permanently-denied'` | Denied. Only the system settings can change it. |

`AlbumQrResult`: `{ status: 'ok' | 'empty' | 'cancelled' | 'error', text?: string }`. `text` is set when `status` is `'ok'`; `'empty'` means no QR code was found.

`QR_CAMERA_ELEMENT` is the default element name, `'qr-camera'`.

### `<qr-camera>`

| Attribute | Type | Description |
|---|---|---|
| `active` | `boolean` | Runs the camera preview and recognition while `true`. |
| `torch` | `boolean` | Torch on or off. |

## Events

| Code | Default name | Payload |
|---|---|---|
| `event.scanCode` | `hostScanCode` | `ScanCodeEvent`: `{ text: string }`. Empty texts are dropped. |

## Native module

Default name `HostScan`, code `module.scan`. Method codes: `scan.*`. Element: `qr-camera`.

## License

MIT
