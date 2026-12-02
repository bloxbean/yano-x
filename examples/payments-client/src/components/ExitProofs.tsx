import { useQuery } from '@tanstack/react-query';
import { Download, ShieldCheck } from 'lucide-react';
import { useEffect, useState } from 'react';
import { errorMessage } from '../lib/errors';
import { apiSources, buildSavedProofs, loadSavedProofs, savedFileName, savingEnabled, setSavingEnabled,
  storeSavedProofs, type SavedProofs } from '../lib/proofsave';
import { trustSummary } from '../lib/trust';
import { usePayments } from '../state';
import { Badge, Button } from '../ui';
import { downloadJson } from './ReceiptProof';

/**
 * Wallet proof saving (ADR-059 D8g §7): after each new anchor the node reports, the client saves in this browser the
 * proofs the account's exits need (exit leaves, reserved claims, deposit records and absences), each verified against
 * the anchored root first. On by default; the user can turn it off, and export the set as a file the exit app reads.
 */
export function ExitProofs() {
  const { api, info, account, credential, config } = usePayments();
  const chainId = api?.chainId ?? '';
  const accountId = account?.accountId ?? '';
  const [enabled, setEnabled] = useState(() => (chainId ? savingEnabled(chainId) : true));
  const [saved, setSaved] = useState<SavedProofs | null>(() => (chainId && accountId
    ? loadSavedProofs(chainId, accountId) : null));
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    if (chainId && accountId) setSaved(loadSavedProofs(chainId, accountId));
  }, [chainId, accountId]);
  const anchor = useQuery({ queryKey: ['x-anchor', chainId], queryFn: () => api!.anchorCommitment(),
    enabled: !!api && enabled, refetchInterval: 60_000, retry: false });
  const latest = anchor.data?.anchoredHeight;
  useEffect(() => {
    if (!api || !info || !account || !credential || !enabled || latest === undefined) return;
    if (saved && saved.height >= latest) return;
    let cancelled = false;
    const keyHashes = [...new Set([credential.keyHash, account.keyHash])];
    buildSavedProofs(info, [account.accountId], keyHashes, apiSources(api, config?.l1ApiUrl || api.nodeUrl))
      .then((next) => {
        if (cancelled || !next) return;
        storeSavedProofs(next, account.accountId);
        setSaved(next);
        setError(null);
      }, (failure) => { if (!cancelled) setError(errorMessage(failure)); });
    return () => { cancelled = true; };
  }, [api, info, account, credential, enabled, latest, saved, config?.l1ApiUrl]);
  if (!api || !account) return null;
  const trust = trustSummary(info?.trust);
  const count = saved ? Object.keys(saved.proofs).length : 0;
  return (
    <div className="space-y-1.5 rounded-xl border border-line bg-surface-2 px-3 py-2.5 text-xs" data-testid="exit-proofs">
      <div className="flex flex-wrap items-center gap-2">
        <ShieldCheck size={14} className="text-accent" />
        <span className="font-medium">Exit proofs</span>
        {!enabled && <Badge tone="default" data-testid="exit-proofs-state">off</Badge>}
        {enabled && saved && <Badge tone="accent" data-testid="exit-proofs-state">saved at anchored height {saved.height}
          {' '}({count} proof{count === 1 ? '' : 's'})</Badge>}
        {enabled && !saved && <Badge tone="amber" data-testid="exit-proofs-state">{anchor.isLoading ? 'checking'
          : latest === undefined ? 'no anchor yet' : 'saving'}</Badge>}
        <span className="flex-1" />
        {saved && <Button variant="ghost" className="px-2 py-0.5 text-[11px]" data-testid="exit-proofs-export"
          onClick={() => downloadJson(savedFileName(saved), saved)}><Download size={12} /> Export</Button>}
        <Button variant="ghost" className="px-2 py-0.5 text-[11px]" data-testid="exit-proofs-toggle"
          onClick={() => { setSavingEnabled(chainId, !enabled); setEnabled(!enabled); }}>
          {enabled ? 'Turn off' : 'Turn on'}</Button>
      </div>
      <p className="text-[11px] text-faint">
        After each anchor, this browser keeps the proofs your exits need, checked against the anchored root the node
        reports (the exit app checks them again against L1). {trust?.saveProofs !== false
          ? 'On this chain your exits may depend on them if the operators stop serving proofs; export them and keep the'
            + ' file.' : 'This chain publishes its state, so they are a convenience.'}
      </p>
      {saved && saved.notes.length > 0 && <ul className="list-disc pl-5 text-[11px] text-amber">
        {saved.notes.slice(0, 4).map((note) => <li key={note}>{note}</li>)}</ul>}
      {error && <p className="text-[11px] text-rose" data-testid="exit-proofs-error">Not saved: {error}</p>}
    </div>
  );
}
