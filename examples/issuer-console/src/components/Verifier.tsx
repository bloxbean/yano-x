/**
 * The verifier's page (ADR-066 D6a): a trusted KYC verifier connects its single-key wallet, writes an attestation or a
 * revocation for an account, signs it with CIP-30 signData and submits it on asset-payments.kyc.
 *
 * The verifier's own record of the check (free text or a file) is hashed here with blake2b-256 and never leaves the
 * browser: the ledger stores only the account, the verifier, seq, the dates and that hash (I65).
 */
import { useQuery } from '@tanstack/react-query';
import clsx from 'clsx';
import { BadgeCheck, FileUp, PenLine, Send, ShieldOff, Wallet } from 'lucide-react';
import { useRef, useState } from 'react';
import { composeAttestation, submitAttestation } from '../flows';
import { short } from '../lib/display';
import { errorMessage } from '../lib/errors';
import { toHex } from '../lib/hex';
import { claimsHash, decodeAttestationBody } from '../lib/kyc';
import { connectWallet, signBody, type ConnectedWallet, type WalletDescriptor, type WalletKey } from '../lib/wallet';
import { useConsole } from '../state';
import { Badge, Button, Card, ErrorBox, Facts, Field, inputClass, Mono } from '../ui';
import { AccountIds, useResolved } from './Fields';
import { WalletPicker } from './WalletPicker';

const DAY_MS = 86_400_000;

function dateInput(ms: number): string {
  return new Date(ms).toISOString().slice(0, 10);
}

