/**
 * Reads what a CIP-30 signData result claims, so the client can refuse to submit anything other than the exact
 * envelope the user approved (#109 §3.1: no silent downgrade). The ledger verifies the signature itself; this only
 * checks the payload and the signing address before submission.
 */
import { readAll, type Item } from './cbor';
import { toHex } from './hex';
import type { BatchSignature } from './intents';

export interface CoseSign1View {
  protectedAddress: Uint8Array | null;
  payload: Uint8Array | null;
  hashed: boolean | null;
  /** The protected header exactly as signed. */
  protectedHeader: Uint8Array;
  signature: Uint8Array | null;
}

export function parseCoseSign1(bytes: Uint8Array): CoseSign1View {
  let item: Item = readAll(bytes);
  if (item.kind === 'tag') {
    if (item.tag !== 18n) throw new Error('COSE_Sign1 must be untagged or tag 18');
    item = item.item;
  }
  if (item.kind !== 'array' || item.items.length !== 4) throw new Error('COSE_Sign1 is a 4-element array');
  const [protectedItem, unprotectedItem, payloadItem, signatureItem] = item.items;
  if (protectedItem.kind !== 'bytes') throw new Error('COSE_Sign1 protected header is a byte string');
  let protectedAddress: Uint8Array | null = null;
  if (protectedItem.value.length > 0) {
    const header = readAll(protectedItem.value);
    if (header.kind !== 'map') throw new Error('COSE_Sign1 protected header is a map');
    for (const [key, value] of header.entries) {
      if (key.kind === 'text' && key.value === 'address' && value.kind === 'bytes') protectedAddress = value.value;
    }
  }
  let hashed: boolean | null = null;
  if (unprotectedItem.kind === 'map') {
    for (const [key, value] of unprotectedItem.entries) {
      if (key.kind === 'text' && key.value === 'hashed' && value.kind === 'simple') hashed = value.value === 21;
    }
  }
  const payload = payloadItem.kind === 'bytes' ? payloadItem.value : null;
  const signature = signatureItem.kind === 'bytes' ? signatureItem.value : null;
  return { protectedAddress, payload, hashed, protectedHeader: protectedItem.value, signature };
}

/**
 * A CIP-30 signData result as a batch entry (ADR-078 D2): its protected header, the COSE_Key's public key (label -2)
 * and the signature. The payload is left out, because the batch carries the envelope once for every payer.
 */
export function detachSignature(coseSign1: Uint8Array, coseKey: Uint8Array): BatchSignature {
  const { protectedHeader, signature } = parseCoseSign1(coseSign1);
  const key = readAll(coseKey);
  const x = key.kind === 'map' ? key.entries.find(([label]) => label.kind === 'nint' && label.value === -2n)?.[1]
    : undefined;
  if (signature?.length !== 64 || x?.kind !== 'bytes' || x.value.length !== 32) {
    throw new Error('the wallet returned no Ed25519 signature and public key');
  }
  return { kind: 'OWNER', protectedHex: toHex(protectedHeader), publicKeyHex: toHex(x.value),
    signatureHex: toHex(signature) };
}
