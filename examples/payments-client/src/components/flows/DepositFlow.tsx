import { useQuery } from '@tanstack/react-query';
import { ArrowDownToLine, ExternalLink, Hourglass, Info } from 'lucide-react';
import { useState } from 'react';
import {
  deposit, DEPOSIT_DEADLINE_MS, depositOutcome, heldNote, neverListable, recoveryText, unlistedTarget,
  type DepositOutcome, type DepositSubmitted
} from '../../flows';
import type { VaultView } from '../../lib/api';
import { formatUnits } from '../../lib/amounts';
import { walletAssets } from '../../lib/deposit';
import { explorerLink, short, inputTicker, vaultLabel } from '../../lib/display';
import { describeCode, errorMessage } from '../../lib/errors';
import { assetNameText, type AssetRef } from '../../lib/lanes';
import { depositQuery, useAccountView, usePayments } from '../../state';
import { Button, ErrorBox, Field, inputClass, Modal } from '../../ui';
import { AmountInput, AssetCaption, assetOptionLabel, Stepper, useAction, type Step } from '../common';

/** ADR-065 D7-D9: the sheet's promise for each outcome; never-credited deposits are never promised a credit. */
export const SUBTITLES: Record<DepositOutcome['kind'], string> = {
  CREDITED: 'Your wallet signs an L1 transaction to the asset\'s vault; the ledger credits it once Cardano is stable, '
    + 'if the amount fits your balance limits (checked when it is built).',
  HELD: 'Your wallet signs an L1 transaction to the open vault; the ledger holds the deposit until you can claim it, '
    + 'or you release it for a refund.',
  NEVER: 'The ledger would never credit a deposit of this asset now; it could only be released for a refund, so this '
    + 'client does not build it.',
};

export const MIN_ADA_HINTS: Record<DepositOutcome['kind'], string> = {
  CREDITED: 'Becomes your min-ADA credit for this asset; withdrawable later.',
  HELD: 'Held with the token; it becomes your min-ADA credit when you claim, or comes back with a release.',
  NEVER: 'Nothing is built: a deposit of this asset would only come back through a release.',
};

/** The select value of a token the registry does not list: "unit:" and its policy id and asset name in hex. */
const UNLISTED = 'unit:';

