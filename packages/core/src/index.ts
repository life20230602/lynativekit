/**
 * @lynativekit/core — the JS half every lynativekit plugin package shares.
 *
 * - A names table: native module names, global event names and iOS Sparkling method names are looked up by
 *   neutral codes (`module.notify`, `event.back`, `method.pickAlbum`, …). The defaults below match the native
 *   defaults; a host that registers other names passes the same table to {@link configure}.
 * - Module lookup on `NativeModules`, Promise wrappers for callback methods and fire-and-forget calls.
 * - Global event subscription through `lynx.getJSModule('GlobalEventEmitter')`.
 * - Sparkling method calls (`NativeModules.spkPipe.call`), used by the iOS media methods.
 *
 * Call these from the background thread (event handlers, effects), like any Lynx native module.
 */

/** Neutral defaults for every code. Identical to `host-names.example.json` and the native `HostNames` defaults. */
export const DEFAULT_HOST_NAMES = {
  'module.notify': 'HostNotify',
  'notify.show': 'show',
  'notify.clear': 'clear',
  'notify.clearAll': 'clearAll',
  'notify.playCue': 'playCue',
  'notify.keepAlive': 'keepAlive',
  'notify.permissionState': 'permissionState',
  'notify.requestPermission': 'requestPermission',
  'notify.openSettings': 'openSettings',
  'notify.takeLaunchPayload': 'takeLaunchPayload',
  'notify.registerRemote': 'registerRemote',
  'notify.remoteToken': 'remoteToken',
  'notify.takeRemoteMessages': 'takeRemoteMessages',

  'module.call': 'HostCall',
  'call.initialize': 'initialize',
  'call.configureVideo': 'configureVideo',
  'call.join': 'join',
  'call.leave': 'leave',
  'call.enableMicrophone': 'enableMicrophone',
  'call.setSpeakerphone': 'setSpeakerphone',
  'call.enableCamera': 'enableCamera',
  'call.switchCamera': 'switchCamera',
  'call.renewToken': 'renewToken',
  'call.setCallAlert': 'setCallAlert',

  'module.media': 'HostMedia',
  'media.pickVisualMedia': 'pickVisualMedia',
  'media.selectVisualMedia': 'selectVisualMedia',
  'media.prepareVisualMedia': 'prepareVisualMedia',
  'media.pickDocuments': 'pickDocuments',
  'media.captureCamera': 'captureCamera',
  'media.saveImage': 'saveImage',
  'media.shareImage': 'shareImage',
  'media.shareText': 'shareText',
  'media.openFile': 'openFile',
  'media.writeImageFile': 'writeImageFile',
  'media.clearImageFiles': 'clearImageFiles',

  'module.scan': 'HostScan',
  'scan.cameraPermission': 'cameraPermission',
  'scan.requestCamera': 'requestCamera',
  'scan.canFlash': 'canFlash',
  'scan.setFlash': 'setFlash',
  'scan.openSettings': 'openSettings',
  'scan.pickQrFromAlbum': 'pickQrFromAlbum',

  'module.exit': 'HostExit',
  'exit.exit': 'exit',
  'exit.backResult': 'backResult',
  'exit.reloadPage': 'reloadPage',
  'exit.play': 'play',

  'module.statusBar': 'HostStatusBar',
  'statusBar.setStyle': 'setStyle',
  'statusBar.setNavigationStyle': 'setNavigationStyle',
  'statusBar.setStartupFullscreen': 'setStartupFullscreen',

  'module.resPack': 'HostResPack',
  'resPack.download': 'download',
  'resPack.downloadPack': 'downloadPack',
  'resPack.downloadPackDeflated': 'downloadPackDeflated',
  'resPack.seal': 'seal',
  'resPack.setActive': 'setActive',
  'resPack.prune': 'prune',

  'module.locate': 'HostLocate',
  'locate.permissionState': 'permissionState',
  'locate.requestPermission': 'requestPermission',
  'locate.current': 'current',
  'locate.openSettings': 'openSettings',

  'event.back': 'hostBack',
  'event.notifyOpen': 'hostNotifyOpen',
  'event.netChanged': 'hostNetChanged',
  'event.scanCode': 'hostScanCode',
  'event.resPackProgress': 'hostResPackProgress',
  'event.rtc': 'hostRtc',
  'event.remoteToken': 'hostRemoteToken',
  'event.remoteTokenError': 'hostRemoteTokenError',
  'event.remoteMessage': 'hostRemoteMessage',

  'method.pickAlbum': 'host.pickAlbum',
  'method.saveImage': 'host.saveImage',
  'method.shareImage': 'host.shareImage',
  'method.shareFile': 'host.shareFile',
  'method.openFile': 'host.openFile',
  'method.decodeVoice': 'host.decodeVoice',
  'method.writeImageFile': 'host.writeImageFile',
  'method.clearImageFiles': 'host.clearImageFiles',


  'node.imeCloser': 'host-ime-closer',
} as const;

