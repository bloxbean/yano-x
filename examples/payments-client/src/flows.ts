/**
 * The client's actions, independent of the UI (#109 §3.1, ADR-059 D13/D14). Every app-ledger action is an
 * IntentEnvelopeV1 that this client encodes, cross-checks with the node's encoder, shows in a review, has signed with
 * CIP-30 signData (or a session key), pre-checks with the payments domain API and submits through the node's ordinary
 * message route. L1 deposits are built by the domain API, decoded and checked here, signed with signTx and submitted by
 * the wallet. The UI passes a {@link Reviewer} that shows the review sheet and resolves only when the user approves.
 */
import {
  ApiError, type AccountView, type ActionState, type AssetInstructions, type Balance, type Committed,
  type DepositLookup, type DepositRecordView, type GrantView, type HeldDeposit, type Info, type PaymentsApi,
  type ReceiptView, type VaultView
} from './lib/api';
import { formatUnits, toBaseUnits } from './lib/amounts';
import { addressToBech32 } from './lib/bech32';
import { batchLink, encodeBatchEnvelope, isComplete, openBatch, payerIndex, totalsOf, type SharedBatch } from './lib/batch';
import type { ClientConfig } from './lib/config';
import { detachSignature } from './lib/cose';
import { depositDatum, verifyDeposit, type DecodedDeposit } from './lib/deposit';
import { assetIdText, listingText, short, vaultLabel } from './lib/display';
import { describeCode } from './lib/errors';
import { assetView, depositId, laneId, openVaultId, payableRefundAddress, unitOf, type AssetRef } from './lib/lanes';
import type { Guidance } from './lib/recovery';
import { fromHex, randomBytes, toHex } from './lib/hex';
import { accountIdBech32, ownerAddress, parseAccountId, parseAddress, parseRecipient, recipientAccountId,
  shortId } from './lib/ids';
import { batchJson, batchMessage, bodyFromJson, credentialFromAddress, encodeEnvelope, INTENT_TOPIC, intentId, ownerMessage, PAYMENT_KEY,
  sessionMessage, type Action, type Authorizer, type Batch, type BatchSignature, type Credential, type IntentDomain }
  from './lib/intents';
import { proofMismatch, type Fact } from './lib/proof';
import { checkReceipt, receiptSource, STANDALONE_SOURCE, type ReceiptCheck } from './lib/receipts';

/** A receipt whose outcome proof verified here. */
export type VerifiedReceipt = Extract<ReceiptCheck, { ok: true }>;
import { recipientFields, recipientProblem, resolveRecipient, type ResolvedRecipient } from './lib/recipient';
import { deleteSession, generateSessionKey, isStale, listSessions, MAX_SESSION_VALIDITY_MS, saveSession,
  signWithSession, type StoredSession } from './lib/session';
import { ControlsRefusal, statusRefusal, transferRefusal, withdrawalRefusal } from './lib/controls';
import { assembleSignedTx } from './lib/tx';
import { addressBytes, signEnvelope, type ConnectedWallet } from './lib/wallet';

export type Field = [label: string, value: string];

export interface ReviewRequest {
  /** Owner intents and L1 deposits. Session payments are never reviewed: the user authorized them in advance. */
  kind: 'intent' | 'deposit';
  title: string;
  fields: Field[];
  /** The exact bytes the wallet signs: the envelope, or the unsigned transaction. */
  bytesHex: string;
}

/** Shows the review and resolves when the user approves; rejects (with Cancelled) otherwise. */
export type Reviewer = (request: ReviewRequest) => Promise<void>;

export interface FlowContext {
  config: ClientConfig;
  api: PaymentsApi;
  info: Info;
  wallet: ConnectedWallet;
  /** The account acted for: the credential's own, or one it owns after an owner rotation. */
  account: Credential;
  /** The connected wallet's credential. */
  credential: Credential;
  /** The account's latest view, for the ownership check (undefined while it loads). */
  view: AccountView | undefined;
  review: Reviewer;
}

export interface Submitted {
  intentId: string;
  action: Action;
  title: string;
  fields: Field[];
  notAfterMs: number;
  /** A batch's link with every signature collected so far, and whether it was submitted (ADR-078 D10). */
  batch?: { link: string; submitted: boolean };
  /** A revoke names its grant, so an accepted receipt can delete the local key. */
  grantId?: string;
  /** A claim or release names its deposit, so the activity can show the refund step (ADR-065 D9). */
  deposit?: { depositId: string; laneId: string; txId?: string; outputIndex?: number; asset?: AssetRef | null };
}

// ------------------------------------------------------------------ helpers

/** Whether the credential owns the account acted for (always, until the account is registered). */
export function ownsAccount(view: AccountView | undefined, credential: Credential | null): boolean {
  if (!view?.registered || !view.owner || !credential) return true;
  return view.owner.keyHash === credential.keyHash
    && view.owner.credentialKind === (credential.kind === PAYMENT_KEY ? 'PAYMENT_KEY' : 'STAKE_KEY');
}

export function decimalsOf(info: Info, vaultId: string): number {
  return info.vaults.find((vault) => vault.vaultId === vaultId)?.decimals ?? 0;
}

export function vaultById(info: Info, id: string): VaultView {
  const vault = info.vaults.find((entry) => entry.vaultId === id);
  if (!vault) throw new Error('unknown vault');
  return vault;
}

/** The chain's address network id, which every shown and typed identifier is checked against. */
export function networkOf(info: Pick<Info, 'intentDomain'>): number {
  return info.intentDomain.addressNetworkId;
}

/**
 * A typed, pasted or linked recipient resolved with the node and checked: it must be registered, an address's key must
 * be its account's current owner, and it must not be the payer. Throws the readable reason otherwise, before any
 * review or signature.
 */
export async function checkedRecipient(ctx: Pick<FlowContext, 'api' | 'info' | 'account'>, text: string):
  Promise<ResolvedRecipient> {
  const resolved = await resolveRecipient(ctx.api, parseRecipient(text, networkOf(ctx.info)));
  const problem = recipientProblem(resolved, ctx.account.accountId);
  if (problem) throw new Error(problem);
  return resolved;
}

/**
 * ADR-066: refuses, before any review or signature, a transfer (with {@code toAccount}) or a voluntary withdrawal
 * that the ledger refuses now: the asset's members' status and issuer pause (its registry entry in payments/info),
 * then the sender's hold, freeze and KYC, then the recipient's (AssetControls.transferRefusal). KYC is read from
 * accounts/{id}/kyc. The ledger decides again at block time; a node that does not serve a route (404) leaves that
 * check to the ledger.
 */
export async function checkControls(ctx: Pick<FlowContext, 'api' | 'info'> & { account: { accountId: string } },
                                    vaultId: string, toAccount?: string): Promise<void> {
  const vault = ctx.info.vaults.find((entry) => entry.vaultId === vaultId);
  const optional = async <T extends { accountId: string }>(read: () => Promise<T>, accountId: string) => {
    try {
      const view = await read();
      if (view.accountId !== accountId) throw new Error('the node answered with another account\'s controls');
      return view;
    } catch (error) {
      if (error instanceof ApiError && error.status === 404) return null;
      throw error;
    }
  };
  const from = ctx.account.accountId;
  // A node without the controls routes: the asset's registry entry (issuer pause, transfersEnabled) still applies.
  const sender = await optional(() => ctx.api.accountControls(from), from) ?? { chainId: ctx.info.chainId,
    accountId: from, committed: ctx.info.committed, held: false, hold: null,
    holdProof: { keyHex: '', valueHex: null, height: 0, proofPath: '' }, assets: [] };
  let code: string | null;
  if (toAccount) {
    const [recipient, senderKyc, recipientKyc] = await Promise.all([
      optional(() => ctx.api.accountControls(toAccount), toAccount),
      optional(() => ctx.api.accountKyc(from), from),
      optional(() => ctx.api.accountKyc(toAccount), toAccount),
    ]);
    code = transferRefusal(sender, recipient, vaultId, { vault, senderKyc, recipientKyc });
  } else {
    code = withdrawalRefusal(sender, vaultId, vault);
  }
  if (code) throw new ControlsRefusal(code, describeCode(code) ?? 'The asset\'s controls refuse this now.');
}

