/**
 * The client's actions, independent of the UI (#109 §3.1, ADR-059 D13/D14). Every app-ledger action is an
 * IntentEnvelopeV1 that this client encodes, cross-checks with the node's encoder, shows in a review, has signed with
 * CIP-30 signData (or a session key), pre-checks with the payments domain API and submits through the node's ordinary
 * message route. L1 deposits are built by the domain API, decoded and checked here, signed with signTx and submitted by
 * the wallet. The UI passes a {@link Reviewer} that shows the review sheet and resolves only when the user approves.
 */
import {
  ApiError, type AccountView, type ActionState, type AssetInstructions, type AssetView, type Balance, type Committed,
  type DepositLookup, type DepositRecordView, type GrantView, type HeldDeposit, type Info, type PaymentsApi,
  type ProofRef, type ReceiptView, type VaultView
} from './lib/api';
import { formatUnits, toBaseUnits } from './lib/amounts';
import { addressToBech32 } from './lib/bech32';
import type { ClientConfig } from './lib/config';
import { depositDatum, verifyDeposit, type DecodedDeposit } from './lib/deposit';
import { assetIdText, listingText, short, vaultLabel } from './lib/display';
import { describeCode } from './lib/errors';
import { assetView, depositId, laneId, openVaultId, payableRefundAddress, unitOf, type AssetRef } from './lib/lanes';
import type { Guidance } from './lib/recovery';
import { decodeDepositValue, decodeReceiptValue, depositKeyHex, receiptKeyHex } from './lib/explorer';
import { fromHex, randomBytes, toHex } from './lib/hex';
import { accountIdBech32, ownerAddress, parseAccountId, parseAddress, parseRecipient, recipientAccountId,
  shortId } from './lib/ids';
import { bodyFromJson, credentialFromAddress, encodeEnvelope, INTENT_TOPIC, intentId, ownerMessage, PAYMENT_KEY,
  sessionMessage, type Action, type Authorizer, type Credential, type IntentDomain } from './lib/intents';
import { proofMismatch, type Fact } from './lib/proof';
import { recipientFields, recipientProblem, resolveRecipient, type ResolvedRecipient } from './lib/recipient';
import { deleteSession, generateSessionKey, isStale, listSessions, MAX_SESSION_VALIDITY_MS, saveSession,
  signWithSession, type StoredSession } from './lib/session';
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
    CLAIM_DEPOSIT: 'Claim held deposit', RELEASE_DEPOSIT: 'Release held deposit'
  }[action] ?? action;
}

// ------------------------------------------------------------------ the intent pipeline

/**
 * Encodes the intent locally, cross-checks the bytes with the node's encoder, gets the user's approval, signs, has
 * the domain API pre-check the signed message, and submits it through the host's SUBMIT route.
 */
export async function runIntent(ctx: FlowContext, action: Action, bodyJson: Record<string, unknown>, fields: Field[],
                                session?: StoredSession): Promise<Submitted> {
  const { api, info, wallet, account } = ctx;
  if (!ownsAccount(ctx.view, ctx.credential)) throw new Error('this wallet does not own the account');
  const body = bodyFromJson(action, bodyJson);
  const notAfterMs = Date.now() + Math.max(30_000, Math.min(300_000, info.maxIntentTtlMs - 60_000));
  const nonce = toHex(randomBytes(16));
  const authorizer: Authorizer = session ? { kind: 'SESSION', grantId: session.grantId } : { kind: 'OWNER' };
  const envelope = encodeEnvelope({ domain: info.intentDomain, action, accountId: account.accountId, authorizer,
    nonce, notAfterMs, body });
  const id = intentId(envelope);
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
  await api.submit(INTENT_TOPIC, prepared.bodyHex);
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
                                   extra: Field[] = []): Promise<Submitted> {
  const vault = vaultById(ctx.info, vaultId);
  const to = await checkedRecipient(ctx, toText);
  return runIntent(ctx, 'TRANSFER', { asset: { policyId: vault.asset.policyId, assetName: vault.asset.assetName },
    toAccount: to.accountId, amount: amount.toString() },
  [...transferFields(vault, amount, to, networkOf(ctx.info)), ...extra]);
}

