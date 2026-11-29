import { useQuery } from '@tanstack/react-query';
import { Hourglass, Inbox, PackageCheck, Search, Undo2 } from 'lucide-react';
import { useState } from 'react';
import {
  claimDeposit, definitiveMiss, heldAmount, heldFromLookup, neverListable, recoveryFor, REFUND_STEP, releaseDeposit,
  scopesOf, type Submitted
} from '../flows';
import { ApiError, type AccountView, type ActionState, type DepositLookup, type HeldDeposit, type Info } from '../lib/api';
import { assetIdText, factOf, laneState, listingBadge, listingText, policyText, short } from '../lib/display';
import { describeCode, errorMessage } from '../lib/errors';
import { assetNameText } from '../lib/lanes';
import { usePayments } from '../state';
import { Badge, Button, Card, ErrorBox, Field, inputClass, Mono } from '../ui';
import { ProofCheck, SectionTitle, useAction } from './common';

/** The ledger's refusal codes as one readable line. */
export function blockedText(state: ActionState | undefined): string | null {
  if (!state || state.possible) return null;
  return state.blockedBy.map((code) => describeCode(code) ?? code).join(' ');
}

/**
 * ADR-065 D13: the account's held deposits (tokens not yet creditable), each with Claim and Release, one signature
 * each through the review sheet. The index lists at most 32; a later one is found by its L1 output below.
 */
export function HeldDeposits({ info, view }: { info: Info; view: AccountView }) {
  const held = view.held;
  if (!held || (held.count === 0 && !info.openVault)) return null;
  return (
    <section className="space-y-3" aria-labelledby="held-title" data-testid="held-deposits">
      <SectionTitle icon={<Hourglass size={18} className="text-amber" />}
        aside={<span className="text-[11px] text-faint">{held.count} of at most {held.max} indexed</span>}>
        <span id="held-title">Held deposits</span>
      </SectionTitle>
      {info.exitMode?.frozen && (
        <ErrorBox data-testid="exit-mode-held">{describeCode('EXIT_MODE')} A held deposit is refunded on L1 from its own
          output (RefundUncredited).</ErrorBox>
      )}
      {held.count === 0 && (
        <p className="flex items-start gap-1.5 text-xs text-muted" data-testid="held-empty">
          <Inbox size={13} className="mt-0.5 shrink-0" /> No held deposits. A token sent to the open vault before it is
          listed (or before its lane is creditable) waits here until you claim or release it.
        </p>
      )}
      <div className="grid gap-3">
        {held.entries.map((entry) => <HeldCard key={entry.depositId} held={{ ...entry, committed: held.committed }}
          view={view} />)}
      </div>
      {held.full && (
        <p className="text-xs text-amber" data-testid="held-full">The index is full: a later held deposit is still
          recorded and claimable. Find it by its L1 output below.</p>
      )}
      <FindDeposit info={info} view={view} />
    </section>
  );
}

/**
 * What a held or looked-up record is, from its scope and the registry (ADR-065 D7): a listed lane's listing, a held
 * deposit of a token not listed yet, or an open-vault output that can only be released.
 */
export function heldCaption(held: HeldDeposit, info?: Info): string {
  if (held.lane) return listingText(held.lane);
  const reason = held.deposit?.reason;
  // W22: with the current registry, a token that can never be listed is release-only, not "held until listed".
  const never = info && held.asset.policyId ? neverListable(info, held.asset) : null;
  if (reason === 'PENDING_LISTING' && never) {
    return `Not listed, and it can never be listed here (${never}): never claimable`;
  }
  if (reason === 'PENDING_LISTING') return 'Not listed: held until governance lists this token';
  if (held.scopeKind === 'OPEN_VAULT' || !held.asset.policyId) {
    return 'Open vault, no single token: never credited';
  }
  if (held.scopeKind === 'DEDICATED') return 'Dedicated vault record';
  return reason ? `Open-vault record (${reason})` : 'Open-vault record';
}

