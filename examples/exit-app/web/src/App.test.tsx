// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import { fromHex, toHex } from './lib/hex';
import { txIdOf } from './lib/witness';
import { build, discovery, fakeWalletData, installFakeWallet, manifest, status, VAULT_ID } from './test/scenario';
import { FAKE_VKEY } from './test/txfixture';

type Call = { path: string; body: Record<string, unknown> | null };
let calls: Call[] = [];

function mockBuilder(): void {
  calls = [];
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const path = String(url);
    const body = init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null;
    calls.push({ path, body });
    const now = Date.now();
    const json = (data: unknown, code = 200) => new Response(JSON.stringify(data), { status: code });
    if (path === '/api/manifest') return json(manifest());
    if (path === '/api/status') return json(status(now));
    if (path === '/api/discover') return json(discovery(now));
    if (path === '/api/build') return json(build(body!.action as { claimId?: unknown; kind?: unknown }, now));
    if (path === '/api/submit') return json({ txId: txIdOf(fromHex(String(body!.signedTxCborHex))) });
    if (path.startsWith('/api/tx/')) return json({ confirmed: true, slot: 123 });
    return json({ error: { code: 'NOT_FOUND', message: path } }, 404);
  }));
}

function renderApp() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(<QueryClientProvider client={client}>
    <App initialConfig={{ builderUrl: '', builderSource: 'file', maxFeeLovelace: 10_000_000n }} />
  </QueryClientProvider>);
}

async function connect(): Promise<void> {
  const button = await screen.findByTestId('connect-wallet');
  await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
  fireEvent.click(button);
  fireEvent.click(await screen.findByTestId('wallet-fakewallet'));
  await screen.findByTestId('wallet-connected');
}

function walletGlobals() {
  return window as unknown as { __signed: string[]; __submitted: string[] };
}

beforeEach(() => mockBuilder());
afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  delete (window as { cardano?: unknown }).cardano;
});

describe('the exit app', () => {
  it('shows the deployment, its mode and the trust label before a wallet connects', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    expect((await screen.findByTestId('mode-banner')).getAttribute('data-mode')).toBe('NORMAL');
    expect(screen.getByTestId('deployment').textContent).toMatch(/exit-demo/);
    expect(screen.getByTestId('trust').textContent).toMatch(/FEDERATED_COSIGNED_WITH_ESCAPE_HATCH/);
    expect(screen.getByTestId('triggers').textContent).toMatch(/stale anchor/);
  });

  it('connects, discovers, checks, signs, submits and follows an exit to confirmation', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    const card = await screen.findByTestId('exit-claim-1');
    expect(within(card).getByTestId('exit-amount').textContent).toBe('10 ADA');
    expect(screen.getByTestId('exit-claim-later').textContent).toMatch(/ready in 1 h 30 min|ready in 1 h 29 min/);
    expect(screen.getByTestId('exit-deposit-1').textContent).toMatch(/load a snapshot/);
    const discover = calls.find((c) => c.path === '/api/discover')!;
    expect(discover.body!.addresses).toContain(fakeWalletData().changeAddress);

    fireEvent.click(within(card).getByTestId('exit-act'));
    fireEvent.click(await screen.findByTestId('sheet-sign'));
    const tx = await screen.findByTestId('tx-status');
    await waitFor(() => expect(tx.getAttribute('data-confirmed')).toBe('true'));
    const built = calls.find((c) => c.path === '/api/build')!;
    expect(built.body!.wallet).toMatchObject({ changeAddress: fakeWalletData().changeAddress });
    expect((built.body!.wallet as Record<string, unknown>).collateral).toBeUndefined();
    const { __signed, __submitted } = walletGlobals();
    expect(__signed).toHaveLength(1);
    expect(__submitted).toHaveLength(1);
    expect(__submitted[0]).toContain(toHex(FAKE_VKEY));
  });

  it('refuses a tampered transaction and never asks the wallet to sign it', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    fireEvent.click(within(await screen.findByTestId('exit-claim-evil')).getByTestId('exit-act'));
    expect((await screen.findByTestId('refused')).textContent).toMatch(/not sent to your wallet/);
    expect(screen.getByTestId('rule-outputs').getAttribute('data-ok')).toBe('false');
    expect(screen.queryByTestId('sheet-sign')).toBeNull();
    expect(walletGlobals().__signed).toHaveLength(0);
  });

  it('refuses a wallet on another network', async () => {
    installFakeWallet({ ...fakeWalletData(), networkId: 1 });
    renderApp();
    const button = await screen.findByTestId('connect-wallet');
    await waitFor(() => expect(button.hasAttribute('disabled')).toBe(false));
    fireEvent.click(button);
    fireEvent.click(await screen.findByTestId('wallet-fakewallet'));
    expect((await screen.findByTestId('wallet-error')).textContent).toMatch(/network id 1.*network id 0/);
  });

  it('sends a loaded snapshot with discovery and submits through the builder when the wallet cannot', async () => {
    installFakeWallet({ ...fakeWalletData(), submitFails: true });
    renderApp();
    await connect();
    const file = new File([JSON.stringify({ version: 1, height: 42, mode: 'EXIT', proofs: [], claims: [] })],
      'snapshot.json', { type: 'application/json' });
    fireEvent.change(await screen.findByTestId('snapshot-file'), { target: { files: [file] } });
    expect((await screen.findByTestId('snapshot-loaded')).textContent).toMatch(/height 42/);
    await waitFor(() => expect(calls.some((c) => c.path === '/api/discover' && c.body?.snapshot)).toBe(true));
    fireEvent.click(within(await screen.findByTestId('exit-claim-1')).getByTestId('exit-act'));
    fireEvent.click(await screen.findByTestId('sheet-sign'));
    expect((await screen.findByTestId('tx-status')).textContent).toMatch(/the builder \(the wallet could not/);
    expect(calls.find((c) => c.path === '/api/build')!.body!.snapshot).toMatchObject({ height: 42 });
    expect(calls.some((c) => c.path === '/api/submit')).toBe(true);
  });

  it('reviews a forced withdrawal whose inbox datum is exactly what the user entered', async () => {
    installFakeWallet(fakeWalletData());
    renderApp();
    await connect();
    fireEvent.change(await screen.findByTestId('forced-vault'), { target: { value: VAULT_ID } });
    fireEvent.change(screen.getByTestId('forced-amount'), { target: { value: '2500000' } });
    fireEvent.click(screen.getByTestId('forced-submit'));
    await screen.findByTestId('sheet-sign');
    expect(screen.getByTestId('builder-summary').textContent).toContain('kind: FORCED_WITHDRAW · mode: NORMAL');
    expect(screen.getByTestId('rule-request').getAttribute('data-ok')).toBe('true');
    expect(screen.getByTestId('rule-mint').getAttribute('data-ok')).toBe('true');
    const action = calls.find((c) => c.path === '/api/build')!.body!.action as Record<string, unknown>;
    expect(action).toMatchObject({ kind: 'FORCED_WITHDRAW', vaultId: VAULT_ID, amount: '2500000',
      recipient: fakeWalletData().changeAddress });
  });
});
