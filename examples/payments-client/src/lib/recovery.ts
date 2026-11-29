/**
 * The client's mirror of the domain API's DepositRecovery (ADR-065 D7-D9, D16): what the owner of a deposit can do
 * to recover it, from current facts only. Both are checked against
 * ledgers/asset-payments/ledger/src/test/resources/asset-payments/recovery-vectors-v1.json, so they agree on every
 * case. The client computes it from the chain info it refreshes (the freeze and its frozen height, the registry's
 * lanes and capacity) and the record it reads, never from a hint cached earlier.
 */
export type RecoveryAction = 'CLAIM_DEPOSIT' | 'RELEASE_DEPOSIT' | 'REFUND_RELEASED' | 'GOVERNED_SWEEP'
  | 'REFUND_UNCREDITED' | 'REFUND_ABSENT' | 'BALANCE_EXIT';
export type RecoveryWhen = 'NOW' | 'WHEN_CREDITABLE' | 'ONCE_LISTED' | 'AFTER_REGISTERING' | 'ONCE_ANCHORED'
  | 'IF_UNCREDITED_AT_FROZEN_ROOT' | 'IF_ABSENT_AT_FROZEN_ROOT';
export type RefundNeeds = 'PAYABLE_REFUND_ADDRESS' | 'VALID_REFUND_ADDRESS_AND_KEY';

export interface RecoveryInput {
  frozen: boolean;
  frozenHeight: number;
  /** The record, or null for an output with no record. */
  record: { status: string; reason: string; height: number } | null;
  dedicated: boolean;
  /** The record's lane, when it is listed now. */
  lane: { status: string; creditable: boolean } | null;
  /** The token is not listed and can never be (a CIP-113 policy, or every lane taken). */
  neverListable: boolean;
}

export interface Guidance {
  mode: 'NORMAL' | 'EXIT';
  options: { action: RecoveryAction; when: RecoveryWhen }[];
  refundNeeds: RefundNeeds | null;
  anchorHeight: number | null;
}

const RELEASABLE = new Set(['PENDING_LISTING', 'DEDICATED_ASSET', 'NOT_A_TOKEN', 'MIXED_ASSETS', 'DEPOSITS_PAUSED',
  'UNKNOWN_BENEFICIARY', 'BALANCE_OVERFLOW']);

function guidance(mode: Guidance['mode'], options: Guidance['options'], refundNeeds: RefundNeeds | null = null,
                  anchorHeight: number | null = null): Guidance {
  return { mode, options, refundNeeds, anchorHeight };
}

/** DepositRecovery.of. */
export function recover(input: RecoveryInput): Guidance {
  return input.frozen ? exit(input) : normal(input);
}

function normal(input: RecoveryInput): Guidance {
  const record = input.record;
  if (!record) return guidance('NORMAL', []);
  if (record.status === 'UNATTRIBUTED') return guidance('NORMAL', [{ action: 'GOVERNED_SWEEP', when: 'NOW' }]);
  if (record.status !== 'UNCREDITED') return guidance('NORMAL', []);
  if (input.dedicated) return guidance('NORMAL', [{ action: 'GOVERNED_SWEEP', when: 'NOW' }]);
  if (record.reason === 'RELEASED') {
    return guidance('NORMAL', [{ action: 'REFUND_RELEASED', when: 'ONCE_ANCHORED' }], 'PAYABLE_REFUND_ADDRESS',
      record.height);
  }
  if (record.reason === 'PENDING_LISTING') {
    const options: Guidance['options'] = [];
    if (input.lane) {
      if (input.lane.status !== 'WIND_DOWN' && input.lane.status !== 'RETIRED') {
        options.push({ action: 'CLAIM_DEPOSIT', when: input.lane.creditable ? 'NOW' : 'WHEN_CREDITABLE' });
      }
    } else if (!input.neverListable) {
      options.push({ action: 'CLAIM_DEPOSIT', when: 'ONCE_LISTED' });
    }
    options.push({ action: 'RELEASE_DEPOSIT', when: 'NOW' });
    return guidance('NORMAL', options, 'PAYABLE_REFUND_ADDRESS');
  }
  if (RELEASABLE.has(record.reason)) {
    return guidance('NORMAL', [{ action: 'RELEASE_DEPOSIT',
      when: record.reason === 'UNKNOWN_BENEFICIARY' ? 'AFTER_REGISTERING' : 'NOW' }], 'PAYABLE_REFUND_ADDRESS');
  }
  return guidance('NORMAL', [{ action: 'GOVERNED_SWEEP', when: 'NOW' }]);
}

