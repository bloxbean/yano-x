/**
 * Wallet proof saving (ADR-059 D8g §7, design §2.1, R12, R17): after each new anchor, the client saves, at that
 * anchor's height, the proofs the holder's exits need, the same set FrozenSnapshotPlan names:
 *   - the holder's exit leaves (each vault or lane where the account holds a balance);
 *   - the RESERVED claims paying the holder (the claim leaf and its status);
 *   - the record, or the verified absence, of every deposit-shaped output at each vault where the holder has a
 *     balance (other users' credited deposits included: a BalanceExit may first need to Accept them by proof), and of
 *     every deposit-shaped output refundable to the holder's key anywhere.
 * Every proof is checked here against the anchored root (inclusion or absence, MPF) before anything is written, and
 * nothing is written if one fails. The file is the exit app's snapshot format (version 1, mode ANCHORED), so the exit
 * app reads an exported file as a proof source. It holds public data only: no seed, key or credential.
 *
 * The anchored root is the one the node reports as L1-confirmed; this client does not read L1. The exit app checks
 * every saved proof again against the root it reads from L1 when the proofs are used.
 */
import type { AccountView, Info, PaymentsApi, WithdrawalView } from './api';
import { readAll } from './cbor';
import { depositKeyHex } from './explorer';
import { fromHex } from './hex';
import { depositId } from './lanes';
import { verifyMpfExclusion, verifyMpfInclusion } from './mpf';

export const MAX_SAVED_PROOFS = 2_000;
/** Outputs read per vault address; a vault with more is saved in part, and the notes say so. */
export const MAX_OUTPUTS_PER_VAULT = 500;
export const MAX_SAVED_BYTES = 4 * 1024 * 1024;

/** One output at a vault address, as a Blockfrost-compatible L1 API lists it. */
export interface VaultOutput {
  txId: string;
  index: number;
  /** The inline datum, hex; null when the output has none. */
  datumHex: string | null;
  /** Token units it carries (policy id ‖ asset name hex); lovelace is not listed. */
  units: string[];
}

/** The anchor the proofs are saved under. */
export interface AnchorPoint {
  height: number;
  stateRoot: string;
  transactionHash?: string;
  l1Slot?: number;
}

/** A node's proof envelope for one key at one height, exactly as the state proof route answers it. */
export interface ProofEnvelope {
  key: string;
  presence: 'PRESENT' | 'ABSENT';
  valueHex?: string | null;
  committedHeight: number;
  stateRoot: string;
  proofWireHex: string;
  [field: string]: unknown;
}

/** The exit app's snapshot file (version 1, mode ANCHORED), with what the client adds for the user. */
export interface SavedProofs {
  version: 1;
  mode: 'ANCHORED';
  height: number;
  stateRoot: string;
  proofs: Record<string, ProofEnvelope>;
  /** Saved RESERVED claims: claim id → the asset unit of its vault or lane. */
  claims: Record<string, string>;
  requests: Record<string, string>;
  source: 'payments-client';
  chainId: string;
  accountIds: string[];
  anchor: { transactionHash?: string; l1Slot?: number };
  savedAtMs: number;
  /** What could not be saved, in plain words. */
  notes: string[];
}

/** One key to prove, and why. */
export interface PlannedKey {
  keyHex: string;
  what: string;
  claim?: { claimId: string; unit: string };
}

/** A deposit-shaped output to resolve to its record key (through the payments API's deposit route). */
export interface PlannedDeposit {
  scope: string;
  txId: string;
  index: number;
  what: string;
}

/** True when an inline datum is deposit-shaped: Plutus constructor 0 (VaultOutputShape.classify / classifyOpen). */
export function depositShaped(datumHex: string | null): boolean {
  if (!datumHex) return false;
  try {
    const item = readAll(fromHex(datumHex));
    if (item.kind !== 'tag') return false;
    if (item.tag === 121n) return true;
    return item.tag === 102n && item.item.kind === 'array' && item.item.items[0]?.kind === 'uint'
      && item.item.items[0].value === 0n;
  } catch {
    return false;
  }
}

