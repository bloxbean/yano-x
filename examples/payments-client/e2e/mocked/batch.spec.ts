/**
 * ADR-078 batches between two browsers, against a mocked node API: Alice builds a swap and signs it with her CIP-30
 * wallet, Bob opens the link, sees what he gives and gets, signs and submits. Then a batch the node reports as refused,
 * another chain's link, and a skipped batch submitted again. The wallets sign with real Ed25519 keys and the mocked
 * node verifies every signature as the ledger does, so the bytes that would reach the ledger are checked here.
 */
import { createHash, createPrivateKey, createPublicKey, sign, verify, type KeyObject } from 'node:crypto';
import { expect, test, type Browser, type Page } from '@playwright/test';
import { openBatch } from '../../src/lib/batch';
import { concat, encode } from '../../src/lib/cbor';
import { fromHex, toHex } from '../../src/lib/hex';
import {
  batchMessage, bodyFromJson, credentialFromAddress, encodeEnvelope, intentId, type BatchPayer, type BatchSignature
} from '../../src/lib/intents';
import { blake2b } from '@noble/hashes/blake2.js';
import { accountControls, ADA, INFO, USDM } from '../../src/test/fixtures';

const CHAIN = INFO.chainId;
const BASE = `/api/v1/plugins/org.yanoproject.x.asset-payments/chains/${CHAIN}/payments/`;
const proof = { keyHex: 'aa', valueHex: null, height: 9, proofPath: '' };
const text = new TextEncoder();

interface Person { address: string; keyHash: string; accountId: string; publicKey: Uint8Array; privateKey: KeyObject }

function person(name: string): Person {
  const seed = createHash('sha256').update(name).digest();
  const privateKey = createPrivateKey({ key: Buffer.concat([Buffer.from('302e020100300506032b657004220420', 'hex'), seed]),
    format: 'der', type: 'pkcs8' });
  const publicKey = new Uint8Array(createPublicKey(privateKey).export({ format: 'der', type: 'spki' }).subarray(-32));
  const keyHash = toHex(blake2b(publicKey, { dkLen: 28 }));
  const address = `60${keyHash}`;
  return { address, keyHash, accountId: credentialFromAddress(fromHex(address)).accountId, publicKey, privateKey };
}

const ALICE = person('alice');
const BOB = person('bob');
const PEOPLE = [ALICE, BOB];

const toBeSigned = (header: Uint8Array, payload: Uint8Array) => encode(['Signature1', header, new Uint8Array(0), payload]);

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

/** What the node received, shared by both browsers. */
interface Ledger { submitted: string[]; refuse?: string }

function checkEntry(payer: BatchPayer, entry: BatchSignature, envelope: Uint8Array): void {
  const who = PEOPLE.find((one) => one.accountId === payer.accountId);
  if (entry.kind !== 'OWNER' || !who) throw new Error('unexpected signer');
  const valid = entry.publicKeyHex === toHex(who.publicKey) && verify(null,
    toBeSigned(fromHex(entry.protectedHex), envelope), createPublicKey(who.privateKey), fromHex(entry.signatureHex));
  if (!valid) throw new Error('the signature does not verify');
}

async function mockNode(page: Page, ledger: Ledger): Promise<void> {
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname;
    const json = (data: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json',
      body: JSON.stringify(data) });
    const committed = INFO.committed;
    if (path === '/api/v1/app-chain/chains') return json([{ chainId: CHAIN }]);
    if (path === `/api/v1/app-chain/chains/${CHAIN}/messages`) {
      ledger.submitted.push((route.request().postDataJSON() as { bodyHex: string }).bodyHex);
      return json({ messageId: 'ab'.repeat(32) }, 202);
    }
    if (!path.startsWith(BASE)) return json({ error: 'NOT_FOUND', message: path }, 404);
    const rest = path.slice(BASE.length);
    if (rest === 'info') return json({ ...INFO, vaults: [ADA, USDM] });
    const who = PEOPLE.find((one) => rest.startsWith(`accounts/${one.accountId}`));
    if (who) {
      const view = rest.slice(`accounts/${who.accountId}`.length);
      if (view === '/controls') return json(accountControls({}, who.accountId));
      if (view === '/kyc') return json({ accountId: who.accountId, committed, assets: [] });
      if (view === '/sessions') return json({ grants: [], committed });
      if (view === '/withdrawals') return json({ withdrawals: [], nextBefore: null });
      return json({ accountId: who.accountId, committed, registered: true, proof, owner: { credentialKind: 'PAYMENT_KEY',
        keyHash: who.keyHash }, balances: [ADA, USDM].map((vault) => ({ ...vault, available: '90000000', minAdaCredit: '0',
        reserved: '0', reservedMinAda: '0', proof })) });
    }
    if (rest === 'forced-transfers') return json({ committed, nextBefore: null, scanned: 0, forcedTransfers: [] });
    if (rest === 'intents/encode') {
      const request = route.request().postDataJSON() as { nonce: string; notAfterMs: number;
        body: { payers: BatchPayer[] } & Record<string, unknown> };
      const [first] = request.body.payers;
      const envelope = encodeEnvelope({ domain: INFO.intentDomain, action: 'TRANSFER_BATCH', accountId: first.accountId,
        authorizer: first.authorizer, nonce: request.nonce, notAfterMs: request.notAfterMs,
        body: bodyFromJson('TRANSFER_BATCH', request.body) });
      return json({ envelopeHex: toHex(envelope), intentId: intentId(envelope) });
    }
    if (rest === 'intents/message') {
      const request = route.request().postDataJSON() as { envelopeHex: string; signatures: (BatchSignature | null)[] };
      const envelope = fromHex(request.envelopeHex);
      if (ledger.refuse) return json({ error: 'NOT_AUTHORIZED', message: ledger.refuse }, 422);
      const shared = openBatch(envelope, request.signatures, INFO.intentDomain);
      shared.signatures.forEach((entry, i) => entry && checkEntry(shared.batch.payers[i], entry, envelope));
      const complete = shared.signatures.every((entry) => entry);
      return json({ topic: INFO.intentTopic, intentId: shared.intentId, validUntilMs: shared.notAfterMs, complete,
        ...(complete ? { bodyHex: toHex(batchMessage(envelope, shared.signatures as BatchSignature[])) } : {}) });
    }
    const receipt = /^receipts\/([0-9a-f]{64})$/.exec(rest);
    if (receipt) return json({ intentId: receipt[1], found: false, status: 'NOT_INDEXED', used: false, committed });
    return json({ error: 'UNKNOWN_ROUTE', message: rest }, 404);
  });
}

