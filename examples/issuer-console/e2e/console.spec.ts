/**
 * The issuer console end to end in a browser, against a mocked node API (route interception) and injected CIP-30
 * test wallets that sign with the ledger tests' fixed TestWallet seeds. The mock encodes, verifies and assembles with
 * the console's own codec (whose bytes the unit tests pin to the Java contracts' vectors) and checks every signature
 * and threshold as the domain API does. No chain or node is involved.
 */
import { expect, test, type Page } from '@playwright/test';
import { encode } from '../src/lib/cbor';
import { checkSignature } from '../src/lib/cose';
import { fromHex, toHex } from '../src/lib/hex';
import { accountIdBech32 } from '../src/lib/ids';
import { decodeBody, decodeCommand, encodeBody, encodeCommand, type IssuerAction } from '../src/lib/issuer';
import { issuerReceiptKeyHex } from '../src/lib/receipt';
import { parseRequest, thresholdProgress } from '../src/lib/signing';
import { CONTROLS, INFO, USDM, W1, W2, W3 } from '../src/test/fixtures';
import { signDataWith, type TestKey } from '../src/test/testWallet';
import { V } from '../src/test/vectors';

const SHOTS = 'docs/screenshots';
const CHAIN = INFO.chainId;
const BASE = `/api/v1/plugins/org.yanoproject.x.asset-payments/chains/${CHAIN}/payments/`;
const HOLDER = '11'.repeat(28);
const FROZEN = '33'.repeat(28);
const OTHER = '22'.repeat(28);
/** The e2e chain: the admin (2-of-3) also holds the freezer and pauser roles; forced transfers are 2-of-2. */
const CONTROLS_E2E = { ...CONTROLS, roles: { ...CONTROLS.roles,
  freezer: { enabled: true, holder: null, heldByAdmin: true } } };
const VAULT = { ...USDM, controls: CONTROLS_E2E };

interface Mock {
  submitted: string[];
  frozen: Set<string>;
}

async function mockNode(page: Page): Promise<Mock> {
  const mock: Mock = { submitted: [], frozen: new Set([FROZEN]) };
  const proof = (keyHex: string, valueHex: string | null) => ({ keyHex, valueHex, height: 9, proofPath: '' });
  await page.route('**/api/**', async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    const body = request.postData() ? JSON.parse(request.postData()!) as Record<string, unknown> : {};
    const json = (data: unknown, status = 200) => route.fulfill({ status, contentType: 'application/json',
      body: JSON.stringify(data) });
    const committed = { height: 9 + mock.submitted.length, stateRoot: '3c'.repeat(32) };
    if (path === '/api/v1/app-chain/chains') return json([{ chainId: CHAIN }]);
    if (path === `/api/v1/app-chain/chains/${CHAIN}/messages` && request.method() === 'POST') {
      mock.submitted.push(String(body.bodyHex));
      const command = decodeCommand(fromHex(String(body.bodyHex)));
      if (command.body.action.type === 'FREEZE_ACCOUNT') mock.frozen.add(command.body.action.account);
      return json({ messageId: 'c0'.repeat(32) });
    }
    if (!path.startsWith(BASE)) return json({ error: 'NOT_FOUND', message: path }, 404);
    const route_ = path.slice(BASE.length);
    if (route_ === 'info') return json({ ...INFO, committed, vaults: [INFO.vaults[0], VAULT] });
    if (route_ === `vaults/${V.vaultId}/controls`) {
      return json({ committed, vault: VAULT, declared: { ...CONTROLS_E2E }, controls: CONTROLS_E2E });
    }
    let match = /^accounts\/([0-9a-f]{56})\/controls$/.exec(route_);
    if (match) {
      return json({ accountId: match[1], committed, held: false, hold: null, assets: [{ vaultId: V.vaultId,
        ticker: 'USDM', frozen: mock.frozen.has(match[1]), freeze: null, issuerPaused: false,
        canSend: !mock.frozen.has(match[1]), canReceive: !mock.frozen.has(match[1]) }] });
    }
    match = /^accounts\/([0-9a-f]{56})$/.exec(route_);
    if (match) {
      return json({ accountId: match[1], committed, registered: true, balances: [{ vaultId: V.vaultId,
        available: '250000000', decimals: 6, ticker: 'USDM' }] });
    }
    if (route_ === 'forced-transfers') {
      return json({ committed, nextBefore: 0, scanned: 1, forcedTransfers: [{ sequence: 0, vaultId: V.vaultId,
        commandId: 'ab'.repeat(32), from: HOLDER, to: OTHER, amount: '25000000', reasonHash: V.reasonHash, height: 6,
        proof: proof('aa', null) }] });
    }
    match = /^issuer-receipts\/([0-9a-f]{64})\/([0-9a-f]{64})$/.exec(route_);
    if (match) {
      const [, vaultId, commandId] = match;
      const sent = mock.submitted.map((hex) => decodeCommand(fromHex(hex)).body)
        .find((entry) => entry.commandId === commandId);
      const key = issuerReceiptKeyHex(vaultId, commandId);
      if (!sent) return json({ vaultId, commandId, committed, found: false, proof: proof(key, null) });
      const value = toHex(encode([1, fromHex(vaultId), fromHex(commandId), 0, 0, '', committed.height]));
      return json({ vaultId, commandId, committed, found: true, proof: proof(key, value),
        receipt: { action: 0, outcome: 'ACCEPTED', reason: '', height: committed.height } });
    }
    if (route_ === 'issuer-commands/encode') {
      const action = body.action as Record<string, unknown>;
      const parsed = { ...action, ...(action.amount ? { amount: BigInt(String(action.amount)) } : {}) } as IssuerAction;
      const bytes = encodeBody({ domainId: V.domainId, vaultId: String(body.vaultId), action: parsed,
        commandId: String(body.commandId), notAfterMs: BigInt(Number(body.notAfterMs)) });
      return json({ chainId: CHAIN, vaultId: body.vaultId, commandId: body.commandId, action, bodyHex: toHex(bytes) });
    }
    if (route_ === 'issuer-commands/message') {
      const bytes = fromHex(String(body.bodyHex));
      const decoded = decodeBody(bytes);
      const signatures = [];
      for (const entry of body.signatures as { coseSign1Hex: string; coseKeyHex: string }[]) {
        try {
          const check = await checkSignature(entry.coseSign1Hex, entry.coseKeyHex, bytes, 0);
          signatures.push({ keyHash: check.keyHash, ...entry });
        } catch (error) {
          return json({ error: 'NOT_AUTHORIZED', message: (error as Error).message }, 422);
        }
      }
      if (!thresholdProgress(decoded.action, CONTROLS_E2E, signatures.map((entry) => entry.keyHash)).met) {
        return json({ error: 'NOT_AUTHORIZED', message: 'below the threshold' }, 422);
      }
      return json({ chainId: CHAIN, topic: 'asset-payments.issuer', vaultId: decoded.vaultId,
        commandId: decoded.commandId, signers: signatures.map((entry) => entry.keyHash),
        notAfterMs: Number(decoded.notAfterMs), bodyHex: toHex(encodeCommand(bytes, signatures)) });
    }
    return json({ error: 'UNKNOWN_ROUTE', message: route_ }, 404);
  });
  return mock;
}