/** Whether a deposit datum names one of the holder's key hashes (as its refund key or beneficiary). */
function namesKey(datumHex: string | null, keyHashes: string[]): boolean {
  if (!datumHex) return false;
  const datum = datumHex.toLowerCase();
  return keyHashes.some((key) => datum.includes(`581c${key.toLowerCase()}`));
}

export interface PlanInput {
  info: Info;
  accounts: AccountView[];
  /** The holder's payment key hashes (the wallet's), which claims and refunds are matched by. */
  keyHashes: string[];
  /** The RESERVED claims of the holder's accounts. */
  reserved: WithdrawalView[];
  /** The outputs at each dedicated vault's address (by vault id), and at the open vault's (key "open"). */
  outputs: Map<string, VaultOutput[]>;
}

/** The keys FrozenSnapshotPlan names for these holders, and the deposits to resolve. Pure. */
export function exitProofPlan(input: PlanInput): { keys: PlannedKey[]; deposits: PlannedDeposit[] } {
  const keys = new Map<string, PlannedKey>();
  const deposits = new Map<string, PlannedDeposit>();
  const add = (key: PlannedKey) => { if (!keys.has(key.keyHex)) keys.set(key.keyHex, key); };
  const held = new Set<string>();
  const unitOf = (vaultId: string) => input.info.vaults.find((vault) => vault.vaultId === vaultId)?.asset.unit;
  for (const account of input.accounts) {
    for (const balance of account.balances) {
      held.add(balance.vaultId);
      add({ keyHex: balance.proof.keyHex, what: `the exit leaf of account ${account.accountId} in ${balance.vaultId}` });
    }
  }
  for (const claim of input.reserved) {
    if (claim.status !== 'RESERVED') continue;
    const unit = claim.asset?.unit ?? unitOf(claim.vaultId);
    claim.proofs.forEach((proof, i) => add({ keyHex: proof.keyHex, what: `claim ${claim.claimId}${i ? ' status' : ''}`,
      ...(i === 0 && unit ? { claim: { claimId: claim.claimId, unit } } : {}) }));
  }
  for (const vault of input.info.vaults.filter((v) => v.kind !== 'LANE')) {
    for (const out of (input.outputs.get(vault.vaultId) ?? []).filter((o) => depositShaped(o.datumHex))) {
      if (held.has(vault.vaultId) || namesKey(out.datumHex, input.keyHashes)) {
        deposits.set(`${out.txId}#${out.index}`, { scope: vault.vaultId, txId: out.txId, index: out.index,
          what: `deposit ${out.txId}#${out.index} at vault ${vault.vaultId}` });
      }
    }
  }
  const open = input.info.openVault;
  if (open) {
    const heldLanes = new Set(input.info.vaults.filter((v) => v.kind === 'LANE' && held.has(v.vaultId))
      .map((v) => v.asset.unit));
    for (const out of (input.outputs.get('open') ?? []).filter((o) => depositShaped(o.datumHex))) {
      if (out.units.some((unit) => heldLanes.has(unit)) || namesKey(out.datumHex, input.keyHashes)) {
        deposits.set(`${out.txId}#${out.index}`, { scope: open.openVaultId, txId: out.txId, index: out.index,
          what: `deposit ${out.txId}#${out.index} at the open vault` });
      }
    }
  }
  return { keys: [...keys.values()], deposits: [...deposits.values()] };
}

/** Why {@code envelope} is not a proof of {@code keyHex} at the anchor, or null when it verifies there. */
export function envelopeMismatch(envelope: ProofEnvelope, keyHex: string, anchor: AnchorPoint): string | null {
  try {
    if (envelope.key !== keyHex) return 'the proof is for another key';
    if (envelope.committedHeight !== anchor.height) return `the proof is at height ${envelope.committedHeight}`;
    if (envelope.stateRoot !== anchor.stateRoot) return 'the proof is under another root';
    const root = fromHex(anchor.stateRoot, 32);
    const key = fromHex(keyHex);
    const wire = fromHex(envelope.proofWireHex);
    if (envelope.presence === 'PRESENT') {
      if (typeof envelope.valueHex !== 'string') return 'an inclusion proof without its value';
      return verifyMpfInclusion(root, key, fromHex(envelope.valueHex), wire) ? null : 'the inclusion proof fails';
    }
    if (envelope.presence === 'ABSENT') return verifyMpfExclusion(root, key, wire) ? null : 'the absence proof fails';
    return `unknown presence ${String(envelope.presence)}`;
  } catch {
    return 'the proof is malformed';
  }
}

