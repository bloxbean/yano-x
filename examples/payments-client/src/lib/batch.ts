/**
 * A batch on its way between its payers (ADR-078 D10): the envelope every payer signs, and the signatures collected so
 * far. It travels as a link (or a file holding that link), off the ledger:
 *
 *   <page>#/batch?v=1&d=<base64url of [1, envelope, [+ [] / signature entry]]>
 *
 * Everything a payer reviews is decoded here from the envelope bytes it signs; the link carries no text of its own.
 */
import { encode, readAll, type CborValue } from './cbor';
import { decodeBatchBody, decodeBatchSignature, decodeEnvelope } from './explorer';
import { equalBytes, fromHex, toHex } from './hex';
import { batchBody, encodeEnvelope, intentId, type AssetRef, type Batch, type BatchSignature, type IntentDomain }
  from './intents';

export interface SharedBatch {
  envelopeHex: string;
  intentId: string;
  notAfterMs: number;
  /** The node's reading of when it stops being valid: earlier than {@link notAfterMs} when a payer's session ends first. */
  validUntilMs?: number;
  nonce: string;
  batch: Batch;
  /** One per payer, in the payers' order; null where that payer has not signed. */
  signatures: (BatchSignature | null)[];
}

/** Longer than any batch within the ledger's limits. */
const MAX_LINK_CHARS = 64 * 1024;

/**
 * Reads the exact envelope bytes of a batch for this chain. Refuses another chain's envelope and any bytes that are
 * not the canonical encoding of what is shown, which the ledger would refuse too.
 */
export function openBatch(envelope: Uint8Array, signatures: (BatchSignature | null)[], domain: IntentDomain): SharedBatch {
  const decoded = decodeEnvelope(envelope);
  if (decoded.action !== 'TRANSFER_BATCH') throw new Error('this is not a batch payment');
  const own = decoded.domain;
  if (own.chainId !== domain.chainId || own.genesisId !== domain.genesisId || own.networkMagic !== domain.networkMagic
    || own.addressNetworkId !== domain.addressNetworkId || own.applicationId !== domain.applicationId) {
    throw new Error(`this batch is for chain ${own.chainId}, not for this ledger (${domain.chainId})`);
  }
  if (decoded.notAfterMs > BigInt(Number.MAX_SAFE_INTEGER)) throw new Error('the batch\'s expiry is not a time');
  const batch = decodeBatchBody(decoded.body);
  const notAfterMs = Number(decoded.notAfterMs);
  if (!equalBytes(encodeBatchEnvelope(domain, batch, decoded.nonce, notAfterMs), envelope)) {
    throw new Error('the batch is not in the form the ledger accepts');
  }
  if (signatures.length !== batch.payers.length
    || signatures.some((entry, i) => entry && entry.kind !== batch.payers[i].authorizer.kind)) {
    throw new Error('the batch\'s signatures do not match its payers');
  }
  return { envelopeHex: toHex(envelope), intentId: intentId(envelope), notAfterMs, nonce: decoded.nonce, batch, signatures };
}

/** A batch's envelope names its first payer, as the ledger requires. */
export function encodeBatchEnvelope(domain: IntentDomain, batch: Batch, nonce: string, notAfterMs: number): Uint8Array {
  const [first] = batch.payers;
  return encodeEnvelope({ domain, action: 'TRANSFER_BATCH', accountId: first.accountId, authorizer: first.authorizer,
    nonce, notAfterMs, body: batchBody(batch) });
}

export function batchLink(base: string, shared: Pick<SharedBatch, 'envelopeHex' | 'signatures'>): string {
  const bytes = encode([1, fromHex(shared.envelopeHex), shared.signatures.map((entry): CborValue[] => (entry === null ? []
    : entry.kind === 'OWNER' ? [0, fromHex(entry.protectedHex), fromHex(entry.publicKeyHex), fromHex(entry.signatureHex)]
      : [1, fromHex(entry.signatureHex)]))]);
  const text = btoa(Array.from(bytes, (byte) => String.fromCharCode(byte)).join(''));
  return `${base.replace(/#.*$/, '')}#/batch?v=1&d=${text.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')}`;
}

/** Parses a batch link, or the text of a batch file; throws with the reason when it is not one for this chain. */
export function parseBatchLink(text: string, domain: IntentDomain): SharedBatch {
  const at = text.indexOf('#/batch?');
  if (at < 0) throw new Error('not a batch payment link');
  if (text.length > MAX_LINK_CHARS) throw new Error('the link is too long for a batch payment');
  const params = new URLSearchParams(text.slice(at + '#/batch?'.length).trim());
  if (params.get('v') !== '1') throw new Error('unsupported batch link version');
  const data = params.get('d') ?? '';
  if (!/^[A-Za-z0-9_-]+$/.test(data)) throw new Error('the batch link is damaged');
  let envelope: Uint8Array;
  let signatures: (BatchSignature | null)[];
  try {
    const item = readAll(Uint8Array.from(atob(data.replace(/-/g, '+').replace(/_/g, '/')), (c) => c.charCodeAt(0)));
    if (item.kind !== 'array' || item.items.length !== 3 || item.items[1].kind !== 'bytes'
      || item.items[2].kind !== 'array') throw new Error('its parts are missing');
    envelope = item.items[1].value;
    signatures = item.items[2].items.map((entry) => (entry.kind === 'array' && entry.items.length === 0 ? null
      : decodeBatchSignature(entry)));
  } catch (error) {
    throw new Error(`the batch link is damaged (${error instanceof Error ? error.message : 'unreadable'})`);
  }
  return openBatch(envelope, signatures, domain);
}

export const isComplete = (shared: Pick<SharedBatch, 'signatures'>): boolean =>
  shared.signatures.every((entry) => entry !== null);

/** An account's place among the payers, or -1 when it pays nothing. */
export const payerIndex = (batch: Batch, accountId: string): number =>
  batch.payers.findIndex((payer) => payer.accountId === accountId);

export interface AssetTotal {
  asset: AssetRef;
  gives: bigint;
  gets: bigint;
}

/** What an account gives and gets in total, per asset, in the order the payments first name the assets. */
export function totalsOf(batch: Batch, accountId: string): AssetTotal[] {
  const totals = new Map<string, AssetTotal>();
  for (const leg of batch.legs) {
    const pays = batch.payers[leg.payer].accountId === accountId;
    const receives = leg.toAccount === accountId;
    if (!pays && !receives) continue;
    const key = `${leg.asset.policyId}.${leg.asset.assetName}`;
    const total = totals.get(key) ?? { asset: leg.asset, gives: 0n, gets: 0n };
    if (pays) total.gives += leg.amount;
    if (receives) total.gets += leg.amount;
    totals.set(key, total);
  }
  return [...totals.values()];
}
