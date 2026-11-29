// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, type AccountView, type HeldIndex } from '../lib/api';
import {
  ACCOUNT, HELD_NEWT, HELD_UNLISTED, NEWT, OPEN_DOMAIN_ID, OPEN_INFO, OPEN_VAULT_ID, provenRecord
} from '../test/fixtures';
import { depositId, laneId } from '../lib/lanes';
import type { Guidance } from '../lib/recovery';
import { AssetCaption, assetOptionLabel } from './common';
import { heldCaption, HeldDeposits, RefundHint } from './HeldDeposits';
import { LedgerPanel } from './Ledger';

const payments = vi.hoisted(() => ({
  flow: vi.fn(), track: vi.fn(), api: undefined as unknown, info: undefined as unknown,
}));
vi.mock('../state', () => ({ usePayments: () => payments }));

beforeEach(() => {
  payments.info = OPEN_INFO;
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  payments.api = undefined;
  payments.info = undefined;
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
  ({ entries, count: entries.length, max: 32, full, proof, committed: OPEN_INFO.committed });

const frozenInfo = { ...OPEN_INFO, exitMode: { frozen: true, frozenHeight: 50, height: 60, proof } };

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
    const frozen = frozenInfo;
    payments.info = frozen;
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

  it('renders a record that does not verify against its proof as unavailable, never its JSON', () => {
    const forged = { ...HELD_NEWT, deposit: { ...HELD_NEWT.deposit!, registeredQuantity: '999999' } };
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index([forged]))} />);
    const card = screen.getByTestId(`held-${HELD_NEWT.depositId}`);
    expect(card.textContent).toMatch(/^Unavailable: the node's record/);
    expect(card.textContent).not.toMatch(/9999/);
  });

  it('shows the node\'s guidance, and only while it is at the chain\'s current point (W39)', () => {
    const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT]))} />);
    expect(screen.getByTestId('held-recovery').textContent).toMatch(/^Claim it \(CLAIM_DEPOSIT\) now/);
    // The chain moved on: the verdicts are stale until re-read, so nothing is offered.
    payments.info = { ...OPEN_INFO, committed: { height: 8, stateRoot: '3d'.repeat(32) } };
    view.rerender(<QueryClientProvider client={new QueryClient()}><HeldDeposits info={payments.info as typeof OPEN_INFO}
      view={account(index([HELD_NEWT]))} /></QueryClientProvider>);
    expect(screen.getByTestId('held-recovery').textContent).toMatch(/^Unavailable/);
    expect((screen.getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByTestId('held-release') as HTMLButtonElement).disabled).toBe(true);
  });

  it('discards normal-mode guidance as soon as the freeze arrives, until the node\'s exit guidance is read', () => {
    const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT]))} />);
    expect(screen.getByTestId('held-recovery').textContent).toMatch(/CLAIM_DEPOSIT/);
    payments.info = frozenInfo;
    view.rerender(<QueryClientProvider client={new QueryClient()}><HeldDeposits info={frozenInfo}
      view={account(index([HELD_NEWT]))} /></QueryClientProvider>);
    expect(screen.getByTestId('held-recovery').textContent).toMatch(/^Unavailable/);
    // The node's exit guidance for the record, read at the frozen point.
    const exit: Guidance = { mode: 'EXIT', options: [{ action: 'REFUND_UNCREDITED', when: 'NOW' }],
      refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null, note: null };
    view.rerender(<QueryClientProvider client={new QueryClient()}><HeldDeposits info={frozenInfo}
      view={account(index([{ ...HELD_NEWT, recovery: exit }]))} /></QueryClientProvider>);
    const text = screen.getByTestId('held-recovery').textContent!;
    expect(text).toMatch(/Exit mode is recorded.*RefundUncredited/);
    expect(text).not.toMatch(/RELEASE_DEPOSIT|RefundReleased|CLAIM_DEPOSIT/);
    expect((screen.getByTestId('held-release') as HTMLButtonElement).disabled).toBe(true);
  });

  it('explains the refund after a release with the node\'s guidance, re-read when the freeze arrives', async () => {
    const released = provenRecord(HELD_UNLISTED.depositId, HELD_UNLISTED.laneId, 1, 'UNCREDITED', 'RELEASED', '25', 41);
    const normal: Guidance = { mode: 'NORMAL', options: [{ action: 'REFUND_RELEASED', when: 'ONCE_ANCHORED' }],
      refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: 41, note: null };
    const exit: Guidance = { mode: 'EXIT', options: [{ action: 'REFUND_UNCREDITED', when: 'NOW' }],
      refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null, note: null };
    let guidance = normal;
    let committed = OPEN_INFO.committed;
    payments.api = { chainId: 'c', deposit: vi.fn(async () => ({ found: true, depositId: HELD_UNLISTED.depositId,
      scope: { vaultId: HELD_UNLISTED.laneId, kind: 'UNLISTED_LANE' }, deposit: released.json,
      proof: released.proof, recovery: guidance, committed })) };
    const hint = <RefundHint deposit={{ depositId: HELD_UNLISTED.depositId, laneId: HELD_UNLISTED.laneId,
      txId: 'c1'.repeat(32), outputIndex: 1 }} />;
    const view = wrap(hint);
    expect(await screen.findByText(/RefundReleased.*\(height 41\)/)).toBeTruthy();
    guidance = exit;
    committed = { height: 60, stateRoot: '3e'.repeat(32) };
    payments.info = { ...frozenInfo, committed };
    view.rerender(<QueryClientProvider client={new QueryClient()}>{hint}</QueryClientProvider>);
    expect((await screen.findByText(/RefundUncredited/)).textContent).not.toMatch(/RefundReleased|RELEASE_DEPOSIT/);
  });
});

