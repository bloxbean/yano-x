// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { concat, encode, head } from '../../lib/cbor';
import { fromHex, toHex } from '../../lib/hex';
import { ACCOUNT, NEWT, OPEN_INFO } from '../../test/fixtures';
import { inputTicker } from '../../lib/display';
import { DepositFlow, MIN_ADA_HINTS, SUBTITLES } from './DepositFlow';

/** A wallet UTxO holding 2 ADA and 40 of a token the registry does not list (e3..e3.ONE). */
const tokenUtxo = toHex(concat(head(4, 2n), encode([fromHex('aa'.repeat(32)), 0]), head(4, 2n),
  encode(fromHex(ACCOUNT.addressHex)), head(4, 2n), encode(2_000_000), head(5, 1n), encode(fromHex('e3'.repeat(28))),
  head(5, 1n), encode(fromHex('4f4e45')), encode(40)));

const payments = vi.hoisted(() => ({ info: undefined as unknown, wallet: undefined as unknown, flow: vi.fn(),
  track: vi.fn() }));
vi.mock('../../state', () => ({
  usePayments: () => payments,
  useAccountView: () => ({ data: undefined }),
  depositQuery: () => ({ queryKey: ['deposit'], queryFn: async () => ({ found: false }) }),
}));

afterEach(cleanup);

function open(info = OPEN_INFO) {
  payments.info = info;
  payments.wallet = { key: 'w', name: 'W', api: { getUtxos: async () => [tokenUtxo] } };
  return render(<QueryClientProvider client={new QueryClient()}><DepositFlow onClose={() => {}} /></QueryClientProvider>);
}

describe('the deposit sheet (ADR-065 D13: any token)', () => {
  it('offers a token from the wallet that the registry does not list, and says it will be held', async () => {
    open();
    const option = await screen.findByTestId('deposit-unlisted-option');
    expect(option.textContent).toMatch(/^ONE · policy e3e3e3…e3e3e3 · 40 in wallet · not listed/);
    fireEvent.change(screen.getByTestId('deposit-vault'), { target: { value: (option as HTMLOptionElement).value } });
    const warning = screen.getByTestId('deposit-held-warning').textContent!;
    expect(warning).toMatch(/not listed: the deposit is held until governance lists it/);
    expect(warning).toMatch(/release it and refund it on Cardano/);
    expect(screen.getByTestId('asset-caption').textContent).toContain(`${'e3'.repeat(28)}.4f4e45`);
  });

  it('shows a listed lane with its policy id and listing, and warns when the lane would hold the deposit', () => {
    open({ ...OPEN_INFO, vaults: [{ ...NEWT, creditable: false, creditBlockedBy: ['LANE_NOT_FUNDED'] }] });
    expect(screen.getByTestId('asset-caption').textContent).toContain('listed by governance at height 12');
    expect(screen.getByTestId('deposit-held-warning').textContent).toMatch(/LANE_NOT_FUNDED/);
  });

  it('lists no unlisted tokens on a chain without an open vault, and refuses in exit mode', async () => {
    open({ ...OPEN_INFO, openVault: null, exitMode: { frozen: true, proof: NEWT.proof } });
    expect(screen.queryByTestId('deposit-unlisted-option')).toBeNull();
    expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByText(/recorded exit mode/)).toBeTruthy();
  });

  it('promises credit only for a creditable asset, and never for one the ledger would never credit (W15)', () => {
    open({ ...OPEN_INFO, vaults: [NEWT] });
    expect(screen.getByText(SUBTITLES.CREDITED)).toBeTruthy();
    expect(SUBTITLES.CREDITED).toMatch(/if the amount fits/);
    cleanup();
    open({ ...OPEN_INFO, vaults: [{ ...NEWT, creditable: false, creditBlockedBy: ['NOT_ANCHORED'] }] });
    expect(screen.getByText(SUBTITLES.HELD)).toBeTruthy();
    expect(screen.getByText(MIN_ADA_HINTS.HELD)).toBeTruthy();
    cleanup();
    open({ ...OPEN_INFO, vaults: [{ ...NEWT, creditable: false, creditBlockedBy: ['DEPOSITS_PAUSED'] }] });
    expect(screen.getByText(SUBTITLES.NEVER)).toBeTruthy();
    for (const text of [SUBTITLES.NEVER, MIN_ADA_HINTS.NEVER]) expect(text).not.toMatch(/credits it|becomes your/);
    expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
  });

  it('never shows a bare lane ticker as an amount suffix (W17)', () => {
    expect(inputTicker(NEWT)).toBe('');
    expect(inputTicker(OPEN_INFO.vaults[1])).toBe('USDM');
  });
});