/** W7: the members' asset status, where the ledger's handler checks it (before the recipient; before controls). */
function refuseStatus(vault: VaultView, action: 'transfer' | 'withdraw'): void {
  const code = statusRefusal(vault, action);
  if (code) throw new ControlsRefusal(code, describeCode(code) ?? 'The asset\'s status refuses this now.');
}

/** The fields every owner-signed intent's review adds: who acts, on which chain and genesis, until when. */
export function intentReviewFields(fields: Field[], accountId: string, domain: IntentDomain, notAfterMs: number,
                                  id: string): Field[] {
  return [...fields, ['Account', accountIdBech32(accountId, domain.addressNetworkId)], ['Account (hex)', accountId],
    ['Chain (intent domain)', `${domain.chainId}, application ${domain.applicationId}`],
    ['Genesis id', domain.genesisId],
    ['Network', `magic ${domain.networkMagic}, address network id ${domain.addressNetworkId}`],
    ['Expires', new Date(notAfterMs).toLocaleTimeString()], ['Intent id', id]];
}

export function actionTitle(action: Action): string {
  return {
    REGISTER_ACCOUNT: 'Register account', TRANSFER: 'Send', AUTHORIZE_SESSION: 'Authorize session',
    REVOKE_SESSION: 'Revoke session', REQUEST_WITHDRAWAL: 'Withdraw to L1', ROTATE_OWNER: 'Rotate owner',
    CLAIM_DEPOSIT: 'Claim held deposit', RELEASE_DEPOSIT: 'Release held deposit', TRANSFER_BATCH: 'Batch payment'
  }[action] ?? action;
}

// ------------------------------------------------------------------ the intent pipeline

/** An intent signed by one party is submitted at once: five minutes, less on a chain with a short maximum. */
const intentTtlMs = (info: Info): number =>
  Math.min(300_000, Math.max(info.maxIntentTtlMs - 60_000, Math.floor(info.maxIntentTtlMs / 2)));

/** The ledger's ingress topic as the node names it: the standalone intent topic, or a composite component's own. */
const ingressTopic = (topic: unknown): string =>
  (typeof topic === 'string' && /^[A-Za-z0-9._-]{1,128}$/.test(topic) ? topic : INTENT_TOPIC);

interface Checkout {
  checkout?: string;
  expires?: number;
}

/**
 * Encodes the intent locally, cross-checks the bytes with the node's encoder, gets the user's approval, signs, has
 * the domain API pre-check the signed message, and submits it through the host's SUBMIT route.
 */
export async function runIntent(ctx: FlowContext, action: Action, bodyJson: Record<string, unknown>, fields: Field[],
                                session?: StoredSession, order?: Checkout): Promise<Submitted> {
  if (!order?.checkout) return signAndSubmit(ctx, action, bodyJson, fields, session);
  if (action !== 'TRANSFER' || !/^[a-f0-9]{32}$/.test(order.checkout)) throw new Error('invalid checkout');
  const key = ['yx-checkout', ctx.info.intentDomain.genesisId, ctx.account.accountId, order.checkout].join('/');
  if (!navigator.locks) throw new Error('checkout needs a secure browser with Web Locks');
  return navigator.locks.request(key, () => signAndSubmit(ctx, action, bodyJson, fields, session, key, order));
}

async function signAndSubmit(ctx: FlowContext, action: Action, bodyJson: Record<string, unknown>, fields: Field[],
                             session?: StoredSession, key?: string, order?: Checkout): Promise<Submitted> {
  const { api, info, wallet, account } = ctx;
  if (!ownsAccount(ctx.view, ctx.credential)) throw new Error('this wallet does not own the account');
  const body = bodyFromJson(action, bodyJson);
  // Persist no signature or key. A lost submit response can be retried by signing the *same* envelope.
  const prior: { id: string; expires?: number; notAfterMs: number; sent?: boolean } | null =
    key ? JSON.parse(localStorage.getItem(key) ?? 'null') : null;
  const notAfterMs = prior?.notAfterMs ?? Math.min(order?.expires ?? Infinity, Date.now() + intentTtlMs(info));
  const nonce = order?.checkout ?? toHex(randomBytes(16));
  const authorizer: Authorizer = session ? { kind: 'SESSION', grantId: session.grantId } : { kind: 'OWNER' };
  const envelope = encodeEnvelope({ domain: info.intentDomain, action, accountId: account.accountId, authorizer,
    nonce, notAfterMs, body });
  const id = intentId(envelope);
  if (prior && (prior.id !== id || prior.expires !== order?.expires)) throw new Error('checkout reference conflict');
  if (prior && (prior.sent || (await api.receipt(id)).found)) {
    return { intentId: id, action, title: actionTitle(action), fields, notAfterMs };
  }
  if (key && notAfterMs <= Date.now()) throw new Error('checkout expired, check the original receipt before paying');
  const remote = await api.encodeIntent({ action, accountId: account.accountId, authorizer, nonce, notAfterMs,
    body: bodyJson });
  if (remote.envelopeHex !== toHex(envelope) || remote.intentId !== id) {
    throw new Error('the node encodes this intent differently from this client; refusing to sign');
  }
  let wrapped: Uint8Array;
  let prepare: Record<string, unknown>;
  if (session) {
    const signature = await signWithSession(session.privateKey, envelope);
    wrapped = sessionMessage(envelope, signature);
    prepare = { kind: 'SESSION', envelopeHex: toHex(envelope), signatureHex: toHex(signature) };
  } else {
    await ctx.review({ kind: 'intent', title: actionTitle(action),
      fields: intentReviewFields(fields, account.accountId, info.intentDomain, notAfterMs, id), bytesHex: toHex(envelope) });
    const signed = await signEnvelope(wallet, envelope);
    wrapped = ownerMessage(fromHex(signed.signature), fromHex(signed.key));
    prepare = { kind: 'OWNER', coseSign1Hex: signed.signature, coseKeyHex: signed.key };
  }
  const prepared = await api.prepareMessage(prepare);
  if (prepared.bodyHex !== toHex(wrapped) || prepared.intentId !== id) {
    throw new Error('the prepared message differs from the signed intent; refusing to submit');
  }
  const saved = { id, notAfterMs, expires: order?.expires };
  if (key) localStorage.setItem(key, JSON.stringify(saved));
  await api.submit(ingressTopic(prepared.topic), prepared.bodyHex);
  if (key) localStorage.setItem(key, JSON.stringify({ ...saved, sent: true }));
  return { intentId: id, action, title: actionTitle(action), fields, notAfterMs };
}

// ------------------------------------------------------------------ flows

export async function register(ctx: FlowContext): Promise<Submitted> {
  const { account } = ctx;
  const owner = ownerAddress({ credentialKind: account.kind, keyHash: account.keyHash }, networkOf(ctx.info));
  return runIntent(ctx, 'REGISTER_ACCOUNT', {}, [[owner.label, owner.address],
    ['Owner key hash', `${account.kind === PAYMENT_KEY ? 'payment' : 'stake'} key ${account.keyHash}`]]);
}

