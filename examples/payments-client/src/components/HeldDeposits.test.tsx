// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, type AccountView, type HeldIndex } from '../lib/api';
import {
  ACCOUNT, HELD_NEWT, HELD_UNLISTED, NEWT, OPEN_DOMAIN_ID, OPEN_INFO, OPEN_VAULT_ID
} from '../test/fixtures';
import { recoveryFor } from '../flows';
import { depositKeyHex } from '../lib/explorer';
import { depositId, laneId } from '../lib/lanes';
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

  it('explains the refund after a release from the record and the current mode, never a cached hint', async () => {
    const released = { ...HELD_UNLISTED.deposit!, reason: 'RELEASED', height: 41 };
    payments.api = { chainId: 'c', deposit: vi.fn(async () => ({ found: true, deposit: released,
      recovery: { cached: 'RefundReleased now' } })) };
    payments.info = OPEN_INFO;
    const hint = <RefundHint deposit={{ depositId: HELD_UNLISTED.depositId, laneId: HELD_UNLISTED.laneId,
      txId: 'c1'.repeat(32), outputIndex: 1 }} />;
    const view = wrap(hint);
    expect(await screen.findByText(/RefundReleased.*\(height 41\)/)).toBeTruthy();
    // The freeze arrives while the hint is open: the exit-mode refund replaces RefundReleased at once.
    payments.info = { ...OPEN_INFO, exitMode: { frozen: true, frozenHeight: 50, height: 60, proof } };
    view.rerender(<QueryClientProvider client={new QueryClient()}>{hint}</QueryClientProvider>);
    const text = (await screen.findByTestId('refund-hint')).textContent!;
    expect(text).toMatch(/RefundUncredited against the frozen root/);
    expect(text).not.toMatch(/RefundReleased|RELEASE_DEPOSIT/);
    payments.api = undefined;
    payments.info = undefined;
  });
});

