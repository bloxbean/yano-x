import { describe, expect, it } from 'vitest';
import { CONTROLS, view, W1, W2, W3 } from '../test/fixtures';
import { signDataWith } from '../test/testWallet';
import { V } from '../test/vectors';
import { checkSignature } from './cose';
import { fromHex } from './hex';
import { decodeBody, type IssuerAction } from './issuer';
import {
  addSignatures, exportRequest, mergeRequest, newRequest, parseRequest, removeSignature, signaturesToSubmit,
  thresholdProgress, type SigningRequest
} from './signing';

const body = fromHex(V.signed.body);
const freeze = decodeBody(body).action;

async function signed(...keys: typeof V.wallets): Promise<SigningRequest> {
  const request = newRequest('payments-devnet-1', 0, V.signed.body);
  const entries = await Promise.all(keys.map(async (key) => {
    const result = await signDataWith(key, body);
    return { keyHash: key.keyHash, coseSign1Hex: result.signature, coseKeyHex: result.key };
  }));
  const merged = await addSignatures(request, entries);
  expect(merged.rejected).toEqual([]);
  return merged.request;
}

describe('a signer\'s CIP-8 signature', () => {
  it('is the Java TestWallet\'s, byte for byte, and verifies over the exact body', async () => {
    const result = await signDataWith(W1, body);
    expect(result.signature).toBe(V.signed.signatures[0].coseSign1);
    expect(result.key).toBe(V.signed.signatures[0].coseKey);
    expect(await checkSignature(result.signature, result.key, body, 0)).toEqual({ keyHash: W1.keyHash, verified: true });
  });

  it('is refused over other bytes, on another network, with another key or a forged signature', async () => {
    const other = await signDataWith(W1, fromHex(V.bodies.UNFREEZE_ACCOUNT));
    await expect(checkSignature(other.signature, other.key, body, 0)).rejects.toThrow(/other bytes/);
    const { signature, key } = await signDataWith(W1, body);
    await expect(checkSignature(signature, key, body, 1)).rejects.toThrow(/network 0, the chain on 1/);
    const foreign = await signDataWith(W2, body);
    await expect(checkSignature(signature, foreign.key, body, 0)).rejects.toThrow(/not the signing address's key/);
    const forged = signature.slice(0, -2) + (signature.endsWith('00') ? '01' : '00');
    await expect(checkSignature(forged, key, body, 0)).rejects.toThrow(/does not verify/);
  });
});

describe('threshold tracking (AssetControls.authorized)', () => {
  it('counts a role action as met by its holder or by the admin', () => {
    const none = thresholdProgress(freeze, CONTROLS, []);
    expect(none.paths.map((path) => path.label)).toEqual(['freezer role holder', 'Issuer admin']);
    expect(none.met).toBe(false);
    // The freezer is 1-of-1 (wallet 3).
    expect(thresholdProgress(freeze, CONTROLS, [W3.keyHash]).met).toBe(true);
    // One admin key is not enough; two are.
    expect(thresholdProgress(freeze, CONTROLS, [W1.keyHash]).met).toBe(false);
    const admins = thresholdProgress(freeze, CONTROLS, [W1.keyHash, W2.keyHash]);
    expect(admins.met).toBe(true);
    expect(admins.paths[1].authorities[0].signed).toEqual([W1.keyHash, W2.keyHash].sort());
  });

  it('a role without its own holder is the admin\'s alone; SetRole needs the admin', () => {
    const pause: IssuerAction = { type: 'PAUSE_TRANSFERS', paused: true, reasonHash: V.reasonHash };
    expect(thresholdProgress(pause, CONTROLS, []).paths.map((path) => path.label)).toEqual(['Issuer admin']);
    const setRole: IssuerAction = { type: 'SET_ROLE', role: 'FREEZER', holder: null };
    // The freezer's own key cannot assign roles.
    expect(thresholdProgress(setRole, CONTROLS, [W3.keyHash]).met).toBe(false);
  });

  it('RotateAdmin needs both the current admin\'s and the new admin\'s thresholds', () => {
    const next = '44'.repeat(28);
    const rotate: IssuerAction = { type: 'ROTATE_ADMIN', newAdmin: { threshold: 2, keys: [W3.keyHash, next].sort() } };
    const progress = (signers: string[]) => thresholdProgress(rotate, CONTROLS, signers);
    expect(progress([W1.keyHash, W2.keyHash]).met).toBe(false);
    expect(progress([W1.keyHash, W2.keyHash, W3.keyHash]).met).toBe(false);
    const both = progress([W1.keyHash, W2.keyHash, W3.keyHash, next]);
    expect(both.met).toBe(true);
    expect(both.paths[0].authorities.map((entry) => entry.met)).toEqual([true, true]);
    expect(progress(['55'.repeat(28)]).irrelevant).toEqual(['55'.repeat(28)]);
  });

  it('submits only the signatures that count', async () => {
    const request = await signed(W1, W2, W3);
    const controls = { ...CONTROLS, admin: view(1, [W1.keyHash]), roles: { ...CONTROLS.roles,
      freezer: { enabled: true, holder: null, heldByAdmin: true } } };
    const progress = thresholdProgress(freeze, controls, request.signatures.map((entry) => entry.keyHash));
    expect(signaturesToSubmit(request, progress).map((entry) => entry.keyHash)).toEqual([W1.keyHash]);
  });
});

describe('signing requests across signers', () => {
  it('round-trips through its JSON text, signatures and all', async () => {
    const request = await signed(W1);
    const text = exportRequest({ ...request, reasonText: 'case 42' });
    const parsed = parseRequest(text);
    expect(parsed.bodyHex).toBe(V.signed.body);
    expect(parsed.reasonText).toBe('case 42');
    expect(parsed.signatures.map((entry) => entry.keyHash)).toEqual([W1.keyHash]);
    expect(parseRequest(exportRequest({ ...request, reasonText: 'case 42' }, false)).reasonText).toBeUndefined();
  });

  it('merges another signer\'s partial copy, keeping one signature per key', async () => {
    const mine = await signed(W1);
    const theirs = await signed(W2, W1);
    const merged = await mergeRequest(mine, parseRequest(exportRequest(theirs)));
    expect(merged.added).toEqual([W2.keyHash]);
    expect(merged.duplicates).toEqual([W1.keyHash]);
    expect(merged.request.signatures.map((entry) => entry.keyHash)).toEqual([W1.keyHash, W2.keyHash]);
    expect(thresholdProgress(freeze, CONTROLS, merged.request.signatures.map((entry) => entry.keyHash)).met).toBe(true);
    expect(removeSignature(merged.request, W1.keyHash).signatures).toHaveLength(1);
  });

  it('refuses a request whose fields disagree with its body, another command, and a bad signature', async () => {
    const request = await signed(W1);
    const lying = JSON.parse(exportRequest(request));
    lying.vaultId = '00'.repeat(32);
    expect(() => parseRequest(JSON.stringify(lying))).toThrow(/disagree with its body/);
    expect(() => parseRequest('{"format":"something-else"}')).toThrow(/not a signing request/);
    expect(() => parseRequest('not json')).toThrow(/not JSON/);
    const other = newRequest('payments-devnet-1', 0, V.bodies.UNFREEZE_ACCOUNT);
    await expect(mergeRequest(request, other)).rejects.toThrow(/another command/);
    const wrong = await signDataWith(W2, fromHex(V.bodies.UNFREEZE_ACCOUNT));
    const result = await addSignatures(request, [{ keyHash: W2.keyHash, coseSign1Hex: wrong.signature,
      coseKeyHex: wrong.key }]);
    expect(result.rejected[0].reason).toMatch(/other bytes/);
    const mislabeled = await signDataWith(W2, body);
    expect((await addSignatures(request, [{ keyHash: W3.keyHash, coseSign1Hex: mislabeled.signature,
      coseKeyHex: mislabeled.key }])).rejected[0].reason).toMatch(/not the key hash it names/);
  });
});
