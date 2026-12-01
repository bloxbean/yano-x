/**
 * ADR-066 asset controls as a holder sees them: the trust label additions of a controlled asset (what its issuer can
 * do, with each authority's M-of-N), the account's frozen, held and issuer-paused status per asset, and the client's
 * pre-check, which refuses before signing a transfer or withdrawal the ledger would refuse, in the ledger's own order
 * (AssetControls.transferRefusal / withdrawalRefusal): the issuer pause, then the sender's hold and freeze, then the
 * recipient's hold and freeze.
 *
 * The ledger decides again at block time; this check only spares the user a signature that cannot succeed. A
 * control never stops a deposit from crediting, nor a forced withdrawal or an exit (ADR-066 I59, I62).
 */
import type { AccountControlsView, AssetControlStatus, AuthorityView, ControlsView, RoleName } from './api';

/** What a holder can always do, whatever the controls (I59, I62). */
export const ESCAPE_NOTE = 'Deposits still credit, and a forced withdrawal or an exit from Cardano always works: no '
  + 'freeze, hold or pause can lock your funds in the ledger.';

/** The exit app's documentation: forced withdrawal and exit without this client or the operator. */
export const EXIT_APP_DOCS = 'https://github.com/bloxbean/yano-x/blob/main/examples/exit-app/README.md';

/** The trust labels of ADR-066 D9 in plain words. */
export const TRUST_LABELS: Record<string, string> = {
  ISSUER_CONTROLLED: 'Issuer-controlled token (CIP-113): the issuer\'s own L1 rules apply to it',
  ISSUER_CAN_FREEZE_ACCOUNTS: 'Issuer can freeze accounts',
  ISSUER_CAN_FORCE_TRANSFERS: 'Issuer can force transfers',
  ISSUER_CAN_PAUSE_TRANSFERS: 'Issuer can pause transfers',
  KYC_POLICY: 'KYC may be required to send or to receive',
};

export function trustLabelText(label: string): string {
  return TRUST_LABELS[label] ?? label;
}

/** The control labels (ADR-066), apart from the asset-kind label ISSUER_CONTROLLED. */
export function controlLabels(labels: string[] | undefined): string[] {
  return (labels ?? []).filter((label) => label !== 'ISSUER_CONTROLLED' && label in TRUST_LABELS);
}

export const ROLE_NAMES: Record<RoleName, string> = {
  freezer: 'Freezer', forcedTransfer: 'Forced transfer', pauser: 'Pauser', kycManager: 'KYC manager',
};

/** Who exercises each power: an authority's M-of-N, the admin's included (the admin may act for every role). */
export interface AuthorityRow {
  role: string;
  mOfN: string;
  keys: string[];
  note: string;
}

export function authorityRows(controls: Pick<ControlsView, 'admin' | 'roles'>): AuthorityRow[] {
  const rows: AuthorityRow[] = [{ role: 'Issuer admin', mOfN: controls.admin.mOfN, keys: controls.admin.keys,
    note: 'holds every role; assigns role holders; rotates only with the new admin\'s signatures too' }];
  for (const name of Object.keys(ROLE_NAMES) as RoleName[]) {
    const role = controls.roles[name];
    if (!role?.enabled) continue;
    const holder: AuthorityView | null = role.holder;
    rows.push(holder
      ? { role: ROLE_NAMES[name], mOfN: holder.mOfN, keys: holder.keys, note: 'or the admin' }
      : { role: ROLE_NAMES[name], mOfN: controls.admin.mOfN, keys: controls.admin.keys, note: 'held by the admin' });
  }
  return rows;
}

/** An account's restrictions for one asset: the members' hold (every asset) and the issuer's freeze and pause. */
export interface Restriction {
  held: boolean;
  frozen: boolean;
  issuerPaused: boolean;
}

export function restrictionOf(view: AccountControlsView | undefined, vaultId: string): Restriction {
  const asset: AssetControlStatus | undefined = view?.assets.find((entry) => entry.vaultId === vaultId);
  return { held: !!view?.held, frozen: !!asset?.frozen, issuerPaused: !!asset?.issuerPaused };
}

export function restricted(restriction: Restriction): boolean {
  return restriction.held || restriction.frozen || restriction.issuerPaused;
}

/**
 * The code the ledger would refuse a transfer of {@code vaultId} with, or null (AssetControls.transferRefusal). A
 * controlled asset's {@code canSend} / {@code canReceive} also account for the members' TRANSFERS_PAUSED: when the node
 * reports one false with no hold, freeze or issuer pause, that is the members' pause.
 */
export function transferRefusal(sender: AccountControlsView, recipient: AccountControlsView | null,
                                vaultId: string): string | null {
  const from = restrictionOf(sender, vaultId);
  if (from.issuerPaused) return 'ASSET_PAUSED_BY_ISSUER';
  if (from.held) return 'ACCOUNT_HELD';
  if (from.frozen) return 'ACCOUNT_FROZEN';
  if (recipient) {
    const to = restrictionOf(recipient, vaultId);
    if (to.held) return 'RECIPIENT_HELD';
    if (to.frozen) return 'RECIPIENT_FROZEN';
    const asset = (view: AccountControlsView) => view.assets.find((entry) => entry.vaultId === vaultId);
    if (asset(sender)?.canSend === false || asset(recipient)?.canReceive === false) return 'TRANSFERS_PAUSED';
  }
  return null;
}

/**
 * The code the ledger would refuse a voluntary withdrawal of {@code vaultId} with, or null. The members'
 * TRANSFERS_PAUSED refuses transfers only, so canSend is not consulted here.
 */
export function withdrawalRefusal(account: AccountControlsView, vaultId: string): string | null {
  return transferRefusal(account, null, vaultId);
}

/** What a restricted account still cannot do with one asset, for a balance card. */
export function restrictionText(restriction: Restriction): string | null {
  const reasons: string[] = [];
  if (restriction.held) reasons.push('the ledger\'s members have put this account on hold (every asset)');
  if (restriction.frozen) reasons.push('the issuer has frozen this account for this asset');
  if (restriction.issuerPaused) reasons.push('the issuer has paused this asset\'s transfers and withdrawals');
  if (reasons.length === 0) return null;
  const sentence = reasons.join('; ');
  return `${sentence.charAt(0).toUpperCase()}${sentence.slice(1)}. Sending and voluntary withdrawals are refused.`;
}

/** Thrown before review when the controls would refuse the action; carries the ledger's code. */
export class ControlsRefusal extends Error {
  constructor(readonly code: string, message: string) {
    super(message);
  }
}
