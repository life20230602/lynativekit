# @lynativekit/respack

Hot-update resource packs for Lynx apps: verified downloads, pack splitting, sealing into version directories, switching and pruning versions, and loading lazy bundles from the active version.

The native side only stores files and checks the sizes and SHA-256 hashes it receives. Verify signatures and decide which version to install in JS before calling it.

## Platform support

| | Android | iOS |
|---|---|---|
| Minimum version | minSdk 24 | iOS 15.0 |
| Storage root | `filesDir/res-hot/` | `Documents/res-hot/`, excluded from backup |
| Deflate decoding | `Inflater` (raw) | Compression `COMPRESSION_ZLIB` |
| Lazy bundle loading | `DYNAMIC_COMPONENT` resource provider | `LynxViewBuilder` fetcher |

Downloads run only while the app is running. There is no background download.

## Installation

```sh
npm install @lynativekit/respack
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/respack/android` as the Gradle project `:lynativekit-respack`, and add `pod 'LynativeKitResPack', :path => '../node_modules/@lynativekit/respack'`.

## Setup

Both platforms register the active version as a bundle file reader during `install`, so other plugins such as `@lynativekit/call` read sealed files first.

### Android

1. Call `ResPackPlugin.install(context)` in `Application.onCreate`, after Lynx is initialized.
2. To load lazy bundles from the active version, call `ResPackPlugin.installBundleProvider(lynxView, placeholder, builtinAsset)` before the LynxView loads. Other URLs go to the default loader.

`installBundleProvider` puts a `DYNAMIC_COMPONENT` resource provider into the runtime options of that LynxView through reflection. It returns `false` if the Lynx internals have changed. `builtinAsset` is an optional APK asset path used when no version is sealed. It defaults to `null`, in which case the load fails and the page can offer a retry.

Keep the ReactLynx `engineVersion` at its default. Engine versions 3.9 and later load lazy bundles through `lynx.fetchBundle`, which does not use this provider.

Set `ResPackPlugin.directoryName` (default `res-hot`) before `install` to change the storage directory. The library manifest declares `INTERNET`.

### iOS

1. Register `ResPackModule` on the `LynxConfig`.
2. Call `ResPackPlugin.install()` at start-up.
3. To load lazy bundles from the active version, call `ResPackPlugin.installFetcher(on: builder, placeholder: placeholder, builtinPath: builtinPath)` on the `LynxViewBuilder` after any other fetcher is set. Other URLs go to the previous fetcher. `placeholder` defaults to `DEFAULT_BUNDLE_PLACEHOLDER`. `builtinPath` is relative to the app bundle root and is used when no version is sealed. The default `nil` fails the load instead.

Set `ResPackPlugin.directoryName` (default `res-hot`) before use to change the storage directory. No Info.plist keys are required. Only HTTPS URLs are accepted.

## Usage

```ts
import { ResPack, type PackEntry } from '@lynativekit/respack';

const unsubscribe = ResPack.onProgress(({ received, total }) => {
  if (total > 0) console.log(received / total);
});

const result = await ResPack.download(12, url, 'main.lynx.bundle', size, sha256);
if (result === 'ok' && (await ResPack.seal(12, ['main.lynx.bundle'])) === 'ok') {
  await ResPack.setActive(12);
  await ResPack.prune([12]);
}
```

Load a lazy bundle from the active version by importing the placeholder URL:

```tsx
import { lazy } from '@lynx-js/react';

const Feature = lazy(() => import('https://res.bundle.invalid/main.lynx.bundle'));
```

## API

Each method resolves with `'ok'` or an error string such as `'bad-args'`, `'bad-path'`, `'bad-url'`, `'size-mismatch'`, `'hash-mismatch'` or `'not-sealed'`. Host errors do not reject the Promise.

| Function | Description |
|---|---|
| `isAvailable()` | Whether the host has `download`, `seal`, `setActive` and `prune`. |
| `has(method)` | Whether the host has a given method. |
| `download(version, url, path, size, sha256)` | Downloads one file to `staging/<version>/<path>`. Reuses a verified identical file already staged or in a sealed version. Maximum 16 MiB per file. |
| `downloadPack(version, url, size, sha256, entries)` | Downloads a single-file pack, verifies it and splits it into `staging/<version>/` by `entries`. Maximum 64 MiB and 1024 entries. |
| `downloadPackDeflated(version, url, packedSize, packedSha256, size, sha256, entries)` | Same as `downloadPack` for a raw-deflate compressed pack. Verifies the compressed file, inflates it, then verifies the pack. Progress counts compressed bytes. |
| `seal(version, paths)` | Verifies the staged files, writes a `.sealed` record and moves them to `versions/<version>/`. |
| `setActive(version)` | Makes a sealed version current. `'not-sealed'` if it was never sealed. |
| `prune(keep)` | Deletes every version and staging area except the version numbers in `keep`. |
| `onProgress(listener)` | Subscribes to download progress. Returns `Unsubscribe`. |

`entries`, `paths` and `keep` accept arrays or JSON strings. `PackEntry`: `{ path: string, offset: number, size: number, sha256: string }`. Entries must have valid, unique paths and must not overlap or extend past the pack.

Rules for every method:

- URLs must be HTTPS. Redirects are refused.
- Target paths are resolved with symbolic links and must stay inside the storage root, otherwise the result is `'bad-path'`.
- Files are written to a temporary name, verified, then renamed. On failure the files written by that call are removed.

`DEFAULT_BUNDLE_PLACEHOLDER` is `'https://res.bundle.invalid/main.lynx.bundle'`. The `.invalid` domain never resolves, so the URL is never fetched from the network.

## Events

| Code | Default name | Payload |
|---|---|---|
| `event.resPackProgress` | `hostResPackProgress` | `ResPackProgress`: `{ version: number, path: string, received: number, total: number }`. `path` is `''` for a pack. Sent at most every 100 ms per request and once on completion. |

## Native module

Default name `HostResPack`, code `module.resPack`. Method codes: `resPack.*`.

## License

MIT
