import { callHost, hasHost, onHostEvent, type Unsubscribe } from '@lynativekit/core';

/**
 * `"ok"` or an error string (`bad-args`, `bad-path`, `bad-url`, `size-mismatch`, `hash-mismatch`, `not-sealed`, …).
 * Every method runs in the background on the host.
 */
export type ResPackResult = 'ok' | (string & {});

/** One file inside a single-file pack: where it sits and what it must hash to. */
export interface PackEntry {
  path: string;
  offset: number;
  size: number;
  sha256: string;
}

/** `event.resPackProgress` (default `hostResPackProgress`); `path` is '' for a whole pack. */
export interface ResPackProgress {
  version: number;
  path: string;
  received: number;
  total: number;
}

const result = async (promise: Promise<unknown>): Promise<ResPackResult> => {
  const raw = await promise;
  return typeof raw === 'string' && raw !== '' ? raw : 'fail';
};

const json = (value: unknown): string => (typeof value === 'string' ? value : JSON.stringify(value));

/**
 * Module `HostResPack` (`module.resPack`, default name, configurable): stores hot-update resource packs on disk.
 * The host only trusts sizes and hashes you pass in; verify signatures in JS before calling it.
 */
export const ResPack = {
  isAvailable: (): boolean => ['download', 'seal', 'setActive', 'prune'].every((m) => hasHost('resPack', m as 'download')),
  has: (method: 'download' | 'downloadPack' | 'downloadPackDeflated' | 'seal' | 'setActive' | 'prune'): boolean => hasHost('resPack', method),

  /** Downloads one file into `staging/<version>/<path>` (reuses a verified identical file when it has one). */
  download: (version: number, url: string, path: string, size: number, sha256: string): Promise<ResPackResult> =>
    result(callHost('resPack', 'download', version, url, path, size, sha256)),

  /** Downloads a whole-version pack, checks it, and splits it into `staging/<version>/` by `entries`. */
  downloadPack: (version: number, url: string, size: number, sha256: string, entries: readonly PackEntry[] | string): Promise<ResPackResult> =>
    result(callHost('resPack', 'downloadPack', version, url, size, sha256, json(entries))),

  /** Same as {@link ResPack.downloadPack} for a raw-deflate compressed pack. */
  downloadPackDeflated: (
    version: number,
    url: string,
    packedSize: number,
    packedSha256: string,
    size: number,
    sha256: string,
    entries: readonly PackEntry[] | string,
  ): Promise<ResPackResult> =>
    result(callHost('resPack', 'downloadPackDeflated', version, url, packedSize, packedSha256, size, sha256, json(entries))),

  /** Checks the staged files and seals them as `versions/<version>/`. */
  seal: (version: number, paths: readonly string[] | string): Promise<ResPackResult> => result(callHost('resPack', 'seal', version, json(paths))),

  /** Switches the current version (`not-sealed` when it was never sealed). */
  setActive: (version: number): Promise<ResPackResult> => result(callHost('resPack', 'setActive', version)),

  /** Deletes every version and staging area except `keep`. */
  prune: (keep: readonly number[] | string): Promise<ResPackResult> => result(callHost('resPack', 'prune', json(keep))),

  /** Byte progress of running downloads (at most every 100 ms per request, plus once when complete). */
  onProgress: (listener: (progress: ResPackProgress) => void): Unsubscribe =>
    onHostEvent('resPackProgress', (raw) => {
      if (!raw || typeof raw !== 'object') return;
      const { version, path, received, total } = raw as Record<string, unknown>;
      if (typeof version !== 'number' || typeof path !== 'string' || typeof received !== 'number' || !Number.isFinite(received)) return;
      listener({ version, path, received: Math.max(0, received), total: typeof total === 'number' ? total : -1 });
    }),
} as const;

/** Placeholder URL a lazily loaded bundle is imported from; the host resolves it to the active version. */
export const DEFAULT_BUNDLE_PLACEHOLDER = 'https://res.bundle.invalid/main.lynx.bundle';

