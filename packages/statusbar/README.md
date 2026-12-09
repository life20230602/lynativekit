# @lynativekit/statusbar

Status bar and navigation bar styling that follows the page, and a fullscreen launch screen, for Lynx apps.

## Platform support

| Function | Android (minSdk 24) | iOS (15.0) |
|---|---|---|
| `setStyle` | Bar color and icon shade | Icon shade only |
| `setNavigationStyle` | ✓ | — |
| `setStartupFullscreen` | ✓ | — |

iOS has no navigation bar, and its launch screen is already fullscreen. Do not call the Android-only functions on iOS.

## Installation

```sh
npm install @lynativekit/statusbar
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/statusbar/android` as the Gradle project `:lynativekit-statusbar`, and add `pod 'LynativeKitStatusBar', :path => '../node_modules/@lynativekit/statusbar'`.

## Setup

### Android

1. Call `StatusBarPlugin.install()` in `Application.onCreate`, after Lynx is initialized.
2. Wrap the LynxView when setting the Activity content:

   ```kotlin
   setContentView(StatusBarPlugin.wrapContent(this, lynxView))
   ```

   The wrapper pads the content for the system bars, display cutout and keyboard. It also restores the status bar icon shade when system UI such as permission dialogs or the notification shade resets it.

| Property | Default | Description |
|---|---|---|
| `StatusBarPlugin.canvasColor` | `0xFFF3F5F7` | Color under the bars before JS sends one. |
| `StatusBarPlugin.startsFullscreen` | `false` | Set to `true` when a cold start shows fullscreen launch artwork. The theme must also make the system bars transparent. |
| `StatusBarPlugin.manageWindow` | `true` | Set to `false` when the host manages decor fitting, cutout mode and bar contrast itself. |

On Android 15 and later, where edge-to-edge is enforced, bar colors are drawn as color strips in the decor view.

### iOS

Register `StatusBarModule` on the `LynxConfig`.

By default the plugin calls `UIApplication.setStatusBarStyle`, which requires `UIViewControllerBasedStatusBarAppearance` set to `NO` in Info.plist. A host that manages the style itself sets a hook:

```swift
StatusBarPlugin.applyStyle = { style in
  container.update(statusBarStyle: style)
}
```

## Usage

```ts
import { StatusBar, barStyleFor } from '@lynativekit/statusbar';

const style = barStyleFor('#0E5A8A'); // { color: '#0E5A8A', darkIcons: false }
if (style) StatusBar.setStyle(style.color, style.darkIcons);

// Android only
StatusBar.setNavigationStyle('#FFFFFF', true);
const { top, bottom } = await StatusBar.setStartupFullscreen(true);
```

## API

| Function | Returns | Description |
|---|---|---|
| `isAvailable()` | `boolean` | Whether the host registered the module. |
| `has(method)` | `boolean` | Whether the host has `'setStyle'`, `'setNavigationStyle'` or `'setStartupFullscreen'`. |
| `setStyle(colorHex, darkIcons)` | `boolean` | Status bar color (`#RRGGBB`) and icon shade. |
| `setNavigationStyle(colorHex, darkIcons)` | `boolean` | Android: navigation bar color and icon shade. |
| `setStartupFullscreen(fullscreen)` | `Promise<BarInsets>` | Android: turns the fullscreen launch screen on or off. Resolves with the system bar heights `{ top, bottom }` in dp. |
| `barStyleFor(color)` | `{ color, darkIcons } \| null` | Converts `#RGB`, `#RRGGBB`, `#RRGGBBAA`, `rgb()` or `rgba()` to `#RRGGBB` and picks the icon shade with better contrast. `null` for unsupported input. |

While fullscreen, both bars are transparent with light icons and the content has no padding. Colors sent by JS in the meantime are stored and applied when fullscreen ends.

## Native module

Default name `HostStatusBar`, code `module.statusBar`. Method codes: `statusBar.*`.

## License

MIT