/** A transfer's review rows: the amount, the asset, and the recipient as entered and as the account paid. */
export function transferFields(vault: VaultView, amount: bigint, to: ResolvedRecipient, networkId: number): Field[] {
  return [['Send', `${formatUnits(amount, vault.decimals)} ${vaultLabel(vault)}`],
    ['Amount (base units)', amount.toString()], ['Asset id', assetIdText(vault)], ...recipientFields(to, networkId)];
}

export interface TransferInput {
  vaultId: string;
  to: string;
  amount: string;
  /** Extra review fields, e.g. a payment request's unverified memo. */
  extra?: Field[];
}

export async function transfer(ctx: FlowContext, input: TransferInput): Promise<Submitted> {
  const vault = vaultById(ctx.info, input.vaultId);
  const amount = toBaseUnits(input.amount, vault.decimals);
  return transferBase(ctx, vault.vaultId, input.to, amount, input.extra);
}

/** A transfer of an exact base-unit amount (a payment request) to a recipient as typed or linked. */
export async function transferBase(ctx: FlowContext, vaultId: string, toText: string, amount: bigint,
                                   extra: Field[] = [], order?: Checkout): Promise<Submitted> {
  const vault = vaultById(ctx.info, vaultId);
  refuseStatus(vault, 'transfer');
  const to = await checkedRecipient(ctx, toText);
  await checkControls(ctx, vault.vaultId, to.accountId);
  return runIntent(ctx, 'TRANSFER', { asset: { policyId: vault.asset.policyId, assetName: vault.asset.assetName },
    toAccount: to.accountId, amount: amount.toString() },
  [...transferFields(vault, amount, to, networkOf(ctx.info)), ...extra], undefined, order);
}

export interface SessionInput {
  vaultId: string;
  perPayment: string;
  total: string;
  minutes: string;
  recipient: string;
  /** ADR-078 D2: the key may also sign batches, including swaps, within the same limits. */
  batches?: boolean;
}

export interface Authorized extends Submitted {
  /** False when IndexedDB is unavailable: the key lives only until this tab closes. */
  stored: boolean;
}

export async function authorizeSession(ctx: FlowContext, input: SessionInput): Promise<Authorized> {
  const { info, account } = ctx;
  const vault = vaultById(info, input.vaultId);
  const per = toBaseUnits(input.perPayment, vault.decimals);
  const total = toBaseUnits(input.total, vault.decimals);
  const minutes = Number(input.minutes);
  if (!Number.isFinite(minutes) || minutes <= 0) throw new Error('validity must be a positive number of minutes');
  if (minutes * 60_000 > MAX_SESSION_VALIDITY_MS) {
    throw new Error(`a session is valid for at most ${MAX_SESSION_VALIDITY_MS / 60_000} minutes`);
  }
  const recipientText = input.recipient.trim();
  const recipients = recipientText ? [recipientAccountId(parseRecipient(recipientText, networkOf(info)))] : [];
  const key = await generateSessionKey();
  const notAfterMs = Date.now() + Math.round(minutes * 60_000);
  const submitted = await runIntent(ctx, 'AUTHORIZE_SESSION', { sessionKey: toHex(key.publicKey),
    actions: input.batches ? ['TRANSFER', 'TRANSFER_BATCH'] : ['TRANSFER'], limits: [{ vaultId: vault.vaultId, perPayment: per.toString(), cumulative: total.toString() }],
    recipients, notAfterMs }, [['Session key', toHex(key.publicKey)], ['May do', input.batches
    ? 'TRANSFER and TRANSFER_BATCH, including swaps (never withdraw)' : 'TRANSFER only (never withdraw)'],
    ['Limit', `${formatUnits(per, vault.decimals)} per payment, ${formatUnits(total, vault.decimals)} in total `
      + vaultLabel(vault)], ['Limit (base units)', `${per} per payment, ${total} in total`],
    ['Vault id', vault.vaultId], ['Asset id', assetIdText(vault)],
    ['Recipients', recipients.length ? recipients.map((id) => `${accountIdBech32(id, networkOf(info))} (hex ${id})`)
      .join(', ') : 'any registered account'],
    ['Valid until', new Date(notAfterMs).toLocaleString()]]);
  // The grant id is the AUTHORIZE_SESSION intent id.
  const stored = await saveSession({ id: `${info.chainId}/${account.accountId}/${submitted.intentId}`,
    chainId: info.chainId, accountId: account.accountId, grantId: submitted.intentId,
    publicKeyHex: toHex(key.publicKey), privateKey: key.privateKey, notAfterMs, createdAtMs: Date.now() });
  return { ...submitted, stored };
}

/** A transfer signed by the browser's session key: no wallet prompt and no review (the grant bounds it). */
export async function sessionPay(ctx: FlowContext, session: StoredSession, vaultId: string, toText: string,
                                 amountText: string, order?: Checkout): Promise<Submitted> {
  const vault = vaultById(ctx.info, vaultId);
  const amount = toBaseUnits(amountText, vault.decimals);
  refuseStatus(vault, 'transfer');
  const to = await checkedRecipient(ctx, toText);
  await checkControls(ctx, vault.vaultId, to.accountId);
  return runIntent(ctx, 'TRANSFER', { asset: { policyId: vault.asset.policyId, assetName: vault.asset.assetName },
    toAccount: to.accountId, amount: amount.toString() }, [['Send', `${formatUnits(amount, vault.decimals)} ${vaultLabel(vault)}`],
    ['Amount (base units)', amount.toString()], ['To account', accountIdBech32(to.accountId, networkOf(ctx.info))],
    ['To account (hex)', to.accountId], ['Signed by', `session ${short(session.grantId)}`]],
  session, order);
}

export async function revokeSession(ctx: FlowContext, grantId: string): Promise<Submitted> {
  return { ...await runIntent(ctx, 'REVOKE_SESSION', { grantId }, [['Revoke grant', grantId]]), grantId };
}

// ------------------------------------------------------------------ batches (ADR-078)

/** One payment of a new batch as typed; an empty account is the user's own. */
export interface BatchLegInput {
  from: string;
  to: string;
  vaultId: string;
  amount: string;
}

/** At most this many recipient or controls checks at a time, so a 64-payment batch does not flood the node. */
const CHECKS_AT_ONCE = 8;

async function inChunks<T, R>(items: T[], run: (item: T) => Promise<R>): Promise<R[]> {
  const results: R[] = [];
  for (let i = 0; i < items.length; i += CHECKS_AT_ONCE) {
    results.push(...await Promise.all(items.slice(i, i + CHECKS_AT_ONCE).map(run)));
  }
  return results;
}

function vaultOfAsset(info: Info, asset: AssetRef): VaultView {
  const vault = info.vaults.find((entry) => entry.asset.policyId === asset.policyId
    && entry.asset.assetName === asset.assetName);
  if (!vault) throw new Error(`this ledger does not list the asset ${asset.policyId}.${asset.assetName}`);
  return vault;
}

/**
 * Refuses a batch the ledger would refuse now for an asset's status, an unregistered account or an asset control
 * (each payment as a transfer, ADR-078 D3). One refused payment stops the whole batch and uses it up.
 */
