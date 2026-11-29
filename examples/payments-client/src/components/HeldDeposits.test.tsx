// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, type AccountView, type HeldIndex } from '../lib/api';
import { ACCOUNT, HELD_NEWT, HELD_UNLISTED, NEWT, OPEN_INFO } from '../test/fixtures';
import { recoveryText } from '../flows';
import { AssetCaption, assetOptionLabel } from './common';
import { heldCaption, HeldDeposits, RefundHint } from './HeldDeposits';
import { LedgerPanel } from './Ledger';

const payments = vi.hoisted(() => ({
  flow: vi.fn(), track: vi.fn(), api: undefined as unknown, info: undefined as unknown,
}));
vi.mock('../state', () => ({ usePayments: () => payments }));

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
});

const proof = { keyHex: 'aa', valueHex: null, height: 7, proofPath: '' };

function account(held: HeldIndex): AccountView {
  return { accountId: ACCOUNT.accountId, committed: { height: 7, stateRoot: '3c'.repeat(32) }, registered: true,
    balances: [], proof, held };
}

function wrap(node: ReactNode) {
  return render(<QueryClientProvider client={new QueryClient()}>{node}</QueryClientProvider>);
}

const index = (entries = [HELD_NEWT, HELD_UNLISTED], full = false): HeldIndex =>
  ({ entries, count: entries.length, max: 32, full, proof });

describe('held deposits', () => {
  it('shows each held deposit with its token, policy id and listing, and Claim only when the ledger would accept it', () => {
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index())} />);
    const newt = screen.getByTestId(`held-${HELD_NEWT.depositId}`);
    expect(within(newt).getByTestId('held-amount').textContent).toBe('12.5 NEWT (policy e1e1e1…e1e1e1, governed @12)');
    expect(within(newt).getByTestId('held-asset').textContent).toContain('policy e1e1e1');
    expect(within(newt).getByTestId('held-listing').textContent).toBe('open-vault lane, listed by governance at height 12');
    expect((within(newt).getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(false);

    const unlisted = screen.getByTestId(`held-${HELD_UNLISTED.depositId}`);
    expect(within(unlisted).getByTestId('held-amount').textContent).toBe('25 base units of an unlisted token');
    expect(within(unlisted).getByTestId('held-asset').textContent).toContain('policy e3e3e3');
    expect(within(unlisted).getByText('Unlisted')).toBeTruthy();
    expect((within(unlisted).getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(true);
    expect(within(unlisted).getByTestId('held-claim-blocked').textContent).toMatch(/governance must list it/);
    expect((within(unlisted).getByTestId('held-release') as HTMLButtonElement).disabled).toBe(false);
  });

  it('claims and releases with one click each through the flow, then names the refund as the next step', async () => {
    const review = vi.fn();
    payments.flow.mockReturnValue({ review });
    // The flow's pipeline is tested in flows.test.ts; here the card hands the entry to it and shows the result.
    const flows = await import('../flows');
    const claim = vi.spyOn(flows, 'claimDeposit').mockResolvedValue({ intentId: '01'.repeat(32),
      action: 'CLAIM_DEPOSIT', title: 'Claim held deposit', fields: [], notAfterMs: 0 });
    const release = vi.spyOn(flows, 'releaseDeposit').mockResolvedValue({ intentId: '02'.repeat(32),
      action: 'RELEASE_DEPOSIT', title: 'Release held deposit', fields: [], notAfterMs: 0 });
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index())} />);
    fireEvent.click(within(screen.getByTestId(`held-${HELD_NEWT.depositId}`)).getByTestId('held-claim'));
    expect(await screen.findByText(/Claim held deposit submitted/)).toBeTruthy();
    expect(claim.mock.calls[0][1]).toMatchObject(HELD_NEWT);
    fireEvent.click(within(screen.getByTestId(`held-${HELD_UNLISTED.depositId}`)).getByTestId('held-release'));
    const done = await screen.findByText(/Release held deposit submitted/);
    expect(done.textContent).toMatch(/Next: Refund on Cardano: a RefundReleased transaction/);
    expect(release.mock.calls[0][1]).toMatchObject(HELD_UNLISTED);
    expect(payments.track).toHaveBeenCalledTimes(2);
    claim.mockRestore();
    release.mockRestore();
  });

  it('says when the index is full and offers a lookup by L1 output; disables both actions in exit mode', () => {
    const frozen = { ...OPEN_INFO, exitMode: { frozen: true, height: 30, proof } };
    const blocked = { ...HELD_NEWT, claim: { possible: false, blockedBy: ['EXIT_MODE'] },
      release: { possible: false, blockedBy: ['EXIT_MODE'] } };
    wrap(<HeldDeposits info={frozen} view={account(index([blocked], true))} />);
    expect(screen.getByTestId('held-full').textContent).toMatch(/Find it by its L1 output below/);
    expect(screen.getByTestId('find-deposit')).toBeTruthy();
    expect(screen.getByTestId('exit-mode-held').textContent).toMatch(/exit mode/);
    expect((screen.getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByTestId('held-release') as HTMLButtonElement).disabled).toBe(true);
  });

  it('shows nothing on a chain without an open vault and no held deposits', () => {
    const { container } = wrap(<HeldDeposits info={{ ...OPEN_INFO, openVault: null }} view={account(index([]))} />);
    expect(container.textContent).toBe('');
  });

  it('explains the refund after a release, from the released record when the node has it', async () => {
    payments.api = { chainId: 'c', deposit: vi.fn(async () => ({ found: true, refund: { releasedAtHeight: 41,
      redeemer: 'RefundReleased', signedBy: 'k', paysTo: 'a', next: 'once an anchor at app height 41 or later is on L1, '
        + 'sign a RefundReleased spend' } })) };
    wrap(<RefundHint deposit={{ depositId: 'd2'.repeat(32), laneId: HELD_UNLISTED.laneId, txId: 'c1'.repeat(32),
      outputIndex: 0 }} />);
    expect(await screen.findByText(/Released at height 41/)).toBeTruthy();
    payments.api = undefined;
  });
});

