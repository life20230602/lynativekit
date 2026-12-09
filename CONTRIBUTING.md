# Contributing

Thank you for helping improve lynativekit. This guide covers the repository layout and the checks to run before opening a pull request.

## Repository layout

```
packages/<name>/
  src/index.ts           TypeScript wrapper (compiled to dist/)
  android/               Android library (Gradle project :lynativekit-<name>, Kotlin package io.lynativekit.<name>)
  ios/                   iOS sources
  LynativeKit<Name>.podspec   CocoaPods spec
  README.md              Package documentation (shown on npm)
host-names.example.json  Default names table
verify/android/          Gradle project that compiles every Android library
verify/ios/              Empty iOS app that links every pod
```

The names table exists in three places and must stay identical: `host-names.example.json`, `DEFAULT_HOST_NAMES` in `packages/core/src/index.ts`, and the `HostNames` defaults in `packages/core/android` and `packages/core/ios`.

## Prerequisites

- Node.js 18 or later
- JDK 17 and the Android SDK, for the Android check
- Xcode, Ruby with CocoaPods, and the `xcodeproj` gem, for the iOS check

## JavaScript

```sh
npm install
npm run build
```

`npm install` links the workspace packages and installs the development dependencies. `npm run build` type-checks every package and writes `dist/`.

To see the files a package will publish:

```sh
npm pack --dry-run -w @lynativekit/locate
```

## Android

Create `verify/android/local.properties` with `sdk.dir=/path/to/Android/sdk`, then build:

```sh
cd verify/android
./gradlew assembleDebug
```

The project includes every package through `@lynativekit/core/android/lynativekit.gradle`, the same way a host does. It uses Gradle 8.2, Android Gradle Plugin 7.4.2 and Kotlin 1.8.10.

## iOS

```sh
cd verify/ios
ruby make-project.rb
SPARKLING_METHOD_PODSPEC=/path/to/SparklingMethod.podspec.json pod install
xcodebuild build \
  -workspace VerifyHost.xcworkspace \
  -scheme VerifyHost \
  -sdk iphonesimulator \
  -derivedDataPath build \
  CODE_SIGNING_ALLOWED=NO ARCHS=arm64 ONLY_ACTIVE_ARCH=YES \
  DEBUG_INFORMATION_FORMAT=dwarf GCC_GENERATE_DEBUGGING_SYMBOLS=NO
```

Without `SPARKLING_METHOD_PODSPEC`, `LynativeKitMedia` is skipped. The Lynx pods build from source, so the first build needs several gigabytes of free disk space.

Use this project instead of `pod lib lint`. The lint does not run the host `post_install` hook that raises the Lynx pods' deployment target, so it fails on current Xcode.

## Pull requests

- Keep JS, Android and iOS behavior in line. Document any platform difference in the package README.
- Update the package README and `CHANGELOG.md` when the public API changes.
- Do not commit keys, server addresses, app IDs, signing files or generated files such as `dist/`.
- Run the JavaScript build and the checks for every platform you changed.
