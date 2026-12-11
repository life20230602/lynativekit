# lynativekit

面向 [Lynx](https://lynxjs.org) 应用的 Android 与 iOS 原生插件，每个插件发布为一个独立的 npm 包。

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

[English](README.md) | 简体中文

## 特性

- `@lynativekit/*` 下共十个小包，按需安装。
- 每个包都包含 Android library、CocoaPods spec 和带类型的 TypeScript 封装。
- 一个 Gradle 脚本和一个 Podfile 辅助方法即可把已安装的包接入原生工程。
- 基于 Promise 的 JS API，结果和事件订阅均有类型。
- 模块名、事件名和方法名可通过统一的名字表配置。
- 原生代码只提供设备能力，应用逻辑保留在 JS。

## 包列表

| 包 | 说明 | Android | iOS |
|---|---|:---:|:---:|
| [`@lynativekit/core`](packages/core/README.md) | 公共宿主桥接：名字表、模块查找、事件、Sparkling 方法调用 | ✓ | ✓ |
| [`@lynativekit/notify`](packages/notify/README.md) | 本地通知、通知点击、网络变化、保活支持、iOS 远程推送（APNs） | ✓ | ✓ |
| [`@lynativekit/call`](packages/call/README.md) | 基于系统 WebView 中声网 Web SDK 的语音和视频通话，`<agora-video>` 元件 | ✓ | ✓ |
| [`@lynativekit/media`](packages/media/README.md) | 相册、相机和文件选择，保存与分享，用其他应用打开文件 | ✓ | ✓ |
| [`@lynativekit/scan`](packages/scan/README.md) | 二维码扫描：`<qr-camera>` 元件、手电筒、相册识别 | ✓ | ✓ |
| [`@lynativekit/exit`](packages/exit/README.md) | 在 JS 中处理返回键、退出、重载页面、兜底媒体播放 | ✓ | ✓ |
| [`@lynativekit/statusbar`](packages/statusbar/README.md) | 状态栏和导航栏样式、全屏启动页 | ✓ | ✓ |
| [`@lynativekit/respack`](packages/respack/README.md) | 热更新资源包：校验下载、封存、切换、懒加载包入口 | ✓ | ✓ |
| [`@lynativekit/input`](packages/input/README.md) | `<input>` 和 `<textarea>` 元件，支持 `blur`、`setValue`、密码类型和透明光标 | ✓ | ✓ |
| [`@lynativekit/locate`](packages/locate/README.md) | 前台单次定位和定位权限 | ✓ | ✓ |

所有插件包都依赖 `@lynativekit/core`。各平台的差异见各包的 README。

## 环境要求

| | 版本 |
|---|---|
| Lynx | 4.2.x（Android `org.lynxsdk.lynx` 4.2.0，iOS pod `Lynx` 4.2.0） |
| Android | minSdk 24，compileSdk 34 及以上，Java 11 |
| Android 构建 | Android Gradle Plugin 7.4+ 和 Kotlin 1.8+，由宿主工程提供 |
| iOS | iOS 15.0+，Swift 5 |
| Node.js | 18 及以上 |

`@lynativekit/call`、`@lynativekit/scan` 和 `@lynativekit/input` 使用 kapt，宿主构建需要能解析 `org.jetbrains.kotlin.kapt` 插件。iOS 上的 `@lynativekit/media` 依赖 `SparklingMethod`。

## 安装

安装需要的包，`@lynativekit/core` 会随之安装。

```sh
npm install @lynativekit/notify @lynativekit/scan @lynativekit/locate
```

以下示例假定原生工程位于 `android/` 和 `ios/`，与 `node_modules/` 同级。

### Android

在 `android/settings.gradle.kts` 中加入一行：

```kotlin
apply(from = "../node_modules/@lynativekit/core/android/lynativekit.gradle")
```

该脚本会把每个已安装的 `@lynativekit/*` 包引入为 Gradle 项目 `:lynativekit-<name>`。如只需其中一部分，在 `apply` 之前设置 `lynativekitPackages`，`core` 始终会被引入。

```kotlin
extra["lynativekitPackages"] = listOf("notify", "scan")
apply(from = "../node_modules/@lynativekit/core/android/lynativekit.gradle")
```

然后在 App 模块（`android/app/build.gradle.kts`）中依赖这些项目：

```kotlin
dependencies {
    (gradle.extra["lynativekitProjects"] as List<*>).forEach { implementation(project(it as String)) }
}
```

Groovy 构建使用 `apply from: '../node_modules/@lynativekit/core/android/lynativekit.gradle'` 和 `ext.lynativekitPackages = ['notify', 'scan']`。

宿主 `gradle.properties` 中的可选属性：

| 属性 | 默认值 | 说明 |
|---|---|---|
| `lynativekit.lynxVersion` | `4.2.0` | 插件编译所依赖的 Lynx 版本，引擎由宿主 App 提供 |
| `lynativekit.compileSdk` | `34` | 插件库的 compileSdk |
| `lynativekit.coreProject` | `:lynativekit-core` | core 项目的 Gradle 路径 |

权限、服务、Provider 和 `<queries>` 均声明在各库的清单中，会合并进 App。

### iOS

在 `ios/Podfile` 中引入辅助方法，并在 App target 内调用：

```ruby
require_relative '../node_modules/@lynativekit/core/lynativekit'

target 'YourApp' do
  use_lynativekit!                          # 所有已安装的包
  # use_lynativekit!(only: %w[notify scan]) # 只引入这些，core 始终引入
  # use_lynativekit!(except: %w[media])     # 除这些以外的全部
end
```

然后执行 `pod install`。Podfile 还需要 Lynx 4.2 宿主的常规设置：

- `use_modular_headers!`，使 Swift 插件能以模块方式引用 Lynx。
- `inhibit_all_warnings!`，因为 Lynx 源码在 15.0 部署目标下会产生弃用警告。
- 一个 `post_install` 钩子，把所有 pod target 的 `IPHONEOS_DEPLOYMENT_TARGET` 提到 `15.0`。
- 使用 `@lynativekit/media` 时，用 `:podspec` 引入 `SparklingMethod`，该 pod 不在 CocoaPods trunk 上。

完整示例见 [`verify/ios/Podfile`](verify/ios/Podfile)。

## 宿主接入

### Android

在 `Application.onCreate` 中、Lynx 初始化之后登记插件模块：

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // 先初始化 Lynx。
        NotifyPlugin.install(this)
        ScanPlugin.install()
        LocatePlugin.install()
    }
}
```

承载 LynxView 的 Activity 实现 `PluginHost`，并在 `onCreate` 中接入：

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

生命周期、权限申请和 Activity 结果都经 `HostPlugins` 交给插件，宿主无需转发。

### iOS

1. 在应用 LynxView 使用的 `LynxConfig` 上登记模块类，并把元件类登记为 UI 组件：

   ```swift
   config.register(NotifyModule.self)
   config.register(ScanModule.self)
   config.register(LocateModule.self)
   config.registerUI(LNKScanCameraUI.self, withName: "qr-camera")
   config.registerUI(LNKInput.self, withName: "input")
   ```

2. LynxView 创建后接入，尽量在加载之前：

   ```swift
   HostPlugins.attach(lynxView)
   ```

3. 在 `application(_:didFinishLaunchingWithOptions:)` 中执行所用包的启动钩子，例如 `NotifyCenter.shared.startIfNeeded()` 和 `ScanModule.install()`。

4. 在 Info.plist 中加入各包要求的用途说明。

5. 需要 iOS 远程推送时，把 AppDelegate 的 APNs 回调转给 `NotifyCenter`（见 notify 的 README）。

各包特有的接入步骤见其 README。

## 使用

```ts
import { configure } from '@lynativekit/core';
import { Locate, isFix } from '@lynativekit/locate';
import { Notify } from '@lynativekit/notify';

