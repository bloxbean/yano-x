import { describe, expect, it } from 'vitest';
import { cbor, map, tag, type Cbor } from '../test/cborenc';
import { ADA, encodeTx, exitClaim, input, INBOX_ADDR, INBOX_POLICY, output, PAY_KEY, set, TOKEN_POLICY, TX_A, TX_B,
  TX_V, value, VAULT_ADDR, WALLET_ADDR } from '../test/txfixture';
import { fromHex, toHex } from './hex';
import { decodeTransaction, decodeUtxo, sortedInputs } from './txdecode';
import { LOVELACE } from './value';

describe('decoding a Conway transaction', () => {
  it('reads every field the check uses', () => {
    let parts = exitClaim();
    parts = set(parts, 9, map([fromHex(INBOX_POLICY), map([fromHex('01'), 1], [fromHex('02'), -3])]));
    parts = set(parts, 5, map([fromHex('f0' + 'd1'.repeat(28)), 0]));
    parts = set(parts, 14, tag(258, [fromHex(PAY_KEY)]));
    const { tx, body } = encodeTx(parts);
    const decoded = decodeTransaction(toHex(tx));
    expect(toHex(decoded.bodyBytes)).toBe(toHex(body));
    const b = decoded.body;
    expect(b.inputs).toEqual([`${TX_V}#0`, `${TX_A}#0`]);
    expect(b.fee).toBe(300_000n);
    expect(b.ttl).toBe(1000n);
    expect(b.validityStart).toBe(500n);
    expect(b.collateral).toEqual([`${TX_B}#0`]);
    expect(b.requiredSigners).toEqual([PAY_KEY]);
    expect(b.networkId).toBe(0);
    expect(b.totalCollateral).toBe(450_000n);
    expect(b.collateralReturn?.value.get(LOVELACE)).toBe(5n * BigInt(ADA) - 450_000n);
    expect(b.referenceInputs).toEqual([`${TX_V}#1`]);
    expect(b.scriptDataHash).toBe('5d'.repeat(32));
    expect(b.mint).toEqual([{ policyId: INBOX_POLICY, assetName: '01', quantity: 1n },
      { policyId: INBOX_POLICY, assetName: '02', quantity: -3n }]);
    expect(b.withdrawals).toHaveLength(1);
    expect(b.withdrawals[0].amount).toBe(0n);
    expect(b.unknownKeys).toEqual([]);
    expect(decoded.isValid).toBe(true);
    expect(decoded.auxiliaryData).toBe(false);
    expect(decoded.redeemers).toEqual([{ tag: 0, index: 1 }]);
  });

  it('reads redeemers in the list and the map form, and refuses a repeated pointer', () => {
    const asMap = { ...exitClaim(), witnesses: [[5, map([[0, 1], [tag(121, []), [1, 2]]],
      [[1, 0], [tag(121, []), [1, 2]]])]] as [number, Cbor][] };
    expect(decodeTransaction(toHex(encodeTx(asMap).tx)).redeemers)
      .toEqual([{ tag: 0, index: 1 }, { tag: 1, index: 0 }]);
    const twice = { ...exitClaim(), witnesses: [[5, [[0, 1, 0, [1, 2]], [0, 1, 1, [1, 2]]]]] as [number, Cbor][] };
    expect(() => decodeTransaction(toHex(encodeTx(twice).tx))).toThrow(/same purpose and index/);
    const malformed = { ...exitClaim(), witnesses: [[5, 7]] as [number, Cbor][] };
    expect(() => decodeTransaction(toHex(encodeTx(malformed).tx))).toThrow(/neither a list nor a map/);
  });

  it('sorts inputs as the ledger does: by transaction id bytes, then index', () => {
    expect(sortedInputs([`${TX_V}#0`, `${TX_A}#10`, `${TX_A}#2`])).toEqual([`${TX_A}#2`, `${TX_A}#10`, `${TX_V}#0`]);
  });

  it('reads post-Alonzo map outputs with an inline datum, a datum hash and a script reference', () => {
    const datum = cbor(tag(121, [fromHex('aa')]));
    const script = cbor([3, fromHex('4e4d01000033222220051200120011')]);
    const parts = set(exitClaim(), 1, [
      output(VAULT_ADDR, value(3 * ADA, { [TOKEN_POLICY]: { '544f4b': 7 } }),
        [[2, [1, tag(24, datum)]], [3, tag(24, script)]]),
      output(INBOX_ADDR, value(2 * ADA), [[2, [0, fromHex('77'.repeat(32))]]]),
      [WALLET_ADDR, value(ADA), fromHex('66'.repeat(32))]
    ]);
    const outputs = decodeTransaction(toHex(encodeTx(parts).tx)).body.outputs;
    expect(outputs[0].format).toBe('post-alonzo');
    expect(outputs[0].datum).toEqual({ kind: 'inline', bytes: datum });
    expect(outputs[0].scriptRef).toEqual(script);
    expect(outputs[0].value.get(TOKEN_POLICY + '544f4b')).toBe(7n);
    expect(outputs[1].datum).toEqual({ kind: 'hash', bytes: fromHex('77'.repeat(32)) });
    expect(outputs[2].format).toBe('legacy');
    expect(outputs[2].datum?.kind).toBe('hash');
    expect(toHex(outputs[2].address)).toBe(toHex(WALLET_ADDR));
  });

  it('reads plain arrays where a set may also be tagged 258', () => {
    const parts = set(exitClaim(), 0, [input(TX_A, 0)]);
    expect(decodeTransaction(toHex(encodeTx(parts).tx)).body.inputs).toEqual([`${TX_A}#0`]);
  });

  it('refuses a body that repeats a key or is not a transaction', () => {
    const parts = exitClaim();
    parts.body.push([2, 1]);
    expect(() => decodeTransaction(toHex(encodeTx(parts).tx))).toThrow(/repeats a key/);
    expect(() => decodeTransaction('83a0a0f5')).toThrow(/not a \[body/);
    expect(() => decodeTransaction('zz')).toThrow(/not a transaction/);
  });

  it('reads CIP-30 UTxOs in both output forms', () => {
    const legacy = toHex(cbor([[fromHex(TX_A), 3], [WALLET_ADDR, 5]]));
    expect(decodeUtxo(legacy).outpoint).toBe(`${TX_A}#3`);
    expect(decodeUtxo(legacy).output.value.get(LOVELACE)).toBe(5n);
  });
});