describe('finding a deposit by its L1 output (W18, W20, W27, W28)', () => {
  const tx = 'c1'.repeat(32);
  async function find(deposit: (scope: string) => Promise<unknown>, unit: string, info = OPEN_INFO) {
    payments.api = { chainId: 'c', deposit: vi.fn(deposit) };
    payments.info = info;
    const view = wrap(<HeldDeposits info={info} view={account(index([]))} />);
    fireEvent.change(screen.getByTestId('find-tx'), { target: { value: tx } });
    fireEvent.change(screen.getByTestId('find-unit'), { target: { value: unit } });
    fireEvent.click(screen.getByTestId('find-go'));
    return { text: (await screen.findByTestId('find-result')).textContent!, view };
  }
  const usdm = OPEN_INFO.vaults[1].asset.unit;
  const usdmLane = laneId(OPEN_DOMAIN_ID, OPEN_INFO.vaults[1].asset);
  /** A record answer bound to the request, as the domain API gives it. */
  const answer = (scope: string, reason: string, height = 9) => {
    const id = depositId(scope, tx, 0);
    return { found: true, depositId: id, scope: { vaultId: scope, kind: 'LANE' },
      deposit: { ...HELD_NEWT.deposit!, vaultId: scope, reason, height },
      proof: { keyHex: depositKeyHex(id), valueHex: 'bb', height: 9, proofPath: '' } };
  };
  afterEach(() => {
    payments.api = undefined;
    payments.info = undefined;
  });

  it('moves on only after a miss that names this scope and deposit id', async () => {
    const tried: string[] = [];
    const { text } = await find(async (scope) => {
      tried.push(scope);
      if (scope === OPEN_INFO.vaults[1].vaultId) {
        return { found: false, scope: { vaultId: scope }, depositId: depositId(scope, tx, 0) };
      }
      throw new ApiError(404, 'UNKNOWN_VAULT', 'no record', { scope: { vaultId: scope },
        depositId: depositId(scope, tx, 0) });
    }, usdm);
    expect(tried).toEqual([OPEN_INFO.vaults[1].vaultId, usdmLane]);
    expect(text).toMatch(/^No deposit is recorded/);
  });

  it('treats any unbound or other negative answer as unavailable', async () => {
    for (const failure of [async () => { throw new ApiError(404, 'CHAIN_NOT_FOUND', 'no chain'); },
      async () => { throw new ApiError(404, 'UNKNOWN_VAULT', 'no record'); },
      async (scope: string) => { throw new ApiError(404, 'UNKNOWN_VAULT', 'x', { scope: { vaultId: scope },
        depositId: 'ab'.repeat(32) }); },
      async () => ({ found: false }), async () => ({ found: false, scope: { vaultId: 'ab'.repeat(32) },
        depositId: 'ab'.repeat(32) }),
      async () => ({}), async () => ({ found: 'yes' })]) {
      const { text } = await find(failure, usdm);
      expect(text).toMatch(/^Unavailable/);
      cleanup();
    }
  });

  it('shows nothing of an answer whose scope, id, record vault, outpoint or proof is not the request\'s', async () => {
    const good = answer(NEWT.vaultId, 'PENDING_LISTING');
    for (const bad of [{ ...good, scope: { vaultId: OPEN_VAULT_ID, kind: 'OPEN_VAULT' } },
      { ...good, depositId: 'ab'.repeat(32) },
      { ...good, deposit: { ...good.deposit, vaultId: undefined } },
      { ...good, deposit: { ...good.deposit, outputIndex: 1 } },
      { ...good, proof: { ...good.proof, valueHex: null } },
      { ...good, proof: { ...good.proof, keyHex: 'aa' } }]) {
      const { text } = await find(async () => bad, NEWT.asset.unit);
      expect(text).toMatch(/^Unavailable: the node's answer is incomplete or unverified/);
      expect(screen.queryByText(/PENDING_LISTING/)).toBeNull();
      cleanup();
    }
  });

  it('renders the guidance from the current registry: a listing into the last slot after the lookup', async () => {
    const unlisted = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const scope = laneId(OPEN_DOMAIN_ID, unlisted);
    const { text, view } = await find(async () => answer(scope, 'PENDING_LISTING'), unlisted.policyId
      + unlisted.assetName);
    expect(text).toMatch(/Claim it \(CLAIM_DEPOSIT\) once governance lists the token/);
    // Another token takes the last lane: this one can never be listed now, so it is release only.
    payments.info = { ...OPEN_INFO, openVault: { ...OPEN_INFO.openVault!, laneCount: 64, maxLanes: 64 } };
    view.rerender(<QueryClientProvider client={new QueryClient()}><HeldDeposits info={payments.info as typeof OPEN_INFO}
      view={account(index([]))} /></QueryClientProvider>);
    const after = screen.getAllByTestId('find-result').map((node) => node.textContent).join(' ');
    expect(after).not.toMatch(/CLAIM_DEPOSIT/);
    expect(after).toMatch(/Release it \(RELEASE_DEPOSIT\)/);
  });

  it('reports a busy or unreachable node as unavailable, never as "no deposit"', async () => {
    const tried: string[] = [];
    const { text } = await find(async (scope) => {
      tried.push(scope);
      throw new ApiError(503, 'BUSY', 'the chain committed new blocks');
    }, usdm);
    expect(tried).toHaveLength(1);
    expect(text).toMatch(/^Unavailable/);
    expect(text).not.toMatch(/No deposit/);
  });
});

describe('recovery by mode, record height and vault kind (B)', () => {
  const frozenAt = (height: number) => ({ ...OPEN_INFO, exitMode: { frozen: true, frozenHeight: height, height: 60,
    proof } });

  it('calls an unlisted held deposit release-only once every lane is taken', () => {
    const full = { ...OPEN_INFO, openVault: { ...OPEN_INFO.openVault!, laneCount: 64, maxLanes: 64 } };
    expect(heldCaption(HELD_UNLISTED, full)).toBe('Not listed, and it can never be listed here (LANES_FULL): '
      + 'never claimable');
    expect(recoveryFor(full, HELD_UNLISTED.deposit, HELD_UNLISTED.laneId, HELD_UNLISTED.asset))
      .toMatch(/^Release it \(RELEASE_DEPOSIT\)/);
    expect(heldCaption(HELD_UNLISTED, OPEN_INFO)).toBe('Not listed: held until governance lists this token');
  });

  it('in exit mode gives the frozen-root refund by the record\'s height, never a release', () => {
    const held = { status: 'UNCREDITED', reason: 'PENDING_LISTING', height: 9 };
    expect(recoveryFor(frozenAt(20), held, HELD_NEWT.laneId)).toMatch(/RefundUncredited against the frozen root, now/);
    expect(recoveryFor(frozenAt(5), held, HELD_NEWT.laneId)).toMatch(/RefundAbsent against the frozen root, now/);
    const claimed = { status: 'CREDITED', reason: 'NONE', height: 30 };
    expect(recoveryFor(frozenAt(20), claimed, HELD_NEWT.laneId)).toMatch(/if the frozen root records it uncredited.*/);
    expect(recoveryFor(frozenAt(40), claimed, HELD_NEWT.laneId)).toMatch(/BalanceExit/);
    for (const text of [recoveryFor(frozenAt(20), held, HELD_NEWT.laneId), recoveryFor(frozenAt(5),
      { status: 'UNCREDITED', reason: 'RELEASED', height: 9 }, HELD_NEWT.laneId)]) {
      expect(text).not.toMatch(/RELEASE_DEPOSIT|RefundReleased/);
    }
    // Without the record's height, both conditions are stated, neither picked.
    expect(recoveryFor(frozenAt(20), { status: 'UNCREDITED', reason: 'RELEASED' }, HELD_NEWT.laneId))
      .toMatch(/RefundUncredited if the frozen root records it uncredited, or with RefundAbsent if/);
    expect(recoveryFor(frozenAt(20), { status: 'UNCREDITED', reason: 'DATUM_MALFORMED', height: 9 }, NEWT.vaultId))
      .toMatch(/only if its refund address and refund key are valid/);
  });

  it('never advises releasing a dedicated record, and a released record waits for an anchor', () => {
    const usdm = OPEN_INFO.vaults[1].vaultId;
    expect(recoveryFor(OPEN_INFO, { status: 'UNCREDITED', reason: 'BALANCE_OVERFLOW', height: 9 }, usdm))
      .toMatch(/^Only a governed sweep/);
    expect(recoveryFor(OPEN_INFO, { status: 'UNCREDITED', reason: 'RELEASED', height: 12 }, HELD_NEWT.laneId))
      .toMatch(/RefundReleased.*once an anchor at or after the release height is on L1 \(height 12\)/);
    expect(recoveryFor(OPEN_INFO, { status: 'CREDITED', reason: 'NONE', height: 9 }, HELD_NEWT.laneId)).toBeNull();
  });

  it('changes a held card\'s guidance at once when the freeze arrives while it is open', () => {
    payments.info = OPEN_INFO;
    const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT]))} />);
    expect(screen.getByTestId('held-recovery').textContent).toMatch(/CLAIM_DEPOSIT/);
    payments.info = frozenAt(20);
    view.rerender(<QueryClientProvider client={new QueryClient()}><HeldDeposits info={frozenAt(20)}
      view={account(index([HELD_NEWT]))} /></QueryClientProvider>);
    const text = screen.getByTestId('held-recovery').textContent!;
    expect(text).toMatch(/Exit mode is recorded.*RefundUncredited/);
    expect(text).not.toMatch(/RELEASE_DEPOSIT|RefundReleased|CLAIM_DEPOSIT/);
    payments.info = undefined;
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