export function HeldCard({ held, view }: { held: HeldDeposit; view: AccountView }) {
  const { flow, track, info } = usePayments();
  const action = useAction();
  const [done, setDone] = useState<Submitted | null>(null);
  const lane = held.lane;
  // From the current chain info: a freeze or a listing arriving while the card is open changes it at once.
  const recovery = info && held.deposit ? recoveryFor(info, held.deposit, held.laneId, held.asset) : null;
  const state = lane ? laneState(lane) : null;
  const name = assetNameText(held.asset.assetName);
  const run = (act: typeof claimDeposit) => action.run(async () => {
    const submitted = await act(flow(), held);
    track(submitted);
    setDone(submitted);
  });
  return (
    <Card className="rise space-y-3 p-4" data-testid={`held-${held.depositId}`}>
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="min-w-0">
          <div className="font-semibold" data-testid="held-amount">{heldAmount(held)}</div>
          <div className="truncate font-mono text-[10px] text-faint" title={assetIdText({ asset: held.asset })}
            data-testid="held-asset">{held.asset.policyId ? `${policyText({ asset: held.asset })} · ${name ?? held.asset.assetName}`
              : 'no single token'}</div>
          <div className="text-[11px] text-muted" data-testid="held-listing">{heldCaption(held, info)}</div>
        </div>
        <div className="flex flex-wrap justify-end gap-1">
          {lane ? <Badge tone="cyan" title={listingText(lane)}>{listingBadge(lane.listing) ?? 'Lane'}</Badge>
            : <Badge tone="amber">Unlisted</Badge>}
          {state && <Badge tone={state.tone} title={state.title} data-testid="held-lane-state">{state.label}</Badge>}
          {held.deposit && <Badge title={describeCode(held.deposit.reason)}>{held.deposit.reason}</Badge>}
        </div>
      </div>
      <div className="grid gap-1 text-[11px] text-faint">
        <span>deposit <Mono className="text-[11px]" title={held.depositId}>{short(held.depositId, 6)}</Mono>
          {held.deposit?.txId && <> · L1 output <Mono className="text-[11px]" title={held.deposit.txId}>
            {short(held.deposit.txId, 6)}#{held.deposit.outputIndex}</Mono></>}
          {' '}· lane <Mono className="text-[11px]" title={held.laneId}>{short(held.laneId, 6)}</Mono></span>
      </div>
      {done ? (
        <p className="text-xs text-accent-strong" data-testid="held-submitted">{done.title} submitted; follow it under
          Your activity.{done.action === 'RELEASE_DEPOSIT' ? ` Next: ${REFUND_STEP}` : ''}</p>
      ) : (
        <div className="flex flex-wrap items-center gap-2">
          <Button disabled={!held.claim?.possible || action.busy} busy={action.busy} data-testid="held-claim"
            title={blockedText(held.claim) ?? 'Credit it to this account'} onClick={() => void run(claimDeposit)}>
            <PackageCheck size={14} /> Claim</Button>
          <Button variant="ghost" disabled={!held.release?.possible || action.busy} data-testid="held-release"
            title={blockedText(held.release) ?? 'Give up the credit and refund it on Cardano'}
            onClick={() => void run(releaseDeposit)}><Undo2 size={14} /> Release</Button>
        </div>
      )}
      {!done && blockedText(held.claim) && (
        <p className="text-xs text-muted" data-testid="held-claim-blocked">Claim: {blockedText(held.claim)}</p>
      )}
      {recovery && <p className="text-xs text-muted" data-testid="held-recovery">{recovery}</p>}
      {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
      <ProofCheck fact={factOf(held.proof, held.committed ?? view.committed)} label="Verify record" />
    </Card>
  );
}

/** A deposit read by its L1 output: one beyond the held index, a released one, or any open-vault output. */
function FindDeposit({ info, view }: { info: Info; view: AccountView }) {
  const { api } = usePayments();
  const [txId, setTxId] = useState('');
  const [index, setIndex] = useState('0');
  const [unit, setUnit] = useState('');
  const action = useAction();
  const [found, setFound] = useState<HeldDeposit | null>(null);
  const [text, setText] = useState<string | null>(null);
  const go = () => action.run(async () => {
    setFound(null);
    setText(null);
    const tx = txId.trim().toLowerCase();
    if (!/^[0-9a-f]{64}$/.test(tx)) throw new Error('an L1 transaction id is 32 bytes of hex');
    const raw = unit.trim().toLowerCase().replace('.', '');
    if (raw && !/^[0-9a-f]{56}([0-9a-f]{2}){0,32}$/.test(raw)) {
      throw new Error('the token is its policy id and asset name in hex (policy.name), or empty for no single token');
    }
    const asset = raw ? { policyId: raw.slice(0, 56), assetName: raw.slice(56) } : null;
    const outputIndex = Number(index);
    if (!Number.isSafeInteger(outputIndex) || outputIndex < 0) throw new Error('an output index is a natural number');
    // A dedicated asset's deposit may sit under its vault or, sent to the open address, under its lane id.
    const scopes = scopesOf(info, asset);
    let lookup: DepositLookup | null = null;
    let scope = '';
    for (const candidate of scopes) {
      let answer: DepositLookup;
      const outpoint = { txId: tx, outputIndex };
      try {
        answer = await api!.deposit(candidate, tx, outputIndex);
      } catch (error) {
        // Only a definitive miss moves on to the next scope: a 404 UNKNOWN_VAULT naming this scope and this deposit
        // id. Any other 404 (such as CHAIN_NOT_FOUND), or any other failure, is not an answer.
        if (error instanceof ApiError && error.status === 404 && error.code === 'UNKNOWN_VAULT'
          && definitiveMiss(error.body as Parameters<typeof definitiveMiss>[0], candidate, outpoint)) {
          continue;
        }
        setText(`Unavailable: the node did not answer for ${short(candidate, 6)} (${errorMessage(error)}). `
          + 'Try again.');
        return;
      }
      // A found:false is a miss only when it names this scope and this deposit id.
      if (answer?.found === false && definitiveMiss(answer as Parameters<typeof definitiveMiss>[0], candidate,
        outpoint)) {
        continue;
      }
      if (answer?.found !== true || !answer.deposit) {
        setText(`Unavailable: the node's answer for ${short(candidate, 6)} is incomplete. Try again.`);
        return;
      }
      lookup = answer;
      scope = candidate;
      break;
    }
    if (!lookup?.deposit) {
      setText(`No deposit is recorded for ${short(tx, 6)}#${index} under ${scopes.map((entry) => short(entry, 6))
        .join(' or ')}.`);
      return;
    }
    const held = heldFromLookup(info, lookup, asset, { txId: tx, outputIndex }, scope);
    // W19: an answer that is not a complete, verified record of this output shows nothing of its content.
    if (!held) {
      setText('Unavailable: the node\'s answer is incomplete or unverified for this output; nothing of it is shown.');
      return;
    }
    if (lookup.deposit.beneficiary && lookup.deposit.beneficiary !== view.accountId) {
      setText(`${lookup.deposit.status} (${lookup.deposit.reason}); its beneficiary is another account.`);
      return;
    }
    // The record is kept; what it means is rendered from the current chain info on every render.
    setFound(held);
  });
  // A listing, a freeze or a full registry that arrives after the lookup changes the guidance at once.
  const recovery = found?.deposit ? recoveryFor(info, found.deposit, found.laneId, found.asset) : null;
  return (
    <details className="rounded-xl border border-line/70 bg-surface-2/60 px-3 py-2 text-sm" data-testid="find-deposit">
      <summary className="flex cursor-pointer select-none items-center gap-1.5 text-xs font-medium text-muted">
        <Search size={13} /> Find a deposit by its L1 output</summary>
      <form className="mt-3 grid gap-2 sm:grid-cols-[1fr_5rem]" onSubmit={(event) => { event.preventDefault(); void go(); }}>
        <Field label="L1 transaction id"><input className={`${inputClass} font-mono`} value={txId}
          onChange={(event) => setTxId(event.target.value)} data-testid="find-tx" /></Field>
        <Field label="Output"><input className={`${inputClass} font-mono`} inputMode="numeric" value={index}
          onChange={(event) => setIndex(event.target.value)} data-testid="find-index" /></Field>
        <Field label="Token (policy.name hex)" hint="Empty for a lovelace-only or several-token output."
          className="sm:col-span-2"><input className={`${inputClass} font-mono`} value={unit}
            onChange={(event) => setUnit(event.target.value)} data-testid="find-unit" /></Field>
        <div className="sm:col-span-2"><Button type="submit" variant="ghost" busy={action.busy}
          data-testid="find-go">Look up</Button></div>
      </form>
      {action.error && <div className="mt-2"><ErrorBox>{action.error}</ErrorBox></div>}
      {text && <p className="mt-2 text-xs text-muted" data-testid="find-result">{text}</p>}
      {found?.deposit && (
        <p className="mt-2 text-xs text-muted" data-testid="find-result">
          {`${found.deposit.status} (${found.deposit.reason}).${recovery ? ` ${recovery}` : ''}`}</p>
      )}
      {found && <div className="mt-2"><HeldCard held={found} view={view} /></div>}
    </details>
  );
}

/**
 * After an accepted RELEASE_DEPOSIT: the refund is an L1 RefundReleased transaction the depositor's refund key
 * signs once an anchor covers the release (ADR-065 D9, V22). Shows the released record and that next step.
 */
export function RefundHint({ deposit }: { deposit: NonNullable<Submitted['deposit']> }) {
  const { api, info } = usePayments();
  const record = useQuery({
    queryKey: ['deposit', api?.chainId, deposit.laneId, deposit.txId, deposit.outputIndex],
    queryFn: () => api!.deposit(deposit.laneId, deposit.txId!, deposit.outputIndex!),
    enabled: !!api && deposit.txId !== undefined && deposit.outputIndex !== undefined,
  });
  // Never the node's cached hint: the guidance comes from the record and the current chain info (a freeze replaces
  // RefundReleased with the exit-mode refund at once).
  const current = record.data?.found && record.data.deposit ? record.data.deposit
    : { status: 'UNCREDITED', reason: 'RELEASED' };
  const text = info ? recoveryFor(info, current, deposit.laneId) : REFUND_STEP;
  return (
    <div className="rounded-xl border border-amber/30 bg-amber/5 px-3 py-2 text-xs text-muted" data-testid="refund-hint">
      <div className="font-semibold text-ink">Next: refund on Cardano</div>
      <p className="mt-1">{text ?? REFUND_STEP}</p>
    </div>
  );
}