/** The reads proof saving needs; the payments API and an L1 reader in service, fakes in tests. */
export interface SaveSources {
  anchor(): Promise<AnchorPoint | null>;
  account(accountId: string): Promise<AccountView>;
  withdrawals(accountId: string): Promise<WithdrawalView[]>;
  /** The deposit record key of a deposit-shaped output, or null when the API cannot name it. */
  depositKey(scope: string, txId: string, index: number): Promise<string | null>;
  outputsAt(address: string): Promise<VaultOutput[]>;
  proof(keyHex: string, height: number): Promise<ProofEnvelope>;
  now(): number;
}

/**
 * Builds and verifies the holder's exit proofs at the latest anchor. Throws when any proof fails to verify (nothing
 * is saved then); returns null when there is no anchor yet.
 */
export async function buildSavedProofs(info: Info, accountIds: string[], keyHashes: string[],
                                       sources: SaveSources): Promise<SavedProofs | null> {
  const anchor = await sources.anchor();
  if (!anchor) return null;
  const notes: string[] = [];
  const accounts = await Promise.all(accountIds.map((id) => sources.account(id)));
  const reserved = (await Promise.all(accountIds.map((id) => sources.withdrawals(id)))).flat()
    .filter((claim) => claim.status === 'RESERVED');
  const outputs = new Map<string, VaultOutput[]>();
  const read = async (key: string, address: string) => {
    const list = await sources.outputsAt(address);
    if (list.length > MAX_OUTPUTS_PER_VAULT) notes.push(`only ${MAX_OUTPUTS_PER_VAULT} outputs of ${address} were read`);
    outputs.set(key, list.slice(0, MAX_OUTPUTS_PER_VAULT));
  };
  for (const vault of info.vaults.filter((v) => v.kind !== 'LANE')) await read(vault.vaultId, vault.address);
  if (info.openVault) await read('open', info.openVault.address);
  const plan = exitProofPlan({ info, accounts, keyHashes, reserved, outputs });
  const keys = [...plan.keys];
  for (const deposit of plan.deposits) {
    let key = await sources.depositKey(deposit.scope, deposit.txId, deposit.index);
    if (key === null && !info.componentId) key = depositKeyHex(depositId(deposit.scope, deposit.txId, deposit.index));
    if (key === null) {
      notes.push(`${deposit.what}: its record key could not be named, so its absence is not saved`);
      continue;
    }
    if (!keys.some((planned) => planned.keyHex === key)) keys.push({ keyHex: key, what: deposit.what });
  }
  if (keys.length > MAX_SAVED_PROOFS) {
    throw new Error(`${keys.length} proofs exceed the ${MAX_SAVED_PROOFS} this client saves; use the exit app or`
      + ' gw frozen-snapshot');
  }
  const proofs: Record<string, ProofEnvelope> = {};
  const claims: Record<string, string> = {};
  for (const planned of keys) {
    const envelope = await sources.proof(planned.keyHex, anchor.height);
    const mismatch = envelopeMismatch(envelope, planned.keyHex, anchor);
    if (mismatch) throw new Error(`${planned.what}: ${mismatch}; nothing was saved`);
    proofs[planned.keyHex] = envelope;
    if (planned.claim && envelope.presence === 'PRESENT') claims[planned.claim.claimId] = planned.claim.unit;
  }
  return { version: 1, mode: 'ANCHORED', height: anchor.height, stateRoot: anchor.stateRoot, proofs, claims,
    requests: {}, source: 'payments-client', chainId: info.chainId, accountIds: [...accountIds],
    anchor: { transactionHash: anchor.transactionHash, l1Slot: anchor.l1Slot }, savedAtMs: sources.now(), notes };
}

// ------------------------------------------------------------------ service sources