async function checkBatchLegs(ctx: Pick<FlowContext, 'api' | 'info'>, batch: Batch): Promise<void> {
  const accounts = [...new Set([...batch.payers.map((payer) => payer.accountId),
    ...batch.legs.map((leg) => leg.toAccount)])];
  await inChunks(accounts, async (accountId) => {
    if (!(await ctx.api.account(accountId)).registered) {
      throw new Error(`the account ${accountIdBech32(accountId, networkOf(ctx.info))} is not registered on this ledger`);
    }
  });
  const checks = new Map<string, () => Promise<void>>();
  for (const leg of batch.legs) {
    const vault = vaultOfAsset(ctx.info, leg.asset);
    const from = batch.payers[leg.payer].accountId;
    if (from === leg.toAccount) throw new Error('a payment goes to another account than its payer');
    refuseStatus(vault, 'transfer');
    checks.set(`${from}/${leg.toAccount}/${vault.vaultId}`, () =>
      checkControls({ api: ctx.api, info: ctx.info, account: { accountId: from } }, vault.vaultId, leg.toAccount));
  }
  await inChunks([...checks.values()], (check) => check());
}

/** A batch's review rows, all read from the bytes to be signed: every payment, then the account's own totals. */
export function batchFields(info: Info, shared: SharedBatch, accountId: string): Field[] {
  const networkId = networkOf(info);
  const { batch } = shared;
  const name = (id: string) => (id === accountId ? 'you' : accountIdBech32(id, networkId));
  const money = (asset: AssetRef, amount: bigint) => {
    const vault = vaultOfAsset(info, asset);
    return `${formatUnits(amount, vault.decimals)} ${vaultLabel(vault)}`;
  };
  const totals = totalsOf(batch, accountId);
  const sum = (side: 'gives' | 'gets') => totals.filter((total) => total[side] > 0n)
    .map((total) => money(total.asset, total[side])).join(', ') || 'nothing';
  return [['You give', sum('gives')], ['You get', sum('gets')],
    ...batch.legs.map((leg, i): Field => [`Payment ${i + 1}`, `${money(leg.asset, leg.amount)} from `
      + `${name(batch.payers[leg.payer].accountId)} to ${name(leg.toAccount)} (${leg.amount} base units of `
      + `${assetIdText(vaultOfAsset(info, leg.asset))})`]),
    ['All or nothing', `every payment is made, or none; ${batch.payers.length} account${batch.payers.length === 1
      ? ' signs' : 's sign'}`],
    ...(batch.payers.length > 1 ? [['After you sign', 'the others can submit it at any time until it expires; moving '
      + 'your funds away does not cancel it'] as Field] : [])];
}

/** How long a batch may wait for its other payers: five minutes, or half the chain's maximum when that is shorter. */
export const sharedTtlMs = (info: Info): number => Math.min(300_000, Math.floor(info.maxIntentTtlMs / 2));

/**
 * Builds a batch from typed payments. The user's own account pays with {@code session} when one is given; every other
 * payer signs with its wallet. Nothing is signed yet.
 */
export async function buildBatch(ctx: FlowContext, inputs: BatchLegInput[], session?: StoredSession): Promise<SharedBatch> {
  const { info, account, api } = ctx;
  const own = account.accountId;
  const typed = [...new Set(inputs.flatMap((input) => [input.from.trim(), input.to.trim()]))];
  const resolved = new Map((await inChunks(typed, async (text): Promise<[string, string]> => {
    if (!text) return [text, own];
    const to = await resolveRecipient(api, parseRecipient(text, networkOf(info)));
    const problem = recipientProblem(to);
    if (problem) throw new Error(`${text}: ${problem}`);
    return [text, to.accountId];
  })));
  const batch: Batch = { payers: [], legs: [] };
  inputs.forEach((input, i) => {
    const vault = vaultById(info, input.vaultId);
    const from = resolved.get(input.from.trim())!;
    let payer = payerIndex(batch, from);
    if (payer < 0) {
      payer = batch.payers.push({ accountId: from, authorizer: session && from === own
        ? { kind: 'SESSION', grantId: session.grantId } : { kind: 'OWNER' } }) - 1;
    }
    const amount = toBaseUnits(input.amount, vault.decimals);
    if (amount <= 0n) throw new Error(`payment ${i + 1}: the amount must be more than zero`);
    batch.legs.push({ payer, toAccount: resolved.get(input.to.trim())!, amount,
      asset: { policyId: vault.asset.policyId, assetName: vault.asset.assetName } });
  });
  const ttl = batch.payers.length > 1 ? sharedTtlMs(info) : intentTtlMs(info);
  const envelope = encodeBatchEnvelope(info.intentDomain, batch, toHex(randomBytes(16)), Date.now() + ttl);
  return openBatch(envelope, batch.payers.map(() => null), info.intentDomain);
}

export interface BatchCheck {
  /** The earliest of the batch's expiry and the expiries of the sessions that signed it. */
  validUntilMs: number;
  topic: string;
  bodyHex?: string;
}

/** The node's check of the signatures collected so far, each as the ledger will judge it. */
export async function checkBatchSignatures(ctx: Pick<FlowContext, 'api'>, shared: SharedBatch): Promise<BatchCheck> {
  const prepared = await ctx.api.prepareBatch({ envelopeHex: shared.envelopeHex, signatures: shared.signatures });
  if (prepared.intentId !== shared.intentId) throw new Error('the node checked another batch');
  return { validUntilMs: Math.min(shared.notAfterMs, prepared.validUntilMs),
    topic: ingressTopic(prepared.topic), bodyHex: prepared.bodyHex };
}

/**
 * Signs a batch for the user's account: the payments are checked and reviewed as decoded from the envelope bytes, and
 * the node's encoder must give the same bytes. Returns the batch with the added signature; nothing is submitted.
 */
export async function signBatch(ctx: FlowContext, shared: SharedBatch, session?: StoredSession): Promise<SharedBatch> {
  const { info, api, account, wallet } = ctx;
  if (!ownsAccount(ctx.view, ctx.credential)) throw new Error('this wallet does not own the account');
  const index = payerIndex(shared.batch, account.accountId);
  if (index < 0) throw new Error('your account pays nothing in this batch, so it does not sign');
  if (shared.signatures[index]) throw new Error('your account has signed this batch already');
  if (Date.now() >= shared.notAfterMs) throw new Error('this batch has expired; ask for a new one');
  if (shared.notAfterMs > Date.now() + info.maxIntentTtlMs) throw new Error('this batch\'s expiry is too far ahead for this ledger');
  const envelope = fromHex(shared.envelopeHex);
  // The payments as the bytes say them, whatever the caller holds.
  const read = openBatch(envelope, shared.signatures, info.intentDomain);
  await checkBatchLegs(ctx, read.batch);
  // The signatures collected so far must count before this account adds its own.
  const { validUntilMs } = await checkBatchSignatures(ctx, read);
  const remote = await api.encodeIntent({ action: 'TRANSFER_BATCH', nonce: read.nonce, notAfterMs: read.notAfterMs,
    body: batchJson(read.batch) });
  if (remote.envelopeHex !== read.envelopeHex || remote.intentId !== read.intentId) {
    throw new Error('the node encodes this batch differently from this client; refusing to sign');
  }
  const who = read.batch.payers[index].authorizer;
  let signature: BatchSignature;
  if (who.kind === 'SESSION') {
    if (session?.grantId !== who.grantId) throw new Error('this browser does not hold the session key this batch names');
    signature = { kind: 'SESSION', signatureHex: toHex(await signWithSession(session.privateKey, envelope)) };
  } else {
    await ctx.review({ kind: 'intent', title: actionTitle('TRANSFER_BATCH'), bytesHex: read.envelopeHex,
      fields: intentReviewFields([...batchFields(info, read, account.accountId), ...(validUntilMs < read.notAfterMs
        ? [['Can be submitted until', `${new Date(validUntilMs).toLocaleTimeString()}, when a payer's session ends`] as Field]
        : [])], account.accountId, info.intentDomain, read.notAfterMs, read.intentId) });
    const signed = await signEnvelope(wallet, envelope);
    signature = detachSignature(fromHex(signed.signature), fromHex(signed.key));
  }
  const next = { ...read, signatures: read.signatures.map((entry, i) => (i === index ? signature : entry)) };
  return { ...next, validUntilMs: (await checkBatchSignatures(ctx, next)).validUntilMs };
}

