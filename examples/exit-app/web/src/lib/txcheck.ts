/**
 * The transaction check: the browser's own verdict on an unsigned transaction the builder returned, before the wallet
 * is asked to sign it. The builder is not trusted for value. Everything here comes from the transaction bytes, the
 * wallet's own CIP-30 answers, what the user chose (the exit card's amount, a forced request's fields) and the pinned
 * deployment; the builder's {@code expected} payout can only raise the bar, never lower it. Every rule is evaluated
 * and reported, so the review shows each one that failed.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import { parseAddress } from './address';
import type { Deployment } from './deployment';
import { fromHex, toHex } from './hex';
import { ownershipOf, type Ownership, type WalletView } from './ownership';
import type { ForcedRequestSpec } from './plutus';
import { checkBody, checkRequest } from './txrules';
import { decodeTransaction, DecodeError, type DecodedTx } from './txdecode';
import { emptyValue, fromApiValue, lovelaceOf, LOVELACE, minus, sum, unitOf, unitsOf, type ApiValue,
  type Value } from './value';

export type ActionKind = 'EXIT_CLAIM' | 'BALANCE_EXIT' | 'REFUND_RELEASED' | 'REFUND_UNCREDITED' | 'REFUND_ABSENT'
  | 'ACCEPT_PROVED' | 'CONSOLIDATE' | 'ENTER_EXIT_MODE' | 'FORCED_WITHDRAW' | 'FORCED_RELEASE' | 'FORCED_BURN';

/** Kinds that pay the user: the browser requires a payout of at least the card's amount (A2). */
export const PAYOUT_KINDS: ReadonlySet<ActionKind> = new Set<ActionKind>(['EXIT_CLAIM', 'BALANCE_EXIT',
  'REFUND_RELEASED', 'REFUND_UNCREDITED', 'REFUND_ABSENT', 'FORCED_BURN']);
/** Kinds that mint one forced-request token into the inbox and lock its lovelace there (R1). */
export const REQUEST_KINDS: ReadonlySet<ActionKind> = new Set<ActionKind>(['FORCED_WITHDRAW', 'FORCED_RELEASE']);

const ADA = 1_000_000n;
/** The fee cap a hoster may set in exit-app.json is clamped to this (A9). */
export const FEE_CAP_CEILING = 25n * ADA;

/** Caps. Only maxFeeLovelace is configurable (up to FEE_CAP_CEILING); the rest are constants. */
export const LIMITS = {
  maxFeeLovelace: 10n * ADA,
  /** The most lovelace, beyond the fee, the wallet may add to script outputs (min-UTxO supplements, A5). */
  maxSupplementLovelace: 5n * ADA,
  /** The most lovelace a forced request may lock in the inbox (returned by its burn, A1). */
  maxRequestDepositLovelace: 5n * ADA,
};
export type Limits = typeof LIMITS;

export function collateralCap(limits: Limits): bigint {
  return limits.maxFeeLovelace * 2n;
}

export interface BuildResponse {
  unsignedTxCborHex: string;
  txId: string;
  fee: string;
  validFromSlot?: number | string | null;
  ttlSlot?: number | string | null;
  requiredSigners?: string[];
  expected: { payTo: string; value: ApiValue } | null;
  /** The builder's description of the transaction (an object of plain fields); shown as text, never trusted. */
  summary?: unknown;
}

export interface CheckContext {
  kind: ActionKind;
  deployment: Deployment;
  /** The current L1 slot, from the deployment's slot configuration and this browser's clock. */
  nowSlot: bigint;
  /** For a payout kind, the amount on the card the user chose. */
  cardAmount?: Value | null;
  /** The address the browser told the builder to pay (BALANCE_EXIT), hex. */
  recipient?: string | null;
  /** For a forced request, what the user entered. */
  request?: ForcedRequestSpec | null;
  limits?: Partial<Limits>;
}

export type RuleId = 'decode' | 'wallet-value' | 'fee' | 'collateral' | 'payout' | 'mint' | 'signers' | 'network'
  | 'tx-id' | 'outputs' | 'body' | 'request';

export const RULE_TITLES: Record<RuleId, string> = {
  decode: 'The transaction decodes',
  'wallet-value': 'Rule 1 · Your wallet only pays the fee, deposits and capped supplements',
  fee: 'Rule 2 · The fee is bounded',
  collateral: 'Rule 3 · Collateral is yours and bounded',
  payout: 'Rule 4 · The payout reaches your address',
  mint: 'Rule 5 · No unexpected minting',
  signers: 'Rule 6 · Only your keys sign',
  network: 'Rule 7 · Right network, still valid',
  'tx-id': 'Rule 8 · The transaction id is the body\'s hash',
  outputs: 'Rule 9 · Every output pays you or a deployment script',
  body: 'Rule 10 · Only allowed transaction fields',
  request: 'Rule 11 · The forced request is what you entered',
};