export function DepositFlow({ onClose, initialVault }: { onClose: () => void; initialVault?: string }) {
  const { info, flow, track, wallet } = usePayments();
  const view = useAccountView().data;
  const vaults = info?.vaults ?? [];
  const [choice, setChoice] = useState(initialVault ?? vaults[0]?.vaultId ?? '');
  const [amount, setAmount] = useState('');
  const [lovelace, setLovelace] = useState('1500000');
  const [step, setStep] = useState<string | null>(null);
  const [submitted, setSubmitted] = useState<DepositSubmitted | null>(null);
  const action = useAction();
  // ADR-065 D13: any token the wallet holds; one the registry does not list goes to the open vault and is held.
  const openAddress = info?.openVault?.address;
  const walletTokens = useQuery({
    queryKey: ['wallet-assets', wallet?.key, wallet?.name],
    queryFn: async () => walletAssets((await wallet!.api.getUtxos()) ?? []),
    enabled: !!wallet && !!openAddress,
    staleTime: 30_000,
  });
  const unlisted = (walletTokens.data ?? []).filter((token) => !vaults.some((vault) =>
    vault.asset.policyId === token.policyId && vault.asset.assetName === token.assetName));
  const asset: AssetRef | undefined = choice.startsWith(UNLISTED)
    ? { policyId: choice.slice(UNLISTED.length, UNLISTED.length + 56), assetName: choice.slice(UNLISTED.length + 56) }
    : undefined;
  let vault: VaultView | undefined;
  let targetError: string | null = null;
  try {
    vault = asset ? (info ? unlistedTarget(info, asset) : undefined) : vaults.find((entry) => entry.vaultId === choice);
  } catch (error) {
    targetError = errorMessage(error);
  }
  const notes = vault && info ? heldNote(vault, info) : [];
  const outcome = vault && info ? depositOutcome(info, vault) : null;
  const frozen = !!info?.exitMode?.frozen;

  const go = () => action.run(async () => {
    const result = await deposit(flow(), { vaultId: asset ? '' : choice, amount, lovelace, asset }, setStep);
    track(result);
    setSubmitted(result);
  }).finally(() => setStep(null));

  return (
    <Modal title="Deposit from Cardano" icon={<ArrowDownToLine size={18} />} onClose={onClose} data-testid="deposit-sheet"
      subtitle={SUBTITLES[outcome?.kind ?? 'CREDITED']}
      footer={submitted ? <Button variant="ghost" onClick={onClose}>Done</Button> : <>
        <Button variant="ghost" onClick={onClose}>Cancel</Button>
        <Button onClick={() => void go()} busy={action.busy}
          disabled={!vault || !amount.trim() || !vault.depositsEnabled || frozen || outcome?.kind === 'NEVER'}
          data-testid="deposit-go">
          Build &amp; review</Button>
      </>}>
      {submitted ? <DepositTracker item={submitted} testId="deposit-state" /> : (
        <form className="space-y-4" onSubmit={(event) => { event.preventDefault(); void go(); }}>
          <Field label="Asset">
            <select className={inputClass} value={choice} disabled={action.busy} data-testid="deposit-vault"
              onChange={(event) => setChoice(event.target.value)}>
              <optgroup label="Listed on this ledger">
                {vaults.map((entry) => {
                  const balance = view?.balances.find((item) => item.vaultId === entry.vaultId);
                  return <option key={entry.vaultId} value={entry.vaultId}>{assetOptionLabel(entry)}
                    {balance ? ` · ${formatUnits(balance.available, balance.decimals)} available` : ''}
                    {entry.status !== 'ACTIVE' ? ` (${entry.status.toLowerCase().replace('_', ' ')})` : ''}</option>;
                })}
              </optgroup>
              {unlisted.length > 0 && (
                <optgroup label="Other tokens in your wallet (not listed: held)">
                  {unlisted.map((token) => (
                    <option key={`${token.policyId}.${token.assetName}`} value={UNLISTED + token.policyId + token.assetName}
                      data-testid="deposit-unlisted-option">
                      {assetNameText(token.assetName) ?? (short(token.assetName, 6) || '(no name)')} · policy{' '}
                      {short(token.policyId, 6)} · {token.quantity.toString()} in wallet · not listed
                    </option>
                  ))}
                </optgroup>
              )}
            </select>
            <AssetCaption vault={vault} />
          </Field>
          {frozen && <ErrorBox>{describeCode('EXIT_MODE')}</ErrorBox>}
          {targetError && <ErrorBox>{targetError}</ErrorBox>}
          {vault && !vault.depositsEnabled && (
            <ErrorBox>Deposits of {vaultLabel(vault)} are paused ({vault.status}). {describeCode('DEPOSITS_PAUSED')}</ErrorBox>
          )}
          {notes.map(([label, text]) => (
            <div key={label} role="note" data-testid="deposit-held-warning"
              className="flex gap-2 rounded-xl border border-amber/30 bg-amber/5 px-3 py-2 text-xs text-muted">
              <Hourglass size={14} className="mt-0.5 shrink-0 text-amber" /><span><b className="text-ink">{label}.</b> {text}</span>
            </div>
          ))}
          <Field label="Amount" hint={vault?.asset.ada ? 'Converted at lovelace\'s 6 decimals.'
            : asset ? 'In base units: an unlisted token has no registry decimals.' : undefined}>
            <AmountInput value={amount} onChange={setAmount} ticker={vault ? inputTicker(vault) : ''} placeholder="10"
              disabled={action.busy} data-testid="deposit-amount" />
          </Field>
          {vault && !vault.asset.ada && (
            <Field label="Lovelace sent with the token" hint={MIN_ADA_HINTS[outcome?.kind ?? 'CREDITED']}>
              <input className={`${inputClass} font-mono`} inputMode="numeric" value={lovelace} disabled={action.busy}
                onChange={(event) => setLovelace(event.target.value)} data-testid="deposit-lovelace" />
            </Field>
          )}
          <div className="flex gap-2 rounded-xl border border-lime/20 bg-lime/5 px-3 py-2 text-xs text-muted">
            <Info size={14} className="mt-0.5 shrink-0 text-lime" />
            <span>The node builds the transaction from your wallet's UTxOs, but this client decodes it and refuses it
              unless it spends only your UTxOs, pays exactly this vault with your deposit datum, returns the rest to
              you and pays at most the configured fee. You review the decoded values before the wallet signs.</span>
          </div>
          {step && <p className="text-sm text-muted" role="status" data-testid="deposit-step">{step}</p>}
          {action.error && <ErrorBox data-testid="action-error">{action.error}</ErrorBox>}
        </form>
      )}
    </Modal>
  );
}

