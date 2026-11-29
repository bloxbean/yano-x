import { useQuery } from '@tanstack/react-query';
import { Hourglass, Inbox, PackageCheck, Search, Undo2 } from 'lucide-react';
import { useState } from 'react';
import {
  claimDeposit, definitiveMiss, heldAmount, heldFromLookup, REFUND_STEP, releaseDeposit, scopesOf, verifiedHeld,
  verifiedRecord, type Submitted
} from '../flows';
import {
  ApiError, type AccountView, type ActionState, type Committed, type DepositLookup, type HeldDeposit, type Info
} from '../lib/api';
import { assetIdText, factOf, laneState, listingBadge, listingText, policyText, short } from '../lib/display';
import { describeCode, errorMessage } from '../lib/errors';
import { assetNameText, depositId, type AssetRef } from '../lib/lanes';
import { recoveryText, type Guidance } from '../lib/recovery';
import { usePayments } from '../state';
import { Badge, Button, Card, ErrorBox, Field, inputClass, Mono } from '../ui';
import { ProofCheck, SectionTitle, useAction } from './common';

/** The ledger's refusal codes as one readable line. */
export function blockedText(state: ActionState | undefined): string | null {
  if (!state || state.possible) return null;
  return state.blockedBy.map((code) => describeCode(code) ?? code).join(' ');
}

/** The chain's current committed point and freeze, which every rendered verdict and guidance must be at. */
export function infoPoint(info: Info | undefined): string {
  return info ? `${info.committed.height}:${info.committed.stateRoot}:${info.exitMode?.frozen ? 'frozen' : 'live'}`
    : 'none';
}

/**
 * Whether verdicts and guidance read at {@code committed} are behind the chain info now: an older height, another
 * root at the same height, or a freeze the guidance does not reflect. Such a card re-reads before it acts.
 */
export function stale(committed: Committed | undefined, guidance: Guidance | undefined, info: Info | undefined): boolean {
  if (!committed || !info) return true;
  if (committed.height < info.committed.height) return true;
  if (committed.height === info.committed.height && committed.stateRoot !== info.committed.stateRoot) return true;
  return !!info.exitMode?.frozen && guidance?.mode !== 'EXIT';
}

/**
 * ADR-065 D13: the account's held deposits (tokens not yet creditable), each with Claim and Release, one signature
 * each through the review sheet. Each record is decoded from its proof and checked before it is shown; what it means
 * is the node's guidance. The index lists at most 32; a later one is found by its L1 output below.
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
        <ErrorBox data-testid="exit-mode-held">{describeCode('EXIT_MODE')} Each deposit below says how it is refunded
          on L1.</ErrorBox>
      )}
      {held.count === 0 && (
        <p className="flex items-start gap-1.5 text-xs text-muted" data-testid="held-empty">
          <Inbox size={13} className="mt-0.5 shrink-0" /> No held deposits. A token sent to the open vault before it is
          listed (or before its lane is creditable) waits here until you claim or release it.
        </p>
      )}
      <div className="grid gap-3">
        {held.entries.map((entry) => {
          const verified = verifiedHeld({ ...entry, committed: held.committed });
          return verified ? <HeldCard key={entry.depositId} held={verified} view={view} /> : (
            <Card key={entry.depositId} className="p-4 text-xs text-muted" data-testid={`held-${entry.depositId}`}>
              Unavailable: the node's record for deposit {short(entry.depositId, 6)} does not verify.</Card>
          );
        })}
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
 * What a held or looked-up record is: a listed lane's listing, or, for a token not listed, what the node's guidance
 * says about listing it; otherwise its scope.
 */
