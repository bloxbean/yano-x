/** A CIP-30 test wallet with a real Ed25519 key, injected into a page: it signs what the client asks, unseen. */
import { createPrivateKey, createPublicKey, sign, type KeyObject } from 'node:crypto';
import { expect, type Page } from '@playwright/test';
import { blake2b } from '@noble/hashes/blake2.js';
import { concat, encode } from '../src/lib/cbor';
import { fromHex, toHex } from '../src/lib/hex';
import { credentialFromAddress } from '../src/lib/intents';

const text = new TextEncoder();

export interface Person { address: string; keyHash: string; accountId: string; publicKey: Uint8Array; privateKey: KeyObject }

/** The wallet of a 32-byte seed, with its enterprise testnet address. */
export function person(seed: Uint8Array): Person {
  const privateKey = createPrivateKey({ key: Buffer.concat([Buffer.from('302e020100300506032b657004220420', 'hex'), seed]),
    format: 'der', type: 'pkcs8' });
  const publicKey = new Uint8Array(createPublicKey(privateKey).export({ format: 'der', type: 'spki' }).subarray(-32));
  const keyHash = toHex(blake2b(publicKey, { dkLen: 28 }));
  const address = `60${keyHash}`;
  return { address, keyHash, accountId: credentialFromAddress(fromHex(address)).accountId, publicKey, privateKey };
}

export const toBeSigned = (header: Uint8Array, payload: Uint8Array) => encode(['Signature1', header, new Uint8Array(0), payload]);

/** CIP-30 signData: a COSE_Sign1 with the protected header {1: -8, "address": address}, and the COSE_Key. */
function signData(who: Person, payloadHex: string): { signature: string; key: string } {
  const payload = fromHex(payloadHex);
  const header = concat(Uint8Array.of(0xa2, 0x01, 0x27, 0x67), text.encode('address'), encode(fromHex(who.address)));
  const signature = new Uint8Array(sign(null, toBeSigned(header, payload), who.privateKey));
  return {
    signature: toHex(concat(Uint8Array.of(0x84), encode(header), fromHex('a166686173686564f4'), encode(payload), encode(signature))),
    key: toHex(concat(fromHex('a4010103272006215820'), who.publicKey)),
  };
}

export async function installWallet(page: Page, who: Person): Promise<void> {
  await page.exposeFunction('testSignData', (address: string, payload: string) => {
    expect(address).toBe(who.address);
    return signData(who, payload);
  });
  await page.addInitScript((address) => {
    const api = { getNetworkId: async () => 0, getUtxos: async () => [], getUsedAddresses: async () => [address],
      getChangeAddress: async () => address, getRewardAddresses: async () => [],
      signTx: async () => { throw { code: 2, info: 'not in this test' }; },
      signData: (window as unknown as { testSignData: unknown }).testSignData };
    (window as unknown as { cardano: unknown }).cardano = { testwallet: { name: 'Test Wallet', icon: '',
      apiVersion: '0.1.0', enable: async () => api } };
  }, who.address);
}
