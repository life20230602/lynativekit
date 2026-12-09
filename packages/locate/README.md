# @lynativekit/locate

One foreground location fix and location permission handling for Lynx apps.

The plugin uses only the system location services. It does not use a third-party location SDK and does not track location in the background.

## Platform support

| | Android | iOS |
|---|---|---|
| Minimum version | minSdk 24 | iOS 15.0 |
| Provider | `LocationManager` GPS provider | CoreLocation `requestLocation()` |
| Permission | Precise location only | When in use |
| `'restricted'` state | — | ✓ |
| `'disabled'` result | ✓ (GPS off) | — |

## Installation

```sh
npm install @lynativekit/locate
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/locate/android` as the Gradle project `:lynativekit-locate`, and add `pod 'LynativeKitLocate', :path => '../node_modules/@lynativekit/locate'`.

## Setup

### Android

Call `LocatePlugin.install()` in `Application.onCreate`, after Lynx is initialized. The permission prompt is launched through the Activity's `ActivityResultRegistry`, so the host does not forward `onRequestPermissionsResult`.

The library manifest declares `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION` and the optional feature `android.hardware.location.gps`. Both permissions are requested together. Fixes come from the GPS provider, so a grant for approximate location only is reported as `'denied'` or `'notDetermined'`.

Android cannot tell "never asked" from "don't ask again". The plugin records its first request and reports `'denied'` once the system no longer shows a rationale.

### iOS

1. Register `LocateModule` on the `LynxConfig`.
2. Add `NSLocationWhenInUseUsageDescription` to Info.plist. Without it the system does not show the prompt.

## Usage

```ts
import { Locate, isFix } from '@lynativekit/locate';

let permission = await Locate.permissionState();
if (permission === 'notDetermined') {
  permission = await Locate.requestPermission();
}

if (permission === 'granted') {
  const result = await Locate.current(15000);
  if (isFix(result)) {
    console.log(result.lat, result.lng, result.accuracy);
  } else {
    console.log('no fix:', result);
  }
} else if (permission === 'denied') {
  await Locate.openSettings();
}
```

## API

| Function | Returns | Description |
|---|---|---|
| `isAvailable()` | `boolean` | Whether the host has the module. |
| `permissionState()` | `Promise<LocatePermission>` | Current permission. Never prompts. |
| `requestPermission()` | `Promise<LocatePermission>` | Shows the system prompt when possible and resolves with the resulting state. |
| `current(timeoutMs?)` | `Promise<GeoFix \| LocateFailure>` | One fix. The timeout defaults to 15000 ms and is clamped to 1–60 s. |
| `openSettings()` | `Promise<'ok' \| 'fail'>` | Opens the app's page in the system settings. |
| `isFix(value)` | `boolean` | Type guard for the result of `current()`. |
| `parseFix(raw)` | `GeoFix \| null` | Parses the raw JSON string returned by the host. |
| `asLocatePermission(raw)` | `LocatePermission` | Normalizes a raw permission value. |

`LOCATE_TIMEOUT_MS` is the default timeout, 15000.

`LocatePermission`:

| Value | Meaning |
|---|---|
| `'granted'` | Location access granted. Android requires precise location. |
| `'notDetermined'` | Not asked yet. The app can show the prompt. |
| `'denied'` | Denied. Only the system settings can change it. |
| `'restricted'` | Blocked by the system. iOS only. |
| `'unavailable'` | Unknown value. |

`GeoFix`: `{ lat: number, lng: number, accuracy: number, time: number }`. Coordinates are WGS-84. `accuracy` is the horizontal radius in meters, or -1 when unknown. `time` is a Unix timestamp in milliseconds.

`LocateFailure`:

| Value | Meaning |
|---|---|
| `'denied'` | No location permission. |
| `'disabled'` | GPS is turned off. Android only. |
| `'timeout'` | No fix within the timeout. |
| `'fail'` | Any other error. |

On Android, a GPS fix younger than two minutes is returned immediately. Otherwise the plugin waits for a new fix. Concurrent calls are handled independently.

## Native module

Default name `HostLocate`, code `module.locate`. Method codes: `locate.*`.

## License

MIT
