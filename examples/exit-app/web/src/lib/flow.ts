/**
 * One exit, end to end: ask the builder for the unsigned transaction, refetch the wallet's UTxOs, check the
 * transaction here (txcheck.ts), and only then sign (partial), merge the signatures into the unchanged body,
 * recheck the id, and submit through the wallet (or the builder if the wallet cannot).
 */
import { parseAddress } from './address';
import type { Action, Builder, Exit, ManifestResponse } from './api';
import { slotAt, type Deployment } from './deployment';
import { fromHex, toHex } from './hex';
import type { ForcedRequestSpec } from './plutus';
import { checkTransaction, type BuildResponse, type CheckReport } from './txcheck';
import { readWalletView, type ConnectedWallet } from './wallet';
import { mergeWitnesses, txIdOf, unexpectedSigners } from './witness';
import { emptyValue, LOVELACE, type Value } from './value';

export interface FlowInput {
  action: Action;
  /** The card the user chose (for a payout kind, its amount is the minimum payout). */
  exit?: Exit | null;
  /** A forced request as the user entered it. */
  request?: ForcedRequestSpec | null;
  title: string;
}

export interface FlowOptions {
  builder: Builder;
  wallet: ConnectedWallet;
  deployment: Deployment;
  manifest: ManifestResponse;
  snapshot: unknown;
  maxFeeLovelace: bigint;
  now?: () => number;
}

export interface Prepared {
  input: FlowInput;
  build: BuildResponse;
  report: CheckReport;
}

/** The current slot: from the manifest's slot configuration and this clock, else from the builder's L1 tip. */
export function currentSlot(deployment: Deployment, manifest: ManifestResponse, nowMs: number): bigint {
  if (deployment.slotConfig) return slotAt(deployment.slotConfig, nowMs);
  const tip = manifest.l1;
  if (typeof tip?.tipSlot === 'number' && typeof tip.tipTimeMs === 'number') {
    return BigInt(tip.tipSlot) + BigInt(Math.max(0, Math.floor((nowMs - tip.tipTimeMs) / 1000)));
  }
  return 0n;
}

export function cardAmount(exit: Exit | null | undefined): Value | null {
  if (!exit?.amount) return null;
  const value = emptyValue();
  const quantity = BigInt(exit.amount.quantity);
  if (quantity > 0n) value.set(exit.amount.unit, quantity);
  if (exit.amount.unit !== LOVELACE && exit.amount.lovelace && BigInt(exit.amount.lovelace) > 0n) {
    value.set(LOVELACE, BigInt(exit.amount.lovelace));
  }
  return value;
}

/**
 * The BALANCE_EXIT recipient the browser chooses (A2): the CIP-113 smart-wallet address for a CIP-113 vault (the
 * deployment's programmable logic base, staked to the holder key), otherwise the wallet's change address.
 */
export function balanceRecipient(exit: Exit, changeAddress: string, deployment: Deployment): string {
  if (exit.vault?.kind === 'CIP113' && deployment.plbScriptHash) {
    const change = parseAddress(fromHex(changeAddress));
    const stakeKey = exit.signer ?? (change.payment?.kind === 'key' ? change.payment.hash : null);
    if (!stakeKey) throw new Error('no key to own the smart-wallet address');
    return toHex(Uint8Array.of(0x10 | deployment.networkId, ...fromHex(deployment.plbScriptHash, 28),
      ...fromHex(stakeKey, 28)));
  }
  return changeAddress;
}

export async function prepare(input: FlowInput, options: FlowOptions): Promise<Prepared> {
  const { builder, wallet, deployment } = options;
  const before = await readWalletView(wallet.api);
  const action: Action = { ...input.action };
  let recipient: string | null = null;
  if (action.kind === 'BALANCE_EXIT' && input.exit) {
    recipient = balanceRecipient(input.exit, before.changeAddress, deployment);
    action.recipient = recipient;
  }
  const build = await builder.build({ action, wallet: { utxos: before.utxos, changeAddress: before.changeAddress },
    ...(options.snapshot ? { snapshot: options.snapshot } : {}) });
  // A8: the wallet's own view, fetched again just before the check.
  const view = await readWalletView(wallet.api);
  const now = (options.now ?? Date.now)();
  const report = checkTransaction(build, view, {
    kind: action.kind, deployment, nowSlot: currentSlot(deployment, options.manifest, now),
    cardAmount: cardAmount(input.exit), recipient, request: input.request ?? null,
    limits: { maxFeeLovelace: options.maxFeeLovelace }
  });
  return { input: { ...input, action }, build, report };
}

export interface Submitted {
  txId: string;
  via: 'wallet' | 'builder';
  walletError?: string;
}

export async function signAndSubmit(prepared: Prepared, options: FlowOptions): Promise<Submitted> {
  const { report, build } = prepared;
  if (!report.ok || !report.decoded || !report.txId) throw new Error('This transaction failed the check; it is not signed.');
  const unsigned = fromHex(build.unsignedTxCborHex);
  const witnessHex = await options.wallet.api.signTx(build.unsignedTxCborHex, true);
  const witnessSet = fromHex(witnessHex);
  const extra = unexpectedSigners(witnessSet, report.decoded.body, report.ownership);
  if (extra.length) throw new Error(`Not submitted: ${extra.join('; ')}.`);
  const signed = mergeWitnesses(unsigned, witnessSet);
  const txId = txIdOf(signed);
  if (txId !== report.txId) throw new Error('Not submitted: the signed transaction has a different id.');
  const signedHex = toHex(signed);
  let walletError: string | undefined;
  if (typeof options.wallet.api.submitTx === 'function') {
    try {
      await options.wallet.api.submitTx(signedHex);
      return { txId, via: 'wallet' };
    } catch (error) {
      walletError = error instanceof Error ? error.message : String((error as { info?: string })?.info ?? error);
    }
  }
  const result = await options.builder.submit(signedHex);
  if (result.txId && result.txId.toLowerCase() !== txId) throw new Error('The builder submitted a different transaction id.');
  return { txId, via: 'builder', walletError };
}
