# @lynativekit/notify

Local message notifications, notification taps, foreground cues, network change events and background support for Lynx apps.

This package posts local notifications only. It does not integrate a push service.

## Platform support

| Feature | Android | iOS |
|---|---|---|
| Message notifications, permission, taps | ✓ (minSdk 24) | ✓ (iOS 15.0) |
| Network change events | ✓ | ✓ |
| Background support while `keepAlive(true)` | Foreground service | Background task |
| Foreground banners for local notifications | Shown | Not shown |

## Installation

```sh
npm install @lynativekit/notify
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/notify/android` as the Gradle project `:lynativekit-notify`, and add `pod 'LynativeKitNotify', :path => '../node_modules/@lynativekit/notify'`.

## Setup

### Android

Call `NotifyPlugin.install(context)` in `Application.onCreate`, after Lynx is initialized. The host Activity must forward `onNewIntent` to `HostPlugins.onNewIntent`, because notification taps arrive through it.

Optional settings, before `install`:

| Property | Default | Description |
|---|---|---|
| `NotifyPlugin.texts` | Chinese strings | Channel names and the folded summary text (`NotifyPlugin.Texts`) |
| `NotifyPlugin.smallIconRes` | `0` | Notification small icon. `0` uses the app icon. Use a monochrome drawable in production. |
| `NotifyPlugin.tapActivity` | Attached host Activity | Activity opened by a notification tap |
| `NotifyPlugin.inboxService` | `true` | Whether `keepAlive(true)` also starts the foreground service |

The library manifest declares `POST_NOTIFICATIONS`, `VIBRATE`, `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_REMOTE_MESSAGING` and the service `io.lynativekit.notify.InboxService`.

Notification channels: group `host_messages_group` with `host_msg_sv`, `host_msg_s`, `host_msg_v` and `host_msg_quiet` for the sound and vibration combinations, and `host_inbox` for the background service.

### iOS

1. Register `NotifyModule` on the `LynxConfig`.
2. Call `NotifyCenter.shared.startIfNeeded()` in `application(_:didFinishLaunchingWithOptions:)`, before it returns. This makes the plugin the `UNUserNotificationCenter` delegate, so taps that launch the app are delivered.

No Info.plist keys are required.

## Usage

```ts
import { Notify } from '@lynativekit/notify';

if ((await Notify.permissionState()) === 'undetermined') {
  await Notify.requestPermission();
}

await Notify.showMessage({
  groupKey: 'chat_1_42',
  title: 'Alice',
  body: 'Hello',
  sound: true,
  tap: JSON.stringify({ conversation: 42 }),
});

// Cold start from a notification.
const launch = await Notify.takeLaunchPayload();

// Taps while the app is running.
const unsubscribe = Notify.onOpen(async () => {
  const payload = await Notify.takeLaunchPayload();
});
```

## API

| Function | Returns | Description |
|---|---|---|
| `isAvailable()` | `boolean` | Whether the host registered the module. |
| `permissionState()` | `Promise<NotifyPermission>` | `'granted'`, `'denied'`, `'undetermined'` or `'unavailable'`. |
| `requestPermission()` | `Promise<NotifyPermission>` | Shows the system prompt where possible (Android 13+, undecided on iOS) and resolves with the resulting state. |
| `openSettings()` | `boolean` | Opens the app's notification settings. |
| `takeLaunchPayload()` | `Promise<string>` | `tap` string of the latest tapped notification not yet taken, or `''`. Taking it clears it. |
| `showMessage(notification)` | `Promise<'ok' \| 'denied' \| 'fail'>` | Shows or replaces the notification of `notification.groupKey`. |
| `clearMessageChannel(channelId, channelType)` | `boolean` | Clears the notification with group key `chat_<channelType>_<channelId>`. A `channelType` other than 1 or 2 clears both. |
| `clearFriendRequests()` | `boolean` | Clears notifications with group key `friend_request`. |
| `clearAllMessages()` | `boolean` | Clears all message notifications. |
| `playCue(sound, vibration)` | `boolean` | Plays a short foreground sound and/or vibration. |
| `keepAlive(on)` | `boolean` | Turns background support and network change events on or off. |
| `onOpen(listener)` | `Unsubscribe` | Subscribes to notification taps. |
| `onNetChanged(listener)` | `Unsubscribe` | Subscribes to network changes. |

`MessageNotification`:

| Field | Type | Description |
|---|---|---|
| `groupKey` | `string` | Required. One notification per key. Android folds up to 5 lines. |
| `title` | `string` | Title |
| `body` | `string` | Text |
| `tap` | `string` | Required. Returned unchanged when the notification is tapped. |
| `sound` | `boolean` | Play a sound |
| `vibration` | `boolean` | Vibrate |
| `notificationId` | `string \| number` | Optional identifier |
| `data` | `Record<string, unknown>` | Optional fields. `channel_id` helps iOS clear a conversation's notifications. |

### keepAlive

- Android: watches the default network and, when `NotifyPlugin.inboxService` is `true`, starts `InboxService`, a `remoteMessaging` foreground service with one ongoing notification. On Android 12 and later the service starts only while the app is visible; a request made in the background is applied the next time the app becomes visible. The service is stopped when the host Activity is destroyed. It does not restart itself or start on boot.
- iOS: watches the network with `NWPathMonitor` and requests background execution time with `beginBackgroundTask` when the app enters the background.

### Remote notifications on iOS

When the host has set up remote notifications, a tapped remote notification is returned through the same channel. Its payload is `{"im":{"notificationId":…,"actionIdentifier":"default","data":{…}}}`, where `data` holds the notification's fields other than `aps`. Remote notifications received in the foreground only update the badge.

## Events

| Code | Default name | Payload |
|---|---|---|
| `event.notifyOpen` | `hostNotifyOpen` | `NotifyOpenEvent`: `{ payload?: string }`. Read the payload with `takeLaunchPayload()`. |
| `event.netChanged` | `hostNetChanged` | `NetChangedEvent`: `{ online: boolean, switched: boolean }`. Sent only while `keepAlive(true)` is on. The first state is recorded, not sent. |

## Native module

Default name `HostNotify`, code `module.notify`. Method codes: `notify.*`.

## License

MIT
