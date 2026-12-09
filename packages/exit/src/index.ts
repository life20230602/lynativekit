import { callHost, hasHost, onHostEvent, sendHost, type Unsubscribe } from '@lynativekit/core';

/** Module `HostExit` (`module.exit`, default name, configurable). */
export const Exit = {
  isAvailable: (): boolean => hasHost('exit'),
  has: (method: 'exit' | 'backResult' | 'reloadPage' | 'play'): boolean => hasHost('exit', method),

  /** Android ends the task; iOS parks the app by default (the host can replace it). */
  exit: (): boolean => sendHost('exit', 'exit'),

  /** Android: answers back request `token` (from {@link Exit.onBack}). */
  backResult: (token: number, handled: boolean): boolean => sendHost('exit', 'backResult', token, handled),

  /** Rebuilds the page (process and stored data stay). `"fail"` when the host cannot. */
  reloadPage: async (): Promise<'ok' | 'fail'> => ((await callHost('exit', 'reloadPage')) === 'ok' ? 'ok' : 'fail'),

  /** Plays an HTTPS audio file in the app (`"audio"`) or opens an HTTPS video in the system player (`"video"`). */
  play: async (url: string, kind: 'audio' | 'video'): Promise<'ok' | 'fail'> =>
    ((await callHost('exit', 'play', url, kind)) === 'ok' ? 'ok' : 'fail'),

  /** Android `event.back` (default `hostBack`): the system back key, with a token to answer. */
  onBack: (listener: (token: number) => void): Unsubscribe =>
    onHostEvent('back', (raw) => {
      if (typeof raw === 'number') listener(raw);
    }),

  /**
   * Android: hands the back key to `handler` and answers the host for you. Return true when you consumed it,
   * false to let the host do its default (move to background). A handler that throws counts as handled.
   */
  handleBack: (handler: () => boolean): Unsubscribe =>
    Exit.onBack((token) => {
      let handled = true;
      try {
        handled = handler();
      } catch {
        handled = true;
      }
      Exit.backResult(token, handled);
    }),
};