describe('finding a deposit by its L1 output (W18)', () => {
  async function find(deposit: (scope: string) => Promise<unknown>, unit: string) {
    payments.api = { chainId: 'c', deposit: vi.fn(deposit) };
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index([]))} />);
    fireEvent.change(screen.getByTestId('find-tx'), { target: { value: 'c1'.repeat(32) } });
    fireEvent.change(screen.getByTestId('find-unit'), { target: { value: unit } });
    fireEvent.click(screen.getByTestId('find-go'));
    return (await screen.findByTestId('find-result')).textContent!;
  }
  const usdm = OPEN_INFO.vaults[1].asset.unit;

  it('tries the next scope only after a definitive miss, and finds the record under the lane', async () => {
    const tried: string[] = [];
    const text = await find(async (scope) => {
      tried.push(scope);
      if (scope === OPEN_INFO.vaults[1].vaultId) return { found: false };
      throw new ApiError(404, 'UNKNOWN_VAULT', 'no record');
    }, usdm);
    expect(tried).toHaveLength(2);
    expect(text).toMatch(/^No deposit is recorded/);
    payments.api = undefined;
  });

  it('treats only 404 UNKNOWN_VAULT or found:false as a miss; any other 404 or a malformed body is unavailable',
    async () => {
      for (const failure of [async () => { throw new ApiError(404, 'CHAIN_NOT_FOUND', 'no chain'); },
        async () => ({}), async () => ({ found: 'yes' })]) {
        const text = await find(failure, usdm);
        expect(text).toMatch(/^Unavailable/);
        cleanup();
      }
      payments.api = undefined;
    });

  it('shows nothing of an answer that is not a complete, verified record of the output (W19)', async () => {
    const record = { ...HELD_NEWT.deposit!, reason: 'RELEASED' };
    const text = await find(async () => ({ found: true, depositId: HELD_NEWT.depositId, deposit: record,
      scope: { vaultId: NEWT.vaultId, kind: 'LANE' },
      refund: { mode: 'NORMAL', redeemer: 'RefundReleased', signedBy: 'k', paysTo: 'a', next: 'sign it' } }),
    NEWT.asset.unit);
    expect(text).toMatch(/^Unavailable: the node's answer is incomplete or unverified/);
    expect(text).not.toMatch(/RELEASED|sign it|RefundReleased/);
    expect(screen.queryByTestId(`held-${HELD_NEWT.depositId}`)).toBeNull();
    payments.api = undefined;
  });

  it('reports a busy or unreachable node as unavailable, never as "no deposit"', async () => {
    const tried: string[] = [];
    const text = await find(async (scope) => {
      tried.push(scope);
      throw new ApiError(503, 'BUSY', 'the chain committed new blocks');
    }, usdm);
    expect(tried).toHaveLength(1);
    expect(text).toMatch(/^Unavailable/);
    expect(text).not.toMatch(/No deposit/);
    payments.api = undefined;
  });
});

