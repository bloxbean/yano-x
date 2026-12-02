/**
 * Receipts (ADR-059 D14, r28): an intent's receipt is an outcome record, read only through the payments route
 * {@code receipts/{intentId}} and checked here, in the browser, with the outcome-proof verifier. What the client
 * shows comes from the verified ReceiptV1 body, after its inner intent id is matched to the one requested; the
 * route's own JSON fields are never shown as the outcome.
 *
 * The root a proof is checked under comes from the node: the latest L1-anchored root with its anchor reference, or
 * the committed root, labelled "committed, not anchored". This client does not read L1, so it never claims to have
 * checked an anchored root on L1: it says so, and links the anchor transaction so the user can.
 */
import { ApiError, type ReceiptView } from './api';
import { readAll, type Item } from './cbor';
import { describeCode } from './errors';
import { toHex } from './hex';
import { MPF_PROFILE, verifyOutcomeProof, type OutcomeProofView } from './outcomes';

/** The ledger's machine id: the receipts' outcome source on a standalone chain. */
export const STANDALONE_SOURCE = 'asset-payments';

/**
 * The outcome source receipts must carry on this chain, from its configuration (the payments component id on a
 * composite chain), never from the receipt answer itself.
 */
export function receiptSource(info: { componentId?: string | null } | null | undefined): string {
  return info?.componentId || STANDALONE_SOURCE;
}

export interface ReceiptBody {
  intentId: string;
  accountId: string;
  action: string;
  /** The asset unit ("lovelace", or policy id ‖ asset name in hex), or null when the action names none. */
  assetUnit: string | null;
  amount: bigint;
  outcome: 'ACCEPTED' | 'REJECTED';
  reason: string;
  height: number;
}

function arrayOf(item: Item | undefined, min: number, max: number, what: string): Item[] {
  if (!item || item.kind !== 'array' || item.items.length < min || item.items.length > max) throw new Error(what);
  return item.items;
}

function uintOf(item: Item | undefined, what: string): bigint {
  if (!item || item.kind !== 'uint') throw new Error(what);
  return item.value;
}

function bytesOf(item: Item | undefined, what: string, min: number, max: number): Uint8Array {
  if (!item || item.kind !== 'bytes' || item.value.length < min || item.value.length > max) throw new Error(what);
  return item.value;
}

function textOf(item: Item | undefined, what: string, max: number): string {
  if (!item || item.kind !== 'text' || item.value.length > max) throw new Error(what);
  return item.value;
}

/** ReceiptV1 [1, intent_id, account_id, action, asset / [], amount, outcome, reason, height], as the ledger decodes. */
export function decodeReceiptBody(bytes: Uint8Array): ReceiptBody {
  const items = arrayOf(readAll(bytes), 9, 9, 'the receipt is malformed');
  if (uintOf(items[0], 'receipt version') !== 1n) throw new Error('unknown receipt version');
  const asset = arrayOf(items[4], 0, 2, 'receipt asset');
  if (asset.length === 1) throw new Error('receipt asset');
  const assetUnit = asset.length === 0 ? null : (() => {
    const policy = bytesOf(asset[0], 'receipt asset policy', 0, 28);
    const name = bytesOf(asset[1], 'receipt asset name', 0, 32);
    return policy.length === 0 && name.length === 0 ? 'lovelace' : toHex(policy) + toHex(name);
  })();
  const amount = uintOf(items[5], 'receipt amount');
  if (amount > 0xffffffffffffffffn) throw new Error('receipt amount');
  const outcome = uintOf(items[6], 'receipt outcome');
  if (outcome > 1n) throw new Error('receipt outcome');
  const reason = textOf(items[7], 'receipt reason', 64);
  const height = uintOf(items[8], 'receipt height');
  if (height > BigInt(Number.MAX_SAFE_INTEGER)) throw new Error('receipt height');
  if ((outcome === 0n) !== (reason === '')) throw new Error('a receipt has a reason exactly when it is rejected');
  return {
    intentId: toHex(bytesOf(items[1], 'receipt intent id', 32, 32)),
    accountId: toHex(bytesOf(items[2], 'receipt account', 28, 28)),
    action: textOf(items[3], 'receipt action', 64),
    assetUnit, amount, outcome: outcome === 0n ? 'ACCEPTED' : 'REJECTED', reason, height: Number(height),
  };
}

/** Where the root a receipt was proved under comes from, as the node reports it. */
export interface ReceiptRoot {
  kind: 'anchored' | 'committed';
  height: number;
  stateRoot: string;
  anchor?: { anchoredHeight: number; transactionHash: string; l1Slot: number; stateRoot: string };
}

export type ReceiptCheck =
  | {
    ok: true;
    receipt: ReceiptBody;
    root: ReceiptRoot;
    /** Always false here: this client does not read L1 (the anchor reference is the node's report). */
    l1Checked: false;
    /** The record's position, which a saved proof binds. */
    position: { height: number; ordinal: number };
    text: string;
  }
  | { ok: false; text: string };

