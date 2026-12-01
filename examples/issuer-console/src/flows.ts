/**
 * The console's actions, independent of the UI: compose a command (encode it here, cross-check the node's encoder,
 * refuse what the ledger would refuse for certain), and assemble and submit a fully signed one (assemble it here,
 * cross-check the node's assembly and pre-check, submit through the host's SUBMIT route). Signing is in wallet.ts and
 * collection in signing.ts.
 */
import type { AccountControlsView, AccountView, Info, IssuerApi, VaultView } from './lib/api';
import { fromHex, toHex } from './lib/hex';
import { parseRecipient, recipientAccountId } from './lib/ids';
import {
  ACTION_POWER, actionJson, encodeBody, encodeCommand, ISSUER_TOPIC, newCommandId, ROLE_POWER, type IssuerAction
} from './lib/issuer';
import { newRequest, signaturesToSubmit, type Progress, type SigningRequest } from './lib/signing';

/** Room left for the clock skew between this browser, the node and the block time. */
export const EXPIRY_MARGIN_MS = 30_000;
export const MIN_VALIDITY_MS = 60_000;
const MIN_FORCED_TRANSFER_THRESHOLD = 2;

/** The longest validity a command may ask for on this chain (its intent TTL bound, less the margin). */
export function maxValidityMs(info: Pick<Info, 'maxIntentTtlMs'>): number {
  return Math.max(MIN_VALIDITY_MS, info.maxIntentTtlMs - EXPIRY_MARGIN_MS);
}

/**
 * What the ledger would certainly refuse, before anyone signs: a vault without controls, exit mode, a power that is
 * not set (ISSUER_POWER_ABSENT), and an authority below two signatures while forced transfers are enabled
 * (THRESHOLD_TOO_LOW). Null when none applies.
 */
export function composeProblem(info: Info, vault: VaultView, action: IssuerAction): string | null {
  const controls = vault.controls;
  if (!controls) return 'This vault declares no issuer controls (NO_CONTROLS).';
  if (info.exitMode?.frozen) return 'The ledger is in exit mode: no issuer command applies any more (EXIT_MODE).';
  const powers = controls.powers;
  const needed = action.type === 'SET_ROLE' ? ROLE_POWER[action.role] : ACTION_POWER[action.type];
  if (action.type === 'ROTATE_ADMIN' ? powers.length === 0 : needed !== null && !powers.includes(needed)) {
    return `The asset's ${needed ?? 'issuer'} power is not set (declared at genesis, or removed by the members): the `
      + 'ledger would refuse this command (ISSUER_POWER_ABSENT).';
  }
  if (action.type === 'SET_KYC_POLICY') return 'KYC policies arrive with milestone M1b.';
  if (powers.includes('FORCED_TRANSFER')) {
    if (action.type === 'ROTATE_ADMIN' && action.newAdmin.threshold < MIN_FORCED_TRANSFER_THRESHOLD) {
      return 'With forced transfers enabled, the new admin needs a threshold of at least 2 (THRESHOLD_TOO_LOW).';
    }
    if (action.type === 'SET_ROLE' && action.role === 'FORCED_TRANSFER' && action.holder
      && action.holder.threshold < MIN_FORCED_TRANSFER_THRESHOLD) {
      return 'A forced-transfer authority needs a threshold of at least 2 (THRESHOLD_TOO_LOW).';
    }
  }
  if (action.type === 'FORCED_TRANSFER' && action.from === action.to) {
    return 'The source and destination are the same account (SELF_TRANSFER).';
  }
  return null;
}

export interface ComposeInput {
  vault: VaultView;
  action: IssuerAction;
  validityMs: number;
  /** The reason text whose hash the action carries; put in the signing request only when {@code shareReason}. */
  reasonText?: string;
  shareReason?: boolean;
}

/**
 * Encodes the command here with a fresh command id and an expiry within the chain's TTL, has the node encode the same
 * JSON, and refuses to go on if the bytes differ. Returns a signing request with no signatures yet.
 */
