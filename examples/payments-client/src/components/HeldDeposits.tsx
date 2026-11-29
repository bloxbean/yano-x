import { useQuery } from '@tanstack/react-query';
import { Hourglass, Inbox, PackageCheck, Search, Undo2 } from 'lucide-react';
import { useState } from 'react';
import {
  checkedHeld, claimDeposit, findDeposit, heldAmount, proofHolds, readDeposit, releaseDeposit, resolveLane, scopesOf,
  Unverified, type DepositRead, type Submitted
} from '../flows';
import type { AccountView, ActionState, Committed, HeldDeposit, Info } from '../lib/api';
import { assetIdText, factOf, laneState, listingBadge, listingText, policyText, short } from '../lib/display';
import { describeCode, errorMessage } from '../lib/errors';
import { assetNameText, type AssetRef } from '../lib/lanes';
import { recoveryText, type Guidance } from '../lib/recovery';
import { usePayments } from '../state';
import { Badge, Button, Card, ErrorBox, Field, inputClass, Mono } from '../ui';
import { ProofCheck, SectionTitle, useAction, useLastVerified } from './common';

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
 * A verified record with its lane resolved from the chain info as it is now (by lane id and asset), or null when
 * that lane conflicts with the record's asset or with the lane object the node sent ({@code claimed}).
 */
export function withCurrentLane(info: Info, held: HeldDeposit, claimed?: HeldDeposit['lane']): HeldDeposit | null {
  const lane = resolveLane(info, held.laneId, held.asset, claimed);
  return lane === 'conflict' ? null : { ...held, lane, listed: !!lane };
}

/**
 * ADR-065 D13: the account's held deposits (tokens not yet creditable), each with Claim and Release, one signature
 * each through the review sheet. Each record is decoded from its proof, its inclusion proof verified against the
 * index's committed root, and only then shown; what it means is the node's guidance. The index lists at most 32; a
 * later one is found by its L1 output below.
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
        {held.entries.map((entry) => (
          <HeldEntry key={entry.depositId} info={info} view={view} entry={entry} committed={held.committed} />
        ))}
      </div>
      {held.full && (
        <p className="text-xs text-amber" data-testid="held-full">The index is full: a later held deposit is still
          recorded and claimable. Find it by its L1 output below.</p>
      )}
      <FindDeposit info={info} view={view} />
    </section>
  );
}

function Unavailable({ id, text }: { id: string; text: string }) {
  return <Card className="p-4 text-xs text-muted" data-testid={`held-${id}`}>{text}</Card>;
}

/**
 * One held-index entry: checked (decoded record bound to its id and lane, lane object agreeing with the chain info)
 * and its inclusion proof verified at the index's committed point before it is shown. While a new point's entry is
 * verified, or if that re-read fails, the last verified record stays shown with its guidance marked as re-reading.
 */
function HeldEntry({ info, view, entry, committed }: { info: Info; view: AccountView; entry: HeldDeposit;
  committed: Committed | undefined }) {
  const { api } = usePayments();
  const verified = useQuery({
    // The whole entry (record, lane object, verdicts, guidance) at its point: any change is verified again.
    queryKey: ['held-verified', api?.chainId, entry.depositId, JSON.stringify(entry), committed?.height,
      committed?.stateRoot],
    queryFn: async (): Promise<HeldDeposit> => {
      const checked = checkedHeld(info, { ...entry, committed });
      if (!checked) throw new Unverified('the record or its lane does not match the deposit');
      if (!committed || !await proofHolds(api!, entry.proof, committed)) {
        throw new Unverified('the record\'s inclusion proof does not verify against the committed root');
      }
      return checked;
    },
    enabled: !!api,
    retry: false,
    refetchInterval: (query) => query.state.status === 'error' && !(query.state.error instanceof Unverified)
      ? 5_000 : false,
  });
  const last = useLastVerified(verified.data);
  if (verified.error instanceof Unverified) {
    return <Unavailable id={entry.depositId}
      text={`Unavailable: the node's record for deposit ${short(entry.depositId, 6)} does not verify.`} />;
  }
  const shown = verified.data ?? last;
  if (!shown) {
    return <Unavailable id={entry.depositId} text={verified.isError
      ? `Unavailable: deposit ${short(entry.depositId, 6)} could not be verified (${errorMessage(verified.error)}).`
      : `Verifying deposit ${short(entry.depositId, 6)}…`} />;
  }
  const current = withCurrentLane(info, shown, entry.lane);
  if (!current) {
    return <Unavailable id={entry.depositId}
      text={`Unavailable: the lane the node shows for deposit ${short(entry.depositId, 6)} is not the chain's.`} />;
  }
  return <HeldCard held={current} view={view} rereading={verified.data === undefined || verified.isFetching} />;
}

/**
 * What a held or looked-up record is: a listed lane's listing (from the chain info now), or, for a token not listed,
 * what the node's guidance says about listing it, only while that guidance is at the chain's current point
 * ({@code fresh}); otherwise its scope.
 */