const failed = (text: string): ReceiptCheck => ({ ok: false, text });

function rootOf(view: ReceiptView): ReceiptRoot | string {
  const root = view.root as Partial<ReceiptRoot> | undefined;
  const proof = view.proof as Partial<OutcomeProofView> | undefined;
  if (!root || !proof || (root.kind !== 'anchored' && root.kind !== 'committed')
    || typeof root.stateRoot !== 'string' || !/^[0-9a-f]{64}$/.test(root.stateRoot)
    || !Number.isSafeInteger(root.height)) return 'the answer names no root';
  if (proof.stateRootHex !== root.stateRoot || proof.stateHeight !== root.height) {
    return 'the proof is not under the root the answer names';
  }
  if (root.kind === 'anchored') {
    const anchor = root.anchor;
    if (!anchor || anchor.stateRoot !== root.stateRoot || anchor.anchoredHeight !== root.height
      || typeof anchor.transactionHash !== 'string') {
      return 'the answer says anchored but its anchor reference does not name that root';
    }
  }
  return root as ReceiptRoot;
}

/** The plain words for how the root was established. */
export function rootText(root: ReceiptRoot): string {
  if (root.kind === 'committed') {
    return `committed, not anchored: proved under the node's committed root at height ${root.height}`;
  }
  return `anchored: proved under the root the node reports as anchored on L1 at height ${root.height}`
    + ` (transaction ${root.anchor!.transactionHash.slice(0, 12)}…). This client does not read L1, so it has not`
    + ' checked that anchor itself; open the transaction on an explorer to compare its datum root.';
}

/**
 * Checks a {@code receipts/{intentId}} answer that says found: the proof must verify, in this browser, for this
 * chain's receipt source and {@code intentId} under the root the answer names, and the verified body must be this
 * intent's receipt. The answer's JSON receipt fields must agree with the verified body.
 */
export function checkReceipt(intentId: string, expectedSource: string, view: ReceiptView): ReceiptCheck {
  if (!view || view.found !== true) return failed('no receipt in this answer');
  if (view.intentId !== intentId) return failed('the node answered with another intent\'s receipt');
  if (view.source !== undefined && view.source !== expectedSource) {
    return failed(`the receipt is from source ${String(view.source)}, not this chain's ${expectedSource}`);
  }
  const root = rootOf(view);
  if (typeof root === 'string') return failed(root);
  const verdict = verifyOutcomeProof(view.proof, { source: expectedSource, lookupKeyHex: intentId }, root.stateRoot,
    MPF_PROFILE);
  if (!verdict.valid) return failed(`the receipt proof does not verify: ${verdict.reason}`);
  return bodyCheck(intentId, verdict.record.body, root, { height: verdict.record.height,
    ordinal: verdict.record.ordinal }, view.receipt);
}

function bodyCheck(intentId: string, body: Uint8Array, root: ReceiptRoot, position: { height: number;
  ordinal: number }, shown?: { outcome?: unknown; reason?: unknown }): ReceiptCheck {
  let receipt: ReceiptBody;
  try {
    receipt = decodeReceiptBody(body);
  } catch (error) {
    return failed(`the verified record is not a receipt: ${(error as Error).message}`);
  }
  if (receipt.intentId !== intentId) return failed('the verified record is another intent\'s receipt');
  if (shown && (shown.outcome !== receipt.outcome || (shown.reason ?? '') !== receipt.reason)) {
    return failed('the node\'s receipt fields disagree with the verified record');
  }
  const outcome = receipt.outcome === 'ACCEPTED' ? `accepted at height ${receipt.height}`
    : `rejected (${receipt.reason}) at height ${receipt.height}`;
  return { ok: true, receipt, root, l1Checked: false, position, text: `Verified in this browser: ${outcome}.` };
}

/** Plain words for a receipts route refusal (ADR-059 D14 statuses). */
export function receiptErrorText(error: unknown): string {
  const code = error instanceof ApiError ? error.code : '';
  switch (code) {
    case 'PRUNED':
      return 'PRUNED: retention removed this receipt\'s rows on this node. A proof saved earlier still verifies'
        + ' against its own anchor.';
    case 'STATE_PRUNED':
      return 'STATE_PRUNED: this node pruned the state proofs of the requested root; ask a node that keeps them.';
    case 'NO_ROOT':
      return 'NO_ROOT: this node has no committed block at the requested root yet.';
    case 'NOT_IN_ROOT':
      return 'NOT_IN_ROOT: the requested root precedes this receipt.';
    case 'INTEGRITY':
      return 'INTEGRITY: the node holds an outcome leaf without its records, which is a fault on that node. Do not'
        + ' rely on its answers; report it to the operator.';
    default:
      return error instanceof Error ? `The receipt could not be read: ${error.message}` : 'The receipt could not be read.';
  }
}

