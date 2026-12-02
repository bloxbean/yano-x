package org.yanoproject.x.framework.api.appchain.transition;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeBuffer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransitionPlanOutcomesTest {

    @Test
    void existingConstructorsCarryNoOutcomesAndCopiesKeepThem() {
        TransitionPlan legacy = new TransitionPlan(List.of(StateMutation.put(new byte[]{1}, new byte[]{1})),
                List.of(), List.of(), List.of());
        assertThat(legacy.outcomes()).isEmpty();

        TransitionPlan.Outcome outcome = new TransitionPlan.Outcome(new byte[]{7}, new byte[]{8});
        TransitionPlan plan = new TransitionPlan(List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(outcome));
        TransitionPlan copied = plan.withEvents(List.of(new TransitionEvent("e", TransitionScalars.encode(java.util.Map.of("x", 1L)))))
                .withMutations(List.of(StateMutation.put(new byte[]{2}, new byte[]{2})));
        assertThat(copied.outcomes()).containsExactly(outcome);
        assertThat(copied.events()).hasSize(1);
        assertThat(copied.mutations()).hasSize(1);
    }

    @Test
    void outcomesAreBoundedAndEmittedInOrder() {
        List<TransitionPlan.Outcome> tooMany = new ArrayList<>(Collections.nCopies(
                TransitionPlan.MAX_OUTCOMES_PER_PLAN + 1, new TransitionPlan.Outcome(new byte[0], new byte[0])));
        assertThatThrownBy(() -> new TransitionPlan(List.of(), List.of(), List.of(), List.of(), List.of(), tooMany))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TransitionPlan.Outcome(new byte[65], new byte[0]))
                .isInstanceOf(IllegalArgumentException.class);

        TransitionPlan plan = new TransitionPlan(List.of(), List.of(), List.of(), List.of(), List.of(), List.of(
                new TransitionPlan.Outcome(new byte[]{1}, new byte[]{1}),
                new TransitionPlan.Outcome(new byte[]{2}, new byte[]{2})));
        OutcomeBuffer buffer = new OutcomeBuffer(3);
        TransitionPlans.emitOutcomes(plan, buffer.emitter("payments"));
        assertThat(buffer.records()).extracting(record -> record.lookupKey()[0]).containsExactly((byte) 1, (byte) 2);
    }
}
