package org.yanoproject.x.client;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentMilestonesTest {
    @Test
    void coverageCannotEstablishRecoveryOrPayout() {
        for (long anchor : new long[] {100, 105, 106}) {
            var facts = new PaymentMilestones(true, OptionalLong.of(105), OptionalLong.of(anchor),
                    Optional.empty(), Optional.empty());
            assertThat(facts.anchorGap()).hasValue(Math.max(0, 105 - anchor));
            assertThat(facts.verifiedRecoveryRoot()).isEmpty();
            assertThat(facts.confirmedWithdrawalTx()).isEmpty();
        }
    }
}