export interface RuleResult {
  id: RuleId;
  title: string;
  ok: boolean;
  /** Each problem found, or one line saying what was checked. */
  detail: string[];
}

export interface CheckedOutput {
  index: number;
  address: Uint8Array;
  owner: 'you' | 'script' | 'other';
  value: Value;
}

export interface CheckReport {
  ok: boolean;
  rules: RuleResult[];
  decoded: DecodedTx | null;
  /** blake2b-256 of the body bytes, computed here. */
  txId: string | null;
  fee: bigint;
  /** What your wallet gains (positive) or spends (negative) per unit, fee included. */
  walletNet: Value;
  /** The payout this page required (card amount, raised by the builder's expected). */
  payout: Value | null;
  /** Lovelace your wallet adds to script outputs beyond the fee and the request deposit (A5). */
  supplement: bigint;
  /** Lovelace locked in a forced request's inbox output. */
  requestDeposit: bigint;
  outputs: CheckedOutput[];
  ownership: Ownership;
}

export function fmt(value: Value): string {
  const units = unitsOf(value);
  return units.length === 0 ? 'nothing' : units.map((unit) => `${value.get(unit)} ${unit}`).join(', ');
}

function covers(value: Value, need: Value): boolean {
  return unitsOf(need).every((unit) => (value.get(unit) ?? 0n) >= need.get(unit)!);
}

function maxValue(a: Value, b: Value): Value {
  const out = emptyValue();
  for (const unit of unitsOf(a, b)) {
    const n = (a.get(unit) ?? 0n) > (b.get(unit) ?? 0n) ? a.get(unit)! : b.get(unit) ?? 0n;
    if (n > 0n) out.set(unit, n);
  }
  return out;
}

