// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, type AccountView, type HeldDeposit, type HeldIndex, type Info } from '../lib/api';
import { depositKeyHex } from '../lib/explorer';
import {
  ACCOUNT, HELD_NEWT, HELD_UNLISTED, NEWT, OPEN_DOMAIN_ID, OPEN_INFO, OPEN_VAULT_ID, proofEndpoint, provenRecord
} from '../test/fixtures';
import { depositId, laneId } from '../lib/lanes';
import type { Fact } from '../lib/proof';
import type { Guidance } from '../lib/recovery';
import { AssetCaption, assetOptionLabel } from './common';
import { heldCaption, HeldDeposits, RefundHint } from './HeldDeposits';
import { LedgerPanel } from './Ledger';

const payments = vi.hoisted(() => ({
  flow: vi.fn(), track: vi.fn(), api: undefined as unknown, info: undefined as unknown,
}));
vi.mock('../state', () => ({ usePayments: () => payments }));

/** A node whose proof endpoint proves every fact as stated; tests replace {@code deposit}. */
function node(deposit: (...args: never[]) => Promise<unknown> = async () => ({})) {
  return { chainId: 'c', proof: vi.fn(proofEndpoint()), deposit: vi.fn(deposit) };
}

beforeEach(() => {
  payments.info = OPEN_INFO;
  payments.api = node();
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

/** Renders under one query client; {@code update} re-renders under the same one (its cache kept, as in the app). */
function wrap(node: ReactNode) {
  const client = new QueryClient();
  const view = render(<QueryClientProvider client={client}>{node}</QueryClientProvider>);
  return { ...view, update: (next: ReactNode) => view.rerender(<QueryClientProvider client={client}>{next}
  </QueryClientProvider>) };
}

const index = (entries = [HELD_NEWT, HELD_UNLISTED], full = false, committed = OPEN_INFO.committed): HeldIndex =>
  ({ entries, count: entries.length, max: 32, full, proof, committed });

/** A held entry as read at another committed point: its proof at that height. */
const at = (held: HeldDeposit, height: number): HeldDeposit => ({ ...held, proof: { ...held.proof, height } });

const frozenInfo = { ...OPEN_INFO, exitMode: { frozen: true, frozenHeight: 50, height: 60, proof } };

/** A held card once its record has verified. */
async function card(id: string) {
  await waitFor(() => expect(within(screen.getByTestId(`held-${id}`)).queryByTestId('held-amount')).toBeTruthy());
  return screen.getByTestId(`held-${id}`);
}

describe('held deposits', () => {
  it('shows each held deposit with its token, policy id and listing, and Claim only when the ledger would accept it',
    async () => {
      wrap(<HeldDeposits info={OPEN_INFO} view={account(index())} />);
      const newt = await card(HELD_NEWT.depositId);
      expect(within(newt).getByTestId('held-amount').textContent)
        .toBe('12.5 NEWT (policy e1e1e1…e1e1e1, governed @12)');
      expect(within(newt).getByTestId('held-asset').textContent).toContain('policy e1e1e1');
      expect(within(newt).getByTestId('held-listing').textContent)
        .toBe('open-vault lane, listed by governance at height 12');
      expect((within(newt).getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(false);

      const unlisted = await card(HELD_UNLISTED.depositId);
      expect(within(unlisted).getByTestId('held-amount').textContent).toBe('25 base units of an unlisted token');
      expect(within(unlisted).getByTestId('held-asset').textContent).toContain('policy e3e3e3');
      expect(within(unlisted).getByText('Unlisted')).toBeTruthy();
      expect((within(unlisted).getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(true);
      expect(within(unlisted).getByTestId('held-claim-blocked').textContent).toMatch(/not listed as a lane/);
      expect((within(unlisted).getByTestId('held-release') as HTMLButtonElement).disabled).toBe(false);
    });

  it('verifies each record\'s inclusion proof at the index\'s committed point before showing it (W46)', async () => {
    const api = node();
    payments.api = api;
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT]))} />);
    // Nothing of the record is shown before its proof verifies.
    expect(screen.getByTestId(`held-${HELD_NEWT.depositId}`).textContent).toMatch(/^Verifying/);
    await card(HELD_NEWT.depositId);
    const fact: Fact = { keyHex: HELD_NEWT.proof.keyHex, valueHex: HELD_NEWT.proof.valueHex, height: 7,
      stateRoot: OPEN_INFO.committed.stateRoot };
    expect(api.proof).toHaveBeenCalledWith(fact);
    cleanup();
    payments.api = { ...node(), proof: vi.fn(proofEndpoint(true)) };
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT]))} />);
    await waitFor(() => expect(screen.getByTestId(`held-${HELD_NEWT.depositId}`).textContent)
      .toMatch(/^Unavailable: the node's record/));
    expect(screen.queryByTestId('held-amount')).toBeNull();
  });

  it('claims and releases with one click each through the flow, and says only what was submitted (W52)', async () => {
    const review = vi.fn();
    payments.flow.mockReturnValue({ review });
    // The flow's pipeline is tested in flows.test.ts; here the card hands the entry to it and shows the result.
    const flows = await import('../flows');
    const claim = vi.spyOn(flows, 'claimDeposit').mockResolvedValue({ intentId: '01'.repeat(32),
      action: 'CLAIM_DEPOSIT', title: 'Claim held deposit', fields: [], notAfterMs: 0 });
    const release = vi.spyOn(flows, 'releaseDeposit').mockResolvedValue({ intentId: '02'.repeat(32),
      action: 'RELEASE_DEPOSIT', title: 'Release held deposit', fields: [], notAfterMs: 0 });
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index())} />);
    fireEvent.click(within(await card(HELD_NEWT.depositId)).getByTestId('held-claim'));
    expect(await screen.findByText(/Claim held deposit submitted/)).toBeTruthy();
    expect(claim.mock.calls[0][1]).toMatchObject(HELD_NEWT);
    fireEvent.click(within(await card(HELD_UNLISTED.depositId)).getByTestId('held-release'));
    const done = await screen.findByText(/Release held deposit submitted/);
    expect(done.textContent).not.toMatch(/Refund/);
    expect(release.mock.calls[0][1]).toMatchObject(HELD_UNLISTED);
    expect(payments.track).toHaveBeenCalledTimes(2);
    claim.mockRestore();
    release.mockRestore();
  });

  it('says when the index is full and offers a lookup by L1 output; disables both actions in exit mode', async () => {
    const frozen = frozenInfo;
    payments.info = frozen;
    const blocked = { ...HELD_NEWT, claim: { possible: false, blockedBy: ['EXIT_MODE'] },
      release: { possible: false, blockedBy: ['EXIT_MODE'] } };
    wrap(<HeldDeposits info={frozen} view={account(index([blocked], true))} />);
    expect(screen.getByTestId('held-full').textContent).toMatch(/Find it by its L1 output below/);
    expect(screen.getByTestId('find-deposit')).toBeTruthy();
    expect(screen.getByTestId('exit-mode-held').textContent).toMatch(/exit mode/);
    await card(HELD_NEWT.depositId);
    expect((screen.getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByTestId('held-release') as HTMLButtonElement).disabled).toBe(true);
  });

  it('shows nothing on a chain without an open vault and no held deposits', () => {
    const { container } = wrap(<HeldDeposits info={{ ...OPEN_INFO, openVault: null }} view={account(index([]))} />);
    expect(container.textContent).toBe('');
  });

  it('renders a record that does not verify against its proof as unavailable, never its JSON', async () => {
    const forged = { ...HELD_NEWT, deposit: { ...HELD_NEWT.deposit!, registeredQuantity: '999999' } };
    wrap(<HeldDeposits info={OPEN_INFO} view={account(index([forged]))} />);
    await waitFor(() => expect(screen.getByTestId(`held-${HELD_NEWT.depositId}`).textContent)
      .toMatch(/^Unavailable: the node's record/));
    expect(screen.getByTestId(`held-${HELD_NEWT.depositId}`).textContent).not.toMatch(/9999/);
  });

  it('renders an entry whose lane object is not the chain info\'s lane as unavailable (W49)', async () => {
    for (const lane of [{ ...HELD_NEWT.lane!, ticker: 'USDM' }, { ...HELD_NEWT.lane!, decimals: 6 }]) {
      wrap(<HeldDeposits info={OPEN_INFO} view={account(index([{ ...HELD_NEWT, lane }]))} />);
      await waitFor(() => expect(screen.getByTestId(`held-${HELD_NEWT.depositId}`).textContent)
        .toMatch(/^Unavailable/));
      expect(screen.queryByText(/USDM/)).toBeNull();
      cleanup();
    }
    // The ticker, decimals and listing badge come from the chain info as it is now.
    const relisted = { ...OPEN_INFO, vaults: OPEN_INFO.vaults.map((vault) => vault.vaultId === NEWT.vaultId
      ? { ...vault, listing: { source: 'GOVERNED' as const, height: 13 } } : vault) };
    payments.info = relisted;
    wrap(<HeldDeposits info={relisted} view={account(index([{ ...HELD_NEWT, lane: null, listed: false }]))} />);
    const newt = await card(HELD_NEWT.depositId);
    expect(within(newt).getByTestId('held-listing').textContent).toMatch(/height 13/);
  });

  it('shows the node\'s guidance, and only while it is at the chain\'s current point (W39, W51)', async () => {
    const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT, HELD_UNLISTED]))} />);
    await card(HELD_UNLISTED.depositId);
    const newt = await card(HELD_NEWT.depositId);
    expect(within(newt).getByTestId('held-recovery').textContent).toMatch(/^Claim it \(CLAIM_DEPOSIT\) now/);
    // The chain moved on: the verdicts are stale until re-read, so nothing is offered and no caption advises.
    payments.info = { ...OPEN_INFO, committed: { height: 8, stateRoot: '3d'.repeat(32) } };
    view.update(<HeldDeposits info={payments.info as Info} view={account(index([HELD_NEWT, HELD_UNLISTED]))} />);
    expect(within(newt).getByTestId('held-recovery').textContent).toMatch(/^Unavailable/);
    expect((within(newt).getByTestId('held-claim') as HTMLButtonElement).disabled).toBe(true);
    expect((within(newt).getByTestId('held-release') as HTMLButtonElement).disabled).toBe(true);
    const unlisted = screen.getByTestId(`held-${HELD_UNLISTED.depositId}`);
    expect(within(unlisted).getByTestId('held-listing').textContent).toBe('Not listed');
  });

  it('keeps the last verified record while a new point is verified, marking only its guidance (A22)', async () => {
    const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT]))} />);
    const newt = await card(HELD_NEWT.depositId);
    // The account's re-read at the next point: its proof is verified again, slowly.
    let release: () => void = () => {};
    const api = payments.api as ReturnType<typeof node>;
    api.proof.mockImplementation((fact: Fact) => new Promise((resolve) => {
      release = () => resolve(proofEndpoint()(fact));
    }));
    const next = { ...OPEN_INFO, committed: { height: 8, stateRoot: '3d'.repeat(32) } };
    payments.info = next;
    view.update(<HeldDeposits info={next} view={account(index([at({ ...HELD_NEWT,
      committed: next.committed }, 8)], false, next.committed))} />);
    expect(within(newt).getByTestId('held-amount').textContent).toMatch(/12.5 NEWT/);
    expect(within(newt).getByTestId('held-recovery').textContent).toMatch(/^Unavailable: re-reading/);
    release();
    await waitFor(() => expect(within(screen.getByTestId(`held-${HELD_NEWT.depositId}`))
      .getByTestId('held-recovery').textContent).toMatch(/^Claim it/));
  });

  it('discards normal-mode guidance as soon as the freeze arrives, until the node\'s exit guidance is read',
    async () => {
      const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([HELD_NEWT]))} />);
      expect(within(await card(HELD_NEWT.depositId)).getByTestId('held-recovery').textContent)
        .toMatch(/CLAIM_DEPOSIT/);
      payments.info = frozenInfo;
      view.update(<HeldDeposits info={frozenInfo} view={account(index([HELD_NEWT]))} />);
      expect(screen.getByTestId('held-recovery').textContent).toMatch(/^Unavailable/);
      // The node's exit guidance for the record, read at the frozen point.
      const exit: Guidance = { mode: 'EXIT', options: [{ action: 'REFUND_UNCREDITED', when: 'NOW' }],
        refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null, note: null };
      view.update(<HeldDeposits info={frozenInfo} view={account(index([{ ...HELD_NEWT, recovery: exit }]))} />);
      await waitFor(() => expect(screen.getByTestId('held-recovery').textContent)
        .toMatch(/Exit mode is recorded.*RefundUncredited/));
      expect(screen.getByTestId('held-recovery').textContent)
        .not.toMatch(/RELEASE_DEPOSIT|RefundReleased|CLAIM_DEPOSIT/);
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
    const api = node(async () => ({ found: true, depositId: HELD_UNLISTED.depositId,
      scope: { vaultId: HELD_UNLISTED.laneId, kind: 'UNLISTED_LANE' }, deposit: released.json,
      proof: { ...released.proof, height: committed.height }, recovery: guidance, committed }));
    payments.api = api;
    // A new element each render, as the app's parent re-renders it.
    const hint = () => <RefundHint deposit={{ depositId: HELD_UNLISTED.depositId, laneId: HELD_UNLISTED.laneId,
      txId: 'c1'.repeat(32), outputIndex: 1, asset: { policyId: 'e3'.repeat(28), assetName: '4f4e45' } }} />;
    const view = wrap(hint());
    expect(await screen.findByText(/RefundReleased.*\(height 41\)/)).toBeTruthy();
    // W50: the token is forwarded with the read.
    expect(api.deposit.mock.calls[0]).toEqual([HELD_UNLISTED.laneId, 'c1'.repeat(32), 1, 'e3'.repeat(28) + '4f4e45']);
    guidance = exit;
    committed = { height: 60, stateRoot: '3e'.repeat(32) };
    payments.info = { ...frozenInfo, committed };
    view.update(hint());
    expect((await screen.findByText(/RefundUncredited/)).textContent).not.toMatch(/RefundReleased|RELEASE_DEPOSIT/);
  });
});