/** The activity entry of a batch this tab signed or submitted. */
export function trackedBatch(ctx: Pick<FlowContext, 'info' | 'account'>, shared: SharedBatch, submitted: boolean): Submitted {
  return { intentId: shared.intentId, action: 'TRANSFER_BATCH', title: actionTitle('TRANSFER_BATCH'),
    fields: batchFields(ctx.info, shared, ctx.account.accountId), notAfterMs: shared.validUntilMs ?? shared.notAfterMs,
    batch: { link: batchLink(window.location.href, shared), submitted } };
}

/**
 * Submits a completely signed batch. Anyone may, and the same bytes may be submitted again until the expiry when a
 * block had no room (ADR-078 D6): the batch is decided once, so a repeat never pays twice. The caller tracks the
 * batch first: when the answer is lost, the node may have it, and only the same bytes may go again.
 */
export async function submitBatch(ctx: Pick<FlowContext, 'api'>, shared: SharedBatch): Promise<void> {
  if (!isComplete(shared)) throw new Error('some payers have not signed yet');
  const prepared = await checkBatchSignatures(ctx, shared);
  const body = toHex(batchMessage(fromHex(shared.envelopeHex), shared.signatures as BatchSignature[]));
  if (prepared.bodyHex !== body) throw new Error('the prepared message differs from the signed batch; refusing to submit');
  await ctx.api.submit(prepared.topic, body);
}

export interface WithdrawInput {
  vaultId: string;
  amount: string;
  all: boolean;
  /** Min-ADA credit to spend with a token withdrawal, in lovelace. */
  lovelace: string;
  to: string;
}

/**
 * The min-ADA (lovelace) a withdrawal of this vault must carry for the operator to settle it, or null when there is
 * none: an ADA vault, or a node that does not report it. Below it the ledger reserves the claim but never queues it,
 * so only Exit can pay it (ADR-059 D11).
 */
export function settlementMinAda(info: Info, vault: VaultView): bigint | null {
  return vault.asset.ada || info.minQueuedVaultLovelace === undefined ? null : BigInt(info.minQueuedVaultLovelace);
}

export async function withdraw(ctx: FlowContext, input: WithdrawInput, balance: Balance | undefined):
  Promise<Submitted> {
  const { info } = ctx;
  const vault = vaultById(info, input.vaultId);
  const amount = input.all ? BigInt(balance?.available ?? '0') : toBaseUnits(input.amount, vault.decimals);
  const vaultLovelace = vault.asset.ada ? 0n : BigInt(input.lovelace.trim() || '0');
  const recipient = parseAddress(input.to, networkOf(info));
  // W7: as AssetPaymentsStateMachine.withdraw: the asset status, then the controls, then the amount checks.
  refuseStatus(vault, 'withdraw');
  await checkControls(ctx, vault.vaultId);
  if (vault.asset.ada && amount < BigInt(info.minAdaPayout)) {
    throw new Error(`an ADA withdrawal is at least ${formatUnits(info.minAdaPayout, 6)} ADA`);
  }
  const minAda = settlementMinAda(info, vault);
  if (minAda !== null && amount > 0n && vaultLovelace < minAda) {
    throw new Error(`a ${vaultLabel(vault)} withdrawal needs at least ${formatUnits(minAda, 6)} ADA of min-ADA `
      + 'credit; with less, the operator never settles it and only Exit can pay it');
  }
  return runIntent(ctx, 'REQUEST_WITHDRAWAL', { vaultId: vault.vaultId, recipient: toHex(recipient),
    amount: amount.toString(), vaultLovelace: vaultLovelace.toString() },
  [['Withdraw', `${formatUnits(amount, vault.decimals)} ${vaultLabel(vault)}` + (vaultLovelace > 0n
    ? ` + ${formatUnits(vaultLovelace, 6)} ADA min-ADA credit` : '')],
  ['Amount (base units)', `${amount}` + (vaultLovelace > 0n ? ` + ${vaultLovelace} lovelace` : '')],
  ['Vault id', vault.vaultId], ['Asset id', assetIdText(vault)], ['To L1 address', addressToBech32(recipient)]]);
}

// ------------------------------------------------------------------ L1 deposit

export interface DepositInput {
  /** A registry entry: a dedicated vault or a listed lane. Ignored when {@link asset} is set. */
  vaultId: string;
  amount: string;
  /** Lovelace sent with a token (its min-ADA credit). */
  lovelace: string;
  /** ADR-065 D13: a token the registry does not list, deposited to the open vault and held until it is listed. */
  asset?: AssetRef;
}

export interface DepositSubmitted {
  vaultId: string;
  txId: string;
  outputIndex: number;
  /** The decoded amount, in display units with the ticker. */
  label: string;
  submittedAtMs: number;
  /** The token deposited (not lovelace), so a held deposit's prospects can be judged against the registry. */
  asset?: AssetRef;
}

/** The deposit review: every value decoded from the transaction itself, not from the API's summary. */
export function depositReviewFields(vault: VaultView, decoded: DecodedDeposit, accountId: string,
                                    refundAddress: Uint8Array, networkId: number, notes: Field[] = []): Field[] {
  const amount = vault.asset.ada ? `${formatUnits(decoded.quantity, 6)} ADA`
    : `${formatUnits(decoded.quantity, vault.decimals)} ${vaultLabel(vault)}`;
  return [['Deposit', amount], ['Amount (base units)', decoded.quantity.toString()], ['Asset id', assetIdText(vault)],
    ...(vault.kind === 'LANE' ? [['Vault', vault.ticker ? listingText(vault) : 'open vault, token not listed'] as Field]
      : []),
    ...notes,
    ['Lovelace in the vault output', formatUnits(decoded.outputLovelace, 6) + ' ADA'],
    ['To vault', addressToBech32(addressBytes(vault.address))],
    ['Credited to (datum)', accountIdBech32(accountId, networkId)], ['Credited to (hex)', accountId],
    ['Refund address (datum)', addressToBech32(refundAddress)],
    ['Inputs', `${decoded.inputs.length}, all from this wallet`],
    ['Change back to you', formatUnits(decoded.change, 6) + ' ADA'],
    ['Fee', formatUnits(decoded.fee, 6) + ' ADA'], ['Valid until slot', decoded.ttl.toString()],
    ['Transaction id', decoded.transactionId]];
}

/**
 * Builds the deposit with the domain API, decodes and checks the unsigned transaction, shows the decoded review,
 * then has the wallet sign (signTx) and submit it. {@code onStep} reports progress for the status line.
 */
/**
 * ADR-065 D13: an unlisted token as a deposit target: its lane id recomputed here (never the node's), at the open
 * vault's address from info, with no ticker or decimals. The ledger holds such a deposit until the token is listed.
 */
