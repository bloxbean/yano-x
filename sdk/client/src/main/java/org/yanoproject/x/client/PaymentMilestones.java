package org.yanoproject.x.client;

import org.yanoproject.x.framework.proof.OutcomeProofVerifier;

import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Observations for one payment. A finalized outcome may be a rejection. The caller supplies the trusted
 * finalized root, an independently verified recovery root and a confirmed payout transaction separately.
 * An anchor height describes coverage only. It cannot authenticate the supplied proof or prove recovery.
 */
public record PaymentMilestones(boolean submitted, OptionalLong finalizedHeight, OptionalLong anchorHeight,
                                Optional<String> verifiedRecoveryRoot, Optional<String> confirmedWithdrawalTx) {
    public PaymentMilestones {
        if (finalizedHeight.orElse(1) < 1 || anchorHeight.orElse(0) < 0) {
            throw new IllegalArgumentException("invalid payment height");
        }
        verifiedRecoveryRoot.ifPresent(PaymentMilestones::requireHash);
        confirmedWithdrawalTx.ifPresent(PaymentMilestones::requireHash);
    }

    private static void requireHash(String hex) {
        if (!hex.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("expected a 32-byte hex identifier");
    }

    public OptionalLong anchorGap() {
        if (finalizedHeight.isEmpty() || anchorHeight.isEmpty()) return OptionalLong.empty();
        return OptionalLong.of(Math.max(0, finalizedHeight.getAsLong() - anchorHeight.getAsLong()));
    }

    /** Verify the outcome for this intent. Decode its receipt body before treating it as an accepted payment. */
    public static OutcomeProofVerifier.Result verifyOutcome(AppChainClient.OutcomeProofResult result,
                                                             String source, String intentId, byte[] trustedRoot) {
        requireHash(intentId);
        return OutcomeProofVerifier.verifyFor(result.proof(),
                OutcomeProofVerifier.Expected.of(source, HexFormat.of().parseHex(intentId)), trustedRoot,
                result.stateProfile());
    }
}
