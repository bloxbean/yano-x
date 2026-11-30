import { describe, expect, it } from 'vitest';
import { cbor, map, tag, type Cbor } from '../test/cborenc';
import { ADA, base, deployment, DELEGATE_SCRIPT, encodeTx, enterprise, exitClaim, get, input, INBOX_ADDR, INBOX_POLICY,
  output, PAY_KEY, PLB_SCRIPT, response, rewardAddr, set, SHARD_ADDR, SMART_WALLET_ADDR, STAKE_KEY, STRANGER_ADDR,
  STRANGER_KEY, TOKEN_POLICY, TOKEN_UNIT, TX_A, TX_B, TX_V, utxo, value, VAULT_ADDR, wallet, WALLET_ADDR,
  type TxParts } from '../test/txfixture';
import { concat } from './cbor';
import { fromHex, toHex } from './hex';
import type { WalletView } from './ownership';
import type { ForcedRequestSpec } from './plutus';
import { checkTransaction, type BuildResponse, type CheckContext, type CheckReport, type RuleId } from './txcheck';
import { LOVELACE } from './value';

const ada = (n: number) => new Map([[LOVELACE, BigInt(Math.round(n * ADA))]]);

function context(overrides: Partial<CheckContext> = {}): CheckContext {
  return { kind: 'EXIT_CLAIM', deployment: deployment(), nowSlot: 600n, cardAmount: ada(10), ...overrides };
}

function check(parts: TxParts, ctx: Partial<CheckContext> = {}, resp: Partial<BuildResponse> = {},
               view: WalletView = wallet()): CheckReport {
  return checkTransaction(response(parts, resp), view, context(ctx));
}

function failing(report: CheckReport): RuleId[] {
  return report.rules.filter((rule) => !rule.ok).map((rule) => rule.id);
}

function outputs(parts: TxParts): Cbor[] {
  return get(parts, 1) as Cbor[];
}

describe('a well-formed exit passes every rule', () => {
  it('accepts the EXIT_CLAIM fixture and reports what the wallet gains', () => {
    const report = check(exitClaim());
    expect(failing(report)).toEqual([]);
    expect(report.ok).toBe(true);
    expect(report.walletNet.get(LOVELACE)).toBe(9_700_000n);
    expect(report.supplement).toBe(0n);
    expect(report.outputs.map((o) => o.owner)).toEqual(['you', 'script', 'you']);
  });

  it('accepts a payout to the CIP-113 smart-wallet address the page chose (BALANCE_EXIT)', () => {
    const parts = set(exitClaim(), 1, [
      output(SMART_WALLET_ADDR, value(2 * ADA, { [TOKEN_POLICY]: { '544f4b': 40 } })),
      output(VAULT_ADDR, value(90 * ADA)),
      [WALLET_ADDR, value(50 * ADA - 300_000 - 2 * ADA)]
    ]);
    const card = new Map([[TOKEN_UNIT, 40n], [LOVELACE, 2_000_000n]]);
    const report = check(parts, { kind: 'BALANCE_EXIT', cardAmount: card, recipient: toHex(SMART_WALLET_ADDR) });
    expect(failing(report)).toEqual([]);
  });

  it('allows a stake-key required signer and a withdrawal from the deployment\'s delegate script', () => {
    let parts = set(exitClaim(), 14, tag(258, [fromHex(PAY_KEY), fromHex(STAKE_KEY)]));
    parts = set(parts, 5, map([rewardAddr(DELEGATE_SCRIPT, true), 0]));
    expect(failing(check(parts))).toEqual([]);
  });
});

