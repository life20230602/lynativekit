# lynativekit

Native plugins for [Lynx](https://lynxjs.org) apps on Android and iOS, published as one npm package per plugin.

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

English | [Simplified Chinese](README.zh-CN.md)

## Features

- Ten small packages under `@lynativekit/*`. Install only the plugins you need.
- Each package ships an Android library, a CocoaPods spec and a typed TypeScript wrapper.
- One Gradle script and one Podfile helper wire every installed package into the native projects.
- Promise-based JS API with typed results and event subscriptions.
- Module, event and method names are configurable through a shared names table.
- Native code only provides device capabilities. Application logic stays in JS.

## Packages

| Package | Description | Android | iOS |
|---|---|:---:|:---:|
| [`@lynativekit/core`](packages/core/README.md) | Shared host bridge: names table, module lookup, events, Sparkling method calls | ✓ | ✓ |
| [`@lynativekit/notify`](packages/notify/README.md) | Local notifications, notification taps, network changes, keep-alive support, iOS remote notifications (APNs) | ✓ | ✓ |
| [`@lynativekit/call`](packages/call/README.md) | Voice and video calls on the Agora Web SDK in a system WebView, `<agora-video>` element | ✓ | ✓ |
| [`@lynativekit/media`](packages/media/README.md) | Photo, camera and document pickers, saving and sharing, opening files in other apps | ✓ | ✓ |
| [`@lynativekit/scan`](packages/scan/README.md) | QR code scanning with a `<qr-camera>` element, torch and album recognition | ✓ | ✓ |
| [`@lynativekit/exit`](packages/exit/README.md) | Back key handling in JS, exit, page reload, fallback media player | ✓ | ✓ |
| [`@lynativekit/statusbar`](packages/statusbar/README.md) | Status bar and navigation bar styling, fullscreen launch screen | ✓ | ✓ |
| [`@lynativekit/respack`](packages/respack/README.md) | Hot-update resource packs: verified download, sealing, switching, lazy bundle loading | ✓ | ✓ |
| [`@lynativekit/input`](packages/input/README.md) | `<input>` and `<textarea>` elements with `blur`, `setValue`, password type and transparent caret | ✓ | ✓ |
| [`@lynativekit/locate`](packages/locate/README.md) | One foreground location fix and location permission | ✓ | ✓ |

Every plugin package depends on `@lynativekit/core`. Platform differences are listed in each package README.

## Requirements

| | Version |
|---|---|
| Lynx | 4.2.x (Android `org.lynxsdk.lynx` 4.2.0, iOS pod `Lynx` 4.2.0) |
| Android | minSdk 24, compileSdk 34 or later, Java 11 |
| Android build | Android Gradle Plugin 7.4+ and Kotlin 1.8+, provided by the host project |
| iOS | iOS 15.0+, Swift 5 |
| Node.js | 18 or later |

`@lynativekit/call`, `@lynativekit/scan` and `@lynativekit/input` use kapt, so the host build must be able to resolve the `org.jetbrains.kotlin.kapt` plugin. `@lynativekit/media` on iOS depends on `SparklingMethod`.

## Installation

Install the packages you need. `@lynativekit/core` is installed with them.

```sh
npm install @lynativekit/notify @lynativekit/scan @lynativekit/locate
```

The examples below assume the native projects live in `android/` and `ios/`, next to `node_modules/`.

### Android

Add one line to `android/settings.gradle.kts`:

```kotlin
apply(from = "../node_modules/@lynativekit/core/android/lynativekit.gradle")
```

This includes every installed `@lynativekit/*` package as the Gradle project `:lynativekit-<name>`. To include only some of them, set `lynativekitPackages` before the `apply` line. `core` is always included.

```kotlin
extra["lynativekitPackages"] = listOf("notify", "scan")
apply(from = "../node_modules/@lynativekit/core/android/lynativekit.gradle")
```

Then depend on the included projects from the app module (`android/app/build.gradle.kts`):

```kotlin
dependencies {
    (gradle.extra["lynativekitProjects"] as List<*>).forEach { implementation(project(it as String)) }
}
```

Groovy builds use `apply from: '../node_modules/@lynativekit/core/android/lynativekit.gradle'` and `ext.lynativekitPackages = ['notify', 'scan']`.

Optional properties in the host `gradle.properties`:

| Property | Default | Description |
|---|---|---|
| `lynativekit.lynxVersion` | `4.2.0` | Lynx version the plugins compile against. The host app provides the engine. |
| `lynativekit.compileSdk` | `34` | compileSdk of the plugin libraries |
| `lynativekit.coreProject` | `:lynativekit-core` | Gradle path of the core project |

Permissions, services, providers and `<queries>` entries are declared in each library manifest and merged into the app.

### iOS

Add the helper to `ios/Podfile` and call it inside the app target:

```ruby
require_relative '../node_modules/@lynativekit/core/lynativekit'

target 'YourApp' do
  use_lynativekit!                          # every installed package
  # use_lynativekit!(only: %w[notify scan]) # only these; core is always added
  # use_lynativekit!(except: %w[media])     # all but these
end
```

Then run `pod install`. The Podfile also needs the usual Lynx 4.2 host settings:

- `use_modular_headers!`, so the Swift plugins can import Lynx as a module.
- `inhibit_all_warnings!`, because Lynx sources emit deprecation warnings at a 15.0 deployment target.
- A `post_install` hook that raises `IPHONEOS_DEPLOYMENT_TARGET` of every pod target to `15.0`.
- For `@lynativekit/media`, a `SparklingMethod` pod added with `:podspec`, because it is not on the CocoaPods trunk.

See [`verify/ios/Podfile`](verify/ios/Podfile) for a complete example.

## Host setup

### Android

Register the plugin modules in `Application.onCreate`, after Lynx is initialized:

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Initialize Lynx first.
        NotifyPlugin.install(this)
        ScanPlugin.install()
        LocatePlugin.install()
    }
}
```

The Activity that shows the LynxView implements `PluginHost` and attaches itself in `onCreate`:

```kotlin
class MainActivity : ComponentActivity(), PluginHost {
    private var lynxView: LynxView? = null