export function checkTransaction(build: BuildResponse, wallet: WalletView, context: CheckContext): CheckReport {
  const limits: Limits = { ...LIMITS, ...context.limits };
  if (limits.maxFeeLovelace > FEE_CAP_CEILING) limits.maxFeeLovelace = FEE_CAP_CEILING;
  const { deployment } = context;
  const own = ownershipOf(wallet, deployment.networkId, deployment.plbScriptHash);
  const rules: RuleResult[] = [];
  const report = (id: RuleId, problems: string[], okText: string) =>
    rules.push({ id, title: RULE_TITLES[id], ok: problems.length === 0, detail: problems.length ? problems : [okText] });

  let decoded: DecodedTx;
  try {
    decoded = decodeTransaction(build.unsignedTxCborHex);
  } catch (error) {
    report('decode', [error instanceof DecodeError ? error.message : `it cannot be read (${String(error)})`], '');
    return { ok: false, rules, decoded: null, txId: null, fee: 0n, walletNet: emptyValue(), payout: null,
      supplement: 0n, requestDeposit: 0n, outputs: [], ownership: own };
  }
  report('decode', [], 'A Conway transaction: body, witness set, validity flag, auxiliary data.');
  const body = decoded.body;
  const outputs: CheckedOutput[] = body.outputs.map((out, index) => ({
    index, address: out.address, value: out.value,
    owner: own.isWalletAddress(out.address) ? 'you'
      : deployment.scriptAddresses.has(toHex(out.address)) ? 'script' : 'other'
  }));

  // The payout the browser requires (A2): the card's amount for a payout kind, raised by the builder's expected.
  const payoutProblems: string[] = [];
  let expected: Value | null = null;
  let payTo: string | null = context.recipient ?? null;
  if (build.expected) {
    try {
      expected = fromApiValue(build.expected.value);
      const declared = toHex(fromHex(build.expected.payTo));
      if (payTo && declared !== payTo) payoutProblems.push('the builder declares a payout to another address than the '
        + 'recipient this page chose');
      payTo = payTo ?? declared;
    } catch (error) {
      payoutProblems.push(`the declared payout is malformed (${error instanceof Error ? error.message : error})`);
    }
  }
  const payoutKind = PAYOUT_KINDS.has(context.kind);
  let required: Value | null = null;
  if (payoutKind) {
    if (!context.cardAmount || context.cardAmount.size === 0) payoutProblems.push('this page has no amount to require');
    required = maxValue(context.cardAmount ?? emptyValue(), expected ?? emptyValue());
  } else if (expected) {
    required = expected;
  }
  let payoutOutput: CheckedOutput | null = null;
  if (required) {
    if (payTo && !own.isWalletAddress(fromHex(payTo))) payoutProblems.push('the payout address is not this wallet\'s');
    // The smallest covering output: a change output also covers the amount, but then the supplement in rule 1
    // counts the change as payout, and a transaction that pays nothing new is refused there.
    payoutOutput = outputs.filter((out) => out.owner === 'you' && (!payTo || toHex(out.address) === payTo)
      && covers(out.value, required!))
      .sort((a, b) => (lovelaceOf(a.value) < lovelaceOf(b.value) ? -1 : 1))[0] ?? null;
    if (!payoutOutput) {
      payoutProblems.push(`no output pays ${payTo ? 'the payout address' : 'your address'} at least ${fmt(required)}`);
    }
  }

  // Rule 1: wallet value (A5). Inputs are the wallet's only if the wallet reported them.
  const walletIn = sum(body.inputs.filter((input) => own.utxos.has(input)).map((input) => own.utxos.get(input)!.value));
  const walletOut = sum(outputs.filter((out) => out.owner === 'you').map((out) => out.value));
  const net = minus(walletOut, walletIn);
  const request = REQUEST_KINDS.has(context.kind) ? checkRequest(body, outputs, context, limits) : null;
  const deposit = request?.deposit ?? 0n;
  const payoutLovelace = payoutOutput ? lovelaceOf(payoutOutput.value) : 0n;
  const supplement = payoutLovelace - body.fee - lovelaceOf(net) - deposit;
  const valueProblems: string[] = [];
  const floor = (required ? lovelaceOf(required) : 0n) - body.fee - deposit - limits.maxSupplementLovelace;
  if (lovelaceOf(net) < floor) {
    valueProblems.push(`your wallet's lovelace changes by ${lovelaceOf(net)}, below the ${floor} allowed (payout `
      + `${required ? lovelaceOf(required) : 0n} − fee ${body.fee} − deposit ${deposit} − supplement cap ${
        limits.maxSupplementLovelace})`);
  }
  if (supplement > limits.maxSupplementLovelace) {
    valueProblems.push(`it adds ${supplement} lovelace of your wallet's to script outputs, above the cap of ${
      limits.maxSupplementLovelace}`);
  }
  for (const unit of unitsOf(walletIn, net, required ?? emptyValue())) {
    if (unit === LOVELACE) continue;
    const want = required?.get(unit) ?? 0n;
    const got = net.get(unit) ?? 0n;
    if (got < want) valueProblems.push(`token ${unit} changes by ${got} in your wallet, below the ${want} required`);
  }
  report('wallet-value', valueProblems, `Your wallet changes by ${fmt(net)}; supplements ${
    supplement > 0n ? supplement : 0n} lovelace.`);

  // Rule 2: fee.
  const feeProblems: string[] = [];
  if (body.fee > limits.maxFeeLovelace) {
    feeProblems.push(`the fee of ${body.fee} lovelace is above this page's cap of ${limits.maxFeeLovelace}`);
  }
  if (!/^\d+$/.test(String(build.fee)) || BigInt(build.fee) !== body.fee) {
    feeProblems.push(`the builder says the fee is ${build.fee}, but the body's fee field is ${body.fee}`);
  }
  report('fee', feeProblems, `${body.fee} lovelace, at most ${limits.maxFeeLovelace}.`);

  // Rule 3: collateral.
  const collateralProblems: string[] = [];
  const cap = collateralCap(limits);
  for (const input of body.collateral) {
    if (!own.utxos.has(input)) collateralProblems.push(`collateral input ${input} is not one of this wallet's UTxOs`);
  }
  const collateralIn = sum(body.collateral.filter((input) => own.utxos.has(input))
    .map((input) => own.utxos.get(input)!.value));
  const returned = body.collateralReturn?.value ?? emptyValue();
  if (body.collateralReturn && !own.isWalletAddress(body.collateralReturn.address)) {
    collateralProblems.push('the collateral return pays an address that is not this wallet\'s');
  }
  const atRisk = lovelaceOf(collateralIn) - lovelaceOf(returned);
  if (body.collateral.length > 0 && atRisk > cap) {
    collateralProblems.push(`${atRisk} lovelace of collateral is at risk, above the cap of ${cap}`);
  }
  if (body.totalCollateral !== null && body.totalCollateral > cap) {
    collateralProblems.push(`the total collateral of ${body.totalCollateral} is above the cap of ${cap}`);
  }
  for (const unit of unitsOf(collateralIn)) {
    if (unit !== LOVELACE && (returned.get(unit) ?? 0n) < (collateralIn.get(unit) ?? 0n)) {
      collateralProblems.push(`token ${unit} in the collateral is not returned in full`);
    }
  }
  report('collateral', collateralProblems, body.collateral.length === 0 ? 'No collateral.'
    : `${atRisk} lovelace at risk only if a script fails, at most ${cap}.`);

  // Rule 4: payout.
  report('payout', payoutProblems, required ? `Output ${payoutOutput?.index} pays your address ${fmt(required)} or more.`
    : 'This action pays out nothing.');

  // Rule 5: minting.
  const mintProblems: string[] = [];
  const policy = deployment.inboxPolicyId;
  if (REQUEST_KINDS.has(context.kind) || context.kind === 'FORCED_BURN') {
    const minting = REQUEST_KINDS.has(context.kind);
    if (!policy) mintProblems.push('the deployment pins no forced inbox policy');
    for (const asset of body.mint) {
      if (asset.policyId !== policy) mintProblems.push(`it mints under policy ${asset.policyId}, not the inbox's`);
      else if (minting && asset.quantity !== 1n) mintProblems.push(`it mints ${asset.quantity} request tokens, not 1`);
      else if (!minting && asset.quantity >= 0n) mintProblems.push('a burn mints a request token');
    }
    if (minting && body.mint.length !== 1) mintProblems.push('a request mints exactly one inbox token');
    if (!minting && body.mint.length === 0) mintProblems.push('a burn burns at least one request token');
  } else if (body.mint.length > 0) {
    mintProblems.push(`it mints or burns ${body.mint.map((m) => `${m.quantity} ${unitOf(m.policyId, m.assetName)}`)
      .join(', ')}; this action mints nothing`);
  }
  report('mint', mintProblems, body.mint.length ? 'Only the forced inbox token.' : 'Nothing is minted.');

  // Rule 6: required signers (A7).
  const signerProblems = body.requiredSigners.filter((s) => !own.paymentKeys.has(s) && !own.stakeKeys.has(s))
    .map((s) => `required signer ${s} is not this wallet's key`);
  report('signers', signerProblems, body.requiredSigners.length
    ? `Required signers are all this wallet's keys (${body.requiredSigners.length}).` : 'No extra required signers.');

  // Rule 7: network and validity.
  const networkProblems: string[] = [];
  const networkId = deployment.networkId;
  if (body.networkId !== null && body.networkId !== networkId) {
    networkProblems.push(`the body's network id is ${body.networkId}, not the deployment's ${networkId}`);
  }
  const wrongNetwork = (address: Uint8Array) => {
    try {
      return parseAddress(address).networkId !== networkId;
    } catch {
      return true;
    }
  };
  for (const out of outputs) {
    if (out.owner === 'you' && wrongNetwork(out.address)) networkProblems.push(`output ${out.index} is on another network`);
  }
  if (body.collateralReturn && wrongNetwork(body.collateralReturn.address)) {
    networkProblems.push('the collateral return is on another network');
  }
  if (body.ttl === null) networkProblems.push('it has no validity upper bound (TTL)');
  else if (body.ttl <= context.nowSlot) {
    networkProblems.push(`its TTL (slot ${body.ttl}) has passed (now slot ${context.nowSlot})`);
  }
  if (body.validityStart !== null && body.ttl !== null && body.validityStart >= body.ttl) {
    networkProblems.push('its validity window is empty');
  }
  report('network', networkProblems, `Network id ${networkId}; valid until slot ${body.ttl}.`);

  // Rule 8: the id.
  const txId = toHex(blake2b(decoded.bodyBytes, { dkLen: 32 }));
  report('tx-id', String(build.txId).toLowerCase() === txId ? [] : [`the builder says ${build.txId}, the body hashes `
    + `to ${txId}`], txId);

  // Rule 9: the output allow-list (A3).
  report('outputs', outputs.filter((out) => out.owner === 'other')
    .map((out) => `output ${out.index} pays an address that is neither yours nor a deployment script (${
      fmt(out.value)})`), `${outputs.length} output(s): yours or the deployment's scripts.`);

  // Rule 10: the body allow-list (A4, A6).
  report('body', checkBody(decoded, deployment), 'Inputs, outputs, scripts and the fields above only.');

  // Rule 11: the forced request (A1).
  if (request) {
    report('request', request.problems, 'One inbox output with one request token and the datum you entered.');
  }

  return {
    ok: rules.every((rule) => rule.ok), rules, decoded, txId, fee: body.fee, walletNet: net, payout: required,
    supplement: supplement > 0n ? supplement : 0n, requestDeposit: deposit, outputs, ownership: own
  };
}