/** A deposit from submission to its ledger record; polls until the record exists (or the deadline passes). */
export function DepositTracker({ item, testId, compact }: { item: DepositSubmitted; testId: string; compact?: boolean }) {
  const { api, config, info, now } = usePayments();
  const record = useQuery({ ...depositQuery(api!, item), enabled: !!api });
  const deposit = record.data?.deposit;
  const late = !deposit && now > item.submittedAtMs + DEPOSIT_DEADLINE_MS;
  const decimals = info?.vaults.find((vault) => vault.vaultId === item.vaultId)?.decimals ?? 0;
  const vault = info?.vaults.find((entry) => entry.vaultId === item.vaultId);
  const credited = deposit?.status === 'CREDITED';
  const held = deposit?.reason === 'PENDING_LISTING';
  // W22: with the current registry, an unlisted token that can never be listed is release-only.
  const tracked = info?.vaults.find((entry) => entry.vaultId === item.vaultId);
  const never = held && info && !tracked && item.asset ? neverListable(info, item.asset) : null;
  const recovery = info && deposit && !credited
    ? recoveryText(info, deposit, tracked && tracked.kind !== 'LANE' ? 'DEDICATED' : 'OPEN') : null;
  const steps: Step[] = [
    { label: 'Signed', state: 'done' },
    { label: 'On Cardano', state: 'done' },
    { label: held ? 'Held' : deposit && !credited ? deposit.status.toLowerCase() : 'Credited',
      state: credited || held ? 'done' : deposit ? 'failed' : late ? 'todo' : 'active' },
  ];
  const link = explorerLink(config?.explorerTxUrl ?? '', item.txId);
  const text = credited ? `CREDITED ${formatUnits(deposit.creditedAmount, decimals)} ${vault ? vaultLabel(vault) : ''}`.trim()
    : never ? `HELD (PENDING_LISTING), release only: this token can never be listed here (${never})`
    : held && info?.exitMode?.frozen ? 'HELD (PENDING_LISTING): exit mode is recorded, so it is refunded on L1'
    : held ? 'HELD (PENDING_LISTING): claim it under Held deposits once the token is listed and creditable'
    : deposit ? `${deposit.status} (${deposit.reason})`
      : late ? 'not credited within 10 minutes; check the deposit record later'
        : 'waiting for L1 stability and the next app-ledger block…';
  return (
    <div className="space-y-3">
      {!compact && <div className="text-sm">Deposit of <b>{item.label}</b> submitted.</div>}
      <Stepper steps={steps} />
      <p className={credited ? 'text-sm font-semibold text-accent-strong' : held ? 'text-sm text-amber'
        : deposit ? 'text-sm text-rose' : 'text-sm text-muted'}
        data-testid={testId} aria-live="polite">{text}</p>
      {recovery && <p className="text-xs text-muted" data-testid="deposit-recovery">{recovery}</p>}
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-[11px] text-faint" data-testid="deposit-tx">
        <span>L1 tx <span className="font-mono">{short(item.txId, 10)}</span>#{item.outputIndex}</span>
        {link && <a href={link} target="_blank" rel="noreferrer" className="inline-flex items-center gap-1 text-accent-strong hover:underline">
          view on explorer <ExternalLink size={11} /></a>}
      </div>
    </div>
  );
}
