// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../../lib/api';
import { concat, encode, head } from '../../lib/cbor';
import { inputTicker } from '../../lib/display';
import { fromHex, toHex } from '../../lib/hex';
import { ACCOUNT, NEWT, OPEN_INFO } from '../../test/fixtures';
import { DepositFlow, MIN_ADA_HINTS, sheetOutcome, SUBTITLES } from './DepositFlow';

/** A wallet UTxO holding 2 ADA and 40 of a token the registry does not list (e3..e3.ONE). */
const tokenUtxo = toHex(concat(head(4, 2n), encode([fromHex('aa'.repeat(32)), 0]), head(4, 2n),
  encode(fromHex(ACCOUNT.addressHex)), head(4, 2n), encode(2_000_000), head(5, 1n), encode(fromHex('e3'.repeat(28))),
  head(5, 1n), encode(fromHex('4f4e45')), encode(40)));

const payments = vi.hoisted(() => ({ info: undefined as unknown, wallet: undefined as unknown, flow: vi.fn(),
  track: vi.fn(), api: undefined as unknown, account: { accountId: 'cd'.repeat(28) } }));
vi.mock('../../state', () => ({
  usePayments: () => payments,
  useAccountView: () => ({ data: undefined }),
  depositQuery: () => ({ queryKey: ['deposit'], queryFn: async () => ({ found: false }) }),
}));

afterEach(cleanup);

/** The sheet against a node whose deposit-instructions verdict is {@code verdict}. */
function open(verdict: () => Promise<unknown>, info = OPEN_INFO) {
  payments.info = info;
  payments.api = { chainId: 'c', assetDepositInstructions: vi.fn(verdict) };
  payments.wallet = { key: 'w', name: 'W', changeAddress: fromHex(ACCOUNT.addressHex),
    api: { getUtxos: async () => [tokenUtxo] } };
  return render(<QueryClientProvider client={new QueryClient()}><DepositFlow onClose={() => {}} /></QueryClientProvider>);
}

const credited = async () => ({ outcome: 'CREDITED_IF_FITS', held: false, warnings: [] });
const held = async () => ({ outcome: 'HELD', held: true, warnings: ['HELD_UNTIL_LISTED: held until governance '
  + 'lists the token'] });

describe('the deposit sheet (ADR-065 D13): the node\'s verdict, never a local guess (W43)', () => {
  it('offers a token from the wallet that the registry does not list, with the node\'s held warning', async () => {
    open(held);
    const option = await screen.findByTestId('deposit-unlisted-option');
    expect(option.textContent).toMatch(/^ONE · policy e3e3e3…e3e3e3 · 40 in wallet · not listed/);
    fireEvent.change(screen.getByTestId('deposit-vault'), { target: { value: (option as HTMLOptionElement).value } });
    expect((await screen.findByTestId('deposit-held-warning')).textContent).toMatch(/HELD_UNTIL_LISTED/);
    expect(await screen.findByText(SUBTITLES.HELD)).toBeTruthy();
    expect(payments.api).toBeTruthy();
    const calls = (payments.api as { assetDepositInstructions: ReturnType<typeof vi.fn> }).assetDepositInstructions
      .mock.calls;
    expect(calls.at(-1)![0]).toBe('e3'.repeat(28) + '4f4e45');
  });

  it('promises credit only on the node\'s verdict, and nothing while it is read or when it refuses (W15, W39)',
    async () => {
      open(credited, { ...OPEN_INFO, vaults: [NEWT] });
      expect(screen.getByText(SUBTITLES.UNAVAILABLE)).toBeTruthy();
      expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
      expect(await screen.findByText(SUBTITLES.CREDITED)).toBeTruthy();
      expect(SUBTITLES.CREDITED).toMatch(/if the amount fits/);
      cleanup();
      open(async () => { throw new ApiError(409, 'NEVER_CREDITED', 'the ledger would never credit this deposit'); },
        { ...OPEN_INFO, vaults: [NEWT] });
      expect(await screen.findByText(SUBTITLES.NEVER)).toBeTruthy();
      expect(screen.getByTestId('deposit-held-warning').textContent).toMatch(/NEVER_CREDITED/);
      for (const text of [SUBTITLES.NEVER, MIN_ADA_HINTS.NEVER]) expect(text).not.toMatch(/credits it|becomes your/);
      fireEvent.change(screen.getByTestId('deposit-amount'), { target: { value: '1' } });
      expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
    });

  it('lists no unlisted tokens on a chain without an open vault, and refuses in exit mode', async () => {
    open(credited, { ...OPEN_INFO, openVault: null, exitMode: { frozen: true, proof: NEWT.proof } });
    expect(screen.queryByTestId('deposit-unlisted-option')).toBeNull();
    expect((screen.getByTestId('deposit-go') as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByText(/recorded exit mode/)).toBeTruthy();
  });

  it('maps the verdict to the sheet\'s outcome', () => {
    expect(sheetOutcome(undefined, false)).toBe('UNAVAILABLE');
    expect(sheetOutcome({ instructions: { outcome: 'HELD' } as never }, true)).toBe('UNAVAILABLE');
    expect(sheetOutcome({ instructions: { outcome: 'HELD' } as never }, false)).toBe('HELD');
    expect(sheetOutcome({ instructions: { outcome: 'CREDITED_IF_FITS' } as never }, false)).toBe('CREDITED');
    expect(sheetOutcome({ refused: new ApiError(409, 'EXIT_MODE', 'x') }, false)).toBe('NEVER');
  });

  it('never shows a bare lane ticker as an amount suffix (W17)', () => {
    expect(inputTicker(NEWT)).toBe('');
    expect(inputTicker(OPEN_INFO.vaults[1])).toBe('USDM');
  });
});