/** CIP-30 test wallets in the page: each signs with its fixed test seed, as the ledger tests' TestWallet does. */
function installTestWallets(wallets: (TestKey & { id: string; name: string })[]): void {
  const hex = (bytes: Uint8Array) => Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
  const unhex = (text: string) => Uint8Array.from(text.match(/../g)!.map((pair) => parseInt(pair, 16)));
  const bstr = (bytes: Uint8Array) => {
    const n = bytes.length;
    const head = n < 24 ? [0x40 | n] : n < 256 ? [0x58, n] : [0x59, n >> 8, n & 0xff];
    return Uint8Array.of(...head, ...bytes);
  };
  const cat = (...parts: Uint8Array[]) => Uint8Array.from(parts.flatMap((part) => Array.from(part)));
  const target = window as unknown as { cardano?: Record<string, unknown> };
  target.cardano = target.cardano ?? {};
  for (const wallet of wallets) {
    const api = {
      getNetworkId: async () => 0,
      getUsedAddresses: async () => [wallet.address],
      getUnusedAddresses: async () => [],
      getChangeAddress: async () => wallet.address,
      getRewardAddresses: async () => [],
      signData: async (addressHex: string, payloadHex: string) => {
        const payload = unhex(payloadHex);
        const address = unhex(addressHex);
        const protectedBytes = cat(Uint8Array.of(0xa2, 0x01, 0x27, 0x67), new TextEncoder().encode('address'),
          bstr(address));
        const toSign = cat(Uint8Array.of(0x84, 0x6a), new TextEncoder().encode('Signature1'), bstr(protectedBytes),
          Uint8Array.of(0x40), bstr(payload));
        const key = await crypto.subtle.importKey('pkcs8', unhex('302e020100300506032b657004220420' + wallet.seed),
          { name: 'Ed25519' }, false, ['sign']);
        const signature = new Uint8Array(await crypto.subtle.sign({ name: 'Ed25519' }, key, toSign));
        const sign1 = cat(Uint8Array.of(0x84), bstr(protectedBytes), Uint8Array.of(0xa0), bstr(payload), bstr(signature));
        const coseKey = cat(Uint8Array.of(0xa4, 0x01, 0x01, 0x03, 0x27, 0x20, 0x06, 0x21), bstr(unhex(wallet.publicKey)));
        return { signature: hex(sign1), key: hex(coseKey) };
      },
    };
    target.cardano[wallet.id] = { name: wallet.name, icon: '', apiVersion: '0.1.0', enable: async () => api };
  }
}

