/**
 * Runtime configuration from the hosted /exit-app.json. Nothing here names a network: the wallet is checked against
 * the deployment manifest the builder serves. The builder URL may be changed by ?builder= or in the page (the builder
 * is untrusted for value anyway: the page checks every transaction itself); the fee cap may only be lowered or raised
 * up to FEE_CAP_CEILING, and never by a URL.
 */
import { FEE_CAP_CEILING, LIMITS } from './txcheck';

export interface AppConfig {
  /** The exit builder's base URL; empty means this origin. */
  builderUrl: string;
  /** Where the builder URL came from, for display. */
  builderSource: 'file' | 'url' | 'saved';
  maxFeeLovelace: bigint;
}

export const SAVED_BUILDER_KEY = 'yano-x-exit-app.builderUrl';

export function resolveConfig(file: Record<string, unknown>, search: string, saved: string | null): AppConfig {
  let builderUrl = typeof file.builderUrl === 'string' ? file.builderUrl : '';
  let builderSource: AppConfig['builderSource'] = 'file';
  if (saved) {
    builderUrl = saved;
    builderSource = 'saved';
  }
  const fromUrl = new URLSearchParams(search).get('builder');
  if (fromUrl) {
    builderUrl = fromUrl;
    builderSource = 'url';
  }
  let maxFeeLovelace = LIMITS.maxFeeLovelace;
  const fee = file.maxFeeLovelace;
  if ((typeof fee === 'string' || typeof fee === 'number') && /^\d+$/.test(String(fee))) {
    maxFeeLovelace = BigInt(fee);
  }
  if (maxFeeLovelace > FEE_CAP_CEILING) maxFeeLovelace = FEE_CAP_CEILING;
  return { builderUrl: normalizeBuilderUrl(builderUrl), builderSource, maxFeeLovelace };
}

export function normalizeBuilderUrl(url: string): string {
  const value = url.trim().replace(/\/+$/, '');
  if (value && !/^https?:\/\//i.test(value)) throw new Error('the builder URL starts with http:// or https://');
  return value;
}

function savedBuilder(): string | null {
  try {
    return localStorage.getItem(SAVED_BUILDER_KEY);
  } catch {
    return null;
  }
}

export function saveBuilder(url: string | null): void {
  try {
    if (url) localStorage.setItem(SAVED_BUILDER_KEY, url);
    else localStorage.removeItem(SAVED_BUILDER_KEY);
  } catch {
    // Storage is unavailable: the choice lasts for this page only.
  }
}

export async function loadConfig(location: Location): Promise<AppConfig> {
  let file: Record<string, unknown> = {};
  try {
    const response = await fetch('exit-app.json', { cache: 'no-store' });
    if (response.ok) file = (await response.json()) as Record<string, unknown>;
  } catch {
    // The defaults call this origin's /api.
  }
  try {
    return resolveConfig(file, location.search, savedBuilder());
  } catch {
    return resolveConfig(file, '', null);
  }
}
