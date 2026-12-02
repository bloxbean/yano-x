/**
 * The trust label's data-availability field (ADR-059 D8g §7 and §9, r28), read from the pinned manifest's
 * `dataAvailability.mode` and worded here, so a builder cannot change what the page says about it. The builder's own
 * `dataAvailabilityLabel` and `proofSources` are left out of the pin and only describe that builder.
 */
import { pinnedView, type Manifest } from './deployment';

export type DataAvailabilityLabel = 'PUBLISHED' | 'MEMBER_RETENTION' | 'OPERATORS_ONLY' | 'UNSTATED' | 'INVALID';

export interface DataAvailability {
  mode: string;
  label: DataAvailabilityLabel;
  meaning: string;
}

const MODES: Record<string, Omit<DataAvailability, 'mode'>> = {
  published: { label: 'PUBLISHED', meaning: 'Exits work with every operator gone: anyone rebuilds the state at the'
    + ' frozen root from L1 and the data published to independent stores.' },
  'member-retention': { label: 'MEMBER_RETENTION', meaning: 'Exits work while one member organization survives and'
    + ' serves proofs, or with the user\'s own saved proofs for the frozen root.' },
  none: { label: 'OPERATORS_ONLY', meaning: 'Exits need an operator\'s proofs, or the user\'s own saved proofs for the'
    + ' frozen root.' },
};

/** The deployment's data-availability mode, from the pinned manifest only. */
export function dataAvailabilityOf(manifest: Manifest): DataAvailability {
  const field = pinnedView(manifest).dataAvailability;
  if (field === undefined || field === null) {
    return { mode: 'unstated', label: 'UNSTATED', meaning: 'The deployment manifest does not state the'
      + ' data-availability mode: exits work with proofs from a node, from published data, or from your own saved'
      + ' snapshot.' };
  }
  const mode = typeof field === 'object' && !Array.isArray(field) ? (field as Record<string, unknown>).mode : null;
  const known = typeof mode === 'string' && Object.hasOwn(MODES, mode) ? MODES[mode] : null;
  if (!known) {
    return { mode: String(mode), label: 'INVALID', meaning: 'The manifest names an unknown data-availability mode;'
      + ' do not rely on proofs being available without the operators.' };
  }
  return { mode: mode as string, ...known };
}

/** Where this builder takes proofs from, in plain words (from its own, unpinned `proofSources`). */
export function proofSourcesText(manifest: Manifest): string {
  const sources = manifest.proofSources;
  const object = sources !== null && typeof sources === 'object' && !Array.isArray(sources)
    ? sources as Record<string, unknown> : {};
  const names = ['your saved snapshot'];
  if (object.published === true) names.push('published data rebuilt from L1');
  if (object.nodes === true || manifest.nodes === true) names.push('the configured nodes');
  return `This builder takes proofs from ${names.join(', ')}. Every proof is checked against the root on L1.`;
}