/** Every code of the names table. */
export type HostNameCode = keyof typeof DEFAULT_HOST_NAMES;

/** Plugin keys that own a native module (`notify`, `call`, `media`, …). */
export type HostPluginKey = HostNameCode extends infer C ? (C extends `module.${infer M}` ? M : never) : never;

/** Method keys of plugin `P` (`show` for `notify`, …). */
export type HostMethodKey<P extends HostPluginKey> = HostNameCode extends infer C ? (C extends `${P}.${infer K}` ? K : never) : never;

/** Global event keys (`back`, `notifyOpen`, …). */
export type HostEventKey = HostNameCode extends infer C ? (C extends `event.${infer E}` ? E : never) : never;

/** iOS Sparkling method keys (`pickAlbum`, …). */
export type HostSparklingMethodKey = HostNameCode extends infer C ? (C extends `method.${infer M}` ? M : never) : never;

/** A names table: any subset of codes; unknown keys and non-string values are ignored. */
export type HostNamesTable = Partial<Record<HostNameCode, string>> & Record<string, unknown>;

/** The emitter Lynx returns for `GlobalEventEmitter`. */
export interface HostEventEmitter {
  addListener(name: string, listener: (...args: unknown[]) => void, context?: unknown): void;
  removeListener(name: string, listener: (...args: unknown[]) => void): void;
}

/** Calls a Sparkling method: `(name, params, callback)`. */
export type SparklingCaller = (name: string, params: unknown, callback: (response: unknown) => void) => void;

export interface LynativeKitOptions {
  /**
   * Names the host registered, keyed by code (for example the parsed `host-names.json` the native side reads).
   * Merged over the current table; pass `reset: true` to start from the defaults.
   */
  names?: HostNamesTable;
  /** Start from {@link DEFAULT_HOST_NAMES} before applying `names`. */
  reset?: boolean;
  /** Where modules are looked up. Default: the Lynx `NativeModules` global. `null` restores the default. */
  nativeModules?: Record<string, unknown> | null;
  /** Event source. Default: `lynx.getJSModule('GlobalEventEmitter')`. `null` restores the default. */
  eventEmitter?: HostEventEmitter | null;
  /**
   * How Sparkling methods are called. Default: `NativeModules.spkPipe.call(name, {containerID, protocolVersion, data}, cb)`,
   * the same as `sparkling-method`'s `pipe.call`. `null` restores the default.
   */
  sparklingCaller?: SparklingCaller | null;
}

/** Thrown (as a rejected Promise) when the host has no such module or method. */
export class HostUnavailableError extends Error {
  readonly code = 'unavailable';
  constructor(readonly target: string) {
    super(`Host module or method not available: ${target}`);
    this.name = 'HostUnavailableError';
  }
}

let names: Record<string, string> = { ...DEFAULT_HOST_NAMES };
let modulesOverride: Record<string, unknown> | undefined;
let emitterOverride: HostEventEmitter | undefined;
let sparklingOverride: SparklingCaller | undefined;