export function VerifierPage() {
  const { api, info, wallets, rescanWallets, walletSdkError } = useConsole();
  const [picker, setPicker] = useState(false);
  const [wallet, setWallet] = useState<ConnectedWallet | null>(null);
  const [signer, setSigner] = useState<WalletKey | null>(null);
  const [accountText, setAccountText] = useState('');
  const [revoke, setRevoke] = useState(false);
  const [expires, setExpires] = useState(() => dateInput(Date.now() + 365 * DAY_MS));
  const [seqText, setSeqText] = useState('');
  const [record, setRecord] = useState<{ name: string; hash: string } | null>(null);
  const [notes, setNotes] = useState('');
  const [body, setBody] = useState<Uint8Array | null>(null);
  const [signature, setSignature] = useState<{ coseSign1Hex: string; coseKeyHex: string } | null>(null);
  const [submitted, setSubmitted] = useState<{ seq: bigint; account: string } | null>(null);
  const [busy, setBusy] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const file = useRef<HTMLInputElement>(null);
  const networkId = info?.intentDomain.addressNetworkId ?? 0;
  const resolved = useResolved(accountText, networkId);
  const accountId = resolved.account?.accountId ?? null;
  const verifiers = useQuery({ queryKey: ['kyc-verifiers', api?.chainId, 0], queryFn: () => api!.kycVerifiers(0),
    enabled: !!api });
  const kyc = useQuery({ queryKey: ['account-kyc', api?.chainId, accountId], queryFn: () => api!.accountKyc(accountId!),
    enabled: !!api && !!accountId, refetchInterval: submitted ? 2_000 : 15_000 });
  const account = useQuery({ queryKey: ['account', api?.chainId, accountId], queryFn: () => api!.account(accountId!),
    enabled: !!api && !!accountId });
  if (!api || !info) return null;

  const known = signer ? verifiers.data?.verifiers.find((entry) => entry.verifier === signer.keyHash) : undefined;
  // The stored entry of this (account, verifier) pair: the same entry serves every asset that trusts the verifier.
  const stored = signer ? kyc.data?.assets.flatMap((asset) => asset.attestations)
    .find((entry) => entry.verifier === signer.keyHash && entry.seq !== undefined) : undefined;
  const nextSeq = BigInt((stored?.seq ?? 0) + 1);
  const seq = seqText.trim() ? (/^\d+$/.test(seqText.trim()) ? BigInt(seqText.trim()) : -1n) : nextSeq;
  const expiresAtMs = revoke ? 0n : BigInt(Date.parse(`${expires}T00:00:00Z`) || 0);
  const claims = record?.hash ?? (notes.trim() ? claimsHash(notes) : null);
  const recorded = submitted && stored && BigInt(stored.seq ?? 0) >= submitted.seq;
  const problem = !signer ? 'Connect the verifier\'s wallet and pick its key.'
    : !accountId ? (resolved.problem ?? 'Enter the account.')
      : account.data && !account.data.registered ? 'The account is not registered: attestations are accepted only for '
        + 'registered accounts (UNKNOWN_ACCOUNT).'
        : seq < 0n ? 'seq is a whole number.'
          : seq <= BigInt(stored?.seq ?? 0) && stored ? `seq must be greater than the stored ${stored.seq} (STALE_SEQ).`
            : !revoke && expiresAtMs <= BigInt(Date.now()) ? 'The expiry must be in the future.'
              : !claims ? 'Add the verifier\'s record (text or a file) to hash.' : null;

  const run = async (label: string, action: () => Promise<void>) => {
    setBusy(label);
    setError(null);
    try {
      await action();
    } catch (failure) {
      setError(errorMessage(failure));
    } finally {
      setBusy(null);
    }
  };
  const connect = (descriptor: WalletDescriptor) => run('connect', async () => {
    setPicker(false);
    const connected = await connectWallet(descriptor, networkId);
    setWallet(connected);
    setSigner(connected.keys[0] ?? null);
  });
  const encode = () => run('encode', async () => {
    if (!signer || !accountId || !claims || !info.domainId) throw new Error('the attestation is incomplete');
    setSignature(null);
    setBody(await composeAttestation(api, { domainId: info.domainId, account: accountId, verifier: signer.keyHash,
      seq, issuedAtMs: BigInt(Date.now()), expiresAtMs, claimsHash: claims }));
  });
  const sign = () => run('sign', async () => {
    const result = await signBody(wallet!, signer!, body!);
    setSignature({ coseSign1Hex: result.signature, coseKeyHex: result.key });
  });
  const submit = () => run('submit', async () => {
    await submitAttestation(api, body!, signature!, networkId);
    const decoded = decodeAttestationBody(body!);
    setSubmitted({ seq: decoded.seq, account: decoded.account });
  });
  const decoded = body ? decodeAttestationBody(body) : null;

  return (
    <div className="grid gap-6 lg:grid-cols-[minmax(0,1.3fr)_minmax(0,1fr)]" data-testid="verifier-page">
      <Card className="space-y-4 p-5">
        <h2 className="flex items-center gap-2 text-lg font-semibold"><BadgeCheck size={18} className="text-accent" />
          Attest an account (KYC verifier)</h2>
        <p className="text-xs text-muted">A trusted verifier signs that an account passed its KYC check, until a date, or
          revokes that. One key per verifier; your review, including any maker-checker step, happens before you sign.</p>
        {!wallet ? (
          <Button variant="ghost" onClick={() => { rescanWallets(); setPicker(true); }} busy={busy === 'connect'}
            data-testid="verifier-connect"><Wallet size={14} /> Connect the verifier's wallet</Button>
        ) : (
          <Field label="Verifier key" hint="The key hash is the verifier the attestation names.">
            <select className={inputClass} value={signer?.keyHash ?? ''} data-testid="verifier-key"
              onChange={(event) => setSigner(wallet.keys.find((key) => key.keyHash === event.target.value) ?? null)}>
              {wallet.keys.map((key) => <option key={key.keyHash} value={key.keyHash}>{key.keyHash}</option>)}
            </select>
          </Field>
        )}
        {signer && (
          <div className="flex flex-wrap gap-1" data-testid="verifier-status">
            {known ? <Badge tone="accent">known verifier</Badge> : <Badge tone="rose">not a known verifier: the ledger
              writes nothing from it (UNKNOWN_VERIFIER)</Badge>}
            {known && (known.trustedBy.length ? <Badge tone="accent">trusted by {known.trustedBy.length} asset(s)</Badge>
              : <Badge tone="amber">trusted by no asset now: it can only update existing entries</Badge>)}
          </div>
        )}
        <Field label="Account" hint="An account id (bech32 or hex), or an address whose key opened it.">
          <input className={clsx(inputClass, 'font-mono')} value={accountText} spellCheck={false}
            onChange={(event) => setAccountText(event.target.value)} data-testid="verifier-account" />
        </Field>
        {resolved.problem && <p className="text-xs text-rose">{resolved.problem}</p>}
        {accountId && <div className="rounded-xl border border-line/70 bg-surface-2 px-3 py-2">
          <AccountIds accountId={accountId} networkId={networkId} testId="verifier-account-ids" />
          <p className="mt-1 text-[11px] text-faint" data-testid="verifier-stored">{stored
            ? `Stored from this verifier: seq ${stored.seq}, ${stored.revoked ? 'revoked'
              : `valid until ${new Date(stored.expiresAtMs ?? 0).toLocaleDateString()}`}.`
            : 'Nothing stored from this verifier for the account yet.'}</p>
        </div>}
        <div className="flex gap-4 text-sm">
          <label className="flex items-center gap-2"><input type="radio" checked={!revoke} onChange={() => setRevoke(false)}
            data-testid="kind-attest" /> Attest</label>
          <label className="flex items-center gap-2"><input type="radio" checked={revoke} onChange={() => setRevoke(true)}
            data-testid="kind-revoke" /> Revoke (expiresAtMs = 0)</label>
        </div>
        {!revoke && <Field label="Valid until (UTC date)">
          <input type="date" className={clsx(inputClass, 'max-w-[200px]')} value={expires}
            onChange={(event) => setExpires(event.target.value)} data-testid="verifier-expires" />
        </Field>}
        <Field label="seq" hint={`The verifier's sequence for this pair: greater than the stored one. Default ${nextSeq}.`}>
          <input className={clsx(inputClass, 'max-w-[140px] font-mono')} value={seqText} placeholder={String(nextSeq)}
            onChange={(event) => setSeqText(event.target.value)} inputMode="numeric" data-testid="verifier-seq" />
        </Field>
        <Field label="Your record of the check" hint="Hashed here (blake2b-256); the text or file never leaves this browser.">
          <textarea className={clsx(inputClass, 'min-h-[64px]')} value={notes} disabled={!!record}
            onChange={(event) => setNotes(event.target.value)} data-testid="verifier-notes"
            placeholder="e.g. your case reference and the documents you checked" />
        </Field>
        <div className="flex flex-wrap items-center gap-2 text-xs">
          <Button variant="subtle" onClick={() => file.current?.click()}><FileUp size={14} /> Hash a file instead</Button>
          {record && <span>{record.name} <button type="button" className="text-faint underline"
            onClick={() => setRecord(null)}>clear</button></span>}
          <input ref={file} type="file" className="hidden" data-testid="verifier-file" onChange={(event) => {
            const chosen = event.target.files?.[0];
            event.target.value = '';
            if (chosen) void chosen.arrayBuffer().then((buffer) => setRecord({ name: chosen.name,
              hash: claimsHash(new Uint8Array(buffer)) }));
          }} />
        </div>
        <div className="rounded-xl border border-line/70 bg-surface-2 px-3 py-2 text-[11px] text-faint" data-testid="claims">
          On the ledger: claims hash <Mono className="break-all text-[11px]" data-testid="claims-hash">{claims ?? '—'}</Mono>.
          No personal data goes on the ledger: only the account id, your key hash, seq, the dates and this hash.
        </div>
        {problem && <p className="text-xs text-faint" data-testid="verifier-problem">{problem}</p>}
        <Button onClick={() => void encode()} disabled={!!problem} busy={busy === 'encode'} data-testid="verifier-encode">
          {revoke ? <ShieldOff size={14} /> : <BadgeCheck size={14} />} Encode and review</Button>
      </Card>
      <div className="space-y-6">
        {decoded && (
          <Card className="space-y-3 p-5" data-testid="attestation-review">
            <h2 className="text-lg font-semibold">What you sign</h2>
            <Facts rows={[
              ['Kind', decoded.expiresAtMs === 0n ? 'Revocation' : 'Attestation'],
              ['Account', <AccountIds accountId={decoded.account} networkId={networkId} testId="attestation-account" />],
              ['Verifier (your key hash)', decoded.verifier],
              ['seq', decoded.seq.toString()],
              ['Issued', new Date(Number(decoded.issuedAtMs)).toISOString()],
              ['Valid until', decoded.expiresAtMs === 0n ? 'revoked (0)' : new Date(Number(decoded.expiresAtMs))
                .toISOString()],
              ['Claims hash', decoded.claimsHash],
              ['Chain domain', <span>{short(decoded.domainId)} <Badge tone={decoded.domainId === info.domainId ? 'accent'
                : 'rose'}>{decoded.domainId === info.domainId ? 'this chain' : 'another chain'}</Badge></span>],
            ]} data-testid="attestation-facts" />
            <details className="text-xs"><summary className="cursor-pointer">Body bytes</summary>
              <pre className="whitespace-pre-wrap break-all font-mono text-[11px] text-muted">{toHex(body!)}</pre></details>
            {!signature ? <Button onClick={() => void sign()} busy={busy === 'sign'} data-testid="verifier-sign">
              <PenLine size={14} /> Sign with key {short(signer?.keyHash ?? '', 6)}</Button>
              : !submitted ? <Button onClick={() => void submit()} busy={busy === 'submit'} data-testid="verifier-submit">
                <Send size={14} /> Check and submit</Button>
                : <div className="text-sm" data-testid="verifier-submitted">{recorded
                  ? <Badge tone="accent">Recorded: seq {stored?.seq}</Badge>
                  : <Badge>Submitted on asset-payments.kyc; waiting for its block…</Badge>}</div>}
          </Card>
        )}
        {error && <ErrorBox data-testid="verifier-error">{error}</ErrorBox>}
      </div>
      {picker && <WalletPicker wallets={wallets} sdkError={walletSdkError} onConnect={(descriptor) => void connect(descriptor)}
        onClose={() => setPicker(false)} />}
    </div>
  );
}
