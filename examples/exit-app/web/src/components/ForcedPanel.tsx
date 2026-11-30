import { Megaphone } from 'lucide-react';
import { useMemo, useState } from 'react';
import { displayAddress, paymentKeyHash } from '../lib/address';
import type { Exit, ManifestResponse } from '../lib/api';
import type { FlowInput } from '../lib/flow';
import { fromHex, toHex } from '../lib/hex';
import { accountId, PAYMENT_KEY, STAKE_KEY } from '../lib/ids';
import { enterpriseAddress } from '../lib/ownership';
import type { ForcedRequestSpec } from '../lib/plutus';
import { Button, Card, ErrorBox, Field, inputClass } from '../ui';
import { ExitCard } from './Exits';

export interface WalletKeys {
  /** Wallet addresses (hex) a payout may go to. */
  addresses: string[];
  paymentKeys: string[];
  stakeKeys: string[];
}

/** The manifest's vault ids, for the vault picker; any 32-byte id may also be typed. */
export function manifestVaults(manifest: ManifestResponse): { vaultId: string; label: string }[] {
  const vaults = Array.isArray(manifest.vaults) ? manifest.vaults as Record<string, unknown>[] : [];
  return vaults.filter((v) => typeof v?.vaultId === 'string' && /^[0-9a-f]{64}$/i.test(v.vaultId as string))
    .map((v) => ({ vaultId: (v.vaultId as string).toLowerCase(),
      label: `${String(v.kind ?? 'vault').toLowerCase()}${v.unit ? ` · ${String(v.unit).slice(0, 16)}` : ''}` }));
}

/**
 * The forced request form (NORMAL mode, censorship path): a forced withdrawal or a D18 release posted on L1. The
 * page keeps exactly what was entered and checks the inbox datum against it (rule 11). The held deposits the
 * builder found are offered for a forced release; old requests to burn are listed below the form.
 */