    override val activity: ComponentActivity get() = this

    override fun sendGlobalEvent(name: String, params: JavaOnlyArray) {
        lynxView?.sendGlobalEvent(name, params)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HostPlugins.attach(this)
        val view = LynxViewBuilder()
            .addBehaviors(ScanPlugin.behaviors() + InputPlugin.behaviors())
            .build(this)
        lynxView = view
        setContentView(view)
        view.renderTemplateUrl("main.lynx.bundle", "")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        HostPlugins.onNewIntent(this, intent)
    }
}
```

Lifecycle events, permission prompts and activity results reach the plugins through `HostPlugins`. The host does not forward them.

### iOS

1. Register the module classes on the `LynxConfig` used for the app's LynxView, and the element classes as UI components:

   ```swift
   config.register(NotifyModule.self)
   config.register(ScanModule.self)
   config.register(LocateModule.self)
   config.registerUI(LNKScanCameraUI.self, withName: "qr-camera")
   config.registerUI(LNKInput.self, withName: "input")
   ```

2. Attach the LynxView after it is created, before it loads if possible:

   ```swift
   HostPlugins.attach(lynxView)
   ```

3. In `application(_:didFinishLaunchingWithOptions:)`, run the start-up hooks of the packages you use, for example `NotifyCenter.shared.startIfNeeded()` and `ScanModule.install()`.

4. Add the Info.plist usage descriptions the packages require.

5. For iOS remote notifications, forward the APNs callbacks of the AppDelegate to `NotifyCenter` (see the notify README).

Each package README lists its own setup steps.

## Usage

```ts
import { configure } from '@lynativekit/core';
import { Locate, isFix } from '@lynativekit/locate';
import { Notify } from '@lynativekit/notify';

// Only needed when the host registered non-default names.
configure({ names: hostNames });

const fix = await Locate.current();
if (isFix(fix)) {
  console.log(fix.lat, fix.lng);
}

const unsubscribe = Notify.onNetChanged(({ online }) => {
  console.log('online', online);
});
```

API conventions:

- Native methods with a callback return a `Promise` that resolves with the normalized callback value.
- If the host does not have the module or method, the Promise rejects with `HostUnavailableError` from `@lynativekit/core`.
- Native methods without a callback return a `boolean` that tells whether the call was sent.
- `isAvailable()` and `has(method)` check what the host provides.
- Event subscriptions such as `onNetChanged(listener)` return a function that removes the listener. Malformed events are dropped.
- Call the API from the background thread, for example in event handlers and effects, as with any Lynx native module.

Packages ship compiled ES2019 modules and type declarations, so no build configuration changes are needed.

## Configuring native names

Native module names, global event names and iOS Sparkling method names are looked up by code. All defaults are neutral names:

| Code | Default |
|---|---|
| `module.notify`, `module.call`, `module.media`, `module.scan` | `HostNotify`, `HostCall`, `HostMedia`, `HostScan` |
| `module.exit`, `module.statusBar`, `module.resPack`, `module.locate` | `HostExit`, `HostStatusBar`, `HostResPack`, `HostLocate` |
| `event.back`, `event.notifyOpen`, `event.netChanged` | `hostBack`, `hostNotifyOpen`, `hostNetChanged` |
| `event.scanCode`, `event.resPackProgress`, `event.rtc` | `hostScanCode`, `hostResPackProgress`, `hostRtc` |
| `event.remoteToken`, `event.remoteTokenError`, `event.remoteMessage` | `hostRemoteToken`, `hostRemoteTokenError`, `hostRemoteMessage` |
| `method.pickAlbum`, `method.saveImage`, `method.shareImage` | `host.pickAlbum`, `host.saveImage`, `host.shareImage` |
| `method.shareFile`, `method.openFile`, `method.decodeVoice` | `host.shareFile`, `host.openFile`, `host.decodeVoice` |
| `method.writeImageFile`, `method.clearImageFiles` | `host.writeImageFile`, `host.clearImageFiles` |
| `node.imeCloser` | `host-ime-closer` |

The full table is in [`host-names.example.json`](host-names.example.json). To rename, load the same table on both sides. Set it natively before the plugins register their modules:

```kotlin
// Android, before the install() calls
HostPlugins.names = HostNames.fromJson(assets.open("host-names.json").reader().readText())
```

```swift
// iOS, before registering modules and Sparkling methods
HostPlugins.names = HostNames.fromJSON(data) ?? HostNames()
```

```ts
// JS
configure({ names: hostNames });
```

Method names cannot be changed. Android dispatches by the Kotlin function name, and iOS uses the same names to keep one contract. Keep method codes such as `notify.show` at their defaults. `node.*` codes are read by JS only.

## Security

The repository contains no keys, secrets, server addresses, public keys, app IDs, signing files or certificates. Credentials such as the Agora App ID and hot-update signing keys are supplied by your app at runtime.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md).

## License

[MIT](LICENSE). Parts of `@lynativekit/input` are derived from Lynx and Sparkling and remain under the Apache License 2.0; see its [NOTICE](packages/input/NOTICE).