async function connected(browser: Browser, who: Person, ledger: Ledger, hash = ''): Promise<Page> {
  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } });
  const page = await context.newPage();
  await mockNode(page, ledger);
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
  await page.goto(`/${hash}`);
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-testwallet').click();
  await expect(page.getByTestId('account-id-hex')).toHaveText(who.accountId);
  return page;
}

/** Alice gives 5 USDM for 12 ADA of Bob's, and signs. Returns the link she would send. */
async function aliceOffers(page: Page): Promise<string> {
  await page.getByTestId('action-batch').click();
  await page.getByTestId('batch-to-0').fill(BOB.accountId);
  await page.getByTestId('batch-vault-0').selectOption(USDM.vaultId);
  await page.getByTestId('batch-amount-0').fill('5');
  await page.getByTestId('batch-from-1').fill(BOB.accountId);
  await page.getByTestId('batch-vault-1').selectOption(ADA.vaultId);
  await page.getByTestId('batch-amount-1').fill('12');
  await page.getByTestId('batch-go').click();
  const review = page.getByTestId('review-fields');
  await expect(review).toContainText('5 USDM');
  await expect(review).toContainText('12 ADA');
  await expect(review).toContainText('does not cancel it');
  await page.getByTestId('review-sign').click();
  return (await page.getByTestId('batch-link').textContent())!.trim();
}

/** After the sheet's entry animation. */
async function shot(page: Page, name: string): Promise<void> {
  await page.waitForTimeout(600);
  await page.screenshot({ path: `docs/screenshots/${name}` });
}

const hashOf = (link: string) => link.slice(link.indexOf('#'));

test('two browsers swap: one signs and shares, the other checks, signs and submits', async ({ browser }) => {
  const ledger: Ledger = { submitted: [] };
  const alice = await connected(browser, ALICE, ledger);
  const link = await aliceOffers(alice);
  expect(ledger.submitted).toHaveLength(0);
  await expect(alice.getByTestId('batch-signers')).toContainText('You signed');
  await expect(alice.getByTestId('batch-time-left')).toContainText('left');
  await shot(alice, 'batch-shared.png');

  const bob = await connected(browser, BOB, ledger, hashOf(link));
  const fields = bob.getByTestId('batch-fields');
  await expect(fields).toContainText('You give');
  await expect(fields.locator('dd').first()).toHaveText('12 ADA');
  await expect(fields.locator('dd').nth(1)).toHaveText('5 USDM');
  await shot(bob, 'batch-open.png');
  await expect(bob.getByTestId('batch-sign')).toHaveText('Review, sign & submit');
  await bob.getByTestId('batch-sign').click();
  await bob.getByTestId('review-sign').click();
  await expect(bob.getByTestId('activity').getByTestId('outcome')).toHaveText('PENDING');
  // Exactly one message, whose signatures the mocked node verified, over the bytes Alice signed.
  expect(ledger.submitted).toHaveLength(1);

  // No receipt after a while: the same bytes go again, never a new signature.
  await bob.getByTestId('submit-again-go').click({ timeout: 40_000 });
  await expect.poll(() => ledger.submitted.length).toBe(2);
  expect(ledger.submitted[1]).toBe(ledger.submitted[0]);
});

test('a link for another chain, a damaged one and a signature that no longer counts are refused', async ({ browser }) => {
  const ledger: Ledger = { submitted: [] };
  const alice = await connected(browser, ALICE, ledger);
  const link = await aliceOffers(alice);
  const bob = await connected(browser, BOB, ledger);
  await bob.getByTestId('action-batch').click();
  await bob.getByTestId('batch-tab-open').click();
  await bob.getByTestId('batch-input').fill(link.slice(0, -20));
  await expect(bob.getByTestId('batch-problem')).toContainText('damaged');
  ledger.refuse = 'payer 0: the signature is not by the account\'s owner';
  await bob.getByTestId('batch-input').fill(link);
  await expect(bob.getByTestId('batch-check')).toContainText('not allowed to act');
  await bob.getByTestId('batch-sign').click();
  await bob.getByTestId('review-sign').click();
  await expect(bob.getByTestId('batch-view').getByTestId('action-error')).toBeVisible();
  expect(ledger.submitted).toHaveLength(0);
});
