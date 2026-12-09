import { callHost, hasHost, onHostEvent, type Unsubscribe } from '@lynativekit/core';

/**
 * Camera permission. `explain`: never asked yet (show your explanation, then {@link Scan.requestCamera}; iOS does
 * not prompt from `cameraPermission`). `permanently-denied`: only system settings can change it.
 */
export type CameraPermission = 'granted' | 'explain' | 'denied' | 'permanently-denied';

export interface AlbumQrResult {
  status: 'ok' | 'empty' | 'cancelled' | 'error';
  /** The decoded text when `status` is `ok`. */
  text?: string;
}

/** `event.scanCode`: text recognised by a live `<qr-camera active>`. */
export interface ScanCodeEvent {
  text: string;
}

function asPermission(raw: unknown): CameraPermission {
  return raw === 'granted' || raw === 'explain' || raw === 'permanently-denied' ? raw : 'denied';
}

/**
 * Module `HostScan` (`module.scan`, default name, configurable) plus the `<qr-camera active torch>` element.
 * Android and iOS.
 */
export const Scan = {
  isAvailable: (): boolean => hasHost('scan', 'cameraPermission'),

  /** Current camera permission; never prompts. */
  cameraPermission: async (): Promise<CameraPermission> => asPermission(await callHost('scan', 'cameraPermission')),

  /** Prompts for the camera when possible; resolves with the state afterwards. */
  requestCamera: async (): Promise<Exclude<CameraPermission, 'explain'>> => {
    const state = asPermission(await callHost('scan', 'requestCamera'));
    return state === 'explain' ? 'denied' : state;
  },

  canFlash: async (): Promise<boolean> => (await callHost('scan', 'canFlash')) === true,

  /** Torch on/off; resolves whether it worked. */
  setFlash: async (on: boolean): Promise<boolean> => (await callHost('scan', 'setFlash', on)) === true,

  /** Opens this app's system settings; resolves whether it opened. */
  openSettings: async (): Promise<boolean> => (await callHost('scan', 'openSettings')) === true,

  /** Lets the user pick an album picture and decodes a QR code in it. */
  pickQrFromAlbum: async (): Promise<AlbumQrResult> => {
    const raw = await callHost('scan', 'pickQrFromAlbum');
    if (!raw || typeof raw !== 'object') return { status: 'error' };
    const { status, text } = raw as { status?: unknown; text?: unknown };
    const known = status === 'ok' || status === 'empty' || status === 'cancelled' ? status : 'error';
    return typeof text === 'string' ? { status: known, text } : { status: known };
  },

  /** `event.scanCode` (default `hostScanCode`). Empty texts are dropped. */
  onScanCode: (listener: (event: ScanCodeEvent) => void): Unsubscribe =>
    onHostEvent('scanCode', (raw) => {
      const text = raw && typeof raw === 'object' ? (raw as { text?: unknown }).text : undefined;
      if (typeof text === 'string' && text.length > 0) listener({ text });
    }),
} as const;

/** Element name of the camera preview. */
export const QR_CAMERA_ELEMENT = 'qr-camera';
