package org.yanoproject.x.assetpayments.ledger;

import org.yanoproject.x.assets.contracts.DepositAdmission.Reason;
import org.yanoproject.x.assets.contracts.DepositRecordV1;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ADR-065 D7-D9, D16 and 059-D8g: what the owner of a deposit can do to recover it, from current facts only: the
 * mode (the recorded exit-mode freeze and its frozen height, read at the response's committed point), the record
 * (status, reason, height), the vault kind, the lane's current state and whether its token can ever be listed. The
 * reference client mirrors this function and both are checked against {@code recovery-vectors-v1.json}.
 *
 * <ul>
 *   <li>Normal mode. A credited record needs nothing. A dedicated vault's record never changes, so an uncredited one
 *       leaves only through a governed sweep. An open-vault held record ({@code PENDING_LISTING}) is claimed now,
 *       when its lane is creditable, or once its token is listed, and can always be released, unless the token can
 *       never be listed or its lane is winding down or retired (release only). Every other releasable reason is
 *       release only ({@code UNKNOWN_BENEFICIARY} after registering). A released record is refunded on L1 with
 *       {@code RefundReleased} once an anchor at or above its release height is on L1. Anything else (a malformed
 *       datum, an unattributed output) is a governed sweep.</li>
 *   <li>Exit mode. Never a release or {@code RefundReleased}. A record at or below the frozen height: credited, its
 *       value is in the holder's exit balance ({@code BalanceExit}); uncredited, {@code RefundUncredited}. A record
 *       written after the frozen height is absent from the frozen root ({@code RefundAbsent}), except an open-vault
 *       record whose height a claim or release rewrote: what the frozen root shows cannot be established from the
 *       record, so both conditions are given. An output with no record is {@code RefundAbsent}.</li>
 * </ul>
 *
 * <p>Every refund pays the refund address in the deposit datum and is signed by its refund key: it needs a payable
 * refund address, and for a {@code DATUM_MALFORMED} record a valid refund address and key as well.
 */
final class DepositRecovery {
    enum Mode { NORMAL, EXIT }

    enum Action { CLAIM_DEPOSIT, RELEASE_DEPOSIT, REFUND_RELEASED, GOVERNED_SWEEP, REFUND_UNCREDITED, REFUND_ABSENT,
        BALANCE_EXIT }

    enum When { NOW, WHEN_CREDITABLE, ONCE_LISTED, AFTER_REGISTERING, ONCE_ANCHORED, IF_UNCREDITED_AT_FROZEN_ROOT,
        IF_ABSENT_AT_FROZEN_ROOT }

    enum Needs { PAYABLE_REFUND_ADDRESS, VALID_REFUND_ADDRESS_AND_KEY }

    /** A record's recovery-relevant fields. */
    record Record(DepositRecordV1.Status status, Reason reason, long height) {
        static Record of(DepositRecordV1 record) {
            return new Record(record.status(), record.reason(), record.height());
        }
    }

    /** A lane's current state: its registry status name and whether it credits now. */
    record Lane(String status, boolean creditable) { }

    /**
     * @param frozen        the ledger has recorded exit mode
     * @param frozenHeight  the frozen root's app height (meaningful only when frozen)
     * @param record        the record, or empty for an output with no record (a deposit not yet observed or sent now)
     * @param dedicated     the record is a dedicated vault's
     * @param lane          the record's lane, when it is listed now
     * @param neverListable the record's token is not listed and can never be (a CIP-113 policy, or every lane taken)
     */
    record Input(boolean frozen, long frozenHeight, Optional<Record> record, boolean dedicated, Optional<Lane> lane,
                 boolean neverListable) { }

    record Option(Action action, When when) { }

    record Guidance(Mode mode, List<Option> options, Optional<Needs> needs, Optional<Long> anchorHeight) {
        Map<String, Object> view() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("mode", mode.name());
            List<Object> list = new ArrayList<>();
            for (Option option : options) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("action", option.action().name());
                item.put("when", option.when().name());
                list.add(item);
            }
            view.put("options", list);
            view.put("refundNeeds", needs.map(Enum::name).orElse(null));
            view.put("anchorHeight", anchorHeight.orElse(null));
            return view;
        }
    }

    private DepositRecovery() {
    }

    static Guidance of(Input input) {
        return input.frozen() ? exit(input) : normal(input);
    }

    private static Guidance normal(Input input) {
        List<Option> options = new ArrayList<>();
        if (input.record().isEmpty()) return guidance(Mode.NORMAL, options, null, null);
        Record record = input.record().get();
        if (record.status() == DepositRecordV1.Status.UNATTRIBUTED) {
            options.add(new Option(Action.GOVERNED_SWEEP, When.NOW));
            return guidance(Mode.NORMAL, options, null, null);
        }
        if (record.status() != DepositRecordV1.Status.UNCREDITED) return guidance(Mode.NORMAL, options, null, null);
        if (input.dedicated()) {
            options.add(new Option(Action.GOVERNED_SWEEP, When.NOW));
            return guidance(Mode.NORMAL, options, null, null);
        }
        Reason reason = record.reason();
        if (reason == Reason.RELEASED) {
            options.add(new Option(Action.REFUND_RELEASED, When.ONCE_ANCHORED));
            return guidance(Mode.NORMAL, options, Needs.PAYABLE_REFUND_ADDRESS, record.height());
        }
        if (reason == Reason.PENDING_LISTING) {
            if (input.lane().isPresent()) {
                Lane lane = input.lane().get();
                if (lane.status().equals("WIND_DOWN") || lane.status().equals("RETIRED")) {
                    // A lane that no longer accepts deposits never credits a claim again (D9 retirement).
                } else {
                    options.add(new Option(Action.CLAIM_DEPOSIT, lane.creditable() ? When.NOW : When.WHEN_CREDITABLE));
                }
            } else if (!input.neverListable()) {
                options.add(new Option(Action.CLAIM_DEPOSIT, When.ONCE_LISTED));
            }
            options.add(new Option(Action.RELEASE_DEPOSIT, When.NOW));
            return guidance(Mode.NORMAL, options, Needs.PAYABLE_REFUND_ADDRESS, null);
        }
        if (DepositRecordV1.RELEASABLE.contains(reason)) {
            options.add(new Option(Action.RELEASE_DEPOSIT, reason == Reason.UNKNOWN_BENEFICIARY
                    ? When.AFTER_REGISTERING : When.NOW));
            return guidance(Mode.NORMAL, options, Needs.PAYABLE_REFUND_ADDRESS, null);
        }
        options.add(new Option(Action.GOVERNED_SWEEP, When.NOW));
        return guidance(Mode.NORMAL, options, null, null);
    }

    private static Guidance exit(Input input) {
        List<Option> options = new ArrayList<>();
        if (input.record().isEmpty()) {
            options.add(new Option(Action.REFUND_ABSENT, When.NOW));
            return guidance(Mode.EXIT, options, Needs.PAYABLE_REFUND_ADDRESS, null);
        }
        Record record = input.record().get();
        if (record.status() == DepositRecordV1.Status.UNATTRIBUTED
                || record.status() == DepositRecordV1.Status.OPERATIONAL) {
            return guidance(Mode.EXIT, options, null, null);
        }
        boolean credited = record.status() == DepositRecordV1.Status.CREDITED;
        // CLAIM_DEPOSIT and RELEASE_DEPOSIT rewrite an open-vault record's height to the transition's.
        boolean rewritten = !input.dedicated() && (credited || record.reason() == Reason.RELEASED);
        Needs needs = record.reason() == Reason.DATUM_MALFORMED ? Needs.VALID_REFUND_ADDRESS_AND_KEY
                : Needs.PAYABLE_REFUND_ADDRESS;
        if (record.height() <= input.frozenHeight()) {
            if (credited) {
                options.add(new Option(Action.BALANCE_EXIT, When.NOW));
                return guidance(Mode.EXIT, options, null, null);
            }
            options.add(new Option(Action.REFUND_UNCREDITED, When.NOW));
            return guidance(Mode.EXIT, options, needs, null);
        }
        if (rewritten) {
            options.add(new Option(Action.REFUND_UNCREDITED, When.IF_UNCREDITED_AT_FROZEN_ROOT));
            options.add(new Option(Action.REFUND_ABSENT, When.IF_ABSENT_AT_FROZEN_ROOT));
        } else {
            options.add(new Option(Action.REFUND_ABSENT, When.NOW));
        }
        return guidance(Mode.EXIT, options, needs, null);
    }

    private static Guidance guidance(Mode mode, List<Option> options, Needs needs, Long anchorHeight) {
        return new Guidance(mode, List.copyOf(options), Optional.ofNullable(needs), Optional.ofNullable(anchorHeight));
    }
}