export async function compose(api: Pick<IssuerApi, 'encode'>, info: Info, input: ComposeInput,
                              now = Date.now()): Promise<SigningRequest> {
  if (!info.domainId) throw new Error('the node does not report the chain\'s domain id, so no command can be bound to it');
  const problem = composeProblem(info, input.vault, input.action);
  if (problem) throw new Error(problem);
  if (!Number.isFinite(input.validityMs) || input.validityMs < MIN_VALIDITY_MS
    || input.validityMs > maxValidityMs(info)) {
    throw new Error(`the validity is ${MIN_VALIDITY_MS / 60_000} to ${Math.floor(maxValidityMs(info) / 60_000)} `
      + 'minutes (the chain\'s TTL bound)');
  }
  const commandId = newCommandId();
  const notAfterMs = now + Math.floor(input.validityMs);
  const bytes = encodeBody({ domainId: info.domainId, vaultId: input.vault.vaultId, action: input.action, commandId,
    notAfterMs: BigInt(notAfterMs) });
  const remote = await api.encode({ vaultId: input.vault.vaultId, commandId, notAfterMs,
    action: actionJson(input.action) });
  if (remote.bodyHex !== toHex(bytes) || remote.commandId !== commandId) {
    throw new Error('the node encodes this command differently from this console; refusing to sign');
  }
  return newRequest(info.chainId, info.intentDomain.addressNetworkId, toHex(bytes),
    input.shareReason ? input.reasonText : undefined);
}

export interface Submitted {
  messageId?: string;
  messageHex: string;
}

/**
 * Assembles the message here from the signatures that count, has the node assemble and pre-check the same
 * signatures (signature over the body, threshold of the current authority, expiry, replay), refuses if the two
 * differ, and submits it on asset-payments.issuer.
 */
export async function assembleAndSubmit(api: Pick<IssuerApi, 'assemble' | 'submit'>, request: SigningRequest,
                                        progress: Progress, now = Date.now()): Promise<Submitted> {
  if (!progress.met) throw new Error('the signatures do not meet the threshold yet');
  if (now > request.notAfterMs) throw new Error('the command has expired; compose it again');
  const signatures = signaturesToSubmit(request, progress);
  const local = encodeCommand(fromHex(request.bodyHex), signatures);
  const assembled = await api.assemble({ bodyHex: request.bodyHex,
    signatures: signatures.map(({ coseSign1Hex, coseKeyHex }) => ({ coseSign1Hex, coseKeyHex })) });
  if (assembled.topic !== ISSUER_TOPIC || assembled.bodyHex !== toHex(local)
    || assembled.commandId !== request.commandId) {
    throw new Error('the node assembled a different message than the signed command; refusing to submit');
  }
  const submitted = await api.submit(ISSUER_TOPIC, assembled.bodyHex);
  return { messageId: submitted.messageId, messageHex: assembled.bodyHex };
}

// ------------------------------------------------------------------ accounts

export interface ResolvedAccount {
  accountId: string;
  /** The address as typed, when the input was an address. */
  address?: string;
}

/** An account typed as an account id (bech32 or hex) or as an address, whose key's credential names the account. */
export function resolveAccount(text: string, networkId: number): ResolvedAccount {
  const parsed = parseRecipient(text, networkId);
  return { accountId: recipientAccountId(parsed), ...(parsed.kind === 'address' ? { address: parsed.address } : {}) };
}

export interface AccountStatus {
  registered: boolean;
  available: string | null;
  held: boolean;
  frozen: boolean;
}

/** An account's state for one asset: registered, its available balance, and its hold and freeze. */
export function accountStatus(vaultId: string, account: AccountView | undefined,
                              controls: AccountControlsView | undefined): AccountStatus {
  const asset = controls?.assets.find((entry) => entry.vaultId === vaultId);
  return { registered: !!account?.registered,
    available: account?.balances.find((entry) => entry.vaultId === vaultId)?.available ?? (account ? '0' : null),
    held: !!controls?.held, frozen: !!asset?.frozen };
}

/** What the ledger would refuse a forced transfer with, from what the node reports now (D5 conditions 2-4). */
export function forcedTransferProblem(amount: bigint, from: AccountStatus, to: AccountStatus): string | null {
  if (!from.registered) return 'UNKNOWN_ACCOUNT';
  if (!to.registered) return 'UNKNOWN_RECIPIENT';
  if (from.available !== null && BigInt(from.available) < amount) return 'INSUFFICIENT_BALANCE';
  if (to.held) return 'RECIPIENT_HELD';
  if (to.frozen) return 'RECIPIENT_FROZEN';
  return null;
}