/** What a {@code NOT_INDEXED} answer means: never an authenticated absence. */
export function notIndexedText(view: ReceiptView): string {
  const base = 'NOT_INDEXED: no receipt of this intent is indexed on this node. This is not proof that none exists'
    + ' (outcome roots cannot prove absence; retention may have removed it, or another node may hold it).';
  if (view.used === true) return `${base} Its single-use marker is in state, so the intent was decided.`;
  if (view.used === false) return `${base} Its single-use marker is not in state: it was not executed, or its`
    + ' marker has expired.';
  return base;
}

/** A plain sentence for a verified receipt's outcome. */
export function outcomeText(receipt: ReceiptBody): string {
  return receipt.outcome === 'ACCEPTED' ? `Accepted at height ${receipt.height}.`
    : describeCode(receipt.reason) ?? 'The ledger rejected it.';
}

// ------------------------------------------------------------------ saved proofs

export const BUNDLE_FORMAT = 'yano-x-receipt-proof/v1';

/** A receipt's proof as a user saves it: public data only, verifiable later against its own anchor. */
export interface ReceiptProofBundle {
  format: typeof BUNDLE_FORMAT;
  chainId: string;
  source: string;
  intentId: string;
  profile: string;
  root: ReceiptRoot;
  proof: OutcomeProofView & { height: number; ordinal: number };
  /** Informational: what the receipt said when saved. Verification re-derives it from the record. */
  receipt: { action: string; outcome: string; reason: string; amount: string; height: number; accountId: string;
    assetUnit: string | null };
  note: string;
}

/** The bundle for a receipt answer that {@link checkReceipt} verified. */
export function receiptBundle(chainId: string, source: string, view: ReceiptView,
                              check: Extract<ReceiptCheck, { ok: true }>): ReceiptProofBundle {
  const proof = view.proof as OutcomeProofView;
  return {
    format: BUNDLE_FORMAT, chainId, source, intentId: check.receipt.intentId, profile: MPF_PROFILE,
    root: check.root,
    proof: { ...proof, height: check.position.height, ordinal: check.position.ordinal,
      merklePath: proof.merklePath.map((step) => ({ side: step.side, siblingHashHex: step.siblingHashHex })) },
    receipt: { action: check.receipt.action, outcome: check.receipt.outcome, reason: check.receipt.reason,
      amount: check.receipt.amount.toString(), height: check.receipt.height, accountId: check.receipt.accountId,
      assetUnit: check.receipt.assetUnit },
    note: check.root.kind === 'anchored'
      ? 'Proved under the root the node reported as anchored on L1; compare it with the anchor transaction\'s datum.'
      : 'Proved under a committed root that was not anchored when saved.',
  };
}

/**
 * Verifies a saved bundle against its own anchor (ADR-059 D14: binding it to another root needs a fresh outer
 * proof): the record at the bundle's height and ordinal, of its source and intent id, under its own root.
 */
export function verifyReceiptBundle(raw: unknown, expected?: { chainId?: string; source?: string }): ReceiptCheck {
  const bundle = raw as Partial<ReceiptProofBundle> | null;
  if (!bundle || typeof bundle !== 'object' || bundle.format !== BUNDLE_FORMAT) return failed('not a receipt proof file');
  if (typeof bundle.intentId !== 'string' || !/^[0-9a-f]{64}$/.test(bundle.intentId)
    || typeof bundle.source !== 'string' || typeof bundle.chainId !== 'string' || !bundle.proof || !bundle.root) {
    return failed('the receipt proof file is incomplete');
  }
  if (expected?.chainId !== undefined && expected.chainId !== bundle.chainId) {
    return failed(`the proof is of chain ${bundle.chainId}, not ${expected.chainId}`);
  }
  if (expected?.source !== undefined && expected.source !== bundle.source) {
    return failed(`the proof is of source ${bundle.source}, not ${expected.source}`);
  }
  const root = rootOf({ intentId: bundle.intentId, found: true, root: bundle.root, proof: bundle.proof } as ReceiptView);
  if (typeof root === 'string') return failed(root);
  const { height, ordinal } = bundle.proof;
  if (!Number.isSafeInteger(height) || !Number.isSafeInteger(ordinal)) return failed('the file names no record position');
  const verdict = verifyOutcomeProof(bundle.proof, { source: bundle.source, lookupKeyHex: bundle.intentId, height,
    ordinal }, root.stateRoot, bundle.profile ?? MPF_PROFILE);
  if (!verdict.valid) return failed(`the saved proof does not verify: ${verdict.reason}`);
  return bodyCheck(bundle.intentId, verdict.record.body, root, { height: verdict.record.height,
    ordinal: verdict.record.ordinal });
}

/** A file name for a saved receipt proof. */
export const bundleFileName = (bundle: ReceiptProofBundle): string =>
  `receipt-${bundle.chainId}-${bundle.intentId.slice(0, 16)}.json`;

