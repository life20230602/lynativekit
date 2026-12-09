# @lynativekit/exit

Back key handling in JS, leaving the app, page reload and a fallback media player for Lynx apps.

## Platform support

| Feature | Android (minSdk 24) | iOS (15.0) |
|---|---|---|
| Back key events | ✓ | — |
| `exit()` | Finishes the task | Parks the app by default |
| `reloadPage()` | Recreates the Activity by default | Requires a host hook |
| `play()` | `MediaPlayer` for audio, system player for video | `AVPlayer`, full screen for video |

## Installation

```sh
npm install @lynativekit/exit
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/exit/android` as the Gradle project `:lynativekit-exit`, and add `pod 'LynativeKitExit', :path => '../node_modules/@lynativekit/exit'`.

## Setup

### Android

Call `ExitPlugin.install()` in `Application.onCreate`, after Lynx is initialized. When the host Activity is attached, the plugin adds an `OnBackPressedCallback` that sends the back key to JS.

| Property | Default | Description |
|---|---|---|
| `ExitPlugin.interceptBack` | `true` | Set to `false` before the Activity is attached if the host handles the back key itself. |
| `ExitPlugin.backTimeoutMs` | `2500` | Time JS has to answer a back request. |
| `ExitPlugin.onUnhandledBack` | Move task to background | Runs when JS does not handle the back key or does not answer in time. |
| `ExitPlugin.reloader` | `activity.recreate()` | Used by `reloadPage()`. Return `false` when the page cannot be rebuilt. The host must load the app's Lynx bundle again in `onCreate`. |

### iOS

Register `ExitModule` on the `LynxConfig`.

| Property | Default | Description |
|---|---|---|
| `ExitPlugin.reloader` | `nil` | `() -> Bool` that rebuilds the page holding the LynxView. Without it, `reloadPage()` resolves `'fail'`. |
| `ExitPlugin.exitHandler` | `nil` | Replaces the default `exit()` behavior. |

By default `exit()` does not terminate the process. It dismisses the keyboard, stops playback, cancels `URLSession.shared` tasks and posts `ExitModule.didRequestParkNotification` (`LynativeKitDidRequestPark`).

## Usage

```ts
import { Exit } from '@lynativekit/exit';

// Return true when the page handled the back key, false to let the host handle it.
const unsubscribe = Exit.handleBack(() => router.back());

if (Exit.has('reloadPage')) {
  await Exit.reloadPage();
}

await Exit.play('https://example.com/clip.mp4', 'video');
```

## API

| Function | Returns | Description |
|---|---|---|
| `isAvailable()` | `boolean` | Whether the host registered the module. |
| `has(method)` | `boolean` | Whether the host has `'exit'`, `'backResult'`, `'reloadPage'` or `'play'`. |
| `exit()` | `boolean` | Leaves the app. |
| `backResult(token, handled)` | `boolean` | Android: answers the back request `token`. |
| `reloadPage()` | `Promise<'ok' \| 'fail'>` | Rebuilds the page. The process and stored data are kept. `'ok'` is sent before the rebuild starts. |
| `play(url, kind)` | `Promise<'ok' \| 'fail'>` | `kind` `'audio'` plays an HTTPS audio file in the app (Android `MediaPlayer`, iOS `AVPlayer`). `'video'` plays an HTTPS video in the system player. |
| `onBack(listener)` | `Unsubscribe` | Android: receives the token of each back request. Answer it with `backResult`. |
| `handleBack(handler)` | `Unsubscribe` | Android: calls `handler` for each back request and answers for you. A handler that throws counts as handled. |

## Events

| Code | Default name | Payload |
|---|---|---|
| `event.back` | `hostBack` | `number`: the request token. Android only. |

## Native module

Default name `HostExit`, code `module.exit`. Method codes: `exit.*`.

## License

MIT