/** A full-page screenshot for the README, from the top (the header is sticky), after transitions settle. */
async function shot(page: Page, name: string): Promise<void> {
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.waitForTimeout(250);
  await page.screenshot({ path: `${SHOTS}/${name}`, fullPage: true });
}

async function open(page: Page): Promise<Mock> {
  await page.addInitScript(installTestWallets, [{ ...W1, id: 'signerone', name: 'Signer One' },
    { ...W2, id: 'signertwo', name: 'Signer Two' }]);
  const mock = await mockNode(page);
  await page.goto('/');
  await expect(page.getByTestId('chain-id')).toHaveText(CHAIN);
  return mock;
}

test('view a controlled vault: powers, admin and roles with their M-of-N, pause and forced transfers', async ({ page }) => {
  await open(page);
  await expect(page.getByTestId(`vault-${V.vaultId}`)).toContainText('admin 2-of-3');
  const card = page.getByTestId('controls-card');
  await expect(card.getByTestId('powers')).toContainText('Freeze accounts');
  await expect(card.getByTestId('powers')).toContainText('Force transfers');
  await expect(page.getByTestId('authority-admin').getByTestId('m-of-n')).toHaveText('2-of-3');
  await expect(page.getByTestId('authority-forcedTransfer').getByTestId('m-of-n')).toHaveText('2-of-2');
  await expect(page.getByTestId('authority-freezer')).toContainText('held by the admin');
  await expect(page.getByTestId('pause-status')).toContainText('Not paused');
  await expect(page.getByTestId('forced-0')).toContainText('25 USDM');
  await expect(page.getByTestId('forced-0').getByTestId('forced-from')).toHaveAttribute('data-bech32',
    accountIdBech32(HOLDER, 0));
  await page.getByTestId('check-account').fill(accountIdBech32(FROZEN, 0));
  await expect(page.getByTestId('account-check').getByTestId('status-frozen')).toBeVisible();
  await shot(page, '01-vault.png');
});

test('a 2-of-3 freeze: sign in this browser, add a co-signer\'s signature from another machine, submit, receipt',
  async ({ page }) => {
    const mock = await open(page);
    await page.getByTestId('page-command').click();
    await page.getByTestId('tab-freeze').click();
    await page.getByTestId('account').fill(accountIdBech32(HOLDER, 0));
    await expect(page.getByTestId('account-account')).toHaveAttribute('data-hex', HOLDER);
    await page.getByTestId('reason-text').fill('Court order 2026/117');
    await expect(page.getByTestId('reason-hash')).toHaveText(/^[0-9a-f]{64}$/);
    await page.getByTestId('share-reason').check();
    await shot(page, '02-compose.png');
    await page.getByTestId('compose-go').click();

    // Exactly what is signed, decoded from the body bytes.
    const facts = page.getByTestId('command-facts');
    await expect(facts.getByTestId('fact-action')).toHaveText('Freeze account');
    await expect(facts.getByTestId('fact-account')).toHaveAttribute('data-bech32', accountIdBech32(HOLDER, 0));
    await expect(facts.getByTestId('fact-domain')).toHaveText('this chain');
    await expect(facts).toContainText('Court order 2026/117');
    await expect(page.getByTestId('threshold-status')).toHaveAttribute('data-met', 'false');

    // Signer one signs here with their wallet.
    await page.getByTestId('connect-wallet').click();
    await page.getByTestId('wallet-signerone').click();
    await expect(page.getByTestId('wallet-connected')).toContainText('Signer One: 1 of its keys');
    await page.getByTestId(`sign-${W1.keyHash}`).click();
    await expect(page.getByTestId(`key-${W1.keyHash}`)).toHaveAttribute('data-signed', 'true');
    await expect(page.getByTestId('authority-count')).toHaveText('1 of 2 needed');
    await expect(page.getByTestId('submit')).toBeDisabled();

    // The request goes to signer three on another machine, who signs it there and sends their copy back.
    const exported = parseRequest(await page.getByTestId('export-text').inputValue());
    expect(exported.reasonText).toBe('Court order 2026/117');
    expect(exported.signatures.map((entry) => entry.keyHash)).toEqual([W1.keyHash]);
    const theirs = await signDataWith(W3, fromHex(exported.bodyHex));
    const back = JSON.stringify({ ...exported, signatures: [{ keyHash: W3.keyHash, coseSign1Hex: theirs.signature,
      coseKeyHex: theirs.key, label: 'signer three' }] });
    await page.getByTestId('import-merge').getByTestId('import-text').fill(back);
    await page.getByTestId('import-merge').getByTestId('import-go').click();
    await expect(page.getByTestId('import-result')).toContainText('Added 1 signature');
    await expect(page.getByTestId('threshold-status')).toHaveAttribute('data-met', 'true');
    await shot(page, '03-threshold-met.png');

    await page.getByTestId('submit').click();
    await expect(page.getByTestId('submitted').getByTestId('receipt-outcome')).toContainText('Applied at height');
    expect(mock.submitted).toHaveLength(1);
    const command = decodeCommand(fromHex(mock.submitted[0]));
    expect(command.body.action).toEqual({ type: 'FREEZE_ACCOUNT', account: HOLDER, reasonHash: expect.any(String) });
    expect(command.signatures.map((entry) => entry.keyHash).sort()).toEqual([W1.keyHash, W3.keyHash].sort());
    await shot(page, '04-receipt.png');
  });

