import { useQuery } from '@tanstack/react-query';
import { Download, RefreshCw, ShieldCheck } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { errorMessage } from '../lib/errors';
import { apiSources, buildSavedProofs, claimOwner, loadSavedProofs, savedFileName, saveTarget,
  savingEnabled, setSavingEnabled,
  storeSavedProofs, supersedes, type SavedProofs } from '../lib/proofsave';
import { usePayments } from '../state';
import { Badge, Button } from '../ui';
import { downloadJson } from './ReceiptProof';

/**
 * Wallet proof saving (ADR-059 D8g §7), mounted for any connected wallet, registered or not (a refund-only holder
 * still needs its deposits' proofs). One collection runs per account and target root; the poll re-plans at every
 * anchor and after each deposit this tab submits, fetches only the keys a same-root set lacks, and retries a failed
 * attempt at the same root. A complete set is kept in memory first, then in the browser; a partial one is shown
 * "saved in part" and never replaces the last complete set; in exit mode the frozen set is kept for good.
 */
export function ExitProofs() {
  const { api, info, account, credential, config, activity } = usePayments();
  const chainId = api?.chainId ?? '';
  const accountId = account?.accountId ?? '';
  const [enabled, setEnabled] = useState(() => (chainId ? savingEnabled(chainId) : true));
  const [complete, setComplete] = useState<SavedProofs | null>(null);
  const [partial, setPartial] = useState<SavedProofs | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [kept, setKept] = useState<string | null>(null);
  const running = useRef<string | null>(null);
  const [loaded, setLoaded] = useState('');
  const scope = info && credential && account
    ? claimOwner(info, { accountId, keyHashes: [credential.keyHash, account.keyHash] }) : '';
  useEffect(() => {
    running.current = null;
    if (!chainId || !accountId) return;
    const stored = loadSavedProofs(chainId, accountId);
    setLoaded(scope);
    setComplete(stored.complete?.scan?.owner === scope ? stored.complete : null);
    setPartial(stored.partial?.scan?.owner === scope ? stored.partial : null);
  }, [chainId, accountId, scope]);
  const deposits = activity.filter((item) => item.kind === 'deposit').length;
  const target = useQuery({ queryKey: ['x-save-target', chainId, info?.exitMode?.frozen, deposits],
    queryFn: () => saveTarget(api!, info!), enabled: !!api && !!info && enabled, refetchInterval: 60_000,
    retry: false });
  const targetKey = target.data ? `${target.data.height}:${target.data.stateRoot}` : null;
  const collect = useCallback(async () => {
    if (loaded !== scope || !api || !info || !account || !credential || !targetKey) return;
    const run = `${scope}:${targetKey}:${deposits}:${target.dataUpdatedAt}`;
    if (running.current === run) return;
    running.current = run;
    try {
      const keyHashes = [...new Set([credential.keyHash, account.keyHash])];
      const inbox = config?.forcedInboxAddress && config.forcedInboxPolicyId
        ? { address: config.forcedInboxAddress, policyId: config.forcedInboxPolicyId } : null;
      const previous = partial && (!complete || partial.height >= complete.height) ? partial : complete;
      const next = await buildSavedProofs(info, { accountId: account.accountId, keyHashes },
        apiSources(api, info, config?.l1ApiUrl || api.nodeUrl),
        { inbox, previous });
      if (!next || running.current !== run) return;
      setError(null);
      if (next.complete) {
        if (!supersedes(next, complete)) return;
        setComplete(next);
        if (partial && partial.height <= next.height) setPartial(null);
      } else {
        if (complete?.frozen) return;
        setPartial(next);
      }
      try {
        // false: a newer set is already kept (a late run); the one in memory is shown until the next poll.
        storeSavedProofs(next, account.accountId);
        setKept(null);
      } catch (failure) {
        setKept(`Verified but not kept in this browser (${errorMessage(failure)}): export it.`);
      }
    } catch (failure) {
      if (running.current !== run) return;
      setError(errorMessage(failure));
      running.current = null;
    }
  }, [api, info, account, credential, config, targetKey, deposits, complete, partial, loaded, scope,
    target.dataUpdatedAt]);
  useEffect(() => {
    if (enabled) void collect();
  }, [enabled, collect]);
  if (!api || !account || loaded !== scope) return null;
  const shown = partial && (!complete || partial.height >= complete.height) ? partial : complete;
  const count = shown ? Object.keys(shown.proofs).length : 0;
  return (
    <div className="space-y-1.5 rounded-xl border border-line bg-surface-2 px-3 py-2.5 text-xs"
      data-testid="exit-proofs">
      <div className="flex flex-wrap items-center gap-2">
        <ShieldCheck size={14} className="text-accent" />
        <span className="font-medium">Exit proofs</span>
        {!enabled && <Badge tone="default" data-testid="exit-proofs-state">off</Badge>}
        {enabled && shown && (
          <Badge tone={shown.complete ? 'accent' : 'amber'} data-testid="exit-proofs-state"
            data-complete={String(shown.complete)}>
            {shown.complete ? 'saved' : 'saved in part'} at {shown.frozen ? 'the frozen' : 'anchored'} height
            {' '}{shown.height} ({count} proof{count === 1 ? '' : 's'})
          </Badge>
        )}
        {enabled && !shown && <Badge tone="amber" data-testid="exit-proofs-state">{target.isLoading ? 'checking'
          : !target.data ? 'no anchor yet' : 'saving'}</Badge>}
        <span className="flex-1" />
        {enabled && (error || (shown && !shown.complete)) && (
          <Button variant="ghost" className="px-2 py-0.5 text-[11px]" data-testid="exit-proofs-retry"
            onClick={() => { running.current = null; void collect(); }}><RefreshCw size={12} /> Retry</Button>
        )}
        {shown && <Button variant="ghost" className="px-2 py-0.5 text-[11px]" data-testid="exit-proofs-export"
          onClick={() => downloadJson(savedFileName(shown), shown)}><Download size={12} /> Export</Button>}
        <Button variant="ghost" className="px-2 py-0.5 text-[11px]" data-testid="exit-proofs-toggle"
          onClick={() => { setSavingEnabled(chainId, !enabled); setEnabled(!enabled); }}>
          {enabled ? 'Turn off' : 'Turn on'}</Button>
      </div>
      {complete && shown !== complete && <Button variant="ghost" className="text-xs"
        onClick={() => downloadJson(savedFileName(complete), complete)}>
        Export last complete set (height {complete.height})
      </Button>}
      <p className="text-[11px] text-faint">
        After each anchor, this browser keeps the proofs your exits need, checked against the root the node reports
        (the exit app checks them again against L1).
        Export and keep the file. Even with publication configured, independent recovery at this root is unverified.
        {info?.trust?.dataAvailability?.notices?.map(note => <span key={note}> {note}</span>)}
      </p>
      {shown && shown.notes.length > 0 && <ul className="list-disc pl-5 text-[11px] text-amber"
        data-testid="exit-proofs-notes">{shown.notes.slice(0, 4).map((note) => <li key={note}>{note}</li>)}</ul>}
      {kept && <p className="text-[11px] text-amber" data-testid="exit-proofs-kept">{kept}</p>}
      {error && <p className="text-[11px] text-rose" data-testid="exit-proofs-error">Not saved: {error}</p>}
    </div>
  );
}
