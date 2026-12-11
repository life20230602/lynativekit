import { asString, callHost, callSparkling, hasHost, type SparklingResponse } from '@lynativekit/core';

export { sparklingMessage, sparklingOk } from '@lynativekit/core';
export type { SparklingResponse } from '@lynativekit/core';

// ---------------------------------------------------------------------------------------------------------------
// Android: module `HostMedia` (`module.media`, default name, configurable).
// ---------------------------------------------------------------------------------------------------------------

/** Why an item was dropped before copying: over the size limit, unreadable size, or empty. */
export type OverLimitReason = 'limit' | 'unread' | 'empty';

/** One picked item. Fields the host could not read are absent. */
export interface PickedAsset {
  /** Two-step picking: the id to pass to {@link Media.prepareVisualMedia}. */
  selectionId?: string;
  /** Local `file://` URI of the copy in the app's private `files/picked` (after preparing). */
  uri?: string;
  name?: string;
  mimeType?: string;
  size?: number;
  width?: number;
  height?: number;
  /** Small JPEG cover, Base64. */
  coverBase64?: string;
  /** Video duration in seconds. */
  seconds?: number;
  /** Images: the unscaled original, kept when it is within the host's size limit. */
  originUri?: string;
  originSize?: number;
  overLimit?: OverLimitReason;
  /** Set when picked with `deferVideoExport`; pass it as `prepareVideo` to export the video. */
  videoSelection?: string;
  /** Set when preparing this item failed. */
  error?: string;
}

export interface PickResult {
  cancelled?: boolean;
  permissionDenied?: boolean;
  /** Camera video longer than the requested limit. */
  tooLong?: boolean;
  error?: string;
  assets?: PickedAsset[];
}

/** Options of {@link Media.captureCamera}. */
export interface CaptureOptions {
  /** Longest video in seconds; 0 for no limit. A video longer than this (plus one second) resolves with `tooLong`. */
  maxSeconds?: number;
}

/** `"image"`, `"video"`, or anything else for both. */
export type VisualMediaMode = 'image' | 'video' | 'all';

/** 0 saved / shared, -1 failed, -2 no storage permission (Android 9 and older, `saveImage` only). */
export type MediaCode = 0 | -1 | -2;

/** `openFile` result. */
export type OpenFileResult = 'ok' | 'no-app' | 'bad-path' | 'fail';

function asPick(raw: unknown): PickResult {
  return raw && typeof raw === 'object' ? (raw as PickResult) : { error: 'fail' };
}

function asCode(raw: unknown): MediaCode {
  return raw === 0 || raw === -2 ? raw : -1;
}

function asOpen(raw: unknown): OpenFileResult {
  return raw === 'ok' || raw === 'no-app' || raw === 'bad-path' ? raw : 'fail';
}

/** Android media module. On iOS use {@link MediaMethods}. */
export const Media = {
  /** True when the host registered the module (Android hosts). */
  isAvailable: (): boolean => hasHost('media'),
  /** True when the host has this method (older hosts may lack the two-step picker or `openFile`). */
  has: (method: 'pickVisualMedia' | 'selectVisualMedia' | 'prepareVisualMedia' | 'pickDocuments' | 'captureCamera' | 'saveImage' | 'shareImage' | 'shareText' | 'openFile' | 'writeImageFile' | 'clearImageFiles'): boolean =>
    hasHost('media', method),

  /** System photo picker; copies, orients and compresses in one step. */
  pickVisualMedia: async (mode: VisualMediaMode, maxCount: number): Promise<PickResult> =>
    asPick(await callHost('media', 'pickVisualMedia', mode, maxCount)),

  /** Two-step picking, step 1: metadata and `selectionId` only, as soon as the picker returns. */
  selectVisualMedia: async (mode: VisualMediaMode, maxCount: number): Promise<PickResult> =>
    asPick(await callHost('media', 'selectVisualMedia', mode, maxCount)),

  /** Step 2: `preview` true gives only a small cover (and duration); false copies, orients, compresses. */
  prepareVisualMedia: async (selectionId: string, preview: boolean): Promise<PickedAsset> => {
    const raw = await callHost('media', 'prepareVisualMedia', selectionId, preview);
    return raw && typeof raw === 'object' ? (raw as PickedAsset) : { error: 'fail' };
  },

  /** System document picker. */
  pickDocuments: async (multiple: boolean): Promise<PickResult> => asPick(await callHost('media', 'pickDocuments', multiple)),

  /**
   * System camera: `"video"` records, anything else takes a photo. `maxSeconds` limits the video length (0: no
   * limit); without it the host's `MediaPlugin.maxCameraVideoSeconds` applies (default 0).
   */
  captureCamera: async (mode: 'photo' | 'video', options?: CaptureOptions): Promise<PickResult> => {
    const max = options?.maxSeconds;
    const seconds = typeof max === 'number' && Number.isFinite(max) && max >= 0 ? Math.floor(max) : -1;
    return asPick(await callHost('media', 'captureCamera', mode, seconds));
  },

  /** Saves an image to the gallery. `base64` may carry a `data:` prefix. */
  saveImage: async (base64: string, mime: string): Promise<MediaCode> => asCode(await callHost('media', 'saveImage', base64, mime)),

  /** Opens the system share sheet with an image. 0 once the sheet opens. */
  shareImage: async (base64: string, mime: string): Promise<MediaCode> => asCode(await callHost('media', 'shareImage', base64, mime)),

  /** Writes `text` to a `.txt` (name `[A-Za-z0-9._-]{1,80}.txt`) and opens the share sheet. */
  shareText: async (name: string, text: string): Promise<MediaCode> => asCode(await callHost('media', 'shareText', name, text)),

  /**
   * Hands a local file (under the app's `filesDir` / `cacheDir`; `.b64` files are Base64 copies decoded first) to
   * another app. `name` becomes the shared copy's file name after sanitising.
   */
  openFile: async (path: string, mime: string, name: string): Promise<OpenFileResult> =>
    asOpen(await callHost('media', 'openFile', path, mime, name)),

  /**
   * Writes a picture the page holds into the plugin's cache directory so `<image>` can show it from a file:// address
   * (a data: address is decoded again by every `<image>`). `name` is `<key>-<version>.<jpg|jpeg|png|gif|webp>` (key and
   * version `[A-Za-z0-9_]{1,64}`); other files of the same key are removed. Answers the file:// address, or `""`.
   */
  writeImageFile: async (name: string, base64: string): Promise<string> => {
    const raw = await callHost('media', 'writeImageFile', name, base64);
    return typeof raw === 'string' ? raw : '';
  },

  /** Removes every file {@link Media.writeImageFile} wrote. */
  clearImageFiles: async (): Promise<MediaCode> => asCode(await callHost('media', 'clearImageFiles')),
} as const;

