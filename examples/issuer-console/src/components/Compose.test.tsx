// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { accountIdBech32 } from '../lib/ids';
import { reasonHash } from '../lib/issuer';
import { CONTROLS, INFO, USDM } from '../test/fixtures';
import { Compose } from './Compose';

const FROZEN = '33'.repeat(28);
const api = {
  chainId: 'c',
  account: vi.fn(async (id: string) => ({ accountId: id, committed: INFO.committed, registered: true,
    balances: [{ vaultId: USDM.vaultId, available: '5000000', decimals: 6, ticker: 'USDM' }] })),
  accountControls: vi.fn(async (id: string) => ({ accountId: id, committed: INFO.committed, held: false, hold: null,
    assets: [{ vaultId: USDM.vaultId, ticker: 'USDM', frozen: id === FROZEN, freeze: null, issuerPaused: false,
      canSend: true, canReceive: true }] })),
  encode: vi.fn(),
};
const state = vi.hoisted(() => ({ info: undefined as unknown, api: undefined as unknown, setSession: () => {} }));
vi.mock('../state', () => ({ useConsole: () => state }));

beforeEach(() => {
  state.info = INFO;
  state.api = api;
});
afterEach(cleanup);

const renderCompose = (vault = USDM) => render(<QueryClientProvider client={new QueryClient()}>
  <Compose vault={vault} /></QueryClientProvider>);

describe('composing', () => {
  it('hashes the reason locally and shows that only the hash goes on the ledger', async () => {
    renderCompose();
    fireEvent.click(screen.getByTestId('tab-freeze'));
    fireEvent.change(screen.getByTestId('account'), { target: { value: accountIdBech32('11'.repeat(28), 0) } });
    fireEvent.change(screen.getByTestId('reason-text'), { target: { value: 'Court order 2026/117' } });
    expect(screen.getByTestId('reason-hash').textContent).toBe(reasonHash('Court order 2026/117'));
    await waitFor(() => expect((screen.getByTestId('compose-go') as HTMLButtonElement).disabled).toBe(false));
  });

  it('warns on a forced transfer and blocks a frozen destination with the ledger\'s code', async () => {
    renderCompose();
    fireEvent.click(screen.getByTestId('tab-forced'));
    expect(screen.getByTestId('forced-warning').textContent).toMatch(/without the holder's signature/);
    fireEvent.change(screen.getByTestId('forced-from'), { target: { value: '11'.repeat(28) } });
    fireEvent.change(screen.getByTestId('forced-to'), { target: { value: FROZEN } });
    fireEvent.change(screen.getByTestId('forced-amount'), { target: { value: '1' } });
    await waitFor(() => expect(screen.getByTestId('compose-refusal').textContent).toMatch(/RECIPIENT_FROZEN/));
    expect((screen.getByTestId('compose-go') as HTMLButtonElement).disabled).toBe(true);
    // More than the source's available balance is refused too.
    fireEvent.change(screen.getByTestId('forced-to'), { target: { value: '22'.repeat(28) } });
    fireEvent.change(screen.getByTestId('forced-amount'), { target: { value: '6' } });
    await waitFor(() => expect(screen.getByTestId('compose-refusal').textContent).toMatch(/INSUFFICIENT_BALANCE/));
  });

  it('leaves the KYC tab for M1b and marks an action whose power is not set', () => {
    renderCompose({ ...USDM, controls: { ...CONTROLS, powers: ['FREEZE'] } });
    expect((screen.getByTestId('tab-kyc') as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByTestId('tab-pause'));
    expect(screen.getByTestId('compose-problem').textContent).toMatch(/ISSUER_POWER_ABSENT/);
  });
});
