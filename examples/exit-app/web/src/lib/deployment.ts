/**
 * What the browser takes from the deployment manifest ("yano-x-exit-manifest/v1") for its checks. The builder
 * serves the manifest, so it is pinned by the hoster, not by the user; it decides which script addresses an output
 * may pay and which script reward accounts may be withdrawn from, never how much of the wallet's value may leave.
 *
 * Fields read (names agreed with the builder):
 *   networkId, chainId                      numbers / strings
 *   slotConfig { zeroTimeMs, zeroSlot, slotLengthMs }
 *   forcedInbox { policyId, address }       the inbox minting policy and address
 *   any key named "...address" / "...addresses" (hex or bech32) whose address has a script payment credential, except
 *     under "anchor": the allow-listed script outputs (vaults, shards, open vault, inbox, exit thread)
 *   any "exitDelegateHash" and every entry of a "withdrawalScriptHashes" list: script reward credentials a
 *     transaction may withdraw from (open-vault exit delegate, CIP-113 delegates)
 *   "programmableLogicBaseScriptHash": the CIP-113 smart-wallet payment credential
 */
import { parseAddress } from './address';
import { bech32Decode } from './bech32';
import { fromHex, toHex } from './hex';

export interface SlotConfig {
  zeroTimeMs: number;
  zeroSlot: number;
  slotLengthMs: number;
}

export interface Deployment {
  networkId: number;
  chainId: string;
  slotConfig: SlotConfig | null;
  inboxPolicyId: string | null;
  inboxAddress: string | null;
  /** Hex of every allow-listed script address. */
  scriptAddresses: Set<string>;
  withdrawalScriptHashes: Set<string>;
  plbScriptHash: string | null;
}

export type Manifest = Record<string, unknown>;

const HASH28 = /^[0-9a-f]{56}$/;

function addressHex(text: string): string | null {
  const value = text.trim();
  try {
    return /^[0-9a-fA-F]+$/.test(value) ? toHex(fromHex(value)) : toHex(bech32Decode(value).bytes);
  } catch {
    return null;
  }
}

function record(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : null;
}

function hash28(value: unknown): string | null {
  return typeof value === 'string' && HASH28.test(value.toLowerCase()) ? value.toLowerCase() : null;
}

export function deploymentOf(manifest: Manifest): Deployment {
  const networkId = Number(manifest.networkId);
  if (!Number.isInteger(networkId) || networkId < 0 || networkId > 15) throw new Error('the manifest has no network id');
  const deployment: Deployment = {
    networkId,
    chainId: typeof manifest.chainId === 'string' ? manifest.chainId : '',
    slotConfig: null,
    inboxPolicyId: null,
    inboxAddress: null,
    scriptAddresses: new Set(),
    withdrawalScriptHashes: new Set(),
    plbScriptHash: null
  };
  const slots = record(manifest.slotConfig);
  if (slots && [slots.zeroTimeMs, slots.zeroSlot, slots.slotLengthMs].every((n) => Number.isFinite(Number(n)))
    && Number(slots.slotLengthMs) > 0) {
    deployment.slotConfig = { zeroTimeMs: Number(slots.zeroTimeMs), zeroSlot: Number(slots.zeroSlot),
      slotLengthMs: Number(slots.slotLengthMs) };
  }
  const inbox = record(manifest.forcedInbox);
  deployment.inboxPolicyId = hash28(inbox?.policyId);
  deployment.inboxAddress = typeof inbox?.address === 'string' ? addressHex(inbox.address) : null;

  const addScriptAddress = (text: unknown) => {
    if (typeof text !== 'string') return;
    const hex = addressHex(text);
    if (!hex) return;
    try {
      const view = parseAddress(fromHex(hex));
      if (view.payment?.kind === 'script' && view.networkId === networkId) deployment.scriptAddresses.add(hex);
    } catch {
      // Not an address: ignored.
    }
  };
  const walk = (node: unknown, key: string) => {
    if (key === 'anchor') return;
    if (Array.isArray(node)) {
      for (const item of node) {
        if (/addresses$/i.test(key)) addScriptAddress(item);
        else if (key === 'withdrawalScriptHashes') {
          const hash = hash28(item);
          if (hash) deployment.withdrawalScriptHashes.add(hash);
        } else walk(item, key);
      }
      return;
    }
    const object = record(node);
    if (!object) {
      if (/address$/i.test(key)) addScriptAddress(node);
      if (key === 'exitDelegateHash' && hash28(node)) deployment.withdrawalScriptHashes.add(hash28(node)!);
      if (key === 'programmableLogicBaseScriptHash' && hash28(node)) deployment.plbScriptHash = hash28(node);
      return;
    }
    for (const [child, value] of Object.entries(object)) walk(value, child);
  };
  walk(manifest, '');
  return deployment;
}

/** The L1 slot at {@code ms} under the Shelley-era linear conversion. */
export function slotAt(config: SlotConfig, ms: number): bigint {
  return BigInt(config.zeroSlot) + BigInt(Math.floor((ms - config.zeroTimeMs) / config.slotLengthMs));
}

export function timeOfSlot(config: SlotConfig, slot: bigint): number {
  return config.zeroTimeMs + Number(slot - BigInt(config.zeroSlot)) * config.slotLengthMs;
}
