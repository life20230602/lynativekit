# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## Unreleased

## 0.4.4 - 2026-12-15

Fixes `@lynativekit/statusbar` on Android 14 and older ROMs that still report system bar and keyboard insets. No breaking changes; all packages move to 0.4.4 together.

### Fixed

- `@lynativekit/statusbar` (Android): `wrapContent` no longer pads below Android 15. There the decor avoids the system bars and adjustResize shrinks the window above the keyboard; some ROMs (seen on Huawei Enjoy 60, HarmonyOS 3.0) still report those insets, and padding by them left a blank band under the status bar and a page avoiding the keyboard twice. On Android 15+ the covered part is measured from the window's visible display frame, and re-measured when that frame changes after layout.

## 0.4.3 - 2026-12-15

Fixes the top padding and bar strips of `@lynativekit/statusbar` on Android. No breaking changes; all packages move to 0.4.3 together.

### Fixed

- `@lynativekit/statusbar` (Android): `wrapContent` pads every side (not only the bottom) by the part of the box the system bars, cutout or keyboard actually cover, and the status / navigation bar strips only paint the covered part of the window. On ROMs that still place the window below the status bar under Android 15+ (seen on Huawei / Honor), pages showed a blank band under the status bar.

## 0.4.2 - 2026-12-15

Fixes the bottom padding of `@lynativekit/statusbar` on Android. No breaking changes; all packages move to 0.4.2 together.

### Fixed

- `@lynativekit/statusbar` (Android): `wrapContent` pads the bottom by the part of the box the navigation bar or keyboard actually covers, measured from the box's position on screen, instead of the raw inset. On ROMs that still shrink the window for the keyboard under Android 15+ edge to edge (seen on Huawei / Honor), the keyboard was given room twice and pages were left only the screen minus two keyboards tall. Unchanged where the window is not resized.

## 0.4.1 - 2026-12-11

Adds picture cache files to `@lynativekit/media`. No breaking changes; all packages move to 0.4.1 together.

### Added

- `@lynativekit/media`: `writeImageFile(name, base64)` and `clearImageFiles()` on both platforms (Android `Media`, iOS `MediaMethods`). `writeImageFile` writes a picture the page already holds (for example a decoded avatar) to a cache file and answers its `file://` address, so `<image>` decodes it once instead of decoding a `data:` address for every view. `name` is `<key>-<version>.<jpg|jpeg|png|gif|webp>`; writing removes other files of the same key; the bytes must match the format's signature. Settings: Android `MediaPlugin.imageFileDirectory` (default `lynativekit-images`), `maxImageFileBytes` (2 MiB), `maxImageFiles` (300); iOS `ImageFiles.directoryName`, `maxBytes`, `maxFiles`.
- `@lynativekit/core`: names-table codes `media.writeImageFile`, `media.clearImageFiles`, `method.writeImageFile` and `method.clearImageFiles`.

## 0.4.0 - 2026-12-10

Adds iOS remote notifications (APNs) to `@lynativekit/notify`. No breaking changes; all packages move to 0.4.0 together.

### Added

- `@lynativekit/notify`
  - Methods `registerRemote()` (iOS asks APNs for a device token when notifications are already authorized, never prompts; answers `ok`, `denied`, or `unsupported` on Android), `remoteToken()` (latest token of this process, lowercase hex) and `takeRemoteMessages()` (received remote notifications not yet taken, as `{ data }` entries; Android answers `[]`).
  - Events `remoteToken` (`{ token }`, default `hostRemoteToken`), `remoteTokenError` (`{ message }`, default `hostRemoteTokenError`) and `remoteMessage` (no fields, default `hostRemoteMessage`). JS: `onRemoteToken`, `onRemoteTokenError`, `onRemoteMessage`, `parseRemoteMessages()`.
  - iOS `NotifyCenter.shared.didRegister(deviceToken:)`, `didFailToRegister(error:)` and `didReceiveRemote(userInfo:completion:)` for the host's AppDelegate, and `maxQueuedRemoteMessages` (default 32) and `remoteMessageGraceSeconds` (default 2).
- `@lynativekit/core`: names-table codes `notify.registerRemote`, `notify.remoteToken`, `notify.takeRemoteMessages`, `event.remoteToken`, `event.remoteTokenError` and `event.remoteMessage`.

### Changed

- `@lynativekit/notify` iOS: in the `data` of a tapped remote notification, non-string userInfo values are now JSON text (a nested object can be read with `JSON.parse`) instead of their Swift description.
- `@lynativekit/notify` iOS: `clearAll()` removes only notifications posted by `show` and delivered remote notifications; notifications the host app posts or schedules itself are left alone (same as Android). It used to remove every pending and delivered notification of the app.

## 0.3.0 - 2026-12-09

Removes every app-specific assumption: the packages are now generic plugins with configurable defaults. All packages move to 0.3.0 together.

### Breaking changes

- `@lynativekit/core`
  - Android `PluginHost.hasBusinessView()` and `HostPlugins.hasBusinessView()` are renamed to `hasLynxView()`.
  - The names-table codes `global.shared`, `global.resBase` and `global.resLoaded` are removed (no package used them).
  - The `notify.*` method codes are now `notify.show`, `notify.clear`, `notify.clearAll`, `notify.playCue`, `notify.keepAlive`, `notify.permissionState`, `notify.requestPermission`, `notify.openSettings` and `notify.takeLaunchPayload`.
