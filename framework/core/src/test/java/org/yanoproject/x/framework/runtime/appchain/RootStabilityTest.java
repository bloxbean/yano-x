package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateMachineProvider;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-059 addition 15: machines that emit no outcomes keep byte-identical state roots. The golden roots were
 * computed on the commit before outcome commitments existed (08dc9b36e) with this exact corpus, and recomputed when
 * ADR-073 D9 added the sequencer binding to the consensus profile marker that every state holds.
 */
class RootStabilityTest {
    static final String ORDERED_LOG_GOLDEN = "f3661d36a86ce91d58b2b6ee9e2d1eca8235c7c73a7642fcf9ba1e0578b3cc39";

    @Test
    void orderedLogRootsAreUnchanged() {
        StateMachineConformance.Result result = StateMachineConformance.builder(new AppStateMachineProvider() {
                    @Override public String id() { return OrderedLogStateMachine.ID; }
                    @Override public AppStateMachine create() { return new OrderedLogStateMachine(); }
                })
                .seed(7)
                .blocks(20)
                .messagesPerBlock(4)
                .runs(2)
                .run();
        assertThat(result.deterministic()).isTrue();
        String root = result.outcomesPerRun().getFirst().get(20L).root();
        System.out.println("ROOT_STABILITY ordered-log " + root);
        assertThat(root).isEqualTo(ORDERED_LOG_GOLDEN);
    }
}
