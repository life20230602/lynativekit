# @lynativekit/media

Photo, camera and document pickers, image saving and sharing, text sharing, opening downloaded files in other apps, and Ogg/Opus audio decoding for Lynx apps.

The plugin processes only the media the user picked or the data the page already holds. It uploads nothing.

## Platform support

The two platforms expose different APIs:

| Feature | Android (`Media`) | iOS (`MediaMethods`) |
|---|---|---|
| Album picker | `pickVisualMedia`, `selectVisualMedia` + `prepareVisualMedia` | `pickAlbum` |
| Document picker | `pickDocuments` | — |
| System camera | `captureCamera` | — |
| Save image | `saveImage` | `saveImage` |
| Share image | `shareImage` | `shareImage` |
| Share text as `.txt` | `shareText` | `shareFile` |
| Open file in another app | `openFile` | `openFile` |
| Decode Ogg/Opus to WAV | — | `decodeVoice` |
| Write a picture to a cache file | `writeImageFile`, `clearImageFiles` | `writeImageFile`, `clearImageFiles` |
| Native interface | Lynx module, minSdk 24 | Sparkling methods, iOS 15.0 |

## Installation

```sh
npm install @lynativekit/media
```

Projects set up with the [`@lynativekit/core` scripts](../../README.md#installation) include this package automatically. Otherwise include `node_modules/@lynativekit/media/android` as the Gradle project `:lynativekit-media`, and add `pod 'LynativeKitMedia', :path => '../node_modules/@lynativekit/media'`.

The iOS pod depends on `SparklingMethod/Core`, which is not on the CocoaPods trunk. Add it to the same target with `:podspec`, or exclude this package with `use_lynativekit!(except: %w[media])`.

## Setup

### Android

Call `MediaPlugin.install()` in `Application.onCreate`, after Lynx is initialized. System pickers are launched through the Activity's `ActivityResultRegistry`, so the host does not forward results.

| Property | Default | Description |
|---|---|---|
| `MediaPlugin.fileProviderAuthority` | `null` | Use the host's own FileProvider. Its paths must cover `cache/share`, `cache/open` and `files/picked`. `null` uses the plugin's provider, `${applicationId}.lynativekit.media`. |
| `MediaPlugin.maxCameraVideoSeconds` | `0` | Longest camera recording when `captureCamera` gets no `maxSeconds`. `0`: no limit. One extra second is accepted when checking. |
| `MediaPlugin.maxFileBytes` | 20 MiB | Largest file returned, saved or shared. Larger processed results are reported with `overLimit: 'unread'`; the image original is kept only up to this size. |
| `MediaPlugin.maxSourceBytes` | 500 MiB | Picked files of this size or larger are rejected before copying with `overLimit: 'limit'`. |
| `MediaPlugin.maxImageSourceBytes` | 80 MiB | Picked images larger than this are not decoded (`overLimit: 'unread'`). |
| `MediaPlugin.maxPickCount` | `9` | Most items one album or document pick returns. |
| `MediaPlugin.imageMaxLongEdge` | `1920` | Long edge of processed images, in pixels. |
| `MediaPlugin.longImageMaxShortEdge` / `longImageMaxLongEdge` | `1280` / `4096` | Bounds for long images (long edge more than 2.6 times the short edge), so text stays readable. |
| `MediaPlugin.imageJpegQuality` | `80` | JPEG quality of re-encoded images (1 to 100). |
| `MediaPlugin.imagePassthroughBytes` | 260 KiB | JPEG, PNG and WebP images up to this size that need no rotation or scaling are returned unchanged. |
| `MediaPlugin.videoMaxLongEdge` | `1280` | Long edge of transcoded videos (720p). |
| `MediaPlugin.videoMaxBitrate` | `2000000` | Highest video bit rate of a transcode, in bit/s. |
| `MediaPlugin.videoTargetBytes` | 18 MiB | The bit rate follows the duration so the transcode stays near this size. |
| `MediaPlugin.videoPassthroughBytes` | 3 MiB | MP4 videos up to this size are not transcoded. |
| `MediaPlugin.videoTranscodeTimeoutMs` | `45000` | A transcode still running after this time is abandoned and the original is used. |
| `MediaPlugin.imageFileDirectory` | `lynativekit-images` | Directory under `cacheDir` that `writeImageFile` writes to. |
| `MediaPlugin.maxImageFileBytes` | 2 MiB | Largest picture `writeImageFile` accepts. |
| `MediaPlugin.maxImageFiles` | `300` | Most files `writeImageFile` keeps; the oldest are removed beyond this. |

The library manifest declares `CAMERA`, `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion` 28), `<queries>` for `VIEW` (`*/*`), `IMAGE_CAPTURE` and `VIDEO_CAPTURE`, and the FileProvider `io.lynativekit.media.MediaFileProvider`.

### iOS

Reference each method class once, then register Sparkling methods. Set `HostPlugins.names` first if you renamed any method.