/** Blockfrost-compatible outputs at an address (a Yano node's /api/v1 serves them), bounded. */
export async function blockfrostOutputs(base: string, address: string,
                                        fetcher: typeof fetch = fetch): Promise<VaultOutput[]> {
  const out: VaultOutput[] = [];
  for (let page = 1; page <= Math.ceil((MAX_OUTPUTS_PER_VAULT + 1) / 100); page++) {
    const response = await fetcher(`${base.replace(/\/$/, '')}/addresses/${encodeURIComponent(address)}/utxos`
      + `?count=100&page=${page}`);
    if (response.status === 404) break;
    if (!response.ok) throw new Error(`the L1 API answered ${response.status} for ${address}`);
    const rows = await response.json() as { tx_hash?: unknown; output_index?: unknown; inline_datum?: unknown;
      amount?: { unit?: unknown }[] }[];
    if (!Array.isArray(rows)) throw new Error('the L1 API answered something else than a list');
    for (const row of rows) {
      if (typeof row.tx_hash !== 'string' || !/^[0-9a-f]{64}$/.test(row.tx_hash) || !Number.isSafeInteger(row.output_index)) continue;
      out.push({ txId: row.tx_hash, index: row.output_index as number,
        datumHex: typeof row.inline_datum === 'string' && /^[0-9a-f]+$/.test(row.inline_datum) ? row.inline_datum : null,
        units: (row.amount ?? []).map((a) => String(a.unit)).filter((unit) => unit !== 'lovelace') });
    }
    if (rows.length < 100) break;
  }
  return out;
}

/** The sources over the payments API and an L1 API base. */
export function apiSources(api: PaymentsApi, l1Base: string): SaveSources {
  return {
    anchor: async () => {
      const commitment = await api.anchorCommitment();
      return commitment ? { height: commitment.anchoredHeight, stateRoot: commitment.stateRoot,
        transactionHash: commitment.transactionHash, l1Slot: commitment.l1Slot } : null;
    },
    account: (id) => api.account(id),
    withdrawals: async (id) => (await api.withdrawals(id)).withdrawals,
    depositKey: async (scope, txId, index) => {
      try {
        const lookup = await api.deposit(scope, txId, index);
        return lookup.proof?.keyHex ?? null;
      } catch {
        return null;
      }
    },
    outputsAt: (address) => blockfrostOutputs(l1Base, address),
    proof: (keyHex, height) => api.stateProof(keyHex, height) as Promise<ProofEnvelope>,
    now: () => Date.now(),
  };
}

// ------------------------------------------------------------------ browser storage

const storageKey = (chainId: string, accountId: string) => `yano-x.exit-proofs.${chainId}.${accountId}`;
const enabledKey = (chainId: string) => `yano-x.exit-proofs.enabled.${chainId}`;

/** Proof saving is on unless the user turned it off for this chain. */
export function savingEnabled(chainId: string): boolean {
  try {
    return globalThis.localStorage?.getItem(enabledKey(chainId)) !== 'off';
  } catch {
    return true;
  }
}

export function setSavingEnabled(chainId: string, enabled: boolean): void {
  try {
    globalThis.localStorage?.setItem(enabledKey(chainId), enabled ? 'on' : 'off');
  } catch {
    // Storage unavailable: the choice lasts for this page only.
  }
}

export function loadSavedProofs(chainId: string, accountId: string): SavedProofs | null {
  try {
    const text = globalThis.localStorage?.getItem(storageKey(chainId, accountId));
    if (!text) return null;
    const saved = JSON.parse(text) as SavedProofs;
    return saved?.version === 1 && saved.mode === 'ANCHORED' ? saved : null;
  } catch {
    return null;
  }
}

/** Keeps the latest set only; refuses one larger than the browser budget (export it instead). */
export function storeSavedProofs(saved: SavedProofs, accountId: string): void {
  const text = JSON.stringify(saved);
  if (text.length > MAX_SAVED_BYTES) {
    throw new Error(`the proofs take ${Math.ceil(text.length / 1024)} KiB, more than this browser keeps; export them`);
  }
  globalThis.localStorage?.setItem(storageKey(saved.chainId, accountId), text);
}

export const savedFileName = (saved: SavedProofs): string =>
  `exit-proofs-${saved.chainId}-h${saved.height}.json`;