function exit(input: RecoveryInput): Guidance {
  const record = input.record;
  if (!record) return guidance('EXIT', [{ action: 'REFUND_ABSENT', when: 'NOW' }], 'PAYABLE_REFUND_ADDRESS');
  if (record.status === 'UNATTRIBUTED' || record.status === 'OPERATIONAL') return guidance('EXIT', []);
  const credited = record.status === 'CREDITED';
  // CLAIM_DEPOSIT and RELEASE_DEPOSIT rewrite an open-vault record's height to the transition's.
  const rewritten = !input.dedicated && (credited || record.reason === 'RELEASED');
  const needs: RefundNeeds = record.reason === 'DATUM_MALFORMED' ? 'VALID_REFUND_ADDRESS_AND_KEY'
    : 'PAYABLE_REFUND_ADDRESS';
  if (record.height <= input.frozenHeight) {
    return credited ? guidance('EXIT', [{ action: 'BALANCE_EXIT', when: 'NOW' }])
      : guidance('EXIT', [{ action: 'REFUND_UNCREDITED', when: 'NOW' }], needs);
  }
  if (rewritten) {
    return guidance('EXIT', [{ action: 'REFUND_UNCREDITED', when: 'IF_UNCREDITED_AT_FROZEN_ROOT' },
      { action: 'REFUND_ABSENT', when: 'IF_ABSENT_AT_FROZEN_ROOT' }], needs);
  }
  return guidance('EXIT', [{ action: 'REFUND_ABSENT', when: 'NOW' }], needs);
}

const WHEN_TEXT: Record<RecoveryWhen, string> = {
  NOW: 'now',
  WHEN_CREDITABLE: 'once its lane is creditable (funded, bootstrapped, anchored and accepting deposits)',
  ONCE_LISTED: 'once governance lists the token and its lane is creditable',
  AFTER_REGISTERING: 'after registering the beneficiary account',
  ONCE_ANCHORED: 'once an anchor at or after the release height is on L1',
  IF_UNCREDITED_AT_FROZEN_ROOT: 'if the frozen root records it uncredited',
  IF_ABSENT_AT_FROZEN_ROOT: 'if the frozen root has no record of it',
};

const ACTION_TEXT: Record<RecoveryAction, string> = {
  CLAIM_DEPOSIT: 'Claim it (CLAIM_DEPOSIT)',
  RELEASE_DEPOSIT: 'Release it (RELEASE_DEPOSIT), then refund it on Cardano with RefundReleased',
  REFUND_RELEASED: 'Refund it on Cardano with RefundReleased, signed by its refund key,',
  GOVERNED_SWEEP: 'Only a governed sweep can move it: its owner has no action',
  REFUND_UNCREDITED: 'Refund it on Cardano from its own output with RefundUncredited against the frozen root,',
  REFUND_ABSENT: 'Refund it on Cardano from its own output with RefundAbsent against the frozen root,',
  BALANCE_EXIT: 'Its value is in the holder\'s exit balance: leave with BalanceExit',
};

/** The guidance as one sentence per option, then the refund's condition. Nothing when there is nothing to do. */
export function recoveryText(guidance: Guidance): string | null {
  if (guidance.options.length === 0) return null;
  const lines = guidance.options.map((option) => `${ACTION_TEXT[option.action]} ${WHEN_TEXT[option.when]}`
    + (option.when === 'ONCE_ANCHORED' && guidance.anchorHeight !== null ? ` (height ${guidance.anchorHeight})` : '')
    + '.');
  if (guidance.mode === 'EXIT') lines.unshift('Exit mode is recorded: claims and releases are refused.');
  if (guidance.refundNeeds === 'PAYABLE_REFUND_ADDRESS') {
    lines.push('A refund pays the refund address in the deposit datum, which must be payable on this network.');
  } else if (guidance.refundNeeds === 'VALID_REFUND_ADDRESS_AND_KEY') {
    lines.push('Its datum is malformed: a refund is possible only if its refund address and refund key are valid.');
  }
  return lines.join(' ');
}
