import { asString, callHost, hasHost, onHostEvent, sendHost, type Unsubscribe } from '@lynativekit/core';

/** Notification permission as the host reports it; 'unavailable' for an answer the package does not know. */
export type NotifyPermission = 'granted' | 'denied' | 'undetermined' | 'unavailable';

/** `show` result: shown, no permission, or failed. */
export type ShowResult = 'ok' | 'denied' | 'fail';

/** A local notification for {@link Notify.show}. */
export interface LocalNotification {
  /**
   * Any string you choose. One notification per key: on Android it is the notification tag and up to
   * `NotifyPlugin.maxGroupLines` (default 5) recent bodies are folded into it; on iOS it is the thread identifier.
   * {@link Notify.clear} removes the notifications of one key.
   */
  groupKey: string;
  title: string;
  body: string;
  /**
   * Android: id of a channel the host registered in `NotifyPlugin.channels` (defaults `default` and `silent`).
   * Missing or unknown ids use `NotifyPlugin.defaultChannel`. Ignored on iOS.
   */
  channel?: string;
  /** Post without sound or vibration, whatever the channel allows. */
  silent?: boolean;
  /** Any string; handed back unchanged by {@link Notify.takeLaunchPayload} when the user taps the notification. */
  tap?: string;
  /** iOS request identifier (default: a new UUID). Posting again with the same id replaces it. Ignored on Android. */
  id?: string;
}

/** `event.notifyOpen`: a notification was tapped. Read the payload with {@link Notify.takeLaunchPayload}. */
export interface NotifyOpenEvent {
  payload?: string;
}

/** `event.netChanged`: sent only while {@link Notify.keepAlive} is on; the first state is recorded, not sent. */
export interface NetChangedEvent {
  online: boolean;
  /** True when the default network changed (for example Wi-Fi to cellular) while staying online. */
  switched: boolean;
}

function asPermission(raw: unknown): NotifyPermission {
  return raw === 'granted' || raw === 'denied' || raw === 'undetermined' ? raw : 'unavailable';
}

/** Module `HostNotify` (`module.notify`, default name, configurable). Android and iOS. */
export const Notify = {
  /** True when the host registered the module. */
  isAvailable: (): boolean => hasHost('notify'),

  /** Current notification permission. */
  permissionState: async (): Promise<NotifyPermission> => asPermission(await callHost('notify', 'permissionState')),

  /** Asks for permission (Android 13+ prompt; iOS prompts when undecided) and resolves with the state afterwards. */
  requestPermission: async (): Promise<NotifyPermission> => asPermission(await callHost('notify', 'requestPermission')),

  /** Opens this app's notification settings. False when the host has no such method. */
  openSettings: (): boolean => sendHost('notify', 'openSettings'),

  /**
   * The `tap` string of the latest tapped notification not yet taken, or '' when there is none. Taking it clears
   * it. Call on start-up (cold start from a notification) and after each {@link Notify.onOpen} event. On iOS a
   * tapped remote notification gives `{"notification":{"id":…,"action":"default","data":{…}}}` (see
   * {@link parseRemoteTap}).
   */
  takeLaunchPayload: async (): Promise<string> => asString(await callHost('notify', 'takeLaunchPayload')),

  /** Shows a local notification (on Android it replaces the one with the same group key). */
  show: async (notification: LocalNotification): Promise<ShowResult> => {
    const raw = await callHost('notify', 'show', notification);
    return raw === 'ok' || raw === 'denied' ? raw : 'fail';
  },

  /** Removes the notifications of one group key. */
  clear: (groupKey: string): boolean => sendHost('notify', 'clear', groupKey),

  /** Android: removes every notification `show` posted. iOS: removes all delivered and pending notifications of the app. */
  clearAll: (): boolean => sendHost('notify', 'clearAll'),

  /** A short foreground sound and/or vibration. */
  playCue: (sound: boolean, vibration: boolean): boolean => sendHost('notify', 'playCue', sound, vibration),

  /**
   * Keep-alive on/off: network change events; on Android a foreground service (unless the host turned
   * `NotifyPlugin.keepAliveService` off), on iOS a background task when the app goes to the background.
   */
  keepAlive: (on: boolean): boolean => sendHost('notify', 'keepAlive', on),

  /** `event.notifyOpen` (default `hostNotifyOpen`). */
  onOpen: (listener: (event: NotifyOpenEvent) => void): Unsubscribe =>
    onHostEvent('notifyOpen', (raw) => {
      const payload = raw && typeof raw === 'object' ? (raw as { payload?: unknown }).payload : undefined;
      listener(typeof payload === 'string' ? { payload } : {});
    }),

  /** `event.netChanged` (default `hostNetChanged`). Malformed events are dropped. */
  onNetChanged: (listener: (event: NetChangedEvent) => void): Unsubscribe =>
    onHostEvent('netChanged', (raw) => {
      if (!raw || typeof raw !== 'object') return;
      const { online, switched } = raw as { online?: unknown; switched?: unknown };
      if (typeof online !== 'boolean') return;
      listener({ online, switched: switched === true });
    }),
} as const;

/** The payload iOS hands back for a tapped remote notification. */
export interface RemoteNotificationTap {
  id: string;
  action: string;
  /** The notification's userInfo fields except `aps`, as strings. */
  data: Record<string, string>;
}

/** Parses a {@link Notify.takeLaunchPayload} value produced by a remote notification; undefined for anything else. */
export function parseRemoteTap(payload: string): RemoteNotificationTap | undefined {
  try {
    const parsed = JSON.parse(payload) as { notification?: Partial<RemoteNotificationTap> } | null;
    const n = parsed && typeof parsed === 'object' ? parsed.notification : undefined;
    if (!n || typeof n !== 'object' || typeof n.id !== 'string') return undefined;
    return { id: n.id, action: typeof n.action === 'string' ? n.action : 'default', data: n.data && typeof n.data === 'object' ? n.data : {} };
  } catch {
    return undefined;
  }
}