export interface SessionInput {
  vaultId: string;
  perPayment: string;
  total: string;
  minutes: string;
  recipient: string;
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
    actions: ['TRANSFER'], limits: [{ vaultId: vault.vaultId, perPayment: per.toString(), cumulative: total.toString() }],
    recipients, notAfterMs }, [['Session key', toHex(key.publicKey)], ['May do', 'TRANSFER only (never withdraw)'],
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
                                 amountText: string): Promise<Submitted> {
  const vault = vaultById(ctx.info, vaultId);
  const amount = toBaseUnits(amountText, vault.decimals);
  const to = await checkedRecipient(ctx, toText);
  return runIntent(ctx, 'TRANSFER', { asset: { policyId: vault.asset.policyId, assetName: vault.asset.assetName },
    toAccount: to.accountId, amount: amount.toString() }, [['Send', `${formatUnits(amount, vault.decimals)} ${vaultLabel(vault)}`],
    ['Amount (base units)', amount.toString()], ['To account', accountIdBech32(to.accountId, networkOf(ctx.info))],
    ['To account (hex)', to.accountId], ['Signed by', `session ${short(session.grantId)}`]],
  session);
}

export async function revokeSession(ctx: FlowContext, grantId: string): Promise<Submitted> {
  return { ...await runIntent(ctx, 'REVOKE_SESSION', { grantId }, [['Revoke grant', grantId]]), grantId };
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
 * judged the exact amounts) or HELD (a lane or unlisted token, never a dedicated vault), with {@code held} and the
 * resolution agreeing. NEVER_CREDITED, CREDITED_IF_FITS (the instructions' outcome, not the builder's), an unknown or
 * missing value, or a contradiction stops the flow before any review or signature.
 */