/** Sets names, module source, event source or Sparkling caller for every lynativekit package. */
export function configure(options: LynativeKitOptions): void {
  if (options.reset) names = { ...DEFAULT_HOST_NAMES };
  if (options.names) {
    const next = { ...names };
    for (const [code, value] of Object.entries(options.names)) {
      if (typeof value === 'string' && value !== '') next[code] = value;
    }
    names = next;
  }
  if (options.nativeModules !== undefined) modulesOverride = options.nativeModules ?? undefined;
  if (options.eventEmitter !== undefined) emitterOverride = options.eventEmitter ?? undefined;
  if (options.sparklingCaller !== undefined) sparklingOverride = options.sparklingCaller ?? undefined;
}

/** The current table (defaults plus overrides). */
export function hostNames(): Readonly<Record<HostNameCode, string>> {
  return names as Record<HostNameCode, string>;
}

/** The name registered for `code`. */
export function hostName(code: HostNameCode): string {
  return names[code] ?? DEFAULT_HOST_NAMES[code];
}

function nativeModules(): Record<string, unknown> | undefined {
  if (modulesOverride) return modulesOverride;
  try {
    return typeof NativeModules === 'undefined' ? undefined : (NativeModules as unknown as Record<string, unknown>);
  } catch {
    return undefined;
  }
}

type AnyFunction = (...args: never[]) => unknown;

/** The native module of `plugin`, or undefined when the host did not register it (Web, other hosts). */
export function hostModule(plugin: HostPluginKey): Record<string, unknown> | undefined {
  try {
    const value = nativeModules()?.[hostName(`module.${plugin}` as HostNameCode)];
    return value && (typeof value === 'object' || typeof value === 'function') ? (value as Record<string, unknown>) : undefined;
  } catch {
    return undefined;
  }
}

/** The bound native method `plugin.method`, or undefined. */
export function hostMethod<P extends HostPluginKey>(plugin: P, method: HostMethodKey<P>): AnyFunction | undefined {
  const module = hostModule(plugin);
  if (!module) return undefined;
  const fn = module[hostName(`${plugin}.${method}` as HostNameCode)];
  return typeof fn === 'function' ? ((...args: unknown[]) => (fn as (...a: unknown[]) => unknown).apply(module, args)) as AnyFunction : undefined;
}

/** True when the host registered the module of `plugin` (and, if given, its method). */
export function hasHost<P extends HostPluginKey>(plugin: P, method?: HostMethodKey<P>): boolean {
  return method === undefined ? hostModule(plugin) !== undefined : hostMethod(plugin, method) !== undefined;
}

/**
 * Calls a native method whose last parameter is a callback and resolves with the callback's first argument.
 * Rejects with {@link HostUnavailableError} when the method is missing, or with what the call threw.
 */
export function callHost<T = unknown, P extends HostPluginKey = HostPluginKey>(plugin: P, method: HostMethodKey<P>, ...args: unknown[]): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const fn = hostMethod(plugin, method) as ((...a: unknown[]) => unknown) | undefined;
    if (!fn) {
      reject(new HostUnavailableError(`${plugin}.${method}`));
      return;
    }
    let settled = false;
    try {
      fn(...args, (value: unknown) => {
        if (settled) return;
        settled = true;
        resolve(value as T);
      });
    } catch (error) {
      if (!settled) {
        settled = true;
        reject(error);
      }
    }
  });
}

/** Calls a native method that has no callback. Returns false when the method is missing or threw. */
export function sendHost<P extends HostPluginKey>(plugin: P, method: HostMethodKey<P>, ...args: unknown[]): boolean {
  const fn = hostMethod(plugin, method) as ((...a: unknown[]) => unknown) | undefined;
  if (!fn) return false;
  try {
    fn(...args);
    return true;
  } catch {
    return false;
  }
}