describe('rule 1: wallet value', () => {
  it('refuses an output to a stranger taking wallet value', () => {
    const parts = set(exitClaim(), 1, [...outputs(exitClaim()).slice(0, 2),
      [WALLET_ADDR, value(47 * ADA - 300_000)], output(STRANGER_ADDR, value(3 * ADA))]);
    expect(failing(check(parts))).toEqual(expect.arrayContaining(['outputs']));
  });

  it('refuses wallet value moved to a deployment script beyond the supplement cap', () => {
    const parts = set(exitClaim(), 1, [outputs(exitClaim())[0], output(VAULT_ADDR, value(96 * ADA)),
      [WALLET_ADDR, value(44 * ADA - 300_000)]]);
    const report = check(parts);
    expect(failing(report)).toEqual(['wallet-value']);
    expect(report.rules.find((r) => r.id === 'wallet-value')!.detail.join()).toMatch(/supplement cap|above the cap/);
  });

  it('accepts a min-UTxO supplement under the cap and reports it', () => {
    const parts = set(exitClaim(), 1, [outputs(exitClaim())[0], output(VAULT_ADDR, value(90 * ADA)),
      output(SHARD_ADDR, value(1_500_000)), [WALLET_ADDR, value(50 * ADA - 300_000 - 1_500_000)]]);
    const report = check(parts);
    expect(failing(report)).toEqual([]);
    expect(report.supplement).toBe(1_500_000n);
  });

  it('refuses spending an extra wallet token that does not come back', () => {
    const parts = set(exitClaim(), 0, tag(258, [input(TX_V, 0), input(TX_A, 0), input(TX_A, 1)]));
    const withChange = set(parts, 1, [...outputs(exitClaim()).slice(0, 2), [WALLET_ADDR, value(52 * ADA - 300_000)]]);
    const report = check(withChange);
    expect(failing(report)).toContain('wallet-value');
    expect(report.rules.find((r) => r.id === 'wallet-value')!.detail.join()).toMatch(new RegExp(TOKEN_UNIT));
  });
});

describe('rule 2: fee', () => {
  it('refuses a fee above the cap', () => {
    let parts = set(exitClaim(), 2, 11 * ADA);
    parts = set(parts, 1, [...outputs(exitClaim()).slice(0, 2), [WALLET_ADDR, value(39 * ADA)]]);
    expect(failing(check(parts))).toEqual(['fee']);
  });

  it('honours a lower configured cap', () => {
    expect(failing(check(exitClaim(), { limits: { maxFeeLovelace: 200_000n } }))).toContain('fee');
  });

  it('refuses a fee that differs from the body\'s fee field', () => {
    expect(failing(check(exitClaim(), {}, { fee: '200000' }))).toEqual(['fee']);
  });
});

describe('rule 3: collateral', () => {
  it('refuses collateral that is not the wallet\'s', () => {
    expect(failing(check(set(exitClaim(), 13, [input(TX_V, 5)])))).toContain('collateral');
  });

  it('refuses a collateral return to a stranger', () => {
    expect(failing(check(set(exitClaim(), 16, output(STRANGER_ADDR, value(4_550_000)))))).toContain('collateral');
  });

  it('refuses total collateral above the cap', () => {
    const big = utxo(TX_B, 1, output(WALLET_ADDR, value(80 * ADA)));
    let parts = set(exitClaim(), 13, [input(TX_B, 1)]);
    parts = set(parts, 16, output(WALLET_ADDR, value(55 * ADA)));
    parts = set(parts, 17, 25 * ADA);
    expect(failing(check(parts, {}, {}, wallet({ collateral: [big] })))).toEqual(['collateral']);
  });
});

