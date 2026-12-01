/**
 * An issuer command's outcome from its issuer receipt (ADR-066 D3), bound to the command: the view must be for this
 * command's receipt key (ap/issuer-receipt/<vault><command>), and the outcome is read from the record value the proof
 * covers, IssuerReceiptV1 [1, vault_id, command_id, action, outcome, reason, height].
 *
 * A receipt is written for every authenticated, unused command, applied or refused. A command that did not
 * authenticate (too few valid signatures, expired at block time, another domain, a vault without controls) or was a
 * replay writes nothing, so after its expiry the absence of a receipt is final.
 */
import type { IssuerReceiptView } from './api';
import { readAll } from './cbor';
import { fromHex, toHex } from './hex';
import { ACTION_TYPES, type ActionType } from './issuer';

export const issuerReceiptKeyHex = (vaultId: string, commandId: string): string =>
  toHex(new TextEncoder().encode('ap/issuer-receipt/')) + vaultId + commandId;

export interface IssuerReceiptValue {
  vaultId: string;
  commandId: string;
  action: ActionType;
  outcome: 'ACCEPTED' | 'REJECTED';
  reason: string;
  height: number;
}

export function decodeIssuerReceipt(valueHex: string): IssuerReceiptValue {
  const item = readAll(fromHex(valueHex));
  const bad = () => new Error('the issuer receipt record is malformed');
  if (item.kind !== 'array' || item.items.length !== 7) throw bad();
  const [version, vault, command, action, outcome, reason, height] = item.items;
  if (version.kind !== 'uint' || version.value !== 1n || vault.kind !== 'bytes' || vault.value.length !== 32
    || command.kind !== 'bytes' || command.value.length !== 32 || action.kind !== 'uint' || action.value > 6n
    || outcome.kind !== 'uint' || outcome.value > 1n || reason.kind !== 'text' || height.kind !== 'uint') {
    throw bad();
  }
  return { vaultId: toHex(vault.value), commandId: toHex(command.value), action: ACTION_TYPES[Number(action.value)],
    outcome: outcome.value === 0n ? 'ACCEPTED' : 'REJECTED', reason: reason.value, height: Number(height.value) };
}

/** How long after its expiry a command without a receipt is still awaited (the block may lag the clock). */
export const RECEIPT_GRACE_MS = 30_000;

export type ReceiptState =
  | { state: 'pending' }
  | { state: 'none'; text: string }
  | { state: 'accepted'; height: number }
  | { state: 'rejected'; code: string; height: number }
  | { state: 'inconsistent'; text: string };

export function receiptState(view: IssuerReceiptView, vaultId: string, commandId: string, notAfterMs: number,
                             nowMs: number): ReceiptState {
  if (view.proof?.keyHex !== issuerReceiptKeyHex(vaultId, commandId)) {
    return { state: 'inconsistent', text: 'The node returned the receipt of another command.' };
  }
  if (!view.found || !view.proof.valueHex) {
    return nowMs > notAfterMs + RECEIPT_GRACE_MS
      ? { state: 'none', text: 'No receipt after the command expired: it did not authenticate (too few valid '
        + 'signatures, expired at block time) or was never sequenced. It changed nothing.' }
      : { state: 'pending' };
  }
  let value: IssuerReceiptValue;
  try {
    value = decodeIssuerReceipt(view.proof.valueHex);
  } catch (error) {
    return { state: 'inconsistent', text: (error as Error).message };
  }
  if (value.vaultId !== vaultId || value.commandId !== commandId) {
    return { state: 'inconsistent', text: 'The receipt record names another command.' };
  }
  if (view.receipt && (view.receipt.outcome !== value.outcome || view.receipt.reason !== value.reason)) {
    return { state: 'inconsistent', text: 'The receipt view disagrees with its own record value.' };
  }
  return value.outcome === 'ACCEPTED' ? { state: 'accepted', height: value.height }
    : { state: 'rejected', code: value.reason, height: value.height };
}