export function heldCaption(held: HeldDeposit): string {
  if (held.lane) return listingText(held.lane);
  const reason = held.deposit?.reason;
  if (reason === 'PENDING_LISTING') {
    const claim = held.recovery?.options.find((option) => option.action === 'CLAIM_DEPOSIT');
    if (!held.recovery) return 'Not listed';
    if (!claim) return 'Not listed, and it can never be claimed here';
    return claim.when === 'IF_LISTABLE' ? 'Not listed: claimable only if governance can list this token'
      : 'Not listed: held until governance lists this token';
  }
  if (held.scopeKind === 'OPEN_VAULT' || !held.asset.policyId) return 'Open vault, no single token: never credited';
  if (held.scopeKind === 'DEDICATED') return 'Dedicated vault record';
  return reason ? `Open-vault record (${reason})` : 'Open-vault record';
}

/** The node's guidance for a record, or "Unavailable" while it is behind the chain's current point. */
function GuidanceLine({ held, info, testId }: { held: HeldDeposit; info: Info | undefined; testId: string }) {
  const text = stale(held.committed, held.recovery, info) || !held.recovery
    ? 'Unavailable: re-reading this deposit at the chain\'s current height.'
    : recoveryText(held.recovery);
  return text ? <p className="text-xs text-muted" data-testid={testId}>{text}</p> : null;
}

export function HeldCard({ held, view }: { held: HeldDeposit; view: AccountView }) {
  const { flow, track, info } = usePayments();
  const action = useAction();
  const [done, setDone] = useState<Submitted | null>(null);
  const lane = held.lane;
  const state = lane ? laneState(lane) : null;
  const name = assetNameText(held.asset.assetName);
  // Verdicts read before the chain's current point, or before a freeze, are not acted on.
  const behind = stale(held.committed, held.recovery, info) || !!info?.exitMode?.frozen;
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
          <div className="text-[11px] text-muted" data-testid="held-listing">{heldCaption(held)}</div>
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
          <Button disabled={!held.claim?.possible || action.busy || behind} busy={action.busy} data-testid="held-claim"
            title={behind ? 'Re-reading at the current height' : blockedText(held.claim) ?? 'Credit it to this account'}
            onClick={() => void run(claimDeposit)}><PackageCheck size={14} /> Claim</Button>
          <Button variant="ghost" disabled={!held.release?.possible || action.busy || behind} data-testid="held-release"
            title={behind ? 'Re-reading at the current height'
              : blockedText(held.release) ?? 'Give up the credit and refund it on Cardano'}
            onClick={() => void run(releaseDeposit)}><Undo2 size={14} /> Release</Button>
        </div>
      )}
      {!done && !behind && blockedText(held.claim) && (
        <p className="text-xs text-muted" data-testid="held-claim-blocked">Claim: {blockedText(held.claim)}</p>
      )}
      <GuidanceLine held={held} info={info} testId="held-recovery" />
      {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
      <ProofCheck fact={factOf(held.proof, held.committed ?? view.committed)} label="Verify record" />
    </Card>
  );
}

interface LookupRequest {
  scope: string;
  txId: string;
  outputIndex: number;
  asset: AssetRef | null;
}