export function heldCaption(held: HeldDeposit, fresh = true): string {
  if (held.lane) return listingText(held.lane);
  const reason = held.deposit?.reason;
  if (reason === 'PENDING_LISTING') {
    const claim = held.recovery?.options.find((option) => option.action === 'CLAIM_DEPOSIT');
    if (!held.recovery || !fresh) return 'Not listed';
    if (!claim) return 'Not listed, and it can never be claimed here';
    return claim.when === 'IF_LISTABLE' ? 'Not listed: claimable only if governance can list this token'
      : 'Not listed: held until governance lists this token';
  }
  if (held.scopeKind === 'OPEN_VAULT' || !held.asset.policyId) return 'Open vault, no single token: never credited';
  if (held.scopeKind === 'DEDICATED') return 'Dedicated vault record';
  return reason ? `Open-vault record (${reason})` : 'Open-vault record';
}

/** Whether a record's guidance is at the chain's current point and freeze, and not being re-read. */
export function fresh(held: HeldDeposit, info: Info | undefined, rereading = false): boolean {
  return !rereading && !!held.recovery && !stale(held.committed, held.recovery, info);
}

/** The node's guidance for a record, or "Unavailable" while it is behind the chain's current point. */
function GuidanceLine({ held, info, rereading, testId }: { held: HeldDeposit; info: Info | undefined;
  rereading: boolean; testId: string }) {
  const text = fresh(held, info, rereading) ? recoveryText(held.recovery!)
    : 'Unavailable: re-reading this deposit at the chain\'s current height.';
  return text ? <p className="text-xs text-muted" data-testid={testId}>{text}</p> : null;
}

export function HeldCard({ held, view, rereading = false }: { held: HeldDeposit; view: AccountView;
  rereading?: boolean }) {
  const { flow, track, info } = usePayments();
  const action = useAction();
  const [done, setDone] = useState<Submitted | null>(null);
  const lane = held.lane;
  const state = lane ? laneState(lane) : null;
  const name = assetNameText(held.asset.assetName);
  const current = fresh(held, info, rereading);
  // Verdicts read before the chain's current point, or before a freeze, are not acted on.
  const behind = !current || !!info?.exitMode?.frozen;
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
          <div className="text-[11px] text-muted" data-testid="held-listing">{heldCaption(held, current)}</div>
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
          Your activity.</p>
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
      <GuidanceLine held={held} info={info} rereading={rereading} testId="held-recovery" />
      {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
      <ProofCheck fact={factOf(held.proof, held.committed ?? view.committed)} label="Verify record" />
    </Card>
  );
}

/** A submitted lookup: the scopes to try and the token entered, kept and re-run at every new committed point. */
export interface Lookup {
  scopes: string[];
  txId: string;
  outputIndex: number;
  asset: AssetRef | null;
  /** Bumped on each submit, so submitting again reads again. */
  serial: number;
}

function sameLookup(a: unknown, b: Lookup | null): boolean {
  if (!a || !b) return false;
  const { serial: _a, ...left } = a as Lookup;
  const { serial: _b, ...right } = b;
  return JSON.stringify(left) === JSON.stringify(right);
}