// ---------------------------------------------------------------------------------------------------------------
// iOS: Sparkling methods (`method.*`, default names `host.pickAlbum`, …, configurable).
// Responses: code 1 success; failure code 0 with `data.__status_message__`. These never reject.
// ---------------------------------------------------------------------------------------------------------------

export interface PickAlbumParams {
  maxCount?: number;
  /** 1 image, 2 video. */
  mediaTypes?: number[];
  compressionQuality?: number;
  thumbnailMaxPixelSize?: number;
  needBase64Data?: boolean;
  asFiles?: boolean;
  /** Return videos right after picking without exporting them; each result carries `videoSelection`. */
  deferVideoExport?: boolean;
  /** Export a video picked with `deferVideoExport`: pass its `videoSelection`. */
  prepareVideo?: string;
  [param: string]: unknown;
}

export interface AlbumTempFile {
  /** 1 image, 2 video. */
  mediaType?: number;
  tempFilePath?: string;
  tempFileAbsolutePath?: string;
  name?: string;
  fileName?: string;
  mimeType?: string;
  size?: number;
  width?: number;
  height?: number;
  coverBase64?: string;
  seconds?: number;
  originTempFilePath?: string;
  overLimit?: OverLimitReason;
  [field: string]: unknown;
}

/** iOS media methods. On Android use {@link Media}. */
export const MediaMethods = {
  /** PHPicker album picking; result in `data.tempFiles`. */
  pickAlbum: (params: PickAlbumParams): Promise<SparklingResponse<{ tempFiles?: AlbumTempFile[] }>> => callSparkling('pickAlbum', params),

  /** Saves a data URL or Base64 image to the photo library (original bytes). */
  saveImage: (payload: string): Promise<SparklingResponse> => callSparkling('saveImage', { payload }),

  /** System share sheet with an image; dismissing it fails with message `"cancelled"`. */
  shareImage: (payload: string): Promise<SparklingResponse> => callSparkling('shareImage', { payload }),

  /** Writes a `.txt` (same name rule as Android `shareText`) and opens the share sheet; dismissing fails with `"cancelled"`. */
  shareFile: (name: string, text: string): Promise<SparklingResponse> => callSparkling('shareFile', { name, text }),

  /** Hands a file under Documents, Library/Caches or tmp to another app. Failure messages: `no-app`, `bad-path`, `fail`. */
  openFile: (path: string, mime: string, name: string): Promise<SparklingResponse<{ result?: string }>> =>
    callSparkling('openFile', { path, mime, name }),

  /** Decodes a downloaded Ogg/Opus audio file to WAV next to it; `data.path` is the WAV. */
  decodeVoice: (path: string): Promise<SparklingResponse<{ path?: string }>> => callSparkling('decodeVoice', { path }),

  /** Same as Android {@link Media.writeImageFile}; `data.path` is the file:// address. Fails with `"write failed"`. */
  writeImageFile: (name: string, base64: string): Promise<SparklingResponse<{ path?: string }>> =>
    callSparkling('writeImageFile', { name, base64 }),

  /** Removes every file {@link MediaMethods.writeImageFile} wrote. */
  clearImageFiles: (): Promise<SparklingResponse> => callSparkling('clearImageFiles', {}),
} as const;

/** Builds a data URL from Base64 and a MIME type (for {@link MediaMethods.saveImage} / `shareImage`). */
export function dataUrl(base64: string, mime: string): string {
  return base64.startsWith('data:') ? base64 : `data:${mime};base64,${base64}`;
}

/** A failure message that means the user dismissed the sheet. */
export function isCancelled(response: SparklingResponse<unknown>): boolean {
  return asString((response.data as { __status_message__?: unknown } | undefined)?.__status_message__) === 'cancelled';
}
