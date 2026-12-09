# @lynativekit/call

Media layer for one-to-one voice and video calls in Lynx apps, built on the Agora Web SDK running in a system WebView.

No native RTC SDK is linked. A system WebView (Android `WebView`, iOS `WKWebView`) runs `agora-rtc-sdk-ng` over WebRTC. The control page is served locally from the virtual origin `https://rtc-host.invalid/`. Your app passes the Agora App ID at runtime.

## Platform support

| | Android | iOS |
|---|---|---|
| Minimum version | minSdk 24 | iOS 15.0 |
| WebView | `android.webkit.WebView` | `WKWebView` |
| Audio routing | `AudioManager` communication mode | `AVAudioSession` `playAndRecord` / `voiceChat` |
| Background calls | Foreground service `CallService` | Not supported. The system may suspend call media in the background. |

## Installation

```sh
npm install @lynativekit/call
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/call/android` as the Gradle project `:lynativekit-call`, and add `pod 'LynativeKitCall', :path => '../node_modules/@lynativekit/call'`.

The Android library uses kapt, so the host build must be able to resolve `org.jetbrains.kotlin.kapt`.

## Setup

### Web SDK file

The app's Lynx bundle must contain the Agora Web SDK at `static/rtc/agora-rtc-sdk-ng.min.js`. Version 4.24.10 is tested. The plugin reads it with `HostPlugins.readBundleFile`: registered readers first (for example the active `@lynativekit/respack` version), then the Android APK assets or the iOS `LynxResources/` folder. Change the path with `CallPlugin.sdkPath`.

### Android

1. Call `CallPlugin.install()` in `Application.onCreate`, after Lynx is initialized.
2. Add the `<agora-video>` element to the LynxView: `LynxViewBuilder().addBehaviors(CallPlugin.behaviors())`.
3. Request `RECORD_AUDIO`, and `CAMERA` for video calls, before joining. The WebView receives capture access only for the virtual origin and only after the system grant.

Optional settings:

| Property | Default | Description |
|---|---|---|
| `CallPlugin.sdkPath` | `static/rtc/agora-rtc-sdk-ng.min.js` | Path of the Agora Web SDK inside the app's Lynx bundle. |
| `CallPlugin.serviceChannelName` | `"Calls"` | Channel name of the call foreground-service notification. |
| `CallPlugin.serviceText` | `"Call in progress"` | Text of that notification. Its title is the app name. |
| `CallPlugin.smallIconRes` | `0` | Small icon of that notification. `0` uses the app icon. |

The library manifest declares `INTERNET`, `ACCESS_NETWORK_STATE`, `RECORD_AUDIO`, `CAMERA`, `MODIFY_AUDIO_SETTINGS`, `VIBRATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE` and the service `io.lynativekit.call.CallService` (`microphone`).

When the host Activity is destroyed, the plugin destroys the WebView and stops alert tones.

### iOS

1. Register `CallModule` on the `LynxConfig`.
2. Register the element: `config.registerUI(LNKCallViewUI.self, withName: "agora-video")`.
3. Add `NSMicrophoneUsageDescription`, and `NSCameraUsageDescription` for video calls, to Info.plist.

## Usage

```tsx
import { Call } from '@lynativekit/call';

const init = await Call.initialize(appId);
if (!init.ok) throw new Error(init.message);

const unsubscribe = Call.onRtcEvent((event) => {
  if (event.engineId !== init.engineId) return;
  console.log(event.type, event);
});

Call.setCallAlert('outgoing');
await Call.configureVideo(true);
await Call.join({ token, channel, uid: 0 });

// <agora-video local style={{ width: '120px', height: '160px', backgroundColor: 'transparent' }} />
// <agora-video uid={remoteUid} style={{ width: '100%', height: '100%' }} />

await Call.leave();
```

## API

Every method except `setCallAlert` resolves with `CallResult`: `{ ok: boolean, code?: number, message?: string, engineId?: string }`. Check `ok`.

| Function | Description |
|---|---|
| `isAvailable()` | Whether the host registered the module. |
| `initialize(appId)` | Creates an engine. Resolves with `engineId`; every later event carries it. |
| `configureVideo(video)` | `false` for a voice call, `true` for a video call. |
| `join(params)` | Joins with `{ token, channel, uid }` or `{ token, channel, account }`. Android also starts `CallService`. |
| `leave()` | Leaves the channel, stops alert tones and restores audio settings. |
| `enableMicrophone(enabled)` | Microphone on or off. |
| `setSpeakerphone(enabled)` | Speaker (`true`) or earpiece (`false`). |
| `enableCamera(enabled)` | Camera on or off. |
| `switchCamera()` | Switches between front and back camera. |
| `renewToken(token)` | Renews the channel token. |
| `setCallAlert(mode)` | Returns `boolean`. `'incoming'` plays the system ringtone with vibration, `'outgoing'` plays a 440 + 480 Hz ringback tone, `'off'` stops. Use before the call connects. |
| `onRtcEvent(listener)` | Subscribes to RTC events. Returns `Unsubscribe`. |

### `<agora-video>`

| Attribute | Type | Description |
|---|---|---|
| `local` | `boolean` | Marks the local video slot. |
| `uid` | `number` | Marks the slot of a remote user. |
| `bind` | `string` | Any changing value rebinds the slot. |

Slots only report their position. During a voice call the WebView stays in a hidden 1×1 container. During a video call it covers the remote slot and shows the local video as picture-in-picture at the local slot's position. Give the local slot a transparent background.

## Events

| Code | Default name | Payload |
|---|---|---|
| `event.rtc` | `hostRtc` | `RtcEvent`: `{ type: string, engineId?: string, ... }` |

Event types: `joinSuccess`, `userJoined`, `userOffline`, `userMuteAudio`, `localVideoState`, `remoteVideoState`, `connectionState`, `connectionLost`, `tokenWillExpire`, `requestToken`. Drop events whose `engineId` differs from the current engine. On iOS, if the system terminates the WebView content process during a call, the plugin reports `connectionState` with state 5 (failed).

## Native module

Default name `HostCall`, code `module.call`. Method codes: `call.*`. Element: `agora-video`.

## License

MIT