describe('finding a deposit by its L1 output (W18, W20, W27, W28, W35, W36, W48)', () => {
  const tx = 'c1'.repeat(32);
  async function find(deposit: (scope: string) => Promise<unknown>, unit: string) {
    payments.api = node(deposit as never);
    const view = wrap(<HeldDeposits info={OPEN_INFO} view={account(index([]))} />);
    fireEvent.change(screen.getByTestId('find-tx'), { target: { value: tx } });
    fireEvent.change(screen.getByTestId('find-unit'), { target: { value: unit } });
    fireEvent.click(screen.getByTestId('find-go'));
    const text = async () => {
      await waitFor(() => expect(screen.getAllByTestId('find-result').at(-1)!.textContent).not.toMatch(/^Reading/));
      return screen.getAllByTestId('find-result').at(-1)!.textContent!;
    };
    return { text, view };
  }
  const usdm = OPEN_INFO.vaults[1].asset.unit;
  const usdmLane = laneId(OPEN_DOMAIN_ID, OPEN_INFO.vaults[1].asset);
  /** A record answer bound to the request, its proof the record's own bytes, with the node's guidance. */
  const answer = (scope: string, reason: string, recovery: Guidance, committed = OPEN_INFO.committed) => {
    const id = depositId(scope, tx, 0);
    const record = provenRecord(id, scope, 0, 'UNCREDITED', reason, '25');
    return { found: true, depositId: id, scope: { vaultId: scope, kind: 'UNLISTED_LANE' }, deposit: record.json,
      proof: { ...record.proof, height: committed.height }, recovery, committed };
  };
  /** A proved miss under {@code scope}. */
  const miss = (scope: string, committed = OPEN_INFO.committed) => ({ found: false, scope: { vaultId: scope },
    depositId: depositId(scope, tx, 0), committed,
    proof: { keyHex: depositKeyHex(depositId(scope, tx, 0)), valueHex: null, height: committed.height,
      proofPath: '' } });
  const onceListed: Guidance = { mode: 'NORMAL', options: [{ action: 'CLAIM_DEPOSIT', when: 'ONCE_LISTED' },
    { action: 'RELEASE_DEPOSIT', when: 'NOW' }], refundNeeds: 'PAYABLE_REFUND_ADDRESS', anchorHeight: null };

  it('moves on only after a miss that names this scope and deposit id, with no record', async () => {
    const tried: string[] = [];
    const { text } = await find(async (scope) => {
      tried.push(scope);
      if (scope === OPEN_INFO.vaults[1].vaultId) return miss(scope);
      const { scope: named, depositId: id, committed, proof: exclusion } = miss(scope);
      throw new ApiError(404, 'UNKNOWN_VAULT', 'no record', { scope: named, depositId: id, committed,
        proof: exclusion });
    }, usdm);
    expect(await text()).toMatch(/^No deposit is recorded/);
    expect(tried).toEqual([OPEN_INFO.vaults[1].vaultId, usdmLane]);
  });

  it('shows a miss only with a verified exclusion proof at or after the chain\'s point (W55, W56, A30)', async () => {
    const older = { height: 6, stateRoot: '3d'.repeat(32) };
    for (const failure of [
      async (scope: string) => ({ ...miss(scope), proof: undefined }),
      async (scope: string) => miss(scope, older),
      async (scope: string) => {
        throw new ApiError(404, 'UNKNOWN_VAULT', 'no record', { scope: { vaultId: scope },
          depositId: depositId(scope, tx, 0), committed: OPEN_INFO.committed });
      }]) {
      const { text } = await find(failure, usdm);
      expect(await text()).toMatch(/^Unavailable/);
      cleanup();
    }
  });

  it('treats any unbound or other negative answer, or one carrying a record, as unavailable', async () => {
    for (const failure of [async () => { throw new ApiError(404, 'CHAIN_NOT_FOUND', 'no chain'); },
      async () => { throw new ApiError(404, 'UNKNOWN_VAULT', 'no record'); },
      async () => ({ found: false }),
      async (scope: string) => ({ ...miss(scope), deposit: HELD_NEWT.deposit }),
      async (scope: string) => ({ ...miss(scope), proof: { ...miss(scope).proof, valueHex: 'bb' } }),
      async (scope: string) => ({ ...miss(scope), proof: { ...miss(scope).proof, keyHex: 'aa'.repeat(32) } }),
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
    expect(await text()).toMatch(/UNCREDITED \(PENDING_LISTING\)/);
    expect((await screen.findByTestId('held-recovery')).textContent).toMatch(/once governance lists the token/);
    // W50: the token entered goes with every read.
    const api = payments.api as ReturnType<typeof node>;
    expect(api.deposit.mock.calls[0]).toEqual([scope, tx, 0, unlisted.policyId + unlisted.assetName]);
    // Another token takes the last lane: at the next point the node says release only.
    guidance = { ...onceListed, options: [{ action: 'RELEASE_DEPOSIT', when: 'NOW' }] };
    const next = { ...OPEN_INFO, committed: { height: 8, stateRoot: '3d'.repeat(32) } };
    payments.info = next;
    api.deposit.mockImplementation(async () => answer(scope, 'PENDING_LISTING', guidance, next.committed));
    view.update(<HeldDeposits info={next} view={account(index([]))} />);
    await waitFor(() => expect(screen.getByTestId('held-recovery').textContent).toMatch(/^Release it/));
    expect(api.deposit.mock.calls.at(-1)).toEqual([scope, tx, 0, unlisted.policyId + unlisted.assetName]);
  });

  it('re-runs a lookup that missed when the chain\'s point changes (W48)', async () => {
    const unlisted = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const scope = laneId(OPEN_DOMAIN_ID, unlisted);
    const { text, view } = await find(async () => miss(scope), unlisted.policyId + unlisted.assetName);
    expect(await text()).toMatch(/^No deposit is recorded/);
    const next = { ...OPEN_INFO, committed: { height: 8, stateRoot: '3d'.repeat(32) } };
    payments.info = next;
    (payments.api as ReturnType<typeof node>).deposit.mockImplementation(async () =>
      answer(scope, 'PENDING_LISTING', onceListed, next.committed));
    view.update(<HeldDeposits info={next} view={account(index([]))} />);
    await waitFor(() => expect(screen.getAllByTestId('find-result').at(-1)!.textContent)
      .toMatch(/UNCREDITED \(PENDING_LISTING\)/));
  });

  it('never turns a failed re-read of a found record into "no deposit" (A22)', async () => {
    const unlisted = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const scope = laneId(OPEN_DOMAIN_ID, unlisted);
    const { text, view } = await find(async () => answer(scope, 'PENDING_LISTING', onceListed),
      unlisted.policyId + unlisted.assetName);
    expect(await text()).toMatch(/UNCREDITED/);
    const next = { ...OPEN_INFO, committed: { height: 8, stateRoot: '3d'.repeat(32) } };
    payments.info = next;
    (payments.api as ReturnType<typeof node>).deposit.mockImplementation(async () => {
      throw new ApiError(503, 'BUSY', 'busy');
    });
    view.update(<HeldDeposits info={next} view={account(index([]))} />);
    await waitFor(() => expect(screen.getAllByTestId('find-result').at(-1)!.textContent).toMatch(/^Unavailable/));
    expect(screen.getAllByTestId('find-result').at(-1)!.textContent).not.toMatch(/No deposit/);
    expect(screen.getByTestId('find-retry')).toBeTruthy();
  });

  it('shows nothing of an answer whose proof, scope, id or record is not the request\'s', async () => {
    const unlisted = { policyId: 'e3'.repeat(28), assetName: '4f4e45' };
    const scope = laneId(OPEN_DOMAIN_ID, unlisted);
    const good = answer(scope, 'PENDING_LISTING', onceListed);
    for (const bad of [{ ...good, proof: { ...good.proof, valueHex: null } },
      { ...good, deposit: { ...good.deposit, reason: 'RELEASED' } },
      { ...good, scope: { vaultId: OPEN_VAULT_ID, kind: 'OPEN_VAULT' } },
      { ...good, depositId: 'ab'.repeat(32) },
      { ...good, committed: { height: 8, stateRoot: '3d'.repeat(32) } }]) {
      const { text } = await find(async () => bad, unlisted.policyId + unlisted.assetName);
      expect(await text()).toMatch(/^Unavailable/);
      expect(screen.queryByText(/PENDING_LISTING|RELEASED/)).toBeNull();
      cleanup();
    }
  });

  it('reports a busy or unreachable node as unavailable, never as "no deposit", with Retry (A23)', async () => {
    const tried: string[] = [];
    const { text } = await find(async (scope) => {
      tried.push(scope);
      throw new ApiError(503, 'BUSY', 'the chain committed new blocks');
    }, usdm);
    const result = await text();
    expect(tried).toHaveLength(1);
    expect(result).toMatch(/^Unavailable/);
    expect(result).not.toMatch(/No deposit/);
    fireEvent.click(screen.getByTestId('find-retry'));
    await waitFor(() => expect(tried).toHaveLength(2));
  });
});

describe('captions of looked-up records (A4)', () => {
  it('says "held until listed" only for a held deposit with no lane; the rest come from the scope and registry', () => {
    expect(heldCaption(HELD_UNLISTED)).toBe('Not listed: held until governance lists this token');
    // W51: guidance-bearing captions only at the chain's current point.
    expect(heldCaption(HELD_UNLISTED, false)).toBe('Not listed');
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
