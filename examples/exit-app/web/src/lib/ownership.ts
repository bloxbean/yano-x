/**
 * Which addresses are the user's, from the wallet's own CIP-30 answers (A3, A7). Nothing here comes from the builder.
 *
 * An address is the wallet's when it is
 *   - exactly an address the wallet reported (used, change, or the address of one of its UTxOs);
 *   - the enterprise address of one of those payment keys on the deployment's network (the forced inbox refunds a
 *     burn, and a D18 release, to the requester's key address);
 *   - a CIP-113 smart-wallet address: the deployment's programmable-logic-base script as payment credential and one
 *     of the wallet's payment or stake keys as stake credential.
 */
import { parseAddress, paymentKeyHash } from './address';
import { fromHex, toHex } from './hex';
import { decodeUtxo, type TxOut } from './txdecode';

/** What the page itself learned from the wallet (CIP-30), never from the builder. */
export interface WalletView {
  /** Every page of getUtxos(), and getCollateral(), as CIP-30 hex. */
  utxos: string[];
  collateral: string[];
  /** getUsedAddresses(), getUnusedAddresses() and getChangeAddress(), raw bytes. */
  addresses: Uint8Array[];
  rewardAddresses: Uint8Array[];
}

export interface Ownership {
  /** Payment key hashes (W). */
  paymentKeys: Set<string>;
  /** Stake key hashes of the wallet's reward addresses. */
  stakeKeys: Set<string>;
  /** Outpoint → output, for every UTxO the wallet reported. */
  utxos: Map<string, TxOut>;
  isWalletAddress(address: Uint8Array): boolean;
}

export function enterpriseAddress(keyHash: string, networkId: number): Uint8Array {
  return Uint8Array.of(0x60 | networkId, ...fromHex(keyHash, 28));
}

export function ownershipOf(wallet: WalletView, networkId: number, plbScriptHash: string | null): Ownership {
  const paymentKeys = new Set<string>();
  const stakeKeys = new Set<string>();
  const utxos = new Map<string, TxOut>();
  const exact = new Set<string>();
  const remember = (address: Uint8Array) => {
    exact.add(toHex(address));
    const key = paymentKeyHash(address);
    if (key) paymentKeys.add(key);
  };
  for (const hex of [...wallet.utxos, ...wallet.collateral]) {
    const utxo = decodeUtxo(hex);
    utxos.set(utxo.outpoint, utxo.output);
    remember(utxo.output.address);
  }
  wallet.addresses.forEach(remember);
  for (const address of wallet.rewardAddresses) {
    try {
      const view = parseAddress(address);
      if (view.stake?.kind === 'key' && view.payment === null) stakeKeys.add(view.stake.hash);
    } catch {
      // Not a reward address: it adds no key.
    }
  }
  for (const key of paymentKeys) exact.add(toHex(enterpriseAddress(key, networkId)));
  return {
    paymentKeys, stakeKeys, utxos,
    isWalletAddress(address: Uint8Array): boolean {
      if (exact.has(toHex(address))) return true;
      if (!plbScriptHash) return false;
      try {
        const view = parseAddress(address);
        return view.type <= 3 && view.payment?.kind === 'script' && view.payment.hash === plbScriptHash
          && view.stake?.kind === 'key' && (paymentKeys.has(view.stake.hash) || stakeKeys.has(view.stake.hash));
      } catch {
        return false;
      }
    }
  };
}