describe('rule 4: payout', () => {
  it('refuses a missing expected payout', () => {
    const expected = { payTo: toHex(enterprise(PAY_KEY)), value: { lovelace: String(10 * ADA) } };
    expect(failing(check(exitClaim(), {}, { expected }))).toEqual(['payout']);
  });

  it('refuses a payout below the card\'s amount even when change could cover it', () => {
    const parts = set(exitClaim(), 1, [output(WALLET_ADDR, value(5 * ADA)), output(VAULT_ADDR, value(95 * ADA)),
      [WALLET_ADDR, value(50 * ADA - 300_000)]]);
    const report = check(parts);
    expect(report.ok).toBe(false);
    expect(failing(report)).toContain('wallet-value');
  });

  it('lets the builder\'s expected raise the bar but not lower it', () => {
    const raised = { payTo: toHex(WALLET_ADDR), value: { lovelace: String(12 * ADA) } };
    expect(failing(check(exitClaim(), {}, { expected: raised }))).toContain('wallet-value');
    const lowered = { payTo: toHex(WALLET_ADDR), value: { lovelace: '1' } };
    const parts = set(exitClaim(), 1, [output(WALLET_ADDR, value(ADA)), output(VAULT_ADDR, value(99 * ADA)),
      [WALLET_ADDR, value(50 * ADA - 300_000)]]);
    expect(check(parts, {}, { expected: lowered }).ok).toBe(false);
  });

  it('refuses a declared payout to an address that is not the wallet\'s', () => {
    const expected = { payTo: toHex(STRANGER_ADDR), value: { lovelace: String(10 * ADA) } };
    expect(failing(check(exitClaim(), {}, { expected }))).toContain('payout');
  });

  it('refuses a payout kind with no amount to require, and a payout to another recipient than the page chose', () => {
    expect(failing(check(exitClaim(), { cardAmount: null }))).toContain('payout');
    const other = toHex(base(PAY_KEY, STRANGER_KEY));
    expect(failing(check(exitClaim(), { kind: 'BALANCE_EXIT', recipient: other }))).toContain('payout');
  });
});

describe('rule 5: minting', () => {
  it('refuses an unexpected mint', () => {
    const parts = set(exitClaim(), 9, map([fromHex(TOKEN_POLICY), map([fromHex('01'), 1])]));
    expect(failing(check(parts))).toContain('mint');
  });
});

describe('rule 6: required signers', () => {
  it('refuses a required signer that is not the wallet\'s key', () => {
    const parts = set(exitClaim(), 14, tag(258, [fromHex(PAY_KEY), fromHex(STRANGER_KEY)]));
    expect(failing(check(parts))).toEqual(['signers']);
  });
});

describe('rule 7: network and validity', () => {
  it('refuses a body network id that is not the deployment\'s', () => {
    expect(failing(check(set(exitClaim(), 15, 1)))).toContain('network');
  });

  it('refuses a wallet output on another network', () => {
    const mainnet = base(PAY_KEY, STAKE_KEY, 1);
    const parts = set(exitClaim(), 1, [...outputs(exitClaim()).slice(0, 2), [mainnet, value(50 * ADA - 300_000)]]);
    expect(failing(check(parts, {}, {}, wallet({ addresses: [WALLET_ADDR, mainnet] })))).toContain('network');
  });

  it('refuses an expired TTL and a missing one', () => {
    expect(failing(check(exitClaim(), { nowSlot: 1000n }))).toEqual(['network']);
    expect(failing(check(set(exitClaim(), 3, undefined)))).toEqual(['network']);
  });
});

describe('rule 8: transaction id', () => {
  it('refuses a body changed after the id was computed', () => {
    const original = response(exitClaim());
    const tampered = response(set(exitClaim(), 18, tag(258, [input(TX_V, 9)])));
    const report = checkTransaction({ ...tampered, txId: original.txId }, wallet(), context());
    expect(failing(report)).toEqual(['tx-id']);
  });
});

describe('rule 9: output allow-list', () => {
  it('refuses an output to a script the deployment does not pin, and a smart wallet staked to a stranger', () => {
    const unknownScript = enterprise('99'.repeat(28), 0, true);
    const parts = set(exitClaim(), 1, [...outputs(exitClaim()), output(unknownScript, value(ADA))]);
    expect(failing(check(parts))).toContain('outputs');
    const strangerSmart = base(PLB_SCRIPT, STRANGER_KEY, 0, 1);
    const smart = set(exitClaim(), 1, [...outputs(exitClaim()), output(strangerSmart, value(ADA))]);
    expect(failing(check(smart))).toContain('outputs');
  });
});

