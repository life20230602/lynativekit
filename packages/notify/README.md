# @lynativekit/notify

Local notifications, notification taps, foreground cues, network change events, keep-alive support and iOS remote notifications (APNs) for Lynx apps.

On iOS it hands the APNs device token and received remote notifications to JS; sending them is up to your server. Android has no remote notifications here (no FCM).

## Platform support

| Feature | Android | iOS |
|---|---|---|
| Local notifications, permission, taps | ✓ (minSdk 24) | ✓ (iOS 15.0) |
| Network change events | ✓ | ✓ |
| Keep-alive while `keepAlive(true)` | Foreground service | Background task |
| Foreground banners for local notifications | Shown | Configurable, not shown by default |
| Remote notifications (device token, received, tapped) | — | ✓ (APNs) |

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
| `NotifyPlugin.channels` | `default` (high importance, sound and vibration) and `silent` (low importance, no sound or vibration) | Notification channels created at install (`NotifyPlugin.Channel`: `id`, `name`, `description`, `importance`, `sound`, `vibration`). `show({ channel })` picks one by id. |
| `NotifyPlugin.defaultChannel` | `"default"` | Channel used when `show` names none or an unknown one. |
| `NotifyPlugin.channelGroup` | `null` | Optional channel group, as `id to name`, that all channels join. |
| `NotifyPlugin.texts` | English strings | Keep-alive channel name and description, keep-alive notification title (`null`: the app name) and text (`null`: none), and the folded summary (`"<n> new"`). |
| `NotifyPlugin.smallIconRes` | `0` | Notification small icon. `0` uses the app icon. Use a monochrome drawable in production. |
| `NotifyPlugin.tapActivity` | Attached host Activity | Activity opened by a notification tap. |
| `NotifyPlugin.maxGroupLines` | `5` | Recent bodies folded into one notification per group key. |
| `NotifyPlugin.category` | `null` | `NotificationCompat.CATEGORY_*` set on every notification. |
| `NotifyPlugin.wakeOnShowMs` | `0` | When greater than 0, `show` holds a self-releasing partial wake lock for up to this many milliseconds (at most 5000). The host must declare `android.permission.WAKE_LOCK`. |
| `NotifyPlugin.keepAliveService` | `true` | Whether `keepAlive(true)` also starts the foreground service. |
| `NotifyPlugin.keepAliveServiceType` | `FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING` | Service type passed to `startForeground` on Android 14 and later. Must match the manifest. |

Channels are created once at install. On Android 8 and later the user controls a channel's sound and vibration after it exists, so changing a channel's settings in code has no effect on installed apps unless its id changes. Channels created by 0.2.x (`host_msg_*`, `host_inbox`, group `host_messages_group`) are deleted at install.

The library manifest declares `POST_NOTIFICATIONS`, `VIBRATE`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_REMOTE_MESSAGING` and the service `io.lynativekit.notify.KeepAliveService`.

#### Keep-alive service type

The service is declared with `foregroundServiceType="remoteMessaging"`, the type Android 14 defines for keeping a messaging connection alive. Google Play reviews the use of each type: if your app keeps something else running, pick the type that describes it (for example `dataSync` or `specialUse`), override the declaration in your app manifest, add the matching permission, and set `NotifyPlugin.keepAliveServiceType`:

```xml
<service
    android:name="io.lynativekit.notify.KeepAliveService"
    android:foregroundServiceType="dataSync"
    tools:replace="android:foregroundServiceType" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
```

```kotlin
NotifyPlugin.keepAliveServiceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
```

Set `NotifyPlugin.keepAliveService = false` if you only want network change events.

### iOS

1. Register `NotifyModule` on the `LynxConfig`.
2. Call `NotifyCenter.shared.startIfNeeded()` in `application(_:didFinishLaunchingWithOptions:)`, before it returns. This makes the plugin the `UNUserNotificationCenter` delegate, so taps that launch the app are delivered.

Optional: `NotifyCenter.shared.foregroundPresentation` (default `[]`, local notifications are not shown while the app is in the foreground) and `NotifyCenter.shared.remoteForegroundPresentation` (default `[.badge]`).

No Info.plist keys are required for local notifications.

#### Remote notifications (APNs)

Optional. To receive remote notifications:

1. Enable the Push Notifications capability (`aps-environment` entitlement). For data-only (`content-available`) notifications also add `remote-notification` to `UIBackgroundModes`.
2. Forward the AppDelegate callbacks:

```swift
func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
  NotifyCenter.shared.didRegister(deviceToken: deviceToken)
}

func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
  NotifyCenter.shared.didFailToRegister(error: error)
}

func application(_ application: UIApplication, didReceiveRemoteNotification userInfo: [AnyHashable: Any],
                 fetchCompletionHandler completionHandler: @escaping (UIBackgroundFetchResult) -> Void) {
  NotifyCenter.shared.didReceiveRemote(userInfo: userInfo, completion: completionHandler)
}
```

Optional: `NotifyCenter.shared.maxQueuedRemoteMessages` (default `32`, received notifications kept for `takeRemoteMessages()`, oldest dropped first) and `remoteMessageGraceSeconds` (default `2`, how long `didReceiveRemote` waits before calling the completion handler so JS can act while the app is awake).

## Usage

```ts
import { Notify } from '@lynativekit/notify';

if ((await Notify.permissionState()) === 'undetermined') {
  await Notify.requestPermission();
}

await Notify.show({
  groupKey: 'order-1042',
  title: 'Order shipped',
  body: 'Your parcel is on its way.',
  tap: JSON.stringify({ screen: 'order', id: 1042 }),
});

// Cold start from a notification.
const launch = await Notify.takeLaunchPayload();

