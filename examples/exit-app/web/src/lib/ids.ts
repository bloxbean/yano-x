/**
 * Account ids (ADR-059 D14a): blake2b-224("acct\0" || credential kind || key hash), kind 0 for a payment key and 1 for
 * a stake key, as examples/payments-client/src/lib/intents.ts derives them.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import { concat } from './cbor';
import { fromHex, toHex } from './hex';

export const PAYMENT_KEY = 0;
export const STAKE_KEY = 1;
const TAG = new TextEncoder().encode('acct\0');

export function accountId(kind: number, keyHash: string): string {
  return toHex(blake2b(concat(TAG, Uint8Array.of(kind), fromHex(keyHash, 28)), { dkLen: 28 }));
}

/** User-typed account ids: 56 hex characters each, separated by commas, spaces or new lines. */
export function parseAccountIds(text: string): string[] {
  const ids = text.split(/[\s,]+/).map((part) => part.trim().replace(/^0x/i, '').toLowerCase()).filter(Boolean);
  for (const id of ids) if (!/^[0-9a-f]{56}$/.test(id)) throw new Error(`"${id}" is not a 56-character hex account id`);
  return [...new Set(ids)];
}