```swift
_ = PickAlbumMethod.self
_ = SaveImageMethod.self
_ = ShareImageMethod.self
_ = ShareFileMethod.self
_ = OpenFileMethod.self
_ = DecodeVoiceMethod.self
_ = WriteImageFileMethod.self
_ = ClearImageFilesMethod.self
MethodRegistry.autoRegisterGlobalMethods()
```

Add `NSPhotoLibraryAddUsageDescription` to Info.plist for `saveImage`. `pickAlbum` uses PHPicker and needs no photo library permission.

Optional `pickAlbum` settings, static properties of `PickAlbumMethod` set before the first call:

| Property | Default | Description |
|---|---|---|
| `maxFileBytes` | 20 MiB | Largest file returned. Larger results are reported with `overLimit: 'unread'`. |
| `maxSourceBytes` | 500 MiB | Picked files of this size or larger are rejected with `overLimit: 'limit'`. |
| `imageMaxLongEdge` | `1920` | Long edge of processed images; also caps `thumbnailMaxPixelSize`. |
| `longImageMaxShortEdge` / `longImageMaxLongEdge` | `1280` / `4096` | Bounds for long images. |
| `imagePassthroughBytes` | 260 KiB | JPEG and PNG images up to this size that need no rotation or scaling are returned unchanged. |
| `videoPassthroughBytes` | 3 MiB | MP4 videos up to this size are not exported. |
| `videoExportPreset` | `nil` | `AVAssetExportSession` preset. `nil` picks by duration: 1280x720 up to 45 s, 960x540 up to 110 s, medium quality beyond. |

`writeImageFile` settings, static properties of `ImageFiles` (`LNKImageFiles`): `directoryName` (default `lynativekit-images`, under Library/Caches), `maxBytes` (2 MiB) and `maxFiles` (300).

## Usage

```ts
import { Media, MediaMethods, dataUrl, sparklingOk } from '@lynativekit/media';

// Android
const result = await Media.pickVisualMedia('all', 9);
if (!result.cancelled) {
  for (const asset of result.assets ?? []) console.log(asset.uri, asset.size);
}
await Media.saveImage(base64, 'image/png');

// iOS
const response = await MediaMethods.pickAlbum({ maxCount: 9, mediaTypes: [1, 2] });
if (sparklingOk(response)) console.log(response.data?.tempFiles);
await MediaMethods.saveImage(dataUrl(base64, 'image/png'));
```

## API

### Android: `Media`

| Function | Returns | Description |
|---|---|---|
| `isAvailable()` | `boolean` | Whether the host registered the module. |
| `has(method)` | `boolean` | Whether the host has a given method. |
| `pickVisualMedia(mode, maxCount)` | `Promise<PickResult>` | System photo picker. Copies, orients and compresses in one step. `mode`: `'image'`, `'video'` or `'all'`. |
| `selectVisualMedia(mode, maxCount)` | `Promise<PickResult>` | Two-step picking, step 1. Returns metadata and `selectionId` as soon as the picker closes. |
| `prepareVisualMedia(selectionId, preview)` | `Promise<PickedAsset>` | Step 2. `preview: true` returns only a small cover and duration. `false` copies, orients and compresses. |
| `pickDocuments(multiple)` | `Promise<PickResult>` | System document picker. |
| `captureCamera(mode, options?)` | `Promise<PickResult>` | System camera. `'video'` records, `'photo'` takes a picture. `options.maxSeconds` limits the video length (`0`: no limit); without it `MediaPlugin.maxCameraVideoSeconds` applies. A longer video resolves with `tooLong: true`. |
| `saveImage(base64, mime)` | `Promise<0 \| -1 \| -2>` | Saves to the gallery. `-2`: no storage permission (Android 9 and earlier). |
| `shareImage(base64, mime)` | `Promise<0 \| -1>` | Opens the share sheet with the image. |
| `shareText(name, text)` | `Promise<0 \| -1>` | Writes a `.txt` file and opens the share sheet. `name` must match `[A-Za-z0-9._-]{1,80}.txt`. Text is limited to 8 Mi characters. |
| `openFile(path, mime, name)` | `Promise<'ok' \| 'no-app' \| 'bad-path' \| 'fail'>` | Opens a local file with another app. |
| `writeImageFile(name, base64)` | `Promise<string>` | Writes a picture the page holds to a cache file and answers its `file://` address (`""` on failure). See below. |
| `clearImageFiles()` | `Promise<0 \| -1>` | Removes every file `writeImageFile` wrote. |

`base64` may include a `data:` prefix.

`PickResult`: `{ cancelled?, permissionDenied?, tooLong?, error?, assets?: PickedAsset[] }`.

`PickedAsset`: `selectionId`, `uri`, `name`, `mimeType`, `size`, `width`, `height`, `coverBase64`, `seconds`, `originUri`, `originSize`, `overLimit` (`'limit'`, `'unread'` or `'empty'`), `error`. Fields the host could not read are absent.

Processing:

- Picked files are copied into the app's private `files/picked` directory. Empty files and files over the size limit are rejected before copying and reported with `overLimit`.
- Images are rotated according to EXIF and scaled to `imageMaxLongEdge` (default 1920 px). Long screenshots keep more detail, PNG with transparency and GIF keep their format, and small images are unchanged. The unscaled original is kept as `originUri` when it is within `maxFileBytes`.
- Videos are transcoded to H.264 with the system MediaCodec, scaled to `videoMaxLongEdge` (default 1280 px, 720p). The first frame becomes the cover.
- If the system Photo Picker is unavailable, the plugin falls back to `ACTION_GET_CONTENT`. If a system screen never returns a result, the request resolves as cancelled when the app returns to the foreground.

`writeImageFile` exists because JS cannot write binary files and a `data:` address is decoded again by every `<image>` that shows it; a `file://` address is decoded once and cached by the image loader. `name` is `<key>-<version>.<ext>` with key and version `[A-Za-z0-9_]{1,64}` and ext `jpg`, `jpeg`, `png`, `gif` or `webp`. The bytes must start with that format's signature and be within `maxImageFileBytes`. Writing removes other files of the same key; a file of the same name and size is reused; beyond `maxImageFiles` the oldest files are removed. Nothing is downloaded or uploaded.

`openFile` accepts only existing files under `filesDir` or `cacheDir` after resolving symbolic links. A file ending in `.b64` is decoded from Base64 first. The plugin copies the file to `cache/open/<random>/<sanitized name>`, deletes the previous copy, and offers it with `ACTION_VIEW` and a read grant.

### iOS: `MediaMethods`

Each method resolves with a `SparklingResponse` and never rejects. `code` 1 means success. On failure, read the message with `sparklingMessage(response)`.

| Function | Result | Description |
|---|---|---|
| `pickAlbum(params)` | `data.tempFiles: AlbumTempFile[]` | PHPicker album picker. |
| `saveImage(payload)` | — | Saves a data URL or Base64 image to the photo library with its original bytes. |
| `shareImage(payload)` | — | Opens the share sheet with an image. |
| `shareFile(name, text)` | — | Writes a `.txt` file under `tmp/share/` and opens the share sheet. Same name rule as `shareText`. |
| `openFile(path, mime, name)` | `data.result` | Opens a file under Documents, Library/Caches or tmp with another app. |
| `decodeVoice(path)` | `data.path` | Decodes a downloaded Ogg/Opus audio file to a WAV file in the same directory. |
| `writeImageFile(name, base64)` | `data.path` | Same rules as on Android, under `Library/Caches/lynativekit-images/`. Fails with `'write failed'`. |
| `clearImageFiles()` | — | Removes every file `writeImageFile` wrote. |

`PickAlbumParams`:

| Field | Type | Description |
|---|---|---|
| `maxCount` | `number` | Maximum number of items. Default 1. |
| `mediaTypes` | `number[]` | `1` images, `2` videos. Default images only. |
| `compressionQuality` | `number` | JPEG quality, 0 to 1. Default 0.8. |
| `thumbnailMaxPixelSize` | `number` | When greater than 0, returns only a JPEG within this long edge. |
| `needBase64Data` | `boolean` | Include Base64 data. |
| `asFiles` | `boolean` | Return original files without processing. |
| `deferVideoExport` | `boolean` | Return videos before transcoding. Each entry then carries a `videoSelection` value. |
| `prepareVideo` | `string` | A `videoSelection` value from a deferred pick. Transcodes that video instead of showing the picker. |

`AlbumTempFile`: `mediaType` (1 image, 2 video), `tempFilePath`, `tempFileAbsolutePath`, `name`, `fileName`, `mimeType`, `size`, `width`, `height`, `coverBase64`, `seconds`, `originTempFilePath`, `overLimit`.

Failure messages: `'cancelled'` when the user dismisses a share sheet, and `'no-app'`, `'bad-path'` or `'fail'` for `openFile`. `openFile` copies the file to `tmp/open/<random>/<sanitized name>`, deletes the previous copy, and shows the "Open in" menu, falling back to the options menu.

### Helpers

| Export | Description |
|---|---|
| `dataUrl(base64, mime)` | Builds a data URL. Returns the input unchanged when it already is one. |
| `isCancelled(response)` | `true` when the failure message is `'cancelled'`. |
| `sparklingOk`, `sparklingMessage` | Re-exported from `@lynativekit/core`. |

## Native module

Android: default name `HostMedia`, code `module.media`. Method codes: `media.*`.

iOS: Sparkling methods with codes `method.pickAlbum`, `method.saveImage`, `method.shareImage`, `method.shareFile`, `method.openFile`, `method.decodeVoice`, `method.writeImageFile` and `method.clearImageFiles`. Default names: `host.pickAlbum`, `host.saveImage`, `host.shareImage`, `host.shareFile`, `host.openFile`, `host.decodeVoice`, `host.writeImageFile`, `host.clearImageFiles`.

## License

MIT
