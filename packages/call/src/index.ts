import { callHost, hasHost, onHostEvent, sendHost, type HostMethodKey, type Unsubscribe } from '@lynativekit/core';

/** Every call method answers `{ok: true}` or `{ok: false, code, message}`. */
export interface CallResult {
  ok: boolean;
  code?: number;
  message?: string;
  /** `initialize` only: id of the new engine; every later `event.rtc` carries it. */
  engineId?: string;
}

/** Join with a numeric uid or a user account string. */
export type JoinParams =
  | { token: string; channel: string; uid: number }
  | { token: string; channel: string; account: string };

/** Ringing before a call connects: incoming ringtone + vibration, outgoing ringback, or off. */
export type CallAlertMode = 'incoming' | 'outgoing' | 'off';

/**
 * `event.rtc` (default `hostRtc`): Web SDK connection state, users joining or leaving, audio / video publishing,
 * network quality, errors. `type` names the event; other fields depend on it. Drop events whose `engineId` is not
 * the one your current `initialize` returned (older engines' events can still be queued).
 */
export interface RtcEvent {
  type: string;
  engineId?: string;
  [field: string]: unknown;
}

function asResult(raw: unknown): CallResult {
  if (!raw || typeof raw !== 'object') return { ok: false };
  const value = raw as Record<string, unknown>;
  const result: CallResult = { ok: value.ok === true };
  if (typeof value.code === 'number') result.code = value.code;
  if (typeof value.message === 'string') result.message = value.message;
  if (typeof value.engineId === 'string') result.engineId = value.engineId;
  return result;
}

const call = async (method: HostMethodKey<'call'>, ...args: unknown[]): Promise<CallResult> =>
  asResult(await callHost('call', method, ...args));

/**
 * Module `HostCall` (`module.call`, default name, configurable): the media layer of one-to-one voice and video
 * calls, Android and iOS. Methods resolve with the host's {@link CallResult}; check `ok`.
 */
export const Call = {
  /** True when the host registered the module. */
  isAvailable: (): boolean => hasHost('call', 'initialize'),

  /** Creates an engine for the Agora App ID (passed in by your app; the plugin holds none). */
  initialize: (appId: string): Promise<CallResult> => call('initialize', appId),
  /** Voice (false) or video (true) call. */
  configureVideo: (video: boolean): Promise<CallResult> => call('configureVideo', video),
  /** Joins the channel; Android also starts the call foreground service. */
  join: (params: JoinParams): Promise<CallResult> => call('join', params),
  /** Leaves, stops alert tones and restores audio settings. */
  leave: (): Promise<CallResult> => call('leave'),
  enableMicrophone: (enabled: boolean): Promise<CallResult> => call('enableMicrophone', enabled),
  /** Speakerphone (true) or earpiece (false). */
  setSpeakerphone: (enabled: boolean): Promise<CallResult> => call('setSpeakerphone', enabled),
  enableCamera: (enabled: boolean): Promise<CallResult> => call('enableCamera', enabled),
  /** Front / back camera. */
  switchCamera: (): Promise<CallResult> => call('switchCamera'),
  renewToken: (token: string): Promise<CallResult> => call('renewToken', token),

  /** Ringtone / ringback before the call connects. No callback. */
  setCallAlert: (mode: CallAlertMode): boolean => sendHost('call', 'setCallAlert', mode),

  /** `event.rtc`. Events without a string `type` are dropped. */
  onRtcEvent: (listener: (event: RtcEvent) => void): Unsubscribe =>
    onHostEvent('rtc', (raw) => {
      if (raw && typeof raw === 'object' && typeof (raw as { type?: unknown }).type === 'string') listener(raw as RtcEvent);
    }),
} as const;
