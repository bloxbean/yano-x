/**
 * Two rules of the transaction check kept apart for size: the body allow-list (A4, A6) and the forced request
 * (A1). See txcheck.ts.
 */
import { parseAddress } from './address';
import { mapEntrySpans } from './cbor';
import { timeOfSlot, type Deployment } from './deployment';
import { toHex } from './hex';
import { matchForcedDatum } from './plutus';
import type { CheckContext, CheckedOutput, Limits } from './txcheck';
import type { DecodedTx, TxBody } from './txdecode';
import { LOVELACE, lovelaceOf } from './value';

const FIELD_NAMES: Record<string, string> = {
  4: 'certificates', 6: 'protocol updates', 7: 'an auxiliary data hash', 19: 'votes', 20: 'proposals',
  21: 'a treasury value', 22: 'a treasury donation'
};

/** Body keys a user transaction may carry (A4). */
const ALLOWED_KEYS = new Set([0, 1, 2, 3, 5, 8, 9, 11, 13, 14, 15, 16, 17, 18].map(String));

export function checkBody(decoded: DecodedTx, deployment: Deployment): string[] {
  const problems: string[] = [];
  const body = decoded.body;
  const present: string[] = [...body.unknownKeys];
  if (body.certificates > 0) present.push('4');
  if (body.auxiliaryDataHash !== null) present.push('7');
  if (body.votingProcedures) present.push('19');
  if (body.proposalProcedures) present.push('20');
  if (body.treasury !== null) present.push('21');
  if (body.donation !== null) present.push('22');
  for (const key of present) {
    if (!ALLOWED_KEYS.has(key)) problems.push(`it carries ${FIELD_NAMES[key] ?? `body field ${key}`}`);
  }
  for (const withdrawal of body.withdrawals) {
    let hash: string | null = null;
    try {
      const view = parseAddress(withdrawal.rewardAddress);
      hash = view.payment === null && view.stake?.kind === 'script' ? view.stake.hash : null;
    } catch {
      hash = null;
    }
    if (!hash || !deployment.withdrawalScriptHashes.has(hash)) {
      problems.push(`it withdraws from reward account ${toHex(withdrawal.rewardAddress)}, which is not a deployment `
        + 'script');
    }
  }
  if (!decoded.isValid) problems.push('it is marked invalid (it would only take collateral)');
  if (decoded.auxiliaryData) problems.push('it carries auxiliary data');
  let witnessKeys: number[] = [];
  try {
    witnessKeys = mapEntrySpans(decoded.witnessSetBytes).entries
      .map(({ key }) => (key.kind === 'uint' ? Number(key.value) : -1));
  } catch {
    problems.push('the builder\'s witness set is not a definite map, so signatures cannot be added to it');
  }
  for (const key of witnessKeys) {
    if (key === 0 || key === 1 || key === 2) {
      problems.push(`the builder's witness set already has ${['key signatures', 'native scripts',
        'bootstrap signatures'][key]}`);
    }
  }
  const seen = new Set<string>();
  for (const input of body.inputs) {
    if (seen.has(input)) problems.push(`it spends ${input} twice`);
    seen.add(input);
  }
  return problems;
}

/**
 * A1: exactly one output carries inbox tokens; it is at the inbox address, carries exactly one inbox token and the
 * datum rebuilt from what the user entered, with postedAtMs inside the validity window, and at most the deposit cap.
 */
export function checkRequest(body: TxBody, outputs: CheckedOutput[], context: CheckContext, limits: Limits):
  { problems: string[]; deposit: bigint } {
  const problems: string[] = [];
  const { deployment, request } = context;
  const policy = deployment.inboxPolicyId;
  if (!policy || !deployment.inboxAddress) {
    return { problems: ['the deployment pins no forced inbox policy and address'], deposit: 0n };
  }
  const carriers = outputs.filter((out) => [...out.value.keys()].some((unit) => unit !== LOVELACE
    && unit.startsWith(policy)));
  if (carriers.length !== 1) {
    return { problems: [`${carriers.length} outputs carry inbox tokens; a request has exactly one`], deposit: 0n };
  }
  const inbox = carriers[0];
  const deposit = lovelaceOf(inbox.value);
  if (toHex(inbox.address) !== deployment.inboxAddress) problems.push('the request output is not at the inbox address');
  const tokens = [...inbox.value.entries()].filter(([unit]) => unit.startsWith(policy));
  if (tokens.length !== 1 || tokens[0][1] !== 1n) problems.push('the request output does not carry exactly one token');
  if (deposit > limits.maxRequestDepositLovelace) {
    problems.push(`the request locks ${deposit} lovelace, above the cap of ${limits.maxRequestDepositLovelace}`);
  }
  const datum = body.outputs[inbox.index].datum;
  if (!request) {
    problems.push('this page has no request to compare the datum with');
  } else if (!datum || datum.kind !== 'inline') {
    problems.push('the request output has no inline datum');
  } else {
    const match = matchForcedDatum(datum.bytes, request);
    if (typeof match === 'string') {
      problems.push(match);
    } else if (!deployment.slotConfig || body.ttl === null) {
      problems.push('the posting time cannot be checked without the slot configuration and a TTL');
    } else {
      const from = body.validityStart === null ? -Infinity : timeOfSlot(deployment.slotConfig, body.validityStart);
      const to = timeOfSlot(deployment.slotConfig, body.ttl);
      const posted = Number(match.postedAtMs);
      if (posted < from || posted > to) problems.push(`the request's posting time ${posted} is outside the validity `
        + `window ${from}..${to}`);
    }
  }
  return { problems, deposit };
}