describe('recovery by mode and vault kind (W22, W23)', () => {
  it('calls an unlisted held deposit release-only once every lane is taken', () => {
    const full = { ...OPEN_INFO, openVault: { ...OPEN_INFO.openVault!, laneCount: 64, maxLanes: 64 } };
    expect(heldCaption(HELD_UNLISTED, full)).toMatch(/can never be listed here \(LANES_FULL\): never claimable/);
    expect(heldCaption(HELD_UNLISTED, OPEN_INFO)).toBe('Not listed: held until governance lists this token');
  });

  it('in exit mode says the L1 exit-mode refund, and never advises releasing a dedicated record', () => {
    const frozen = { ...OPEN_INFO, exitMode: { frozen: true, proof } };
    const held = { status: 'UNCREDITED', reason: 'PENDING_LISTING' };
    expect(recoveryText(frozen, held, 'OPEN')).toMatch(/RefundUncredited.*frozen root.*Releases are refused/);
    expect(recoveryText(OPEN_INFO, { status: 'UNCREDITED', reason: 'UNKNOWN_BENEFICIARY' }, 'DEDICATED'))
      .toMatch(/never released/);
    expect(recoveryText(OPEN_INFO, { status: 'UNCREDITED', reason: 'RELEASED' }, 'OPEN')).toMatch(/RefundReleased/);
    expect(recoveryText(OPEN_INFO, { status: 'CREDITED', reason: 'NONE' }, 'OPEN')).toBeNull();
  });
});

describe('captions of looked-up records (A4)', () => {
  it('says "held until listed" only for a held deposit with no lane; the rest come from the scope and registry', () => {
    expect(heldCaption(HELD_UNLISTED)).toBe('Not listed: held until governance lists this token');
    expect(heldCaption(HELD_NEWT)).toBe('open-vault lane, listed by governance at height 12');
    const released = { ...HELD_UNLISTED, deposit: { ...HELD_UNLISTED.deposit!, reason: 'RELEASED' },
      scopeKind: 'UNLISTED_LANE' as const };
    expect(heldCaption(released)).toBe('Open-vault record (RELEASED)');
    const lovelace = { ...HELD_UNLISTED, asset: { policyId: '', assetName: '', unit: 'lovelace', ada: true },
      deposit: { ...HELD_UNLISTED.deposit!, reason: 'NOT_A_TOKEN' }, scopeKind: 'OPEN_VAULT' as const };
    expect(heldCaption(lovelace)).toMatch(/no single token: never credited/);
    expect(heldCaption({ ...HELD_UNLISTED, deposit: { ...HELD_UNLISTED.deposit!, reason: 'DEDICATED_ASSET' } }))
      .toBe('Open-vault record (DEDICATED_ASSET)');
  });
});

describe('lanes next to dedicated vaults', () => {
  it('never names a lane by its ticker alone: the policy id and the listing source go with it', () => {
    expect(assetOptionLabel(NEWT)).toBe('NEWT (policy e1e1e1…e1e1e1, governed @12) · lane');
    expect(assetOptionLabel(OPEN_INFO.vaults[1])).toBe('USDM · policy f0f0f0…f0f0f0');
    expect(assetOptionLabel(OPEN_INFO.vaults[0])).toBe('ADA');
    render(<AssetCaption vault={NEWT} />);
    const caption = screen.getByTestId('asset-caption').textContent!;
    expect(caption).toContain(`${'e1'.repeat(28)}.4e455754`);
    expect(caption).toContain('listed by governance at height 12');
    expect(caption).toContain('Creditable');
  });

  it('lists the registry with each entry\'s kind, listing and lane state, and the open vault\'s gate', () => {
    payments.api = undefined;
    const unfunded = { ...NEWT, funded: false, creditable: false, creditBlockedBy: ['LANE_NOT_FUNDED'] };
    wrap(<LedgerPanel info={{ ...OPEN_INFO, vaults: [...OPEN_INFO.vaults.slice(0, 2), unfunded] }} />);
    const lane = within(screen.getByTestId(`registry-${NEWT.vaultId}`)).getByTestId('registry-kind').textContent;
    expect(lane).toContain('Lane');
    expect(lane).toContain('Governed @12');
    expect(lane).toContain('Not funded');
    expect(lane).not.toContain('id mismatch');
    const usdm = within(screen.getByTestId(`registry-${OPEN_INFO.vaults[1].vaultId}`)).getByTestId('registry-kind');
    expect(usdm.textContent).toContain('Dedicated');
    expect(usdm.textContent).toContain('Genesis');
    const open = screen.getByTestId('open-vault').textContent!;
    expect(open).toContain(OPEN_INFO.openVault!.openVaultId);
    expect(open).toContain('1 of at most 64');
    expect(open).toContain('2.4 ADA');
  });

  it('flags a lane whose id the node misreports', () => {
    wrap(<LedgerPanel info={{ ...OPEN_INFO, vaults: [{ ...NEWT, vaultId: 'ab'.repeat(32) }] }} />);
    expect(screen.getByText('id mismatch')).toBeTruthy();
  });
});