describe('rule 10: body allow-list', () => {
  it('refuses certificates, votes, proposals, donations and auxiliary data', () => {
    expect(failing(check(set(exitClaim(), 4, [[0, [0, fromHex(STAKE_KEY)]]])))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 19, map())))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 20, [])))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 22, 1)))).toContain('body');
    expect(failing(check({ ...exitClaim(), aux: map() }))).toEqual(['body']);
  });

  it('refuses withdrawals from a key reward account or an unpinned script', () => {
    expect(failing(check(set(exitClaim(), 5, map([rewardAddr(STAKE_KEY), 0]))))).toEqual(['body']);
    expect(failing(check(set(exitClaim(), 5, map([rewardAddr('98'.repeat(28), true), 0]))))).toEqual(['body']);
  });

  it('refuses a builder witness set that is an indefinite-length map', () => {
    const { tx } = encodeTx(exitClaim());
    const hex = toHex(tx);
    const witness = toHex(cbor(map(...exitClaim().witnesses)));
    const indefinite = hex.replace(witness, 'bf' + witness.slice(2) + 'ff');
    const report = checkTransaction({ ...response(exitClaim()), unsignedTxCborHex: indefinite }, wallet(), context());
    expect(failing(report)).toEqual(['body']);
  });

  it('refuses a transaction marked invalid and a builder witness set with key signatures', () => {
    expect(failing(check({ ...exitClaim(), valid: false }))).toEqual(['body']);
    const witnessed = { ...exitClaim(), witnesses: [[0, [[fromHex('11'.repeat(32)), fromHex('22'.repeat(64))]]],
      ...exitClaim().witnesses] as [number, Cbor][] };
    expect(failing(check(witnessed))).toEqual(['body']);
  });
});

// ------------------------------------------------------------------ forced requests (rules 5 and 11)

const SPEC: ForcedRequestSpec = { accountId: '12'.repeat(28), vaultId: '34'.repeat(32), amount: 500n,
  recipient: toHex(WALLET_ADDR), requesterKeyHash: PAY_KEY };
const REQUEST_ID = '56'.repeat(32);

function forcedDatum(spec: ForcedRequestSpec, postedAtMs: number): Uint8Array {
  return cbor(tag(121, [fromHex(spec.accountId), fromHex(spec.vaultId),
    spec.amount === null ? tag(122, []) : tag(121, [spec.amount]), fromHex(spec.recipient),
    fromHex(spec.requesterKeyHash), postedAtMs]));
}

function forcedRequest(datum = forcedDatum(SPEC, 1_000_000), inboxLovelace = 2 * ADA): TxParts {
  return {
    body: [
      [0, tag(258, [input(TX_A, 0)])],
      [1, [
        output(INBOX_ADDR, value(inboxLovelace, { [INBOX_POLICY]: { [REQUEST_ID]: 1 } }), [[2, [1, tag(24, datum)]]]),
        [WALLET_ADDR, value(50 * ADA - inboxLovelace - 400_000)]
      ]],
      [2, 400_000], [3, 1000], [8, 900],
      [9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 1])])],
      [11, fromHex('5d'.repeat(32))],
      [13, [input(TX_B, 0)]]
    ],
    witnesses: [[5, [[1, 0, tag(121, []), [1, 2]]]]],
    valid: true,
    aux: null
  };
}

const request = (ctx: Partial<CheckContext> = {}) => ({ kind: 'FORCED_WITHDRAW' as const, cardAmount: null,
  request: SPEC, ...ctx });

