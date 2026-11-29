/** Display helpers shared by the views. Nothing here decides what is signed. */
import type { Committed, Listing, ProofRef, VaultView } from './api';
import type { Fact } from './proof';

export function short(hex: string, keep = 10): string {
  return hex.length <= 2 * keep + 3 ? hex : `${hex.slice(0, keep)}…${hex.slice(-keep)}`;
}

/** The asset's display name: the registry ticker, ADA, or a shortened unit. Display metadata only. */
export function vaultLabel(vault: Pick<VaultView, 'ticker' | 'asset'>): string {
  return vault.ticker || (vault.asset.ada ? 'ADA' : short(vault.asset.unit, 8));
}

/** The full AssetId the ledger uses (policy id and asset name hex), independent of the node's ticker. */
export function assetIdText(vault: Pick<VaultView, 'asset'>): string {
  return vault.asset.ada ? 'lovelace (ADA)' : `${vault.asset.policyId}.${vault.asset.assetName}`;
}

/** A view's fact for the proof check: its key and value, with the height and root the view was read at. */
export function factOf(ref: ProofRef, committed: Committed): Fact {
  return { keyHex: ref.keyHex, valueHex: ref.valueHex, height: committed.height, stateRoot: committed.stateRoot };
}

/** The registry status as a short label and tone. */
export function vaultStatus(status: string): { label: string; tone: 'accent' | 'amber' | 'rose' | 'default' } {
  switch (status) {
    case 'ACTIVE': return { label: 'Active', tone: 'accent' };
    case 'DEPOSITS_PAUSED': return { label: 'Deposits paused', tone: 'amber' };
    case 'TRANSFERS_PAUSED': return { label: 'Transfers paused', tone: 'amber' };
    case 'WIND_DOWN': return { label: 'Winding down', tone: 'amber' };
    case 'RETIRED': return { label: 'Retired', tone: 'rose' };
    default: return { label: status, tone: 'default' };
  }
}

export function explorerLink(template: string, txId: string | null | undefined): string | null {
  // The id may come from the node, so only a plain 32-byte hex transaction id is put into a link.
  return template && txId && /^[0-9a-f]{64}$/i.test(txId) ? template.replace('{tx}', txId.toLowerCase()) : null;
}

/**
 * Where a registry entry came from (ADR-065 D13): its kind and listing source. A lane is never identified by its
 * ticker alone: this caption goes next to every lane ticker, with the policy id.
 */
export function listingText(vault: { kind?: string; listing?: Listing }): string {
  const kind = vault.kind === 'LANE' ? 'open-vault lane' : 'dedicated vault';
  if (!vault.listing) return kind;
  return vault.listing.source === 'GOVERNED' ? `${kind}, listed by governance at height ${vault.listing.height}`
    : `${kind}, listed at genesis`;
}

/** The short listing badge: Genesis, or Governed @height. */
export function listingBadge(listing: Listing | undefined): string | null {
  if (!listing) return null;
  return listing.source === 'GOVERNED' ? `Governed @${listing.height}` : 'Genesis';
}

/** The policy id, shortened, that goes next to a ticker. */
export function policyText(vault: Pick<VaultView, 'asset'>): string {
  return vault.asset.ada ? 'lovelace' : `policy ${short(vault.asset.policyId, 6)}`;
}

/** A lane's credit state as a badge: creditable, held (with the first reason), or unknown. */
export function laneState(vault: Pick<VaultView, 'kind' | 'creditable' | 'creditBlockedBy' | 'funded'>):
  { label: string; tone: 'accent' | 'amber' | 'default'; title: string } | null {
  if (vault.kind !== 'LANE') return null;
  if (vault.creditable === true) return { label: 'Creditable', tone: 'accent', title: 'Deposits are credited now' };
  const blockers = vault.creditBlockedBy ?? [];
  if (blockers.length > 0) {
    return { label: blockers.includes('LANE_NOT_FUNDED') ? 'Not funded' : 'Deposits held', tone: 'amber',
      title: `Deposits are held until: ${blockers.join(', ')}` };
  }
  return { label: 'Funded?', tone: 'default',
    title: 'The node cannot read the lane\'s required floor; if it is not funded yet, deposits are held' };
}
