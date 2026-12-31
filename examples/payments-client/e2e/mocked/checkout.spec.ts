import { expect, test } from '@playwright/test';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { Book } from '../../merchant/book';
import { page as checkoutPage } from '../../merchant/page';
import { transfers } from '../../merchant/reconcile';
import { accountControls, ADA, INFO } from '../../src/test/fixtures';
import { fromHex, toHex } from '../../src/lib/hex';
import { bodyFromJson, encodeEnvelope, intentId, ownerMessage } from '../../src/lib/intents';
import type { Block } from '../../src/lib/chain';
import { installWallet, person } from '../testWallet';

test('hosted checkout, cancellation, signature, wallet reload and merchant recovery', async ({ page, baseURL }) => {
  const alice = person(Buffer.alloc(32, 1));
  const merchant = person(Buffer.alloc(32, 2));
  const chain = INFO.chainId;
  const path = join(mkdtempSync(join(tmpdir(), 'checkout-ui-')), 'orders');
  const open = () => new Book(path, chain, INFO.intentDomain.genesisId, 0);
  const book = open();
  const id = book.create({ merchant: merchant.accountId, reference: 'coffee', asset: 'lovelace',
    amount: '1000000', policy: 'finalized', expires: Date.now() + 120000, feeBps: 0 });
  const invoice = book.checkout(id, baseURL!);
  const sent: string[] = [];
  await installWallet(page, alice);
  await page.route('**/api/**', async route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const reply = (json: unknown) => route.fulfill({ json });
    const committed = INFO.committed;
    if (path.endsWith('/chains')) return reply([{ chainId: chain }]);
    if (path.endsWith('/info')) return reply({ ...INFO, vaults: [ADA] });
    const who = path.includes(merchant.accountId) ? merchant : alice;
    if (path.endsWith('/controls')) return reply(accountControls({}, who.accountId));
    if (path.endsWith('/kyc')) return reply({ accountId: who.accountId, committed, assets: [] });
    if (path.endsWith('/sessions')) return reply({ grants: [], committed });
    if (path.endsWith('/withdrawals')) return reply({ withdrawals: [], nextBefore: null });
    if (path.endsWith(who.accountId)) return reply({ accountId: who.accountId, registered: true, committed,
      owner: { credentialKind: 'PAYMENT_KEY', keyHash: who.keyHash }, balances: [
        { ...ADA, available: '10000000', reserved: '0', minAdaCredit: '0', reservedMinAda: '0' }] });
    if (path.endsWith('/intents/encode')) {
      const input = request.postDataJSON();
      const bytes = encodeEnvelope({ ...input, domain: INFO.intentDomain, body: bodyFromJson('TRANSFER', input.body) });
      return reply({ envelopeHex: toHex(bytes), intentId: intentId(bytes) });
    }
    if (path.endsWith('/intents/message')) {
      const { coseSign1Hex, coseKeyHex } = request.postDataJSON();
      const bodyHex = toHex(ownerMessage(fromHex(coseSign1Hex), fromHex(coseKeyHex)));
      return reply({ bodyHex, topic: INFO.intentTopic, intentId: decode(bodyHex).intent });
    }
    if (path.endsWith('/messages') && request.method() === 'POST') {
      sent.push(request.postDataJSON().bodyHex);
      return reply({ messageId: 'ab'.repeat(32) });
    }
    if (path.includes('/receipts/')) return reply({ found: false });
    return route.fulfill({ status: 404, json: { error: 'UNKNOWN_ROUTE' } });
  });

  function decode(bodyHex: string) {
    return transfers({ chainId: chain, height: 1, timestamp: Date.now(),
      messages: [{ topic: INFO.intentTopic, bodyHex }] } as Block, INFO)[0];
  }

  await page.setContent(await checkoutPage(invoice));
  await expect(page.locator('img')).toHaveAttribute('src', /^data:image\/png/);
  const link = (await page.locator('a').first().getAttribute('href'))!;
  await page.goto(link);
  await page.getByTestId('connect-wallet').click();
  await page.getByTestId('wallet-testwallet').click();
  await page.getByTestId('payreq-pay').click();
  await expect(page.getByTestId('review-fields')).toContainText('Checkout reference');
  await page.getByTestId('review-cancel').click();
  expect(sent).toHaveLength(0);
  await page.getByTestId('payreq-pay').click();
  await page.getByTestId('review-sign').click();
  await expect.poll(() => sent.length).toBe(1);
  await expect(page.getByTestId('payreq-sheet')).toHaveCount(0);
  await page.reload();
  if (await page.getByTestId('connect-wallet').isVisible()) {
    await page.getByTestId('connect-wallet').click();
    await page.getByTestId('wallet-testwallet').click();
  }
  await expect(page.getByTestId('account-id-hex')).toHaveText(alice.accountId);
  if (!await page.getByTestId('payreq-sheet').isVisible()) {
    await page.getByTestId('action-pay-request').click();
    await page.getByTestId('payreq-input').fill(link);
  }
  await page.getByTestId('payreq-pay').click();
  await expect(page.getByTestId('payreq-sheet')).toHaveCount(0);
  expect(sent).toHaveLength(1);
  const transfer = decode(sent[0]);
  book.discover(1, [transfer]);
  book.resolve(transfer.intent, true, false); // The mock stands in for the receipt verifier.
  await page.goto('about:blank');
  await page.setContent(await checkoutPage(open().checkout(id, baseURL!)));
  await expect(page.locator('h1')).toContainText('PAID');
  await expect(page.locator('img')).toHaveCount(0);
});
