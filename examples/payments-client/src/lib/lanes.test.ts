import { describe, expect, it } from 'vitest';
import { HELD_UNLISTED, NEWT, NEWT_LANE_ID, OPEN_DOMAIN_ID, OPEN_VAULT_ID } from '../test/fixtures';
import { assetNameText, laneId, laneIdMismatch, openVaultId, unitOf, vaultId } from './lanes';

describe('ADR-065 D2 identifiers', () => {
  it('match the Java GatewayIds values pinned by the domain API test (and computed with Python hashlib)', () => {
    expect(laneId(OPEN_DOMAIN_ID, { policyId: 'e1'.repeat(28), assetName: '4e455754' })).toBe(NEWT_LANE_ID);
    expect(openVaultId(OPEN_DOMAIN_ID)).toBe(OPEN_VAULT_ID);
    // The unlisted fixture's lane id, computed with Python hashlib.
    expect(laneId(OPEN_DOMAIN_ID, HELD_UNLISTED.asset)).toBe(HELD_UNLISTED.laneId);
  });

  it('never gives a lane the id of the same asset\'s dedicated vault', () => {
    const asset = { policyId: 'e1'.repeat(28), assetName: '4e455754' };
    expect(vaultId(OPEN_DOMAIN_ID, asset, 0)).not.toBe(laneId(OPEN_DOMAIN_ID, asset));
    expect(() => laneId(OPEN_DOMAIN_ID, { policyId: '', assetName: '' })).toThrow(/native asset/);
  });

  it('flags a lane whose id is not laneId(domain, asset)', () => {
    expect(laneIdMismatch(OPEN_DOMAIN_ID, NEWT)).toBe(false);
    expect(laneIdMismatch(OPEN_DOMAIN_ID, { ...NEWT, vaultId: 'ab'.repeat(32) })).toBe(true);
    expect(laneIdMismatch(undefined, { ...NEWT, vaultId: 'ab'.repeat(32) })).toBe(false);
    expect(laneIdMismatch(OPEN_DOMAIN_ID, { ...NEWT, kind: 'DEDICATED', vaultId: 'ab'.repeat(32) })).toBe(false);
  });

  it('names units and printable asset names', () => {
    expect(unitOf({ policyId: '', assetName: '' })).toBe('lovelace');
    expect(unitOf({ policyId: 'e1'.repeat(28), assetName: '4e' })).toBe('e1'.repeat(28) + '4e');
    expect(assetNameText('4e455754')).toBe('NEWT');
    expect(assetNameText('00ff')).toBeNull();
    expect(assetNameText('')).toBeNull();
  });
});