/** A deposit read by its L1 output: one beyond the held index, a released one, or any open-vault output. */
function FindDeposit({ info, view }: { info: Info; view: AccountView }) {
  const { api } = usePayments();
  const [txId, setTxId] = useState('');
  const [index, setIndex] = useState('0');
  const [unit, setUnit] = useState('');
  const action = useAction();
  const [request, setRequest] = useState<LookupRequest | null>(null);
  const [text, setText] = useState<string | null>(null);
  // The record found is re-read, verified, whenever the chain's committed point or freeze changes.
  const found = useQuery({
    queryKey: ['lookup', api?.chainId, request, infoPoint(info)],
    queryFn: async () => {
      const lookup = await api!.deposit(request!.scope, request!.txId, request!.outputIndex);
      return heldFromLookup(info, lookup, request!.asset, request!, request!.scope);
    },
    enabled: !!api && !!request,
    retry: false,
  });
  const go = () => action.run(async () => {
    setRequest(null);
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
    const outpoint = { txId: tx, outputIndex };
    // A dedicated asset's deposit may sit under its vault or, sent to the open address, under its lane id.
    const scopes = scopesOf(info, asset);
    for (const candidate of scopes) {
      let answer: DepositLookup;
      try {
        answer = await api!.deposit(candidate, tx, outputIndex);
      } catch (error) {
        // Only a definitive miss moves on: a 404 UNKNOWN_VAULT naming this scope and deposit id, with no record.
        if (error instanceof ApiError && error.status === 404 && error.code === 'UNKNOWN_VAULT'
          && definitiveMiss(error.body as Parameters<typeof definitiveMiss>[0], candidate, outpoint, true)) {
          continue;
        }
        setText(`Unavailable: the node did not answer for ${short(candidate, 6)} (${errorMessage(error)}). `
          + 'Try again.');
        return;
      }
      if (definitiveMiss(answer as Parameters<typeof definitiveMiss>[0], candidate, outpoint)) continue;
      const held = answer?.found === true ? heldFromLookup(info, answer, asset, outpoint, candidate) : null;
      if (!held) {
        setText('Unavailable: the node\'s answer is incomplete or unverified for this output; nothing of it is shown.');
        return;
      }
      if (held.deposit?.beneficiary && held.deposit.beneficiary !== view.accountId) {
        setText(`${held.deposit.status} (${held.deposit.reason}); its beneficiary is another account.`);
        return;
      }
      setRequest({ scope: candidate, txId: tx, outputIndex, asset });
      return;
    }
    setText(`No deposit is recorded for ${short(tx, 6)}#${index} under ${scopes.map((entry) => short(entry, 6))
      .join(' or ')}.`);
  });
  const held = found.data ?? null;
  const pending = found.isPending || found.isFetching;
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
      {request && (pending || !held ? (
        <p className="mt-2 text-xs text-muted" data-testid="find-result">{pending
          ? 'Unavailable: re-reading the deposit at the chain\'s current height.'
          : 'Unavailable: the node\'s answer is incomplete or unverified for this output; nothing of it is shown.'}</p>
      ) : (
        <div className="mt-2 space-y-2">
          <p className="text-xs text-muted" data-testid="find-result">
            {`${held.deposit!.status} (${held.deposit!.reason}). ${heldCaption(held)}.`}</p>
          <HeldCard held={held} view={view} />
        </div>
      ))}
    </details>
  );
}

/**
 * After an accepted RELEASE_DEPOSIT: the node's guidance for the released record, re-read whenever the chain's
 * committed point or freeze changes (a freeze replaces RefundReleased with the exit-mode refund at once).
 */
export function RefundHint({ deposit }: { deposit: NonNullable<Submitted['deposit']> }) {
  const { api, info } = usePayments();
  const known = deposit.txId !== undefined && deposit.outputIndex !== undefined;
  const record = useQuery({
    queryKey: ['refund', api?.chainId, deposit.laneId, deposit.txId, deposit.outputIndex, infoPoint(info)],
    queryFn: async () => {
      const lookup = await api!.deposit(deposit.laneId, deposit.txId!, deposit.outputIndex!);
      const id = depositId(deposit.laneId, deposit.txId!, deposit.outputIndex!);
      const verified = lookup.found && lookup.depositId === id && lookup.scope?.vaultId === deposit.laneId
        && lookup.proof ? verifiedRecord(lookup.deposit, lookup.proof, id, deposit.laneId,
          { txId: deposit.txId!, outputIndex: deposit.outputIndex! }) : null;
      return verified && lookup.recovery ? { committed: lookup.committed, recovery: lookup.recovery } : null;
    },
    enabled: !!api && known,
    retry: false,
  });
  const data = record.data;
  const text = !data || record.isFetching || stale(data.committed, data.recovery, info)
    ? 'Unavailable: re-reading the released deposit at the chain\'s current height.'
    : recoveryText(data.recovery) ?? 'Nothing to do.';
  return (
    <div className="rounded-xl border border-amber/30 bg-amber/5 px-3 py-2 text-xs text-muted" data-testid="refund-hint">
      <div className="font-semibold text-ink">Next: refund on Cardano</div>
      <p className="mt-1">{text}</p>
    </div>
  );
}