/** A deposit read by its L1 output: one beyond the held index, a released one, or any open-vault output. */
function FindDeposit({ info, view }: { info: Info; view: AccountView }) {
  const { api } = usePayments();
  const [txId, setTxId] = useState('');
  const [index, setIndex] = useState('0');
  const [unit, setUnit] = useState('');
  const [inputError, setInputError] = useState<string | null>(null);
  const [lookup, setLookup] = useState<Lookup | null>(null);
  // The lookup, misses included, is re-run through the one validator whenever the chain's committed point or freeze
  // changes; the previous answer for the same lookup stays shown meanwhile, marked as re-reading.
  const found = useQuery({
    queryKey: ['lookup', api?.chainId, lookup, infoPoint(info)],
    queryFn: (): Promise<DepositRead> => findDeposit(api!, info, lookup!.scopes, lookup!.txId, lookup!.outputIndex,
      lookup!.asset),
    enabled: !!api && !!lookup,
    retry: false,
    placeholderData: (previous, previousQuery) =>
      sameLookup(previousQuery?.queryKey[2], lookup) ? previous : undefined,
    refetchInterval: (query) => query.state.status === 'error' && !(query.state.error instanceof Unverified)
      ? 5_000 : false,
  });
  const go = () => {
    setInputError(null);
    try {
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
      setLookup({ scopes: scopesOf(info, asset), txId: tx, outputIndex, asset, serial: (lookup?.serial ?? 0) + 1 });
    } catch (error) {
      setLookup(null);
      setInputError(errorMessage(error));
    }
  };
  const read = found.data;
  const rereading = found.isPlaceholderData || found.isFetching;
  let result: { text: string; held?: HeldDeposit } | null = null;
  if (lookup) {
    if (found.error instanceof Unverified) {
      result = { text: `Unavailable: ${found.error.message}; nothing of the node's answer is shown.` };
    } else if (!read) {
      result = { text: found.isError ? `Unavailable: the node did not answer (${errorMessage(found.error)}). Retrying.`
        : 'Reading the deposit at the chain\'s current height…' };
    } else if (read.kind === 'miss') {
      result = { text: `No deposit is recorded for ${short(lookup.txId, 6)}#${lookup.outputIndex} under `
        + `${lookup.scopes.map((entry) => short(entry, 6)).join(' or ')}.`
        + (rereading ? ' Re-reading at the chain\'s current height.' : '') };
    } else {
      const held = withCurrentLane(info, read.held);
      const record = read.held.deposit!;
      if (!held) {
        result = { text: 'Unavailable: the lane under this scope is another token than the one entered.' };
      } else if (record.beneficiary && record.beneficiary !== view.accountId) {
        result = { text: `${record.status} (${record.reason}); its beneficiary is another account.` };
      } else {
        result = { text: `${record.status} (${record.reason}). ${heldCaption(held, fresh(held, info, rereading))}.`,
          held };
      }
    }
  }
  return (
    <details className="rounded-xl border border-line/70 bg-surface-2/60 px-3 py-2 text-sm" data-testid="find-deposit">
      <summary className="flex cursor-pointer select-none items-center gap-1.5 text-xs font-medium text-muted">
        <Search size={13} /> Find a deposit by its L1 output</summary>
      <form className="mt-3 grid gap-2 sm:grid-cols-[1fr_5rem]" onSubmit={(event) => { event.preventDefault(); go(); }}>
        <Field label="L1 transaction id"><input className={`${inputClass} font-mono`} value={txId}
          onChange={(event) => setTxId(event.target.value)} data-testid="find-tx" /></Field>
        <Field label="Output"><input className={`${inputClass} font-mono`} inputMode="numeric" value={index}
          onChange={(event) => setIndex(event.target.value)} data-testid="find-index" /></Field>
        <Field label="Token (policy.name hex)" hint="Empty for a lovelace-only or several-token output."
          className="sm:col-span-2"><input className={`${inputClass} font-mono`} value={unit}
            onChange={(event) => setUnit(event.target.value)} data-testid="find-unit" /></Field>
        <div className="sm:col-span-2"><Button type="submit" variant="ghost" busy={found.isFetching && !read}
          data-testid="find-go">Look up</Button></div>
      </form>
      {inputError && <div className="mt-2"><ErrorBox>{inputError}</ErrorBox></div>}
      {result && (
        <div className="mt-2 space-y-2">
          <p className="text-xs text-muted" data-testid="find-result">{result.text}</p>
          {found.isError && !(found.error instanceof Unverified) && (
            <Button variant="ghost" onClick={() => void found.refetch()} data-testid="find-retry">Retry</Button>
          )}
          {result.held && <HeldCard held={result.held} view={view} rereading={rereading} />}
        </div>
      )}
    </details>
  );
}

/**
 * After an accepted RELEASE_DEPOSIT: the node's guidance for the released record, read through the one deposit
 * validator and re-read whenever the chain's committed point or freeze changes (a freeze replaces RefundReleased with
 * the exit-mode refund at once). Only guidance at the current point is shown.
 */
export function RefundHint({ deposit }: { deposit: NonNullable<Submitted['deposit']> }) {
  const { api, info } = usePayments();
  const known = deposit.txId !== undefined && deposit.outputIndex !== undefined;
  const record = useQuery({
    queryKey: ['refund', api?.chainId, deposit.laneId, deposit.txId, deposit.outputIndex, infoPoint(info)],
    queryFn: () => readDeposit(api!, info!, { scope: deposit.laneId, txId: deposit.txId!,
      outputIndex: deposit.outputIndex!, asset: deposit.asset ?? null }),
    enabled: !!api && !!info && known,
    retry: false,
    refetchInterval: (query) => query.state.status === 'error' && !(query.state.error instanceof Unverified)
      ? 5_000 : false,
  });
  const read = record.data;
  const held = read?.kind === 'record' ? read.held : null;
  const text = record.error instanceof Unverified ? `Unavailable: ${record.error.message}.`
    : record.isError ? `Unavailable: the re-read failed (${errorMessage(record.error)}); retrying.`
      : read?.kind === 'miss' ? 'Unavailable: the node shows no record for the released deposit.'
        : !held || !fresh(held, info, record.isFetching)
          ? 'Unavailable: re-reading the released deposit at the chain\'s current height.'
          : recoveryText(held.recovery!) ?? 'Nothing to do.';
  return (
    <div className="rounded-xl border border-amber/30 bg-amber/5 px-3 py-2 text-xs text-muted" data-testid="refund-hint">
      <div className="font-semibold text-ink">Next: refund on Cardano</div>
      <p className="mt-1">{text}</p>
    </div>
  );
}