describe('forced requests', () => {
  it('accepts the request the user entered, minting one inbox token', () => {
    const report = check(forcedRequest(), request());
    expect(failing(report)).toEqual([]);
    expect(report.requestDeposit).toBe(2_000_000n);
  });

  it('reads the datum from any serialization, such as indefinite-length lists', () => {
    const fields = [fromHex(SPEC.accountId), fromHex(SPEC.vaultId), tag(121, [500]), fromHex(SPEC.recipient),
      fromHex(PAY_KEY), 1_000_000].map((f) => cbor(f));
    const indefinite = concat(fromHex('d8799f'), ...fields, fromHex('ff'));
    expect(failing(check(forcedRequest(indefinite), request()))).toEqual([]);
  });

  it('refuses a datum that differs from what the user entered', () => {
    const report = check(forcedRequest(forcedDatum({ ...SPEC, amount: 900n }, 1_000_000)), request());
    expect(failing(report)).toEqual(['request']);
    expect(report.rules.find((r) => r.id === 'request')!.detail.join()).toMatch(/amount/);
    expect(failing(check(forcedRequest(forcedDatum({ ...SPEC, recipient: toHex(STRANGER_ADDR) }, 1_000_000)),
      request()))).toEqual(['request']);
  });

  it('refuses a posting time outside the validity window', () => {
    expect(failing(check(forcedRequest(forcedDatum(SPEC, 2_000_000)), request()))).toEqual(['request']);
  });

  it('refuses an inbox deposit above the cap', () => {
    expect(failing(check(forcedRequest(undefined, 6 * ADA), request()))).toContain('request');
  });

  it('refuses two inbox outputs and an inbox output elsewhere than the inbox address', () => {
    const twice = set(forcedRequest(), 1, [...outputs(forcedRequest()), output(INBOX_ADDR,
      value(ADA, { [INBOX_POLICY]: { [REQUEST_ID]: 1 } }))]);
    expect(failing(check(twice, request()))).toContain('request');
    const parts = forcedRequest();
    const moved = set(parts, 1, [output(VAULT_ADDR, value(2 * ADA, { [INBOX_POLICY]: { [REQUEST_ID]: 1 } }),
      [[2, [1, tag(24, forcedDatum(SPEC, 1_000_000))]]]), outputs(parts)[1]]);
    expect(failing(check(moved, request()))).toContain('request');
  });

  it('refuses a request minting two tokens or under another policy', () => {
    const two = set(forcedRequest(), 9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 2])]));
    expect(failing(check(two, request()))).toContain('mint');
    const foreign = set(forcedRequest(), 9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 1])],
      [fromHex(TOKEN_POLICY), map([fromHex('01'), 1])]));
    expect(failing(check(foreign, request()))).toContain('mint');
  });

  it('accepts a burn refunding the requester\'s key address, and refuses a burn that mints', () => {
    const refund = enterprise(PAY_KEY);
    const burn: TxParts = {
      ...forcedRequest(),
      body: [
        [0, tag(258, [input(TX_V, 2), input(TX_A, 0)])],
        [1, [output(refund, value(2 * ADA)), [WALLET_ADDR, value(50 * ADA - 400_000)]]],
        [2, 400_000], [3, 1000],
        [9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), -1])])],
        [13, [input(TX_B, 0)]]
      ]
    };
    expect(failing(check(burn, { kind: 'FORCED_BURN', cardAmount: ada(2) }))).toEqual([]);
    const minting = set(burn, 9, map([fromHex(INBOX_POLICY), map([fromHex(REQUEST_ID), 1])]));
    expect(failing(check(minting, { kind: 'FORCED_BURN', cardAmount: ada(2) }))).toContain('mint');
  });
});

describe('a transaction that does not decode', () => {
  it('fails the decode rule and nothing else is claimed', () => {
    const report = checkTransaction({ ...response(exitClaim()), unsignedTxCborHex: toHex(cbor([1, 2])) }, wallet(),
      context());
    expect(report.ok).toBe(false);
    expect(report.rules.map((r) => r.id)).toEqual(['decode']);
  });
});
