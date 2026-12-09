import { asString, callHost, hasHost, onHostEvent, sendHost, type Unsubscribe } from '@lynativekit/core';

/** Notification permission as the host reports it; 'unavailable' for an answer the package does not know. */
export type NotifyPermission = 'granted' | 'denied' | 'undetermined' | 'unavailable';

/** `showMessage` result: shown, no permission, or failed. */
export type ShowMessageResult = 'ok' | 'denied' | 'fail';

export interface MessageNotification {
  /** Your id for this notification; passed back in `tap` if you put it there. */
  notificationId?: string | number;
  /**
   * One notification per group key; Android folds up to 5 lines. Conversation notifications use
   * `chat_<channelType>_<channelId>` so {@link Notify.clearMessageChannel} can find them; `friend_request` is
   * cleared by {@link Notify.clearFriendRequests}.
   */
  groupKey: string;
  title: string;
  body: string;
  sound?: boolean;
  vibration?: boolean;
  /** Any string; handed back unchanged when the user taps the notification. */
  tap: string;
  /** Extra fields. `channel_id` helps iOS clear a conversation's notifications. */
  data?: Record<string, unknown>;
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
   * it. Call on start-up (cold start from a notification) and after each {@link Notify.onOpen} event.
   */
  takeLaunchPayload: async (): Promise<string> => asString(await callHost('notify', 'takeLaunchPayload')),

  /** Shows (or replaces, per group key) a local message notification. */
  showMessage: async (notification: MessageNotification): Promise<ShowMessageResult> => {
    const raw = await callHost('notify', 'showMessage', notification);
    return raw === 'ok' || raw === 'denied' ? raw : 'fail';
  },

  /** Clears the notification of one conversation. `channelType` 1 or 2; other values clear both. */
  clearMessageChannel: (channelId: string, channelType: number): boolean => sendHost('notify', 'clearMessageChannel', channelId, channelType),

  /** Clears notifications with group key `friend_request`. */
  clearFriendRequests: (): boolean => sendHost('notify', 'clearFriendRequests'),

  /** Clears all message notifications. */
  clearAllMessages: (): boolean => sendHost('notify', 'clearAllMessages'),

  /** A short foreground sound and/or vibration. */
  playCue: (sound: boolean, vibration: boolean): boolean => sendHost('notify', 'playCue', sound, vibration),

  /**
   * Background support on/off: network change events; on Android a foreground service (when the host enabled
   * it), on iOS a background task when the app goes to the background.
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