test('a co-signer opens a request, sees what it signs and adds their signature', async ({ page }) => {
  await open(page);
  const body = encodeBody({ domainId: V.domainId, vaultId: V.vaultId, commandId: 'cd'.repeat(32),
    notAfterMs: BigInt(Date.now() + 300_000), action: { type: 'PAUSE_TRANSFERS', paused: true,
      reasonHash: V.reasonHash } });
  const request = { format: 'yano-x/issuer-signing-request', version: 1, chainId: CHAIN, domainId: V.domainId,
    addressNetworkId: 0, vaultId: V.vaultId, commandId: 'cd'.repeat(32), notAfterMs: Number(decodeBody(body).notAfterMs),
    bodyHex: toHex(body), signatures: [] };
  await page.getByTestId('page-command').click();
  await page.getByTestId('import-open').getByTestId('import-text').fill(JSON.stringify(request));
  await page.getByTestId('import-open').getByTestId('import-go').click();
  await expect(page.getByTestId('fact-action')).toHaveText('Pause transfers');
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-signertwo').click();
  await page.getByTestId(`sign-${W2.keyHash}`).click();
  await expect(page.getByTestId(`key-${W2.keyHash}`)).toHaveAttribute('data-signed', 'true');
  const copy = parseRequest(await page.getByTestId('export-text').inputValue());
  expect(copy.signatures.map((entry) => entry.keyHash)).toEqual([W2.keyHash]);
});

test('a forced transfer warns, shows the destination\'s status and blocks a frozen destination', async ({ page }) => {
  await open(page);
  await page.getByTestId('page-command').click();
  await page.getByTestId('tab-forced').click();
  await expect(page.getByTestId('forced-warning')).toContainText('without the holder\'s signature');
  await page.getByTestId('forced-from').fill(accountIdBech32(HOLDER, 0));
  await page.getByTestId('forced-to').fill(accountIdBech32(FROZEN, 0));
  await page.getByTestId('forced-amount').fill('10');
  await expect(page.getByTestId('compose').getByTestId('status-frozen')).toBeVisible();
  await expect(page.getByTestId('compose-refusal')).toContainText('RECIPIENT_FROZEN');
  await expect(page.getByTestId('compose-go')).toBeDisabled();
  await shot(page, '05-forced-transfer-blocked.png');
  await page.getByTestId('forced-to').fill(accountIdBech32(OTHER, 0));
  await expect(page.getByTestId('compose-refusal')).toHaveCount(0);
  await page.getByTestId('compose-go').click();
  await expect(page.getByTestId('fact-amount')).toContainText('10 USDM');
  await expect(page.getByTestId('fact-amount')).toContainText('10000000 base units');
  await expect(page.getByTestId('fact-to')).toHaveAttribute('data-hex', OTHER);
  // Forced transfers need the 2-of-2 role holder or the 2-of-3 admin.
  await expect(page.getByTestId('path-0')).toContainText('Role holder (2-of-2)');
  await expect(page.getByTestId('path-1')).toContainText('Issuer admin (2-of-3)');
});

test('the KYC tab is shaped in for M1b and a rotation needs both admins', async ({ page }) => {
  await open(page);
  await page.getByTestId('page-command').click();
  await expect(page.getByTestId('tab-kyc')).toBeDisabled();
  await page.getByTestId('tab-rotate').click();
  await page.getByTestId('admin-threshold').fill('1');
  await page.getByTestId('admin-keys').fill(`${W1.keyHash}\n${'44'.repeat(28)}`);
  await expect(page.getByTestId('compose-problem')).toContainText('THRESHOLD_TOO_LOW');
  await page.getByTestId('admin-threshold').fill('2');
  await page.getByTestId('compose-go').click();
  await expect(page.getByTestId('path-0')).toContainText('Current admin and new admin');
  await expect(page.getByTestId('path-0').getByTestId('authority-count')).toHaveCount(2);
});
