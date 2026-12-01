/**
 * CIP-8 / CIP-30 signData results: a COSE_Sign1 and a COSE_Key. The console checks each signature before counting it
 * toward a threshold, as the ledger's wallet authorization library (CoseSign1Verifier) will:
 *
 *   - the payload is the exact body bytes, not their hash;
 *   - the protected header's address carries a key credential, on the chain's address network;
 *   - that credential's key hash is blake2b-224 of the COSE_Key's Ed25519 public key (label -2);
 *   - the Ed25519 signature verifies over Sig_structure ["Signature1", protected, h'', payload] (RFC 9052 §4.4),
 *     with WebCrypto where the browser supports Ed25519.
 *
 * The ledger verifies every signature again at block time; this check only keeps a wrong or foreign signature from
 * being collected, exported or counted.
 */
import { concat, encode, readAll, type Item } from './cbor';
import { credentialFromAddress, keyHashOf } from './credential';
import { equalBytes, fromHex } from './hex';

export interface CoseSign1View {
  protectedBytes: Uint8Array;
  protectedAddress: Uint8Array | null;
  algorithm: number | null;
  payload: Uint8Array | null;
  hashed: boolean | null;
  signature: Uint8Array;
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
  if (signatureItem.kind !== 'bytes') throw new Error('COSE_Sign1 signature is a byte string');
  let protectedAddress: Uint8Array | null = null;
  let algorithm: number | null = null;
  if (protectedItem.value.length > 0) {
    const header = readAll(protectedItem.value);
    if (header.kind !== 'map') throw new Error('COSE_Sign1 protected header is a map');
    for (const [key, value] of header.entries) {
      if (key.kind === 'text' && key.value === 'address' && value.kind === 'bytes') protectedAddress = value.value;
      if (key.kind === 'uint' && key.value === 1n && value.kind === 'nint') algorithm = Number(value.value);
    }
  }
  let hashed: boolean | null = null;
  if (unprotectedItem.kind === 'map') {
    for (const [key, value] of unprotectedItem.entries) {
      if (key.kind === 'text' && key.value === 'hashed' && value.kind === 'simple') hashed = value.value === 21;
    }
  }
  const payload = payloadItem.kind === 'bytes' ? payloadItem.value : null;
  return { protectedBytes: protectedItem.value, protectedAddress, algorithm, payload, hashed,
    signature: signatureItem.value };
}

/** The Ed25519 public key (label -2) of an OKP COSE_Key. */
export function coseKeyPublicKey(bytes: Uint8Array): Uint8Array {
  const item = readAll(bytes);
  if (item.kind !== 'map') throw new Error('COSE_Key is a map');
  for (const [key, value] of item.entries) {
    if (key.kind === 'nint' && key.value === -2n) {
      if (value.kind !== 'bytes' || value.value.length !== 32) throw new Error('COSE_Key x is 32 bytes');
      return value.value;
    }
  }
  throw new Error('COSE_Key has no public key (-2)');
}

/** RFC 9052 Sig_structure for a COSE_Sign1 without external data. */
export function sigStructure(protectedBytes: Uint8Array, payload: Uint8Array): Uint8Array {
  return encode(['Signature1', protectedBytes, new Uint8Array(0), payload]);
}

/** Whether WebCrypto can verify Ed25519 here (most current browsers and Node 22). */
export async function ed25519Available(): Promise<boolean> {
  try {
    await crypto.subtle.importKey('raw', new Uint8Array(32).fill(1), { name: 'Ed25519' }, false, ['verify']);
    return true;
  } catch {
    return false;
  }
}

export interface SignatureCheck {
  /** The key hash the signature counts for (blake2b-224 of the COSE_Key). */
  keyHash: string;
  /** True when the Ed25519 signature was verified here; null when this browser cannot verify Ed25519. */
  verified: boolean | null;
}

/**
 * Checks one signData result against the exact body bytes and the chain's address network; throws the reason when
 * it would not count. See the file comment for what is checked.
 */
export async function checkSignature(coseSign1Hex: string, coseKeyHex: string, body: Uint8Array,
                                     addressNetworkId: number): Promise<SignatureCheck> {
  const sign1 = parseCoseSign1(fromHex(coseSign1Hex));
  if (sign1.hashed === true || !sign1.payload) throw new Error('the signature is over a hash of the payload, not the body');
  if (!equalBytes(sign1.payload, body)) throw new Error('the signature is over other bytes than this command\'s body');
  if (sign1.algorithm !== null && sign1.algorithm !== -8) throw new Error('the signature is not EdDSA');
  if (!sign1.protectedAddress) throw new Error('the signature names no address in its protected header');
  let credential;
  try {
    credential = credentialFromAddress(sign1.protectedAddress);
  } catch (error) {
    throw new Error(`the signing address has no key credential (${(error as Error).message})`);
  }
  if (credential.addressNetworkId !== addressNetworkId) {
    throw new Error(`the signing address is on network ${credential.addressNetworkId}, the chain on ${addressNetworkId}`);
  }
  const publicKey = coseKeyPublicKey(fromHex(coseKeyHex));
  const keyHash = keyHashOf(publicKey);
  if (keyHash !== credential.keyHash) throw new Error('the COSE_Key is not the signing address\'s key');
  if (sign1.signature.length !== 64) throw new Error('an Ed25519 signature is 64 bytes');
  if (!(await ed25519Available())) return { keyHash, verified: null };
  const key = await crypto.subtle.importKey('raw', new Uint8Array(publicKey), { name: 'Ed25519' }, false, ['verify']);
  const ok = await crypto.subtle.verify({ name: 'Ed25519' }, key, new Uint8Array(sign1.signature),
    new Uint8Array(sigStructure(sign1.protectedBytes, sign1.payload)));
  if (!ok) throw new Error('the Ed25519 signature does not verify');
  return { keyHash, verified: true };
}

/** A COSE_Sign1 as a CIP-30 wallet produces it (protected {1: -8, "address": address}), for tests and test wallets. */
export function coseParts(address: Uint8Array, payload: Uint8Array): { protectedBytes: Uint8Array; toSign: Uint8Array } {
  const protectedBytes = concat(Uint8Array.of(0xa2, 0x01, 0x27, 0x67), new TextEncoder().encode('address'),
    encode(address));
  return { protectedBytes, toSign: sigStructure(protectedBytes, payload) };
}