describe('finding a deposit by its L1 output (W18, W20, W27, W28, W35, W36)', () => {
  const tx = 'c1'.repeat(32);
  async function find(deposit: (scope: string) => Promise<unknown>, unit: string) {
    payments.api = { chainId: 'c', deposit: vi.fn(deposit) };
    const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([]))} />);
    fireEvent.change(screen.getByTestId('find-tx'), { target: { value: tx } });
    fireEvent.change(screen.getByTestId('find-unit'), { target: { value: unit } });
    fireEvent.click(screen.getByTestId('find-go'));
    return { text: async () => (await screen.findAllByTestId('find-result')).at(-1)!.textContent!, view };
  }
  const usdm = OPEN_INFO.vaults[1].asset.unit;
  const usdmLane = laneId(OPEN_DOMAIN_ID, OPEN_INFO.vaults[1].asset);
  /** A record answer bound to the request, its proof the record's own bytes, with the node's guidance. */
  const answer = (scope: string, reason: string, recovery: Guidance) => {
    const id = depositId(scope, tx, 0);
    const record = provenRecord(id, scope, 0, 'UNCREDITED', reason, '25');
    return { found: true, depositId: id, scope: { vaultId: scope, kind: 'UNLISTED_LANE' }, deposit: record.json,
      proof: record.proof, recovery, committed: OPEN_INFO.committed };
  };
  const onceListed: Guidance = { mode: 'NORMAL', options: [{ action: 'CLAIM_DEPOSIT', when: 'ONCE_LISTED' },
    { action: 'RELEASE_DEPOSIT', when: 'NOW' }], refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null };

  it('moves on only after a miss that names this scope and deposit id, with no record', async () => {
    const tried: string[] = [];
    const { text } = await find(async (scope) => {
      tried.push(scope);
      if (scope === OPEN_INFO.vaults[1].vaultId) {
        return { found: false, scope: { vaultId: scope }, depositId: depositId(scope, tx, 0),
          proof: { valueHex: null } };
      }
      throw new ApiError(404, 'UNKNOWN_VAULT', 'no record', { scope: { vaultId: scope },
        depositId: depositId(scope, tx, 0) });
    }, usdm);
    expect(await text()).toMatch(/^No deposit is recorded/);
    expect(tried).toEqual([OPEN_INFO.vaults[1].vaultId, usdmLane]);
  });

  it('treats any unbound or other negative answer, or one carrying a record, as unavailable', async () => {
    for (const failure of [async () => { throw new ApiError(404, 'CHAIN_NOT_FOUND', 'no chain'); },
      async () => { throw new ApiError(404, 'UNKNOWN_VAULT', 'no record'); },
      async () => ({ found: false }),
      async (scope: string) => ({ found: false, scope: { vaultId: scope }, depositId: depositId(scope, tx, 0),
        deposit: HELD_NEWT.deposit }),
      async (scope: string) => ({ found: false, scope: { vaultId: scope }, depositId: depositId(scope, tx, 0),
        proof: { valueHex: 'bb' } }),
      async () => ({}), async () => ({ found: 'yes' })]) {
      const { text } = await find(failure, usdm);
      expect(await text()).toMatch(/^Unavailable/);
      cleanup();
    }
  });

  it('shows the decoded record and the node\'s guidance, re-read when the chain\'s point changes', async () => {
    const unlisted = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const scope = laneId(OPEN_DOMAIN_ID, unlisted);
    let guidance = onceListed;
    const { text, view } = await find(async () => answer(scope, 'PENDING_LISTING', guidance),
      unlisted.policyId + unlisted.assetName);
    await text();
    await vi.waitFor(() => expect(screen.getAllByTestId('find-result').at(-1)!.textContent)
      .toMatch(/UNCREDITED \(PENDING_LISTING\)/));
    expect((await screen.findByTestId('held-recovery')).textContent).toMatch(/once governance lists the token/);
    // Another token takes the last lane: at the next point the node says release only.
    guidance = { ...onceListed, options: [{ action: 'RELEASE_DEPOSIT', when: 'NOW' }] };
    const next = { ...OPEN_INFO, committed: { height: 8, stateRoot: '3d'.repeat(32) } };
    payments.info = next;
    (payments.api as { deposit: ReturnType<typeof vi.fn> }).deposit.mockImplementation(async () => ({
      ...answer(scope, 'PENDING_LISTING', guidance), committed: next.committed }));
    view.rerender(<QueryClientProvider client={new QueryClient()}><HeldDeposits info={next}
      view={account(index([]))} /></QueryClientProvider>);
    await vi.waitFor(() => expect(screen.getByTestId('held-recovery').textContent).toMatch(/^Release it/));
  });

  it('shows nothing of an answer whose proof, scope, id or record is not the request\'s', async () => {
    const unlisted = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const scope = laneId(OPEN_DOMAIN_ID, unlisted);
    const good = answer(scope, 'PENDING_LISTING', onceListed);
    for (const bad of [{ ...good, proof: { ...good.proof, valueHex: null } },
      { ...good, deposit: { ...good.deposit, reason: 'RELEASED' } },
      { ...good, scope: { vaultId: OPEN_VAULT_ID, kind: 'OPEN_VAULT' } },
      { ...good, depositId: 'ab'.repeat(32) }]) {
      const { text } = await find(async () => bad, unlisted.policyId + unlisted.assetName);
      expect(await text()).toMatch(/^Unavailable/);
      expect(screen.queryByText(/PENDING_LISTING|RELEASED/)).toBeNull();
      cleanup();
    }
  });

  it('reports a busy or unreachable node as unavailable, never as "no deposit"', async () => {
    const tried: string[] = [];
    const { text } = await find(async (scope) => {
      tried.push(scope);
      throw new ApiError(503, 'BUSY', 'the chain committed new blocks');
    }, usdm);
    const result = await text();
    expect(tried).toHaveLength(1);
    expect(result).toMatch(/^Unavailable/);
    expect(result).not.toMatch(/No deposit/);
  });
});

describe('captions of looked-up records (A4)', () => {
  it('says "held until listed" only for a held deposit with no lane; the rest come from the scope and registry', () => {
    expect(heldCaption(HELD_UNLISTED)).toBe('Not listed: held until governance lists this token');
    expect(heldCaption({ ...HELD_UNLISTED, recovery: { ...HELD_UNLISTED.recovery!, options: [
      { action: 'RELEASE_DEPOSIT', when: 'NOW' }] } })).toBe('Not listed, and it can never be claimed here');
    expect(heldCaption({ ...HELD_UNLISTED, recovery: { ...HELD_UNLISTED.recovery!, options: [
      { action: 'CLAIM_DEPOSIT', when: 'IF_LISTABLE' }, { action: 'RELEASE_DEPOSIT', when: 'NOW' }] } }))
      .toBe('Not listed: claimable only if governance can list this token');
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
