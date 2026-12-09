# @lynativekit/core

Shared host bridge for all lynativekit plugins: names table, module lookup, event subscription and Sparkling method calls.

This package registers no native module of its own. Every other `@lynativekit/*` package depends on it.

## Platform support

| Android | iOS |
|---|---|
| minSdk 24 | iOS 15.0 |

## Installation

```sh
npm install @lynativekit/core
```

This package also provides the scripts that wire all installed `@lynativekit/*` packages into the native projects.

Android, in `settings.gradle.kts`:

```kotlin
// Optional: include only some packages. core is always included.
// extra["lynativekitPackages"] = listOf("notify", "scan")
apply(from = "../node_modules/@lynativekit/core/android/lynativekit.gradle")
```

Android, in the app module:

```kotlin
dependencies {
    (gradle.extra["lynativekitProjects"] as List<*>).forEach { implementation(project(it as String)) }
}
```

iOS, in the `Podfile`:

```ruby
require_relative '../node_modules/@lynativekit/core/lynativekit'

target 'YourApp' do
  use_lynativekit!                          # or use_lynativekit!(only: %w[notify]) / use_lynativekit!(except: %w[media])
end
```

Without the scripts, include `node_modules/@lynativekit/core/android` as the Gradle project `:lynativekit-core`, and add `pod 'LynativeKitCore', :path => '../node_modules/@lynativekit/core'`.

## Setup

### Android

The Activity that shows the business LynxView implements `PluginHost`:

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
        // Build and load the LynxView.
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        HostPlugins.onNewIntent(this, intent)
    }
}
```

Override `hasBusinessView()` to return `false` while no business LynxView is loaded. Plugins do not send events then.

### iOS

Call `HostPlugins.attach(lynxView)` once the business LynxView exists, preferably before it loads. Call it again when the view is replaced.

## Usage

```ts
import { callHost, configure, hasHost, onHostEvent } from '@lynativekit/core';

// Use the same names table as the native side when the host renamed anything.
configure({ names: { 'module.notify': 'MyNotify', 'event.back': 'myBack' } });

if (hasHost('notify', 'permissionState')) {
  const state = await callHost<string>('notify', 'permissionState');
}

const unsubscribe = onHostEvent('netChanged', (payload) => console.log(payload));
```

Plugin packages call these functions internally, so the names table is configured once for all of them.

## API

### JavaScript

| Export | Description |
|---|---|
| `DEFAULT_HOST_NAMES` | Default names table. Matches `host-names.example.json` and the native defaults. |
| `configure(options)` | Sets `names` (merged over the current table), `reset`, and optional overrides for `nativeModules`, `eventEmitter` and `sparklingCaller`. Pass `null` to restore a default. |
| `hostName(code)` | Name registered for a code. |
| `hostNames()` | Current table. |
| `hostModule(plugin)` | Native module object, or `undefined`. |
| `hostMethod(plugin, method)` | Bound native method, or `undefined`. |
| `hasHost(plugin, method?)` | `true` when the module, and the method if given, exists. |
| `callHost(plugin, method, ...args)` | Calls a method whose last parameter is a callback. Resolves with the callback's first argument. Rejects with `HostUnavailableError` when the method is missing. |
| `sendHost(plugin, method, ...args)` | Calls a method without a callback. Returns `false` when the method is missing or throws. |
| `onHostEvent(event, listener)` | Subscribes to the global event `event.<key>`. Returns an `Unsubscribe` function. |
| `callSparkling(method, params)` | Calls the iOS Sparkling method `method.<key>` through `NativeModules.spkPipe`. Resolves with `SparklingResponse` and never rejects. |
| `sparklingOk(response)` | `true` when `response.code === 1`. |
| `sparklingMessage(response)` | Failure message from `data.__status_message__` or `msg`, or `''`. |
| `eventPayload(args)` | Normalizes listener arguments to a single payload. |
| `asString(value)` | Returns `value` when it is a string, otherwise `''`. |
| `HostUnavailableError` | Error with `code: 'unavailable'` and the missing `target`. |

Types: `HostNameCode`, `HostPluginKey`, `HostMethodKey`, `HostEventKey`, `HostSparklingMethodKey`, `HostNamesTable`, `HostEventEmitter`, `SparklingCaller`, `SparklingResponse`, `LynativeKitOptions`, `Unsubscribe`.

### Android (`io.lynativekit.core`)

| Type | Description |
|---|---|
| `PluginHost` | Implemented by the host Activity: `activity`, `sendGlobalEvent(name, params)`, `hasBusinessView()`. |
| `HostPlugins` | `names`, `attach(host, launchIntent)`, `onNewIntent(host, intent)`, `addListener` / `removeListener`, `emit(eventCode, payload)`, `emitNamed(name, params)`, `launchForResult(contract, input, onUnavailable, callback)`, `requestPermission(permission, callback)`, `addBundleFileReader(reader)`, `readBundleFile(context, path)`, `registerModule(plugin, moduleClass)`. |
| `HostNames` | `defaults()`, `fromJson(json)`, `of(map)`, `get(code)`, `module(plugin)`, `event(event)`, `with(overrides)`, `asMap()`. |
| `HostListener` | Optional callbacks: `onAttached`, `onStarted`, `onResumed`, `onPaused`, `onStopped`, `onDestroyed(host, finishing)`, `onIntent(host, intent, coldStart)`. |
| `BundleFileReader` | Reads a business bundle file by relative path. |

`launchForResult` and `requestPermission` use the Activity's `ActivityResultRegistry`, so the host does not forward results. `readBundleFile` tries the registered readers first, then the APK assets.

### iOS (`LynativeKitCore`)

| Type | Description |
|---|---|
| `HostPlugins` (`LNKHostPlugins`) | `names`, `attach(_:)`, `emit(_:payload:)`, `emitNamed(_:params:)`, `topViewController()`, `addBundleFileReader(_:)`, `readBundleFile(_:)`, `bundleResourceRoot` (default `LynxResources`). |
| `HostNames` (`LNKHostNames`) | `fromJSON(_:)`, `name(_:)`, `module(_:)`, `event(_:)`, `method(_:)`, `with(_:)`. |

Events are always sent on the main thread. `readBundleFile` tries the registered readers first, then `<app bundle>/<bundleResourceRoot>/`.

Set `HostPlugins.names` before registering modules and Sparkling methods. Module names and Sparkling method names are read from the table at registration time.

## Native module

None. See [Configuring native names](../../README.md#configuring-native-names) for the names table.

## License

MIT
