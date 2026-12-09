# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## Unreleased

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
