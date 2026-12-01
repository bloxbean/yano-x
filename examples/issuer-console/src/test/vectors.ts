import raw from './issuer-vectors-v1.json' with { type: 'json' };
import type { TestKey } from './testWallet';

/** ADR-066 vectors from the Java contracts (IssuerCommandV1, ControlRecords); see the file's _comment. */
export const V = raw as unknown as {
  domainId: string; vaultId: string; commandId: string; notAfterMs: number; reasonHash: string;
  wallets: TestKey[]; authority: { threshold: number; keys: string[] };
  bodies: Record<'FREEZE_ACCOUNT' | 'UNFREEZE_ACCOUNT' | 'FORCED_TRANSFER' | 'FORCED_TRANSFER_SMALL' | 'ROTATE_ADMIN'
    | 'SET_ROLE' | 'SET_ROLE_CLEAR' | 'PAUSE_TRANSFERS' | 'RESUME_TRANSFERS', string>;
  signed: { body: string; signatures: { coseSign1: string; coseKey: string }[]; message: string };
  forcedTransferRecord: string; issuerReceipt: string; issuerReceiptAccepted: string;
};
