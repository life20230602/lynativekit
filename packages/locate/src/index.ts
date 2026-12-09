import { asString, callHost, hasHost } from '@lynativekit/core';

/**
 * Location permission. `notDetermined`: not asked yet (or Android can still ask); `denied`: only system settings
 * can change it; `restricted`: blocked by the system (iOS); `unavailable`: an answer this package does not know.
 */
export type LocatePermission = 'granted' | 'notDetermined' | 'denied' | 'restricted' | 'unavailable';

/** One position fix (WGS-84). `accuracy` is the horizontal radius in metres (-1 unknown); `time` is epoch ms. */
export interface GeoFix {
  lat: number;
  lng: number;
  accuracy: number;
  time: number;
}

/** Why there is no fix: no precise grant, location (GPS) off, no fix in time, or anything else. */
export type LocateFailure = 'denied' | 'disabled' | 'timeout' | 'fail';

/** Default timeout of {@link Locate.current}. The host clamps it to 1–60 s. */
export const LOCATE_TIMEOUT_MS = 15000;

export function asLocatePermission(raw: unknown): LocatePermission {
  return raw === 'granted' || raw === 'notDetermined' || raw === 'denied' || raw === 'restricted' ? raw : 'unavailable';
}

/** Parses the host's JSON fix; null for error strings or bad coordinates. */
export function parseFix(raw: string): GeoFix | null {
  if (!raw.startsWith('{')) return null;
  try {
    const v = JSON.parse(raw) as Record<string, unknown>;
    const { lat, lng } = v;
    if (typeof lat !== 'number' || typeof lng !== 'number' || !Number.isFinite(lat) || !Number.isFinite(lng)) return null;
    if (Math.abs(lat) > 90 || Math.abs(lng) > 180) return null;
    const accuracy = typeof v.accuracy === 'number' && Number.isFinite(v.accuracy) ? v.accuracy : -1;
    const time = typeof v.time === 'number' && Number.isFinite(v.time) ? v.time : Date.now();
    return { lat, lng, accuracy, time };
  } catch {
    return null;
  }
}

/**
 * Module `HostLocate` (`module.locate`, default name, configurable): one foreground position fix.
 * Android: `LocationManager` GPS provider, precise grant only; iOS: CoreLocation when-in-use. No background location.
 */
export const Locate = {
  isAvailable: (): boolean => hasHost('locate', 'current'),

  /** Current permission; never prompts. */
  permissionState: async (): Promise<LocatePermission> => asLocatePermission(await callHost('locate', 'permissionState')),

  /** Shows the system prompt when it still can and resolves with the state afterwards. Explain the purpose first. */
  requestPermission: async (): Promise<LocatePermission> => asLocatePermission(await callHost('locate', 'requestPermission')),

  /**
   * One fix, or why there is none. A fix younger than two minutes may be answered directly (Android).
   */
  current: async (timeoutMs: number = LOCATE_TIMEOUT_MS): Promise<GeoFix | LocateFailure> => {
    const raw = asString(await callHost('locate', 'current', timeoutMs));
    const fix = parseFix(raw);
    if (fix) return fix;
    return raw === 'denied' || raw === 'disabled' || raw === 'timeout' ? raw : 'fail';
  },

  /** Opens this app's page in the system settings. */
  openSettings: async (): Promise<'ok' | 'fail'> => ((await callHost('locate', 'openSettings')) === 'ok' ? 'ok' : 'fail'),
} as const;

/** Type guard for the result of {@link Locate.current}. */
export function isFix(value: GeoFix | LocateFailure): value is GeoFix {
  return typeof value === 'object';
}