- `@lynativekit/notify`
  - `showMessage(notification)` is replaced by `show(notification)`. `LocalNotification` has `groupKey`, `title`, `body`, `channel?`, `silent?`, `tap?` and `id?`. The `sound`, `vibration`, `notificationId` and `data` fields are removed: sound and vibration now come from the Android channel, and `silent: true` posts without either.
  - `clearMessageChannel(channelId, channelType)` and `clearFriendRequests()` are removed. Use `clear(groupKey)` with any group key you choose. No group key is special any more.
  - `clearAllMessages()` is renamed to `clearAll()`. On Android it now removes every notification posted by `show`, whatever its group key.
  - Type `MessageNotification` is renamed to `LocalNotification`, and `ShowMessageResult` to `ShowResult`.
  - The payload of a tapped remote notification on iOS changes from `{"im":{"notificationId","actionIdentifier","data"}}` to `{"notification":{"id","action","data"}}`. `id` is the request identifier, `data` holds every userInfo field except `aps`. Use `parseRemoteTap(payload)` to read it. Local notifications still hand back their `tap` string unchanged.
  - iOS no longer ignores taps whose userInfo `action` is `mark_read`, and no longer reads `channel_id`, `notification_id` or `group_key` from userInfo.
  - Android notification channels: the four sound and vibration channels (`host_msg_sv`, `host_msg_s`, `host_msg_v`, `host_msg_quiet`) and their group `host_messages_group` are replaced by host-defined channels, `NotifyPlugin.channels`, with defaults `default` and `silent`. The 0.2 channels, and the 0.2 keep-alive channel `host_inbox`, are deleted at install. The channel group is now optional (`NotifyPlugin.channelGroup`).
  - Android `NotifyPlugin.texts` (`NotifyPlugin.Texts`) has new fields with English defaults: `keepAliveChannel`, `keepAliveChannelDescription`, `keepAliveTitle`, `keepAliveText` and `summary`. The Chinese defaults and the per-channel name fields are removed.
  - Android `NotifyPlugin.inboxService` is renamed to `keepAliveService`. The service class `InboxService` is renamed to `KeepAliveService` (update any manifest override), and its channel id is `keep_alive`.
  - Android no longer sets `CATEGORY_MESSAGE` on notifications (`NotifyPlugin.category`, default `null`) and no longer holds a 3-second wake lock when posting (`NotifyPlugin.wakeOnShowMs`, default `0`). The library manifest no longer declares `WAKE_LOCK`.
  - Android `MessageNotifier` is renamed to `Notifier`.
- `@lynativekit/media`
  - Android `captureCamera(mode, maxSeconds, callback)` takes the longest video length; the JS wrapper is `captureCamera(mode, { maxSeconds })`. `MediaPlugin.maxCameraVideoSeconds` now defaults to `0` (no limit) instead of `15`.
  - Saved images are named `image_<time>` instead of `chat_<time>`; shared images `image_<time>_<id>` instead of `qr_<time>_<id>`. iOS temporary files use the prefix `lnk_pick_` instead of `chat_pick_`. A video without a name is called `video.mp4`.
  - Android `MediaModule.MAX_BYTES` is removed; use `MediaPlugin.maxFileBytes`. `MediaModule.validateAndNormalizeBase64Payload` takes a `Long` limit.
- `@lynativekit/call`: the Android foreground-service notification defaults are English (`serviceChannelName` `"Calls"`, `serviceText` `"Call in progress"`).
- `@lynativekit/exit`: the `kind` of `play(url, kind)` is typed `'audio' | 'video'` (was `'voice' | 'video'`). Android plays audio with content type `UNKNOWN` instead of `SPEECH`.

### Added

- `@lynativekit/notify`: `NotifyPlugin.channels`, `defaultChannel`, `channelGroup`, `maxGroupLines`, `category`, `wakeOnShowMs` and `keepAliveServiceType` on Android; `NotifyCenter.shared.foregroundPresentation` and `remoteForegroundPresentation` on iOS; `parseRemoteTap()` in JS. The README explains how to replace the keep-alive service's `remoteMessaging` type.
- `@lynativekit/media`: Android `MediaPlugin.maxFileBytes`, `maxSourceBytes`, `maxImageSourceBytes`, `maxPickCount`, `imageMaxLongEdge`, `longImageMaxShortEdge`, `longImageMaxLongEdge`, `imageJpegQuality`, `imagePassthroughBytes`, `videoMaxLongEdge`, `videoMaxBitrate`, `videoTargetBytes`, `videoPassthroughBytes` and `videoTranscodeTimeoutMs`; iOS `PickAlbumMethod.maxFileBytes`, `maxSourceBytes`, `imageMaxLongEdge`, `longImageMaxShortEdge`, `longImageMaxLongEdge`, `imagePassthroughBytes`, `videoPassthroughBytes` and `videoExportPreset`. Defaults match 0.2.0.
- `@lynativekit/input`: iOS `LNKInput.nativeSecureTextEntry` (default `NO`) turns on native secure text entry for `type="password"`.

### Changed

- All native source comments are in English and describe only what the code does.

## 0.2.0 - 2026-12-09

First public release.

### Added

- Ten npm packages: `@lynativekit/core`, `@lynativekit/notify`, `@lynativekit/call`, `@lynativekit/media`, `@lynativekit/scan`, `@lynativekit/exit`, `@lynativekit/statusbar`, `@lynativekit/respack`, `@lynativekit/input` and `@lynativekit/locate`.
- Each package ships an Android library, a CocoaPods spec and a typed TypeScript wrapper.
- Promise-based JS API with typed results, `HostUnavailableError` and event subscriptions that return an unsubscribe function.
- `@lynativekit/core/android/lynativekit.gradle` includes installed packages in an Android project, with optional selection through `lynativekitPackages`.
- `@lynativekit/core/lynativekit.rb` adds `use_lynativekit!` to a Podfile, with `only:` and `except:` options.
- Configurable names table for native module names, global event names and iOS Sparkling method names (`host-names.example.json`).
- `@lynativekit/locate`: one foreground location fix and location permission handling.