// 仅当宿主使用了非默认名字时需要。
configure({ names: hostNames });

const fix = await Locate.current();
if (isFix(fix)) {
  console.log(fix.lat, fix.lng);
}

const unsubscribe = Notify.onNetChanged(({ online }) => {
  console.log('online', online);
});
```

API 约定：

- 带回调的原生方法返回 `Promise`，兑现为规整后的回调值。
- 宿主没有对应模块或方法时，Promise 以 `@lynativekit/core` 的 `HostUnavailableError` 拒绝。
- 不带回调的原生方法返回 `boolean`，表示调用是否已发出。
- `isAvailable()` 和 `has(method)` 用于探测宿主提供的能力。
- `onNetChanged(listener)` 等事件订阅返回取消订阅函数，格式不符的事件会被丢弃。
- 与其他 Lynx 原生模块一样，在后台线程调用，例如事件处理函数和 effect 中。

各包发布的是编译后的 ES2019 模块和类型声明，无需修改构建配置。

## 配置原生名字

原生模块名、全局事件名和 iOS Sparkling 方法名按代号查找，默认值均为中性名字：

| 代号 | 默认值 |
|---|---|
| `module.notify`、`module.call`、`module.media`、`module.scan` | `HostNotify`、`HostCall`、`HostMedia`、`HostScan` |
| `module.exit`、`module.statusBar`、`module.resPack`、`module.locate` | `HostExit`、`HostStatusBar`、`HostResPack`、`HostLocate` |
| `event.back`、`event.notifyOpen`、`event.netChanged` | `hostBack`、`hostNotifyOpen`、`hostNetChanged` |
| `event.scanCode`、`event.resPackProgress`、`event.rtc` | `hostScanCode`、`hostResPackProgress`、`hostRtc` |
| `event.remoteToken`、`event.remoteTokenError`、`event.remoteMessage` | `hostRemoteToken`、`hostRemoteTokenError`、`hostRemoteMessage` |
| `method.pickAlbum`、`method.saveImage`、`method.shareImage` | `host.pickAlbum`、`host.saveImage`、`host.shareImage` |
| `method.shareFile`、`method.openFile`、`method.decodeVoice` | `host.shareFile`、`host.openFile`、`host.decodeVoice` |
| `method.writeImageFile`、`method.clearImageFiles` | `host.writeImageFile`、`host.clearImageFiles` |
| `node.imeCloser` | `host-ime-closer` |

完整的表见 [`host-names.example.json`](host-names.example.json)。改名时两端加载同一份表，原生侧须在插件登记模块之前设置：

```kotlin
// Android，在各 install() 之前
HostPlugins.names = HostNames.fromJson(assets.open("host-names.json").reader().readText())
```

```swift
// iOS，在登记模块和 Sparkling 方法之前
HostPlugins.names = HostNames.fromJSON(data) ?? HostNames()
```

```ts
// JS
configure({ names: hostNames });
```

方法名不能更改。Android 按 Kotlin 函数名派发，iOS 为保持同一契约也使用相同的名字。`notify.show` 等方法代号须保持默认值。`node.*` 代号只由 JS 读取。

## 安全

本仓库不包含任何密钥、服务端地址、公钥、App ID、签名文件或证书。声网 App ID、热更新签名密钥等凭据由应用在运行时提供。

## 参与贡献

见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 许可

[MIT](LICENSE)。`@lynativekit/input` 的部分文件改自 Lynx 和 Sparkling，仍适用 Apache License 2.0，详见其 [NOTICE](packages/input/NOTICE)。