export function builtOutcome(built: { outcome?: string; held?: boolean; resolution?: string }, vault: VaultView):
  'CREDITED' | 'HELD' {
  const resolution = resolutionOf(vault);
  if (built.resolution !== resolution) {
    throw new Error(`the node built a ${String(built.resolution)} deposit for a ${resolution} target; `
      + 'refusing to sign');
  }
  if (built.outcome === 'CREDITED' && built.held === false) return 'CREDITED';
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

/** What one deposit read established, once validated: a definitive miss, or a decoded, proof-verified record. */
export type DepositRead =
  | { kind: 'miss'; committed?: Committed }
  | { kind: 'record'; held: HeldDeposit };

/** A read that is not a verified answer for the request: shown as "Unavailable", never as a miss. */
export class Unverified extends Error {}

export interface DepositRequest {
  scope: string;
  txId: string;
  outputIndex: number;
  /** The token entered (for an open-vault scope); forwarded as the unit, never replaced by the node's. */
  asset: AssetRef | null;
}

/**
 * The record decoded from its proof's value when it is exactly the record asked for: the key is this deposit's, the
 * id, vault and output are the request's, the shape is a deposit, and the node's JSON (a consistency check only)
 * agrees field by field; otherwise null. Only the decoded fields are returned.
 */
export function decodedRecord(json: DepositRecordView | undefined, proof: { keyHex?: string; valueHex?: unknown },
                              id: string, scope: string,
                              outpoint?: { txId: string; outputIndex: number }): DepositRecordView | null {
  if (!json || typeof proof.valueHex !== 'string' || !proof.valueHex || proof.keyHex !== depositKeyHex(id)) {
    return null;
  }
  let decoded;
  try {
    decoded = decodeDepositValue(proof.valueHex);
  } catch {
    return null;
  }
  const record: DepositRecordView = { status: decoded.status, reason: decoded.reason, shape: decoded.shape,
    slot: decoded.slot, beneficiary: decoded.beneficiary, height: decoded.height,
    registeredQuantity: decoded.registeredQuantity.toString(), lovelace: decoded.lovelace.toString(),
    creditedAmount: decoded.creditedAmount.toString(), creditedLovelace: decoded.creditedLovelace.toString(),
    vaultId: decoded.vaultId, txId: decoded.txId, outputIndex: decoded.outputIndex };
  if (decoded.depositId !== id || decoded.vaultId !== scope || decoded.shape !== 'DEPOSIT'
    || depositId(decoded.vaultId, decoded.txId, decoded.outputIndex) !== id
    || (outpoint && (decoded.txId !== outpoint.txId || decoded.outputIndex !== outpoint.outputIndex))) {
    return null;
  }
  for (const key of Object.keys(record) as (keyof DepositRecordView)[]) {
    if (json[key] === undefined || String(json[key]) !== String(record[key])) return null;
  }
  return record;
}

/**
 * The lane a record is under, from the chain info as it is now, by lane id and asset: the listed lane whose id is
 * {@code scope} and whose asset is {@code asset}; null when no lane is listed under it; 'conflict' when the info's
 * lane is another asset, or the node's own lane object disagrees with the info's.
 */
export function resolveLane(info: Info, scope: string, asset: AssetView,
                            claimed: HeldDeposit['lane'] | undefined): VaultView | null | 'conflict' {
  const lane = info.vaults.find((vault) => vault.vaultId === scope && vault.kind === 'LANE') ?? null;
  if (lane && unitOf(lane.asset) !== asset.unit) return 'conflict';
  if (claimed && (!lane || claimed.vaultId !== lane.vaultId || unitOf(claimed.asset) !== unitOf(lane.asset)
    || claimed.ticker !== lane.ticker || claimed.decimals !== lane.decimals)) {
    return 'conflict';
  }
  return lane;
}

/** Whether a proof fact's inclusion proof verifies against the root it names (the node's verifier and its key). */
export async function proofHolds(api: PaymentsApi, proof: { keyHex: string; valueHex: string | null; height: number },
                                 committed: Committed): Promise<boolean> {
  if (proof.height !== committed.height) return false;
  return (await verifyFact(api, { keyHex: proof.keyHex, valueHex: proof.valueHex, height: committed.height,
    stateRoot: committed.stateRoot })).ok;
}

/**
 * The one validator of a deposit read, for the first read and every re-read: the answer must name the scope and
 * DepositId asked, and its proof must be of that deposit's key at the answer's committed point. A negative answer is
 * a miss only with found=false, no record and, if it carries a proof, one of this key with no value. A positive one
 * is accepted only once its inclusion proof verifies against the committed root and the decoded record is exactly the
 * output asked; only the decoded fields are kept. Anything else throws {@link Unverified}.
 */
export async function validateRead(api: PaymentsApi, info: Info, request: DepositRequest,
                                   answer: DepositLookup | 'not-found', notFoundBody?: Record<string, unknown>):
  Promise<DepositRead> {
  const id = depositId(request.scope, request.txId, request.outputIndex);
  const key = depositKeyHex(id);
  if (answer === 'not-found') {
    const body = notFoundBody ?? {};
    const scope = (body.scope as { vaultId?: unknown } | undefined)?.vaultId;
    if (scope !== request.scope || body.depositId !== id || body.deposit !== undefined || body.found === true) {
      throw new Unverified('the node\'s miss is not for this deposit');
    }
    return provedMiss(api, info, key, body.proof as ProofRef | undefined, body.committed as Committed | undefined);
  }
  if (answer.scope?.vaultId !== request.scope || answer.depositId !== id || !answer.committed) {
    throw new Unverified('the node answered for another deposit');
  }
  if (answer.found === false) {
    if (answer.deposit !== undefined) throw new Unverified('the node\'s miss carries a record');
    return provedMiss(api, info, key, answer.proof, answer.committed);
  }
  if (answer.found !== true || !answer.proof || answer.proof.keyHex !== key
    || answer.proof.height !== answer.committed.height) {
    throw new Unverified('the node\'s record is not proved at its committed point');
  }
  const record = decodedRecord(answer.deposit, answer.proof, id, request.scope, request);
  if (!record) throw new Unverified('the node\'s record is not the record of this output');
  const asset = assetView(request.asset ?? { policyId: '', assetName: '' });
  const lane = resolveLane(info, request.scope, asset, undefined);
  if (lane === 'conflict') throw new Unverified('the lane under this scope is another token than the one entered');
  if (!await proofHolds(api, answer.proof, answer.committed)) {
    throw new Unverified('the record\'s inclusion proof does not verify against the committed root');
  }
  return { kind: 'record', held: { depositId: id, laneId: request.scope, asset, listed: !!lane, lane,
    deposit: record, proof: answer.proof, claim: answer.claim, release: answer.release,
    recovery: answer.recovery as Guidance | undefined, scopeKind: answer.scope.kind, committed: answer.committed } };
}

/**
 * A miss counts only as proved (W55, W56): an exclusion proof of exactly this deposit's key, with no value, at the
 * answer's committed height and root, at or after the chain info's point shown (A30), verified against that root.
 */
async function provedMiss(api: PaymentsApi, info: Info, key: string, proof: ProofRef | undefined,
                          committed: Committed | undefined): Promise<DepositRead> {
  if (!committed || !proof || proof.keyHex !== key || proof.valueHex !== null || proof.height !== committed.height) {
    throw new Unverified('the node\'s miss carries no exclusion proof of this deposit\'s key at its point');
  }
  // A30: at or after the chain info's point (the same root at the same height); an older miss proves nothing now.
  if (committed.height < info.committed.height
    || (committed.height === info.committed.height && committed.stateRoot !== info.committed.stateRoot)) {
    throw new Unverified('the node\'s miss is older than the chain\'s current point');
  }
  if (!await proofHolds(api, proof, committed)) {
    throw new Unverified('the exclusion proof does not verify against the committed root');
  }
  return { kind: 'miss', committed };
}

/** Reads one deposit by outpoint under one scope (forwarding the entered unit) and validates the answer. */
export async function readDeposit(api: PaymentsApi, info: Info, request: DepositRequest): Promise<DepositRead> {
  let answer: DepositLookup;
  try {
    answer = await api.deposit(request.scope, request.txId, request.outputIndex,
      request.asset?.policyId ? unitOf(request.asset) : undefined);
  } catch (error) {
    if (error instanceof ApiError && error.status === 404 && error.code === 'UNKNOWN_VAULT') {
      return validateRead(api, info, request, 'not-found', error.body);
    }
    throw error;
  }
  return validateRead(api, info, request, answer);
}

/** Tries each scope in order; a definitive miss moves on, anything unverified stops the scan. */
export async function findDeposit(api: PaymentsApi, info: Info, scopes: string[], txId: string, outputIndex: number,
                                  asset: AssetRef | null): Promise<DepositRead> {
  let committed: Committed | undefined;
  for (const scope of scopes) {
    const read = await readDeposit(api, info, { scope, txId, outputIndex, asset });
    if (read.kind === 'record') return read;
    committed = read.committed;
  }
  // Every scope's miss was proved at the chain info's point; the aggregate keeps it.
  return { kind: 'miss', committed };
}

/**
 * A held-index entry, checked: its record decoded from its proof and bound to its id and lane, its lane resolved
 * from the chain info now (a conflicting lane object is refused). The inclusion proof is verified separately
 * ({@link proofHolds}) before the entry is shown.
 */
export function checkedHeld(info: Info, held: HeldDeposit): HeldDeposit | null {
  const record = decodedRecord(held.deposit ?? undefined, held.proof, held.depositId, held.laneId);
  if (!record) return null;
  const lane = resolveLane(info, held.laneId, held.asset, held.lane);
  if (lane === 'conflict') return null;
  return { ...held, deposit: record, lane, listed: !!lane };
}

/**
 * An intent's receipt, accepted only as its own (W63): the proof is of {@code receiptKeyHex(intentId)} at the view's
 * committed height; a found receipt is decoded from the proven value, names this intent (and this action), agrees with
 * the JSON, and its inclusion proof verifies against the committed root. The returned receipt fields are the decoded
 * ones. No receipt yet is {@code found: false} with a verified exclusion proof; anything else throws
 * {@link Unverified}, so another intent's receipt never marks this one accepted.
 */
export async function verifiedReceipt(api: PaymentsApi, intentId: string, action?: string): Promise<ReceiptView> {
  const view = await api.receipt(intentId);
  const key = receiptKeyHex(intentId);
  if (!view || !view.committed || !view.proof || view.proof.keyHex !== key
    || view.proof.height !== view.committed.height || (view.intentId !== undefined && view.intentId !== intentId)) {
    throw new Unverified('the node answered with another intent\'s receipt');
  }
  if (view.found !== true) {
    if (view.found !== false || view.receipt || view.proof.valueHex !== null) {
      throw new Unverified('the node\'s receipt view contradicts itself');
    }
    // A29: "no receipt yet" only as a verified absence, since expiry is judged from it.
    if (!await proofHolds(api, view.proof, view.committed)) {
      throw new Unverified('the receipt\'s exclusion proof does not verify against the committed root');
    }
    return { ...view, receipt: undefined };
  }
  if (typeof view.proof.valueHex !== 'string') throw new Unverified('the receipt has no proven value');
  let value;
  try {
    value = decodeReceiptValue(view.proof.valueHex);
  } catch {
    throw new Unverified('the receipt record does not decode');
  }
  if (value.intentId !== intentId || (action !== undefined && value.action !== action)) {
    throw new Unverified('the receipt record is another intent\'s');
  }
  if (view.receipt && (view.receipt.outcome !== value.outcome || (view.receipt.reason ?? '') !== value.reason
    || view.receipt.height !== value.height)) {
    throw new Unverified('the receipt view disagrees with its proven record');
  }
  if (!await proofHolds(api, view.proof, view.committed)) {
    throw new Unverified('the receipt\'s inclusion proof does not verify against the committed root');
  }
  return { ...view, receipt: { accountId: value.accountId, action: value.action, amount: value.amount.toString(),
    outcome: value.outcome, reason: value.reason, height: value.height } };
}

/** The node's deposit verdict for one target: its instructions, or a refusal naming why. */
export type DepositVerdict = { instructions: AssetInstructions } | { refused: ApiError };

const OUTCOMES = new Set(['CREDITED', 'CREDITED_IF_FITS', 'HELD']);
const RESOLUTIONS = new Set(['DEDICATED', 'LANE', 'UNLISTED']);
const REFUSALS = new Set(['EXIT_MODE', 'DEPOSITS_PAUSED', 'NEVER_CREDITED', 'VAULT_NOT_ACTIVE',
  'UNPAYABLE_REFUND_ADDRESS']);
/**
 * Refusals the route gives before it resolves a target (the request itself cannot be served): definitive, shown with
 * their message, and not retried; they name no target or point to bind.
 */
export const PRE_TARGET_REFUSALS = new Set(['PROGRAMMABLE_VAULT', 'ACCOUNT_NOT_REGISTERED', 'UNSUPPORTED_ADDRESS',
  'WRONG_NETWORK', 'DATUM_TOO_LARGE', 'UNLISTED_ASSET', 'UNKNOWN_VAULT']);

/**
 * Accepts the node's deposit verdict only when it is a recognized outcome (or refusal) for exactly the target asked
 * ({@code vaultId}: the dedicated vault or the lane id), judged at the chain info's committed point; anything else
 * throws {@link Unverified} and nothing of it is promised.
 */
export function checkVerdict(verdict: DepositVerdict, vaultId: string, info: Info): DepositVerdict {
  if ('refused' in verdict && PRE_TARGET_REFUSALS.has(verdict.refused.code)) return verdict;
  const answer: { vaultId?: unknown; committed?: Committed } = 'refused' in verdict
    ? (verdict.refused.body ?? {}) as { vaultId?: unknown; committed?: Committed } : verdict.instructions;
  if ('refused' in verdict && !REFUSALS.has(verdict.refused.code)) {
    throw new Unverified(`the node refused with ${verdict.refused.code}`);
  }
  if ('instructions' in verdict && (!OUTCOMES.has(verdict.instructions.outcome)
    || !RESOLUTIONS.has(verdict.instructions.resolution)
    || verdict.instructions.held !== (verdict.instructions.outcome === 'HELD'))) {
    throw new Unverified('the node\'s verdict is not one this client knows');
  }
  if (answer.vaultId !== vaultId) throw new Unverified('the node\'s verdict is for another target');
  if (answer.committed?.height !== info.committed.height || answer.committed.stateRoot !== info.committed.stateRoot) {
    throw new Unverified('the node\'s verdict is not at the chain\'s current point');
  }
  return verdict;
}

/** Reads and checks the verdict for a deposit of {@code unit} to {@code vaultId}. */
export async function readVerdict(api: PaymentsApi, info: Info, unit: string, vaultId: string, address: string,
                                  accountId: string): Promise<DepositVerdict> {
  let verdict: DepositVerdict;
  try {
    verdict = { instructions: await api.assetDepositInstructions(unit, address, accountId) };
  } catch (error) {
    if (!(error instanceof ApiError) || error.status < 400 || error.status >= 500) throw error;
    verdict = { refused: error };
  }
  return checkVerdict(verdict, vaultId, info);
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
      receiptHeight = await api.receipt(session.grantId).then((receipt) => receipt.receipt?.height, () => undefined);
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
