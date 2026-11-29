/**
 * ADR-065 D2 identifiers, recomputed here so the client never takes a lane's identity from the node or a ticker:
 *
 *   laneId(asset)  = blake2b-256("yano-asset-gateway-vault-v1\0" || CBOR [domain_id, [policy_id, asset_name], 1])
 *   OpenVaultId    = blake2b-256("yano-asset-gateway-open-vault-v1\0" || CBOR [domain_id])
 *
 * Dedicated vaults use ordinal 0, so a lane id never equals a vault id. GatewayIds.java is the reference.
 */
import { blake2b } from '@noble/hashes/blake2.js';
import type { AssetView, VaultView } from './api';
import { concat, encode } from './cbor';
import { fromHex, toHex } from './hex';

const ascii = new TextEncoder();
const VAULT_TAG = ascii.encode('yano-asset-gateway-vault-v1\0');
const OPEN_VAULT_TAG = ascii.encode('yano-asset-gateway-open-vault-v1\0');

export interface AssetRef {
  policyId: string;
  assetName: string;
}

export function vaultId(domainId: string, asset: AssetRef, ordinal: number): string {
  return toHex(blake2b(concat(VAULT_TAG, encode([fromHex(domainId, 32),
    [fromHex(asset.policyId), fromHex(asset.assetName)], ordinal])), { dkLen: 32 }));
}

export function laneId(domainId: string, asset: AssetRef): string {
  if (asset.policyId.length !== 56) throw new Error('a lane holds a native asset (a 28-byte policy id)');
  return vaultId(domainId, asset, 1);
}

export function openVaultId(domainId: string): string {
  return toHex(blake2b(concat(OPEN_VAULT_TAG, encode([fromHex(domainId, 32)])), { dkLen: 32 }));
}

/** The asset unit the API takes: lovelace, or policy id and asset name in hex. */
export function unitOf(asset: AssetRef): string {
  return asset.policyId ? asset.policyId + asset.assetName : 'lovelace';
}

export function assetView(asset: AssetRef): AssetView {
  return { policyId: asset.policyId, assetName: asset.assetName, unit: unitOf(asset), ada: !asset.policyId };
}

/** A lane entry of info whose id is not laneId(domain, asset): a node that misreports identity. */
export function laneIdMismatch(domainId: string | undefined, vault: Pick<VaultView, 'vaultId' | 'asset' | 'kind'>):
  boolean {
  if (!domainId || vault.kind !== 'LANE' || vault.asset.ada) return false;
  return laneId(domainId, vault.asset) !== vault.vaultId;
}

/** The asset name as text when it is printable ASCII, else null (display only). */
export function assetNameText(assetNameHex: string): string | null {
  if (!assetNameHex) return null;
  const bytes = fromHex(assetNameHex);
  return bytes.every((byte) => byte >= 0x20 && byte < 0x7f) ? String.fromCharCode(...bytes) : null;
}