export function ForcedPanel({ manifest, networkId, keys, extraAccountIds, releases = [], burns, now, onAct }: {
  manifest: ManifestResponse; networkId: number; keys: WalletKeys | null; extraAccountIds: string[];
  releases?: Exit[]; burns: Exit[]; now: number; onAct: (input: FlowInput) => void;
}) {
  const [kind, setKind] = useState<'FORCED_WITHDRAW' | 'FORCED_RELEASE'>('FORCED_WITHDRAW');
  const [account, setAccount] = useState('');
  const [vaultId, setVaultId] = useState('');
  const [amount, setAmount] = useState('');
  const [all, setAll] = useState(false);
  const [recipient, setRecipient] = useState('');
  const [error, setError] = useState<string | null>(null);
  const vaults = useMemo(() => manifestVaults(manifest), [manifest]);
  const accounts = useMemo(() => {
    if (!keys) return [];
    return [...keys.paymentKeys.map((k) => ({ id: accountId(PAYMENT_KEY, k), label: `payment key ${k.slice(0, 8)}…` })),
      ...keys.stakeKeys.map((k) => ({ id: accountId(STAKE_KEY, k), label: `stake key ${k.slice(0, 8)}…` })),
      ...extraAccountIds.map((id) => ({ id, label: 'entered' }))];
  }, [keys, extraAccountIds]);

  /**
   * A held deposit's forced release, from a discovered card. The card is the builder's, so its account and requester
   * must be this wallet's before the page takes them as what the user asks for (rule 11 then checks the datum).
   */
  const release = (exit: Exit) => {
    setError(null);
    const { accountId: account0, depositId, requesterKeyHash } = exit.action as Record<string, unknown>;
    const requester = String(requesterKeyHash ?? '').toLowerCase();
    const accountIdHex = String(account0 ?? '').toLowerCase();
    const deposit = String(depositId ?? '').toLowerCase();
    if (!keys || !keys.paymentKeys.includes(requester)) {
      setError('This release would be signed by a key that is not this wallet\'s; it is not offered.');
      return;
    }
    if (!accounts.some((a) => a.id === accountIdHex)) {
      setError('This release names an account that is not this wallet\'s; it is not offered.');
      return;
    }
    if (!/^[0-9a-f]{64}$/.test(deposit)) {
      setError('This release names no deposit id.');
      return;
    }
    const spec: ForcedRequestSpec = { accountId: accountIdHex, vaultId: deposit, amount: null,
      requesterKeyHash: requester, recipient: toHex(enterpriseAddress(requester, networkId)) };
    onAct({ action: { kind: 'FORCED_RELEASE', accountId: accountIdHex, depositId: deposit,
      requesterKeyHash: requester }, request: spec, title: 'Forced deposit release' });
  };

  const submit = () => {
    setError(null);
    try {
      if (!keys || keys.paymentKeys.length === 0) throw new Error('Connect a wallet with a payment key first.');
      const accountIdHex = account || accounts[0]?.id;
      if (!accountIdHex) throw new Error('Choose the account.');
      const target = (vaultId || vaults[0]?.vaultId || '').trim().toLowerCase();
      if (!/^[0-9a-f]{64}$/.test(target)) throw new Error(`Enter the ${kind === 'FORCED_RELEASE' ? 'deposit' : 'vault'} id (64 hex characters).`);
      // The request is funded and signed by the wallet's first payment key (the change address's, when it has one).
      const requester = keys.paymentKeys[0];
      let spec: ForcedRequestSpec;
      if (kind === 'FORCED_RELEASE') {
        spec = { accountId: accountIdHex, vaultId: target, amount: null, requesterKeyHash: requester,
          recipient: toHex(enterpriseAddress(requester, networkId)) };
      } else {
        const to = recipient || keys.addresses[0];
        if (!to || paymentKeyHash(fromHex(to)) === null) throw new Error('Choose one of your addresses as recipient.');
        let quantity: bigint | null = null;
        if (!all) {
          if (!/^\d+$/.test(amount.trim()) || BigInt(amount.trim()) <= 0n) {
            throw new Error('Enter the amount in base units (a whole number), or tick ALL.');
          }
          quantity = BigInt(amount.trim());
        }
        spec = { accountId: accountIdHex, vaultId: target, amount: quantity, recipient: to, requesterKeyHash: requester };
      }
      const action = kind === 'FORCED_RELEASE'
        ? { kind, accountId: spec.accountId, depositId: spec.vaultId, requesterKeyHash: requester }
        : { kind, accountId: spec.accountId, vaultId: spec.vaultId, amount: spec.amount === null ? 'ALL'
          : spec.amount.toString(), recipient: spec.recipient, requesterKeyHash: requester };
      onAct({ action, request: spec, title: kind === 'FORCED_RELEASE' ? 'Forced deposit release' : 'Forced withdrawal' });
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : String(failure));
    }
  };

  return (
    <Card className="space-y-3 p-4" data-testid="forced">
      <div className="flex items-center gap-2">
        <Megaphone size={18} className="text-accent" />
        <h2 className="text-base font-semibold">Forced request</h2>
      </div>
      <p className="text-xs text-muted">If the operators ignore your withdrawal, post it on Cardano. They must process it
        in time, or anyone may put the vault into exit mode. The request locks a little ADA in the inbox, which you
        get back when you burn it.</p>
      <div className="grid gap-3 sm:grid-cols-2">
        <Field label="Request">
          <select className={inputClass} value={kind} data-testid="forced-kind"
            onChange={(event) => setKind(event.target.value as typeof kind)}>
            <option value="FORCED_WITHDRAW">Withdraw a balance</option>
            <option value="FORCED_RELEASE">Release a held deposit</option>
          </select>
        </Field>
        <Field label="Account">
          <select className={inputClass} value={account} data-testid="forced-account"
            onChange={(event) => setAccount(event.target.value)}>
            {accounts.map((a) => <option key={a.id} value={a.id}>{a.id.slice(0, 12)}… ({a.label})</option>)}
          </select>
        </Field>
        <Field label={kind === 'FORCED_RELEASE' ? 'Deposit id' : 'Vault or lane id'}>
          <input className={inputClass} list="forced-vaults" value={vaultId} data-testid="forced-vault"
            placeholder={vaults[0]?.vaultId ?? '64 hex characters'} onChange={(event) => setVaultId(event.target.value)} />
          <datalist id="forced-vaults">{vaults.map((v) => <option key={v.vaultId} value={v.vaultId}>{v.label}</option>)}
          </datalist>
        </Field>
        {kind === 'FORCED_WITHDRAW' && (<>
          <Field label="Amount (base units)">
            <input className={inputClass} inputMode="numeric" value={amount} disabled={all} data-testid="forced-amount"
              onChange={(event) => setAmount(event.target.value)} />
            <label className="mt-1 flex items-center gap-2 text-xs text-muted">
              <input type="checkbox" checked={all} onChange={(event) => setAll(event.target.checked)}
                data-testid="forced-all" /> ALL of it
            </label>
          </Field>
          <Field label="Pay to" className="sm:col-span-2">
            <select className={inputClass} value={recipient} data-testid="forced-recipient"
              onChange={(event) => setRecipient(event.target.value)}>
              {(keys?.addresses ?? []).map((a) => <option key={a} value={a}>{displayAddress(fromHex(a))}</option>)}
            </select>
          </Field>
        </>)}
      </div>
      {error && <ErrorBox>{error}</ErrorBox>}
      <Button onClick={submit} disabled={!keys} data-testid="forced-submit">Review the request</Button>
      {releases.length > 0 && (
        <div className="space-y-2 pt-2" data-testid="group-FORCED_RELEASE">
          <h3 className="text-sm font-semibold">Your held deposits</h3>
          <p className="text-xs text-muted">The ledger holds these deposits. Ask on Cardano for their release; once
            released, take the refund above.</p>
          {releases.map((exit) => <ExitCard key={exit.id} exit={exit} now={now} canAct={!!keys} onAct={release} />)}
        </div>
      )}
      {burns.length > 0 && (
        <div className="space-y-2 pt-2" data-testid="group-FORCED_BURN">
          <h3 className="text-sm font-semibold">Your old requests</h3>
          {burns.map((exit) => <ExitCard key={exit.id} exit={exit} now={now} canAct={!!keys}
            onAct={(e) => onAct({ action: e.action, exit: e, title: 'Burn an old forced request' })} />)}
        </div>
      )}
    </Card>
  );
}