export function unlistedTarget(info: Info, asset: AssetRef): VaultView {
  const open = info.openVault;
  if (!open?.address) throw new Error('this chain shows no open vault, so it cannot hold an unlisted token');
  if (!info.domainId) throw new Error('the node does not report its domain id, so the lane cannot be checked');
  if (info.vaults.some((vault) => vault.asset.policyId === asset.policyId && vault.asset.assetName === asset.assetName)) {
    throw new Error('this token is in the registry; choose it from the registry\'s assets');
  }
  return { vaultId: laneId(info.domainId, asset), asset: assetView(asset), ticker: '', decimals: 0,
    status: 'UNLISTED', address: open.address, depositsEnabled: true, transfersEnabled: false, kind: 'LANE',
    proof: { keyHex: '', valueHex: null, height: info.committed.height, proofPath: '' } };
}

export async function deposit(ctx: FlowContext, input: DepositInput, onStep: (text: string) => void = () => {}):
  Promise<DepositSubmitted> {
  const { api, info, wallet, account, config } = ctx;
  if (info.exitMode?.frozen) throw new Error(describeCode('EXIT_MODE'));
  const vault = input.asset ? unlistedTarget(info, input.asset) : vaultById(info, input.vaultId);
  // Whether the ledger would credit it is the node's verdict (the instructions and the builder refuse a deposit it
  // would never credit); this client checks only what it signs.
  // ADR-065 D7: the open vault refunds only to a payable address of this network; anything else is DATUM_MALFORMED.
  if (vault.kind === 'LANE' && !payableRefundAddress(wallet.changeAddress, networkOf(info),
    info.openVault?.scriptHash ?? '')) {
    throw new Error('the open vault cannot refund to this wallet\'s change address (another network, a reward or '
      + 'script address, or a non-canonical pointer): a deposit with it would never be credited');
  }
  // An ADA amount is converted at lovelace's 6 decimals, whatever the registry's display metadata says.
  const quantity = toBaseUnits(input.amount, vault.asset.ada ? 6 : vault.decimals);
  const lovelace = vault.asset.ada ? 0n : BigInt(input.lovelace.trim() || '0');
  onStep('Reading your UTxOs…');
  const utxos = await wallet.api.getUtxos();
  if (!utxos || utxos.length === 0) throw new Error('the wallet reports no UTxOs');
  onStep('Building the unsigned deposit…');
  const target = input.asset ? { asset: { policyId: vault.asset.policyId, assetName: vault.asset.assetName } }
    : { vaultId: vault.vaultId };
  const built = await api.buildDeposit({ ...target, quantity: quantity.toString(),
    lovelace: lovelace.toString(), changeAddress: toHex(wallet.changeAddress), utxos,
    beneficiaryAccount: account.accountId });
  // ADR-065 D2: the deposit is recorded under the lane id this client computed, or it is not this deposit.
  if (built.vaultId !== vault.vaultId) {
    throw new Error(`the node built a deposit for ${built.vaultId ? short(built.vaultId) : 'no vault'} rather than `
      + `${short(vault.vaultId)}; refusing to sign`);
  }
  // W61: what the ledger would record, from the amount-aware builder, before anything is reviewed or signed.
  builtOutcome(built, vault);
  // The node built the transaction; this client decides what it does. The vault address is the registry's, read from
  // the configured node, and the datum is recomputed here.
  onStep('Checking the transaction…');
  const refund = credentialFromAddress(wallet.changeAddress);
  if (refund.kind !== PAYMENT_KEY) throw new Error('the change address has no payment key');
  const decoded = verifyDeposit(built.unsignedTxCborHex, {
    walletUtxos: utxos, changeAddress: wallet.changeAddress, vaultAddress: addressBytes(vault.address),
    asset: vault.asset, quantity, lovelace, datum: depositDatum(account.accountId, wallet.changeAddress,
      refund.keyHash), maxFee: BigInt(config.maxDepositFeeLovelace)
  });
  if (decoded.transactionId !== built.transactionId || decoded.outputIndex !== built.outputIndex) {
    throw new Error("the node's summary does not match the transaction it built; refusing to sign");
  }
  onStep('Review the decoded transaction…');
  await ctx.review({ kind: 'deposit', title: 'L1 deposit (decoded from the transaction)',
    fields: depositReviewFields(vault, decoded, account.accountId, wallet.changeAddress, networkOf(info),
      builtNotes(built)), bytesHex: built.unsignedTxCborHex });
  onStep('Waiting for the wallet to sign (signTx)…');
  const witnessSet = await wallet.api.signTx(built.unsignedTxCborHex, false);
  const signed = toHex(assembleSignedTx(fromHex(built.unsignedTxCborHex), fromHex(witnessSet)));
  onStep('Submitting to Cardano…');
  if (wallet.api.submitTx) await wallet.api.submitTx(signed);
  else await api.submitTx(signed);
  const label = vault.asset.ada ? `${formatUnits(decoded.quantity, 6)} ADA`
    : `${formatUnits(decoded.quantity, vault.decimals)} ${vaultLabel(vault)}${vault.status === 'UNLISTED'
      ? ' (unlisted, held)' : ''}`;
  return { vaultId: vault.vaultId, txId: decoded.transactionId, outputIndex: decoded.outputIndex, label,
    submittedAtMs: Date.now(), ...(vault.asset.ada ? {} : { asset: { policyId: vault.asset.policyId,
      assetName: vault.asset.assetName } }) };
}

/** The resolution a deposit to this target must have: a dedicated vault, a listed lane, or an unlisted token's lane. */
function resolutionOf(vault: VaultView): AssetInstructions['resolution'] {
  if (vault.kind !== 'LANE') return 'DEDICATED';
  return vault.status === 'UNLISTED' ? 'UNLISTED' : 'LANE';
}

/**
 * The amount-aware builder's outcome for this target (W61): exactly CREDITED (credited at admission: the builder
 * judged the exact amounts; a dedicated vault or listed lane only, W66) or HELD (a lane or unlisted token, never a
 * dedicated vault), with {@code held} and the resolution agreeing. NEVER_CREDITED, CREDITED_IF_FITS (the instructions' outcome, not the builder's), an unknown or
 * missing value, or a contradiction stops the flow before any review or signature.
 */
export function builtOutcome(built: { outcome?: string; held?: boolean; resolution?: string }, vault: VaultView):
  'CREDITED' | 'HELD' {
  const resolution = resolutionOf(vault);
  if (built.resolution !== resolution) {
    throw new Error(`the node built a ${String(built.resolution)} deposit for a ${resolution} target; `
      + 'refusing to sign');
  }
  // W66: an unlisted token is never credited at admission; only a dedicated vault or a listed lane is.
  if (built.outcome === 'CREDITED' && built.held === false && resolution !== 'UNLISTED') return 'CREDITED';
  if (built.outcome === 'HELD' && built.held === true && resolution !== 'DEDICATED') return 'HELD';
  throw new Error(`the node's outcome for this deposit is ${String(built.outcome)} (held: ${String(built.held)}), `
    + 'not one this client can sign for');
}

/** The node's own outcome and warnings for the built deposit, shown in the review next to this client's. */
export function builtNotes(built: { outcome?: string; held?: boolean; warnings?: string[] }): Field[] {
  const rows: Field[] = [];
  if (built.outcome) {
    rows.push(['Ledger outcome (node)', built.outcome === 'HELD' ? 'HELD: recorded uncredited (PENDING_LISTING)'
      : 'CREDITED at admission (judged with the exact amounts)']);
  }
  for (const warning of built.warnings ?? []) rows.push(['Warning (node)', warning]);
  return rows;
}

/** How long the client follows a deposit before telling the user to check later. */
export const DEPOSIT_DEADLINE_MS = 10 * 60_000;