// Taps while the app is running.
const unsubscribe = Notify.onOpen(async () => {
  const payload = await Notify.takeLaunchPayload();
});

Notify.clear('order-1042');
```

## API

| Function | Returns | Description |
|---|---|---|
| `isAvailable()` | `boolean` | Whether the host registered the module. |
| `permissionState()` | `Promise<NotifyPermission>` | `'granted'`, `'denied'`, `'undetermined'` or `'unavailable'`. |
| `requestPermission()` | `Promise<NotifyPermission>` | Shows the system prompt where possible (Android 13+, undecided on iOS) and resolves with the resulting state. |
| `openSettings()` | `boolean` | Opens the app's notification settings. |
| `takeLaunchPayload()` | `Promise<string>` | `tap` string of the latest tapped notification not yet taken, or `''`. Taking it clears it. |
| `show(notification)` | `Promise<'ok' \| 'denied' \| 'fail'>` | Shows a local notification. On Android it replaces the notification of the same `groupKey`. |
| `clear(groupKey)` | `boolean` | Removes the notifications of one group key. |
| `clearAll()` | `boolean` | Removes every notification posted by `show`; on iOS also every delivered remote notification. Notifications the host app posts or schedules itself are left alone. |
| `playCue(sound, vibration)` | `boolean` | Plays a short foreground sound and/or vibration. |
| `keepAlive(on)` | `boolean` | Turns keep-alive and network change events on or off. |
| `onOpen(listener)` | `Unsubscribe` | Subscribes to notification taps. |
| `onNetChanged(listener)` | `Unsubscribe` | Subscribes to network changes. |
| `registerRemote()` | `Promise<'ok' \| 'denied' \| 'unsupported'>` | iOS: asks APNs for a device token when notifications are already authorized; never prompts. Android: `'unsupported'`. |
| `remoteToken()` | `Promise<string>` | iOS: the latest device token of this process (lowercase hex), or `''`. Android: `''`. |
| `takeRemoteMessages()` | `Promise<RemoteMessage[]>` | iOS: received remote notifications not yet taken, oldest first, including one that woke the app before any page existed. Taking them clears them. Android: `[]`. |
| `onRemoteToken(listener)` | `Unsubscribe` | Subscribes to new device tokens. |
| `onRemoteTokenError(listener)` | `Unsubscribe` | Subscribes to registration failures. |
| `onRemoteMessage(listener)` | `Unsubscribe` | Remote notifications are waiting; take them with `takeRemoteMessages()`. |
| `parseRemoteTap(payload)` | `RemoteNotificationTap \| undefined` | Parses the payload of a tapped remote notification (iOS). |
| `parseRemoteMessages(raw)` | `RemoteMessage[]` | Parses the JSON array the native `takeRemoteMessages` answers. |

`LocalNotification`:

| Field | Type | Description |
|---|---|---|
| `groupKey` | `string` | Required. Any string. Android: notification tag, up to `maxGroupLines` bodies are folded. iOS: thread identifier. |
| `title` | `string` | Title |
| `body` | `string` | Text |
| `channel` | `string` | Android channel id. Default `NotifyPlugin.defaultChannel`. Ignored on iOS. |
| `silent` | `boolean` | Post without sound or vibration. |
| `tap` | `string` | Returned unchanged by `takeLaunchPayload()` when the notification is tapped. |
| `id` | `string` | iOS request identifier. Default: a new UUID. Ignored on Android. |

### keepAlive

- Android: watches the default network and, when `NotifyPlugin.keepAliveService` is `true`, starts `KeepAliveService`, a foreground service with one ongoing notification. On Android 12 and later the service starts only while the app is visible; a request made in the background is applied the next time the app becomes visible. The service is stopped when the host Activity is destroyed. It does not restart itself or start on boot, and holds no wake lock.
- iOS: watches the network with `NWPathMonitor` and requests background execution time with `beginBackgroundTask` when the app enters the background.

### Remote notifications on iOS

When the host has set up remote notifications (see Setup), call `registerRemote()` once notifications are authorized and send the token from `onRemoteToken` (or `remoteToken()`) to your server.

- A received remote notification is queued and announced by `onRemoteMessage`; read it with `takeRemoteMessages()`. Each entry is `{ data }`, the notification's userInfo fields other than `aps`: strings as they are, other values as JSON text. Call `takeRemoteMessages()` on start-up too: a data-only notification that woke the app in the background stays queued until a page takes it.
- A tapped remote notification is returned through the same channel as local ones. Its payload is `{"notification":{"id":…,"action":"default","data":{…}}}`, where `id` is the request identifier and `data` is built the same way. Use `parseRemoteTap(payload)` to read it.
- In the foreground a remote notification is shown with `NotifyCenter.shared.remoteForegroundPresentation` (default `[.badge]`: no banner).

## Events

| Code | Default name | Payload |
|---|---|---|
| `event.notifyOpen` | `hostNotifyOpen` | `NotifyOpenEvent`: `{ payload?: string }`. Read the payload with `takeLaunchPayload()`. |
| `event.netChanged` | `hostNetChanged` | `NetChangedEvent`: `{ online: boolean, switched: boolean }`. Sent only while `keepAlive(true)` is on. The first state is recorded, not sent. |
| `event.remoteToken` | `hostRemoteToken` | `RemoteTokenEvent`: `{ token: string }` (iOS). |
| `event.remoteTokenError` | `hostRemoteTokenError` | `RemoteTokenErrorEvent`: `{ message: string }` (iOS). |
| `event.remoteMessage` | `hostRemoteMessage` | No fields. Remote notifications are waiting for `takeRemoteMessages()` (iOS). |

## Native module

Default name `HostNotify`, code `module.notify`. Method codes: `notify.*`.

## License

MIT
