import { useQuery } from '@tanstack/react-query';
import { CheckCircle2, CircleDashed, Clock, Download, Layers, Plus, Trash2, Upload } from 'lucide-react';
import { useMemo, useState } from 'react';
import {
  batchFields, buildBatch, checkBatchSignatures, sharedTtlMs, signBatch, submitBatch, trackedBatch, type BatchLegInput
} from '../../flows';
import { batchLink, isComplete, parseBatchLink, payerIndex, type SharedBatch } from '../../lib/batch';
import { ApiError } from '../../lib/api';
import { inputTicker } from '../../lib/display';
import { errorMessage } from '../../lib/errors';
import { accountIdBech32, shortId } from '../../lib/ids';
import { MAX_BATCH_LEGS } from '../../lib/intents';
import type { StoredSession } from '../../lib/session';
import { usePayments, useSessions } from '../../state';
import { Badge, Button, Copy, ErrorBox, Facts, Field, inputClass, Modal } from '../../ui';
import { AmountInput, AssetSelect, useAction } from '../common';
import { useNetworkId } from '../ids';

/** The local session keys whose committed grant may sign batches. */
function useBatchSessions(): StoredSession[] {
  const sessions = useSessions(true).data;
  return (sessions?.local ?? []).filter((session) => sessions?.grants.some((grant) =>
    grant.grantId === session.grantId && grant.actions.includes('TRANSFER_BATCH')));
}

/**
 * Batch payments (ADR-078): several payments that all happen or none does. With one payer it is a payout; with more,
 * such as a swap, the payers sign the same bytes one after another, passing a link, and the last one submits.
 */
export function BatchFlow({ onClose, initialLink }: { onClose: () => void; initialLink?: string | null }) {
  const { info } = usePayments();
  const [shared, setShared] = useState<SharedBatch | null>(null);
  const [text, setText] = useState(initialLink ?? '');
  const [mode, setMode] = useState<'new' | 'open'>(initialLink ? 'open' : 'new');
  const opened = useMemo((): { batch?: SharedBatch; error?: string } => {
    if (!text.trim() || !info) return {};
    try {
      return { batch: parseBatchLink(text, info.intentDomain) };
    } catch (failure) {
      return { error: errorMessage(failure) ?? 'not a batch' };
    }
  }, [text, info]);
  const current = shared ?? (mode === 'open' ? opened.batch : undefined);
  return (
    <Modal title="Batch payment" icon={<Layers size={18} />} onClose={onClose} data-testid="batch-sheet" wide
      subtitle="Several payments that all happen, or none does: a payout, or a swap that both sides sign.">
      <div className="space-y-4">
        {!shared && (
          <div className="flex gap-2">
            {([['new', 'New batch'], ['open', 'Open a batch']] as const).map(([id, label]) => (
              <Button key={id} variant={mode === id ? 'primary' : 'ghost'} onClick={() => setMode(id)}
                data-testid={`batch-tab-${id}`}>{label}</Button>
            ))}
          </div>
        )}
        {!shared && mode === 'new' && <NewBatch onSigned={setShared} onClose={onClose} />}
        {!shared && mode === 'open' && (
          <>
            <Field label="Batch link" hint="From the other party. It is read here; nothing is signed yet.">
              <textarea className={`${inputClass} min-h-[76px] resize-y font-mono text-xs`} value={text} spellCheck={false}
                onChange={(event) => setText(event.target.value)} placeholder="https://…#/batch?v=1&d=…"
                data-testid="batch-input" />
            </Field>
            <label className="inline-flex cursor-pointer items-center gap-2 text-sm text-accent-strong hover:underline">
              <Upload size={14} /> Open a batch file
              <input type="file" className="sr-only" data-testid="batch-file" onChange={(event) => {
                void event.target.files?.[0]?.text().then(setText);
              }} />
            </label>
            {opened.error && <ErrorBox data-testid="batch-problem">{opened.error}</ErrorBox>}
          </>
        )}
        {current && <SharedView key={current.intentId} shared={current} onChange={setShared} onClose={onClose} />}
      </div>
    </Modal>
  );
}