// ------------------------------------------------------------------ held deposits (ADR-065 D8, D9)

/** The token of a held deposit as text: the listed lane's ticker with its decimals, or base units of an unlisted one. */
export function heldAmount(held: Pick<HeldDeposit, 'asset' | 'lane' | 'deposit'>): string {
  const quantity = held.deposit?.registeredQuantity ?? '0';
  if (held.lane) return `${formatUnits(quantity, held.lane.decimals)} ${vaultLabel(held.lane)}`;
  if (held.asset.policyId === '' || quantity === '0') return 'lovelace only (no token)';
  return `${quantity} base units of an unlisted token`;
}

/** The review rows of a claim or release: what the deposit is, decoded from the committed record. */
export function heldFields(held: HeldDeposit): Field[] {
  const record: DepositRecordView | null = held.deposit;
  const asset: Pick<VaultView, 'asset'> = { asset: held.asset };
  return [['Deposit', heldAmount(held)], ['Amount (base units)', record?.registeredQuantity ?? '?'],
    ['Asset id', held.asset.policyId ? assetIdText(asset) : 'none (lovelace only, or several tokens)'],
    ['Listing', held.lane ? listingText(held.lane) : 'not listed'],
    ['Lane id', held.laneId], ['Deposit id', held.depositId],
    ['L1 output', record?.txId !== undefined ? `${record.txId}#${record.outputIndex}` : '?'],
    ['Lovelace in the output', record?.lovelace ? `${formatUnits(record.lovelace, 6)} ADA` : '?']];
}

function refuseUnless(state: ActionState | undefined, action: string): void {
  if (state && !state.possible) {
    throw new Error(`the ledger would refuse this ${action} now: ${state.blockedBy.map((code) =>
      `${code} (${describeCode(code) ?? code})`).join('; ')}`);
  }
}

function heldRef(held: HeldDeposit): NonNullable<Submitted['deposit']> {
  return { depositId: held.depositId, laneId: held.laneId, txId: held.deposit?.txId,
    outputIndex: held.deposit?.outputIndex,
    asset: held.asset.policyId ? { policyId: held.asset.policyId, assetName: held.asset.assetName } : null };
}

/**
 * The deposit a claim or release names must be the one reviewed (ADR-065 D2): its scope is laneId(domain, asset)
 * (or the OpenVaultId for no single token), recomputed here, and its id is depositId(scope, tx id, output index) of
 * the output shown. A node cannot swap in another deposit under the same display.
 */
export function checkHeld(info: Info, held: HeldDeposit): void {
  const record = held.deposit;
  if (!record || record.txId === undefined || record.outputIndex === undefined) {
    throw new Error('the deposit record is not known; refusing to sign');
  }
  if (!info.domainId) throw new Error('the node does not report its domain id, so the deposit cannot be checked');
  const scope = held.asset.policyId ? laneId(info.domainId, held.asset) : openVaultId(info.domainId);
  if (held.laneId !== scope || (record.vaultId !== undefined && record.vaultId !== scope)) {
    throw new Error('the node reports a lane id that is not this token\'s; refusing to sign');
  }
  if (depositId(scope, record.txId, record.outputIndex) !== held.depositId) {
    throw new Error('the deposit id is not the id of the output shown; refusing to sign');
  }
}

/**
 * CLAIM_DEPOSIT (ADR-065 D8): credits a held deposit once its lane is listed and creditable. One owner signature
 * through the review sheet; the ledger re-checks every gate at block time.
 */
export async function claimDeposit(ctx: FlowContext, held: HeldDeposit): Promise<Submitted> {
  if (ctx.info.exitMode?.frozen) throw new Error(describeCode('EXIT_MODE'));
  refuseUnless(held.claim, 'claim');
  checkHeld(ctx.info, held);
  const submitted = await runIntent(ctx, 'CLAIM_DEPOSIT', { depositId: held.depositId }, [...heldFields(held),
    ['Effect', `credits ${heldAmount(held)} and the output's lovelace (as min-ADA credit) to this account`]]);
  return { ...submitted, deposit: heldRef(held) };
}

/**
 * RELEASE_DEPOSIT (ADR-065 D9): gives up the credit so the deposit can be refunded on Cardano. The refund itself is
 * an L1 RefundReleased transaction that the deposit's refund key signs, once an anchor covers the release.
 */
export async function releaseDeposit(ctx: FlowContext, held: HeldDeposit): Promise<Submitted> {
  if (ctx.info.exitMode?.frozen) throw new Error(describeCode('EXIT_MODE'));
  refuseUnless(held.release, 'release');
  checkHeld(ctx.info, held);
  const submitted = await runIntent(ctx, 'RELEASE_DEPOSIT', { depositId: held.depositId }, [...heldFields(held),
    ['Effect', 'the deposit can never be credited; it becomes refundable to the refund address in its datum'],
    ['Next step', REFUND_STEP]]);
  return { ...submitted, deposit: heldRef(held) };
}

/** What follows an accepted release (ADR-065 D9, V22). */
export const REFUND_STEP = 'Refund on Cardano: a RefundReleased transaction spends the deposit output and pays it to '
  + 'the refund address in its datum. Your refund key (the depositing wallet) signs it once an anchor at or after the '
  + 'release height is on L1. This client does not build that transaction yet.';

/** What one deposit read says: no record under this scope, or the node's record. */
export type DepositRead =
  | { kind: 'miss'; committed?: Committed }
  | { kind: 'record'; held: HeldDeposit };

export interface DepositRequest {
  scope: string;
  txId: string;
  outputIndex: number;
  /** The token entered (for an open-vault scope); forwarded as the unit, never replaced by the node's. */
  asset: AssetRef | null;
}

/**
 * Reads one deposit by outpoint under one scope, forwarding the entered unit. The client displays what its node
 * reports: a record when {@code found} is true and the answer's id is depositId(scope, tx, index) recomputed here; a
 * miss when {@code found} is false or the scope is unknown (404 UNKNOWN_VAULT); any other failure stays an error.
 */
export async function readDeposit(api: PaymentsApi, info: Info, request: DepositRequest): Promise<DepositRead> {
  let answer: DepositLookup;
  try {
    answer = await api.deposit(request.scope, request.txId, request.outputIndex,
      request.asset?.policyId ? unitOf(request.asset) : undefined);
  } catch (error) {
    if (error instanceof ApiError && error.status === 404 && error.code === 'UNKNOWN_VAULT') {
      return { kind: 'miss', committed: error.body.committed as Committed | undefined };
    }
    throw error;
  }
  const id = depositId(request.scope, request.txId, request.outputIndex);
  if (answer.found === false) return { kind: 'miss', committed: answer.committed };
  if (answer.found !== true || answer.depositId !== id || !answer.deposit || !answer.proof) {
    throw new Error('the node\'s answer is not the record of this output');
  }
  const asset = assetView(request.asset ?? { policyId: '', assetName: '' });
  const lane = laneOf(info, request.scope);
  return { kind: 'record', held: { depositId: id, laneId: request.scope, asset, listed: !!lane, lane,
    deposit: answer.deposit, proof: answer.proof, claim: answer.claim, release: answer.release,
    recovery: answer.recovery as Guidance | undefined, scopeKind: answer.scope?.kind, committed: answer.committed } };
}

/** The listed lane under {@code scope}, from the chain info (for display). */
export function laneOf(info: Info, scope: string): VaultView | null {
  return info.vaults.find((vault) => vault.vaultId === scope && vault.kind === 'LANE') ?? null;
}

