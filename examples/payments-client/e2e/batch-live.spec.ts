/**
 * ADR-078 T9 against a real asset-payments chain with an ADA and a USDM vault, such as the devnet that
 * qa/harness/asset-gateway/m4-setup.sh starts. Two browsers with injected wallets swap, pay out with a session key, and
 * see an expired batch and one with a refused payment. Skipped unless PAYMENTS_LIVE_SEED_A and _B hold the 32-byte
 * hex seeds of two registered test accounts, each with at least 20 ADA and 20 USDM on the ledger (test keys only):
 *
 *   PAYMENTS_NODE_URL=http://localhost:7371 PAYMENTS_LIVE_SEED_A=<hex> PAYMENTS_LIVE_SEED_B=<hex> \
 *     PAYMENTS_LIVE_VAULT_ADA=<vaultId> PAYMENTS_LIVE_VAULT_TOKEN=<vaultId> npx playwright test e2e/batch-live.spec.ts
 */
import { expect, test, type Browser, type Page } from '@playwright/test';
import { fromHex } from '../src/lib/hex';
import { installWallet, person, type Person } from './testWallet';

const SEEDS = [process.env.PAYMENTS_LIVE_SEED_A ?? '', process.env.PAYMENTS_LIVE_SEED_B ?? ''];
const VAULTS = [process.env.PAYMENTS_LIVE_VAULT_ADA ?? '', process.env.PAYMENTS_LIVE_VAULT_TOKEN ?? ''];

test.skip(SEEDS.some((seed) => !/^[0-9a-f]{64}$/.test(seed)) || VAULTS.some((vault) => !vault),
  'live run: set PAYMENTS_LIVE_SEED_A, _SEED_B, _VAULT_ADA and _VAULT_TOKEN');

/** @param behindMs how far this browser's clock is behind, so that what it signs expires sooner */
async function connected(browser: Browser, who: Person, hash = '', behindMs = 0): Promise<Page> {
  const page = await (await browser.newContext({ viewport: { width: 1280, height: 900 } })).newPage();
  if (behindMs) {
    await page.addInitScript((behind) => {
      const real = Date.now.bind(Date);
      Date.now = () => real() - behind;
    }, behindMs);
  }
  await installWallet(page, who);
  await page.goto(`/${hash}`);
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-testwallet').click();
  await expect(page.getByTestId('account-id-hex')).toHaveText(who.accountId);
  await expect(page.getByTestId('registration')).toContainText('Registered');
  return page;
}

interface Leg { from?: string; to?: string; vault: string; amount: string }

async function fill(page: Page, legs: Leg[], session = false): Promise<void> {
  await page.getByTestId('action-batch').click();
  for (const [i, leg] of legs.entries()) {
    await page.getByTestId(`batch-from-${i}`).fill(leg.from ?? '');
    await page.getByTestId(`batch-to-${i}`).fill(leg.to ?? '');
    await page.getByTestId(`batch-vault-${i}`).selectOption(leg.vault);
    await page.getByTestId(`batch-amount-${i}`).fill(leg.amount);
  }
  if (session) await page.getByTestId('batch-signer').selectOption({ index: 1 });
  await page.getByTestId('batch-go').click();
  if (!session) await page.getByTestId('review-sign').click();
}

const newest = (page: Page) => page.getByTestId('activity').getByTestId('outcome').first();
const people = () => SEEDS.map((seed) => person(fromHex(seed)));
const link = async (page: Page) => {
  const text = (await page.getByTestId('batch-link').textContent())!.trim();
  return text.slice(text.indexOf('#'));
};

test('live: two browsers swap', async ({ browser }) => {
  const [alice, bob] = people();
  const a = await connected(browser, alice);
  await fill(a, [{ to: bob.accountId, vault: VAULTS[1], amount: '5' }, { from: bob.accountId, vault: VAULTS[0], amount: '3' }]);
  const b = await connected(browser, bob, await link(a));
  await expect(b.getByTestId('batch-fields').locator('dd').first()).toContainText('3 ADA');
  await b.getByTestId('batch-sign').click();
  await b.getByTestId('review-sign').click();
  // Both browsers read the same receipt: the signer who shared the batch and the one who submitted it.
  await expect(newest(b)).toHaveText('ACCEPTED');
  await expect(newest(a)).toHaveText('ACCEPTED');
});

test('live: a session key pays several accounts, and a refused payment stops the whole batch', async ({ browser }) => {
  const [alice, bob] = people();
  const page = await connected(browser, alice);
  await page.getByTestId('action-session').click();
  await page.getByTestId('session-vault').selectOption(VAULTS[0]);
  await page.getByTestId('session-per').fill('2');
  await page.getByTestId('session-total').fill('6');
  await page.getByTestId('session-minutes').fill('10');
  await page.getByTestId('session-batches').check();
  await page.getByTestId('session-go').click();
  await page.getByTestId('review-sign').click();
  await expect(newest(page)).toHaveText('ACCEPTED');
  const pay = (amounts: string[]) => fill(page, amounts.map((amount) => ({ to: bob.accountId, vault: VAULTS[0], amount })), true);
  await pay(['1', '2']);
  await expect(newest(page)).toHaveText('ACCEPTED');
  // The second payment is over the session's limit for one payment.
  await pay(['1', '2.5']);
  await expect(newest(page)).toHaveText('REJECTED SESSION_LIMIT#2');
});

test('live: a batch nobody completes in time expires', async ({ browser }) => {
  const [alice, bob] = people();
  // Alice's clock is 4 min 40 s behind, so her five-minute batch has about 20 seconds left.
  const a = await connected(browser, alice, '', 280_000);
  await fill(a, [{ to: bob.accountId, vault: VAULTS[1], amount: '1' }, { from: bob.accountId, vault: VAULTS[0], amount: '1' }]);
  const b = await connected(browser, bob, await link(a));
  await expect(b.getByTestId('batch-time-left')).toContainText('left');
  await expect(b.getByTestId('batch-time-left')).toHaveText(/expired/);
  await expect(b.getByTestId('batch-sign')).toBeDisabled();
});