function NewBatch({ onSigned, onClose }: { onSigned: (shared: SharedBatch) => void; onClose: () => void }) {
  const { info, flow, track, toast } = usePayments();
  const vaults = (info?.vaults ?? []).filter((vault) => vault.transfersEnabled);
  const blank = (): BatchLegInput => ({ from: '', to: '', vaultId: vaults[0]?.vaultId ?? '', amount: '' });
  const [legs, setLegs] = useState<BatchLegInput[]>(() => [blank(), blank()]);
  const [grantId, setGrantId] = useState('');
  const sessions = useBatchSessions();
  const prefix = useNetworkId() === 1 ? '' : '_test';
  const action = useAction();
  const change = (index: number, part: Partial<BatchLegInput>) =>
    setLegs((list) => list.map((leg, i) => (i === index ? { ...leg, ...part } : leg)));
  const placeholder = `You, or acct${prefix}1… / addr${prefix}1…`;

  const go = () => action.run(async () => {
    const ctx = flow();
    const session = sessions.find((entry) => entry.grantId === grantId);
    const built = await buildBatch(ctx, legs, session);
    // A batch this account pays nothing in is shared unsigned: its payers sign it.
    if (payerIndex(built.batch, ctx.account.accountId) < 0) {
      onSigned(built);
      return;
    }
    const next = await signBatch(ctx, built, session);
    track(trackedBatch(ctx, next, isComplete(next)));
    // From here on the sheet holds this signed batch: whatever happens to the submission, a retry sends the same bytes.
    onSigned(next);
    if (!isComplete(next)) return;
    try {
      await submitBatch(ctx, next);
    } catch (failure) {
      toast({ tone: 'rose', title: 'The batch may not have been submitted', detail: `${errorMessage(failure)
        ?? 'The node did not answer.'} Submit sends the same signed batch again; it is decided once.` });
      return;
    }
    toast({ tone: 'default', title: 'Batch submitted', detail: 'Waiting for its receipt.' });
    onClose();
  });

  return (
    <form className="space-y-3" onSubmit={(event) => { event.preventDefault(); void go(); }}>
      {legs.map((leg, i) => {
        const vault = vaults.find((entry) => entry.vaultId === leg.vaultId);
        return (
          <div key={i} className="space-y-3 rounded-2xl border border-line bg-surface-2/60 p-3" data-testid={`batch-leg-${i}`}>
            <div className="flex items-center justify-between text-xs font-semibold text-muted">
              Payment {i + 1}
              {legs.length > 2 && (
                <button type="button" aria-label={`Remove payment ${i + 1}`} className="text-faint hover:text-rose"
                  disabled={action.busy} onClick={() => setLegs((list) => list.filter((_, at) => at !== i))}>
                  <Trash2 size={14} /></button>
              )}
            </div>
            <div className="grid gap-3 sm:grid-cols-2">
              {(['from', 'to'] as const).map((side) => (
                <Field key={side} label={side === 'from' ? 'From' : 'To'}>
                  <input className={`${inputClass} font-mono`} value={leg[side]} placeholder={placeholder} spellCheck={false}
                    autoComplete="off" disabled={action.busy} data-testid={`batch-${side}-${i}`}
                    onChange={(event) => change(i, { [side]: event.target.value })} />
                </Field>
              ))}
              <Field label="Asset">
                <AssetSelect vaults={vaults} value={leg.vaultId} disabled={action.busy} data-testid={`batch-vault-${i}`}
                  onChange={(vaultId) => change(i, { vaultId })} />
              </Field>
              <Field label="Amount">
                <AmountInput value={leg.amount} ticker={vault ? inputTicker(vault) : ''} disabled={action.busy}
                  onChange={(amount) => change(i, { amount })} data-testid={`batch-amount-${i}`} />
              </Field>
            </div>
          </div>
        );
      })}
      <Button variant="ghost" disabled={action.busy || legs.length >= MAX_BATCH_LEGS} data-testid="batch-add"
        onClick={() => setLegs((list) => [...list, { ...list[list.length - 1], to: '', amount: '' }])}>
        <Plus size={15} /> Add payment ({legs.length} of {MAX_BATCH_LEGS})
      </Button>
      {sessions.length > 0 && (
        <Field label="Sign with" hint="A session signs without a wallet prompt, within its limits.">
          <select className={inputClass} value={grantId} onChange={(event) => setGrantId(event.target.value)}
            disabled={action.busy} data-testid="batch-signer">
            <option value="">The wallet</option>
            {sessions.map((session) => (
              <option key={session.grantId} value={session.grantId}>Session {session.grantId.slice(0, 8)}, until{' '}
                {new Date(session.notAfterMs).toLocaleTimeString()}</option>
            ))}
          </select>
        </Field>
      )}
      <p className="text-xs text-faint">Leave From or To empty for your own account. When others pay too, they sign after
        you and have {info ? Math.round(sharedTtlMs(info) / 60_000 * 10) / 10 : 5} minutes in all.</p>
      {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
      <div className="flex justify-end">
        <Button type="submit" busy={action.busy} data-testid="batch-go"
          disabled={legs.some((leg) => !leg.amount.trim() || leg.from.trim() === leg.to.trim())}>Review &amp; sign</Button>
      </div>
    </form>
  );
}

/** One batch as its bytes say it: the payments, who has signed, the time left, and this account's next step. */
function SharedView({ shared, onChange, onClose }: {
  shared: SharedBatch; onChange: (shared: SharedBatch) => void; onClose: () => void;
}) {
  const { info, account, flow, track, toast, now, api } = usePayments();
  const networkId = useNetworkId();
  const sessions = useBatchSessions();
  const action = useAction();
  const complete = isComplete(shared);
  const link = batchLink(window.location.href, shared);
  // The node's verdict on the signatures so far: an earlier end when a session signed, or why one no longer counts.
  const check = useQuery({
    queryKey: ['batch-check', api?.chainId, link],
    queryFn: () => checkBatchSignatures({ api: api! }, shared),
    enabled: !!api,
    retry: false,
  });
  const fields = useMemo((): { rows?: [string, string][]; error?: string } => {
    try {
      return { rows: batchFields(info!, shared, account!.accountId) };
    } catch (failure) {
      return { error: errorMessage(failure) ?? 'unreadable' };
    }
  }, [info, shared, account]);
  if (!info || !account) return null;
  const index = payerIndex(shared.batch, account.accountId);
  const toSign = index >= 0 && !shared.signatures[index];
  const last = toSign && shared.signatures.filter((entry) => entry === null).length === 1;
  const untilMs = check.data?.validUntilMs ?? shared.notAfterMs;
  // The node judged the signatures and one does not count, e.g. its session has ended: no copy can be submitted.
  const refused = check.error instanceof ApiError && check.error.status === 422;
  const expired = untilMs <= now;
  const seconds = Math.max(0, Math.round((untilMs - now) / 1_000));

  const submit = async (batch: SharedBatch) => {
    const ctx = flow();
    track(trackedBatch(ctx, batch, true));
    await submitBatch(ctx, batch);
    toast({ tone: 'default', title: 'Batch submitted', detail: 'Waiting for its receipt.' });
    onClose();
  };
  const sign = () => action.run(async () => {
    const ctx = flow();
    const who = shared.batch.payers[index].authorizer;
    const next = await signBatch(ctx, shared, who.kind === 'SESSION'
      ? sessions.find((session) => session.grantId === who.grantId) : undefined);
    track(trackedBatch(ctx, next, isComplete(next)));
    onChange(next);
    if (isComplete(next)) await submit(next);
  });

  return (
    <div className="rise space-y-3 rounded-2xl border border-line bg-surface-2/60 p-4" data-testid="batch-view">
      {fields.error && <ErrorBox data-testid="batch-problem">{fields.error}</ErrorBox>}
      {fields.rows && <Facts rows={fields.rows} data-testid="batch-fields" />}
      <div className="flex flex-wrap items-center gap-2" data-testid="batch-signers">
        {shared.batch.payers.map((payer, i) => (
          <Badge key={payer.accountId} tone={shared.signatures[i] && check.isSuccess ? 'accent' : 'amber'}
            title={payer.accountId}>
            {shared.signatures[i] && check.isSuccess ? <CheckCircle2 size={12} /> : <CircleDashed size={12} />}
            {payer.accountId === account.accountId ? 'You' : shortId(accountIdBech32(payer.accountId, networkId))}
            {!shared.signatures[i] ? ' to sign' : check.isSuccess ? ' signed' : ' signature not checked'}
          </Badge>
        ))}
        <Badge tone={expired ? 'rose' : 'default'} data-testid="batch-time-left"><Clock size={12} />{' '}
          {expired ? 'expired' : `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')} left`}</Badge>
      </div>
      {check.isError && <ErrorBox data-testid="batch-check">{errorMessage(check.error)}{' '}
        <button type="button" className="font-semibold underline" onClick={() => void check.refetch()}>Check again</button>
      </ErrorBox>}
      {!complete && index >= 0 && !toSign && !expired && (
        <div className="space-y-2 rounded-xl border border-accent/25 bg-mint/15 p-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <span className="text-sm font-semibold text-accent-strong">Send this to the accounts still to sign</span>
            <span className="flex items-center gap-3">
              <Copy value={link} label="Copy link" />
              <a className="inline-flex items-center gap-1 text-xs text-accent-strong hover:underline" data-testid="batch-download"
                href={`data:text/plain;charset=utf-8,${encodeURIComponent(link)}`}
                download={`batch-${shared.intentId.slice(0, 8)}.txt`}><Download size={13} /> Save file</a>
            </span>
          </div>
          <code className="block max-h-24 overflow-y-auto break-all font-mono text-[11px] text-muted" data-testid="batch-link">
            {link}</code>
          <p className="text-xs text-muted">Whoever signs last submits the batch. Anyone with the link can read its terms.
            A wallet signature stays valid until the expiry, so sign a replacement only after that.</p>
        </div>
      )}
      {index < 0 && !complete && (
        <p className="text-sm text-muted">Your account does not pay in this batch, so it has nothing to sign. Send the
          link to its payers: <Copy value={link} label="Copy link" /></p>
      )}
      {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
      <div className="flex justify-end gap-2">
        {toSign && <Button onClick={() => void sign()} busy={action.busy} disabled={expired || !fields.rows}
          data-testid="batch-sign">{last ? 'Review, sign & submit' : 'Review & sign'}</Button>}
        {complete && <Button busy={action.busy} disabled={expired || refused} data-testid="batch-submit"
          onClick={() => void action.run(() => submit({ ...shared, validUntilMs: untilMs }))}>Submit</Button>}
      </div>
    </div>
  );
}