/** Tries each scope in order: a miss moves on to the next; the first record, or any error, ends the scan. */
export async function findDeposit(api: PaymentsApi, info: Info, scopes: string[], txId: string, outputIndex: number,
                                  asset: AssetRef | null): Promise<DepositRead> {
  let committed: Committed | undefined;
  for (const scope of scopes) {
    const read = await readDeposit(api, info, { scope, txId, outputIndex, asset });
    if (read.kind === 'record') return read;
    committed = read.committed;
  }
  return { kind: 'miss', committed };
}

/** A receipts route answer, with its verified receipt when found (ADR-059 D14). */
export type ReceiptRead = ReceiptView & { verified?: VerifiedReceipt };

/**
 * An intent's receipt (ADR-059 D14): the answer must name this intent, and a found receipt counts only once its
 * outcome proof verifies in this browser for this chain's receipt {@code source} and this intent id; its outcome and
 * action are the verified ReceiptV1 body's, which must name this action. A proof that does not verify is an error
 * (the intent shows as unavailable with the reason), never a receipt.
 */
export async function readReceipt(api: PaymentsApi, intentId: string, action?: string,
                                  source: string = STANDALONE_SOURCE): Promise<ReceiptRead> {
  const view = await api.receipt(intentId);
  if (view.intentId !== intentId) throw new Error('the node answered with another intent\'s receipt');
  if (!view.found) return view;
  const check = checkReceipt(intentId, source, view);
  if (!check.ok) throw new Error(`the receipt does not verify: ${check.text}`);
  if (action !== undefined && check.receipt.action !== action) {
    throw new Error('the node\'s receipt is for another action');
  }
  return { ...view, verified: check };
}

/** The node's deposit verdict for one target: its instructions, or a refusal naming why. */
export type DepositVerdict = { instructions: AssetInstructions } | { refused: ApiError };

const OUTCOMES = new Set(['CREDITED', 'CREDITED_IF_FITS', 'HELD']);

/**
 * The node's verdict for a deposit to {@code vaultId}: instructions with a known outcome for that target, or a
 * refusal (any 4xx with a code: definitive, shown with its message, not retried). Anything else is an error.
 */
export function checkVerdict(verdict: DepositVerdict, vaultId: string): DepositVerdict {
  if ('refused' in verdict) return verdict;
  if (!OUTCOMES.has(verdict.instructions.outcome)) {
    throw new Error(`the node's verdict ${String(verdict.instructions.outcome)} is not one this client knows`);
  }
  if (verdict.instructions.vaultId !== vaultId) throw new Error('the node\'s verdict is for another target');
  return verdict;
}

/** Reads and checks the verdict for a deposit of {@code unit} to {@code vaultId}. */
export async function readVerdict(api: PaymentsApi, unit: string, vaultId: string, address: string,
                                  accountId: string): Promise<DepositVerdict> {
  let verdict: DepositVerdict;
  try {
    verdict = { instructions: await api.assetDepositInstructions(unit, address, accountId) };
  } catch (error) {
    if (!(error instanceof ApiError) || error.status < 400 || error.status >= 500 || !error.code) throw error;
    verdict = { refused: error };
  }
  return checkVerdict(verdict, vaultId);
}

/**
 * The scopes a deposit of this token may be recorded under, in the order to try (ADR-065 D7): its dedicated vault,
 * then, on a chain with an open vault, its lane (the same token sent to the open address is recorded under its lane
 * id as DEDICATED_ASSET); the OpenVaultId for an output with no single token.
 */
export function scopesOf(info: Info, asset: AssetRef | null): string[] {
  if (!info.domainId) throw new Error('the node does not report its domain id');
  if (!asset) {
    if (!info.openVault) throw new Error('this chain shows no open vault');
    return [openVaultId(info.domainId)];
  }
  const scopes: string[] = [];
  const dedicated = info.vaults.find((vault) => vault.kind !== 'LANE' && unitOf(vault.asset) === unitOf(asset));
  if (dedicated) scopes.push(dedicated.vaultId);
  if (info.openVault && asset.policyId) scopes.push(laneId(info.domainId, asset));
  return scopes;
}

// ------------------------------------------------------------------ proofs and sessions

export interface Verdict {
  ok: boolean;
  text: string;
}

/**
 * Fetches the native proof of a shown fact and checks it is for exactly that key, value, height and root, and that
 * the node's verifier accepts it against the view's root.
 */
export async function verifyFact(api: PaymentsApi, fact: Fact): Promise<Verdict> {
  try {
    const { proof, verification } = await api.proof(fact);
    const mismatch = proofMismatch(fact, proof);
    if (verification.valid === true && mismatch === null) {
      return { ok: true, text: `verified at height ${fact.height} (root ${short(fact.stateRoot, 6)})` };
    }
    return { ok: false, text: `NOT verified (${mismatch ?? 'the verifier refused the proof'})` };
  } catch (error) {
    return { ok: false, text: `proof unavailable: ${error instanceof Error ? error.message : String(error)}` };
  }
}

export interface SessionsState {
  grants: GrantView[];
  local: StoredSession[];
}

/**
 * The account's committed grants and this browser's session keys, after deleting local keys that can never pay again
 * (expired, rejected, revoked or never executed).
 */
export async function loadSessions(api: PaymentsApi, info: Info, accountId: string): Promise<SessionsState> {
  const sessions = await api.sessions(accountId);
  const grants = sessions.grants;
  const committed = new Set(grants.map((grant) => grant.grantId));
  const local: StoredSession[] = [];
  for (const session of await listSessions(info.chainId, accountId)) {
    let receiptHeight: number | undefined;
    if (!committed.has(session.grantId) && session.notAfterMs > Date.now()) {
      // The grant id is the AUTHORIZE_SESSION intent id: its receipt says whether that intent was decided.
      // Only a verified receipt deletes a local key (ADR-059 D14).
      receiptHeight = await readReceipt(api, session.grantId, undefined, receiptSource(info))
        .then((receipt) => {
          const height = receipt.verified?.receipt.height;
          return height === undefined ? undefined : Number(height);
        }, () => undefined);
    }
    if (isStale(session, committed, sessions.committed.height, receiptHeight, Date.now(), info.maxIntentTtlMs)) {
      await deleteSession(session.id);
    } else {
      local.push(session);
    }
  }
  return { grants, local };
}

/** After an accepted revoke: the local key of that grant can never pay again. */
export async function forgetSession(chainId: string, accountId: string, grantId: string): Promise<void> {
  const local = (await listSessions(chainId, accountId)).find((session) => session.grantId === grantId);
  if (local) await deleteSession(local.id);
}

/**
 * Acts for an existing account instead of the credential's own: after ROTATE_OWNER the account keeps its id while a
 * new credential owns it. The account's committed owner must be the connected credential.
 */
export async function chooseAccount(api: PaymentsApi, credential: Credential, text: string, networkId: number):
  Promise<Credential> {
  const id = text.trim() ? parseAccountId(text, networkId) : credential.accountId;
  if (id !== credential.accountId) {
    const chosen = await api.account(id);
    const kind = credential.kind === PAYMENT_KEY ? 'PAYMENT_KEY' : 'STAKE_KEY';
    if (!chosen.registered || chosen.owner?.keyHash !== credential.keyHash || chosen.owner?.credentialKind !== kind) {
      throw new Error(`account ${shortId(accountIdBech32(id, networkId))} is not owned by this wallet's ${kind === 'PAYMENT_KEY' ? 'payment' : 'stake'}`
        + ' key at the committed height');
    }
  }
  return { ...credential, accountId: id };
}