function emitter(): HostEventEmitter | undefined {
  if (emitterOverride) return emitterOverride;
  try {
    return typeof lynx === 'undefined' ? undefined : (lynx.getJSModule('GlobalEventEmitter') as unknown as HostEventEmitter);
  } catch {
    return undefined;
  }
}

/** Removes a subscription. Safe to call more than once. */
export type Unsubscribe = () => void;

/**
 * Hosts send one argument per event. Some runtimes hand listeners the argument list as an array instead; a
 * one-element array is unwrapped so listeners always get the payload itself.
 */
export function eventPayload(args: readonly unknown[]): unknown {
  const first = args[0];
  return args.length === 1 && Array.isArray(first) && first.length === 1 ? first[0] : first;
}

/** Subscribes to the global event `event.<key>`. Returns an unsubscribe function (a no-op when there is no emitter). */
export function onHostEvent(event: HostEventKey, listener: (payload: unknown) => void): Unsubscribe {
  const source = emitter();
  if (!source) return () => {};
  const name = hostName(`event.${event}` as HostNameCode);
  const handler = (...args: unknown[]) => {
    try {
      listener(eventPayload(args));
    } catch {
      // One listener's error does not affect the event source.
    }
  };
  try {
    source.addListener(name, handler);
  } catch {
    return () => {};
  }
  let active = true;
  return () => {
    if (!active) return;
    active = false;
    try {
      source.removeListener(name, handler);
    } catch {
      // Already removed.
    }
  };
}

/** A Sparkling method response: `code` 1 is success; failures carry `data.__status_message__` or `msg`. */
export interface SparklingResponse<D = Record<string, unknown>> {
  code?: number;
  msg?: string;
  data?: D & { __status_message__?: string };
}

function containerId(): string {
  try {
    const props = typeof lynx === 'undefined' ? undefined : (lynx as unknown as { __globalProps?: { containerID?: unknown } }).__globalProps;
    return typeof props?.containerID === 'string' ? props.containerID : '';
  } catch {
    return '';
  }
}

function defaultSparklingCaller(name: string, params: unknown, callback: (response: unknown) => void): void {
  const pipe = nativeModules()?.spkPipe as { call?: (method: string, body: unknown, cb: (response: unknown) => void) => void } | undefined;
  if (typeof pipe?.call !== 'function') {
    callback({ code: -3, msg: 'Native module "spkPipe" is not registered.' });
    return;
  }
  pipe.call(name, { containerID: containerId(), protocolVersion: '1.0.0', data: params ?? null }, callback);
}

/**
 * Calls the Sparkling method registered for `method.<key>` and resolves with its response (never rejects;
 * a missing pipe resolves `{code: -3}` like `sparkling-method` does).
 */
export function callSparkling<D = Record<string, unknown>>(method: HostSparklingMethodKey, params: Record<string, unknown>): Promise<SparklingResponse<D>> {
  return new Promise((resolve) => {
    let settled = false;
    const done = (raw: unknown) => {
      if (settled) return;
      settled = true;
      resolve(raw && typeof raw === 'object' ? (raw as SparklingResponse<D>) : { code: -1 });
    };
    try {
      (sparklingOverride ?? defaultSparklingCaller)(hostName(`method.${method}` as HostNameCode), params, done);
    } catch (error) {
      done({ code: -5, msg: error instanceof Error ? error.message : String(error) });
    }
  });
}

/** True when a Sparkling response reports success (`code === 1`). */
export function sparklingOk(response: SparklingResponse<unknown>): boolean {
  return response.code === 1;
}

/** The failure message of a Sparkling response (`data.__status_message__`, else `msg`), or ''. */
export function sparklingMessage(response: SparklingResponse<unknown>): string {
  const status = (response.data as { __status_message__?: unknown } | undefined)?.__status_message__;
  if (typeof status === 'string') return status;
  return typeof response.msg === 'string' ? response.msg : '';
}

/** Coerces a callback value to a string ('' for anything else). */
export function asString(value: unknown): string {
  return typeof value === 'string' ? value : '';
}
