import { callHost, hasHost, sendHost } from '@lynativekit/core';

/** System bar heights (dp) while the startup screen is fullscreen. */
export interface BarInsets {
  top: number;
  bottom: number;
}

function dp(raw: unknown): number {
  const n = typeof raw === 'number' ? raw : Number(raw);
  return Number.isFinite(n) && n > 0 ? Math.ceil(n) : 0;
}

/** Module `HostStatusBar` (`module.statusBar`, default name, configurable). */
export const StatusBar = {
  isAvailable: (): boolean => hasHost('statusBar'),
  has: (method: 'setStyle' | 'setNavigationStyle' | 'setStartupFullscreen'): boolean => hasHost('statusBar', method),

  /**
   * Status bar colour (`#RRGGBB`) and icon shade. Android sets the colour and icons; iOS only switches icons
   * (the page itself is behind the status bar).
   */
  setStyle: (colorHex: string, darkIcons: boolean): boolean => sendHost('statusBar', 'setStyle', colorHex, darkIcons),

  /** Android only: navigation bar colour and icon shade. */
  setNavigationStyle: (colorHex: string, darkIcons: boolean): boolean => sendHost('statusBar', 'setNavigationStyle', colorHex, darkIcons),

  /**
   * Android only: fullscreen startup screen on/off (transparent bars, white icons, no insets). Resolves with the
   * system bar heights in dp (zeros when unknown).
   */
  setStartupFullscreen: async (fullscreen: boolean): Promise<BarInsets> => {
    const raw = await callHost('statusBar', 'setStartupFullscreen', fullscreen);
    const value = raw && typeof raw === 'object' ? (raw as { top?: unknown; bottom?: unknown }) : {};
    return { top: dp(value.top), bottom: dp(value.bottom) };
  },
} as const;

/** `#RGB`, `#RRGGBB`, `#RRGGBBAA`, `rgb()` / `rgba()` → `#RRGGBB` plus whether dark icons read better on it; null if unknown. */
export function barStyleFor(color: string): { color: string; darkIcons: boolean } | null {
  const text = color.trim().toLowerCase();
  let channels: number[] | null = null;
  const hex = /^#([0-9a-f]{3}|[0-9a-f]{6}|[0-9a-f]{8})$/.exec(text);
  if (hex) {
    const raw = hex[1]!;
    const digits = raw.length === 3 ? raw.split('').map((d) => d + d).join('') : raw.slice(0, 6);
    channels = [0, 2, 4].map((at) => parseInt(digits.slice(at, at + 2), 16));
  } else {
    const rgb = /^rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*[\d.]+\s*)?\)$/.exec(text);
    if (rgb) channels = [rgb[1], rgb[2], rgb[3]].map(Number);
  }
  if (!channels || channels.some((c) => c > 255)) return null;
  const linear = (c: number) => {
    const s = c / 255;
    return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
  };
  const [r, g, b] = channels as [number, number, number];
  const luminance = 0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b);
  return {
    color: `#${channels.map((c) => c.toString(16).padStart(2, '0')).join('').toUpperCase()}`,
    // Dark and white icons have equal contrast at about 0.179.
    darkIcons: luminance > 0.179,
  };
}
