package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.FxResultBody;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeRecordV1;
import org.yanoproject.x.framework.api.appchain.topics.TopicCommandRules;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-069 T2 at the predicate: one case per D4 condition (and the D3, D9 and D2a reasons the predicate reports), each
 * naming its counter reason; a plain block passes. The engine glue and the fallback build are covered by
 * {@link SpeculativeSelectionTest} and {@link ChainedExecutionParityTest}.
 */
class PipelineBarrierTest {

    private static final SystemInputKernel.Result NOTHING = new SystemInputKernel.Result(FxKernel.Result.NONE,
            ObservationKernel.Result.NONE, OutcomeKernel.Result.none(1));

    @Test
    void aPlainBlockSpeculates() {
        assertThat(PipelineBarrier.check(plain(block("orders", "payments")))).isEmpty();
        assertThat(PipelineBarrier.check(plain(block()))).as("an empty block").isEmpty();
        assertThat(PipelineBarrier.check(parent(block("orders"), null, true, true, false, false, false, false)))
                .as("no system-input result at all").isEmpty();
    }

    /** D4.6 (r4): outcome records stage at commit but nothing of the child reads them; no condition. */
    @Test
    void outcomeRecordsAreNoBarrier() {
        OutcomeKernel.Result outcomes = new OutcomeKernel.Result(1, List.of(new OutcomeRecordV1(1, 0, "parity",
                bytes("k"), bytes("receipt"))), null, List.of(1L));
        SystemInputKernel.Result inputs = new SystemInputKernel.Result(FxKernel.Result.NONE,
                ObservationKernel.Result.NONE, outcomes);
        assertThat(PipelineBarrier.check(parent(block("orders"), inputs, true, true, false, false, false, false)))
                .isEmpty();
    }

    @Test
    void d3TheBackendMustChain() {
        assertThat(PipelineBarrier.check(parent(block("orders"), NOTHING, false, true, false, false, false, false)))
                .contains(PipelineBarrier.Reason.BACKEND);
    }

    @Test
    void d9TheMachineMustOptIn() {
        assertThat(PipelineBarrier.check(parent(block("orders"), NOTHING, true, false, false, false, false, false)))
                .contains(PipelineBarrier.Reason.MACHINE);
    }

    @Test
    void d4_1EffectRecords() {
        FxKernel.Result effects = new FxKernel.Result(List.of(), null, List.of(), Map.of(), 7, 0, 0);
        assertThat(PipelineBarrier.check(parent(block("orders"), new SystemInputKernel.Result(effects,
                ObservationKernel.Result.NONE, OutcomeKernel.Result.none(1)), true, true, false, false, false, false)))
                .contains(PipelineBarrier.Reason.EFFECTS);
    }

    @Test
    void d4_1ObservationRecords() {
        ObservationKernel.Result observations = new ObservationKernel.Result(List.of(), List.of(), List.of(),
                List.of(), List.of(), 0, 0, 42);
        assertThat(PipelineBarrier.check(parent(block("orders"), new SystemInputKernel.Result(FxKernel.Result.NONE,
                observations, OutcomeKernel.Result.none(1)), true, true, false, false, false, false)))
                .contains(PipelineBarrier.Reason.OBSERVATION_RECORDS);
    }

    @Test
    void d4_2ObservationFactsResultsAndTicksInTheParent() {
        for (String topic : List.of(L1Observation.TOPIC_PREFIX + "deposit", ObservationTopics.RESULT,
                ObservationTopics.TICK)) {
            assertThat(PipelineBarrier.check(plain(block("orders", topic)))).as(topic)
                    .contains(PipelineBarrier.Reason.OBSERVATION_INPUTS);
        }
    }

    /** D4.2 (r4): anything ready for the child, by the read-only probe, bars it. */
    @Test
    void d4_2ReadySystemWork() {
        assertThat(PipelineBarrier.check(parent(block("orders"), NOTHING, true, true, false, false, true, false)))
                .contains(PipelineBarrier.Reason.SYSTEM_WORK);
    }

    @Test
    void d4_3GovernanceAndTopicRegistryInTheParent() {
        assertThat(PipelineBarrier.check(plain(block(GovernedMembership.TOPIC))))
                .contains(PipelineBarrier.Reason.PARENT_GOVERNANCE);
        assertThat(PipelineBarrier.check(plain(block(TopicCommandRules.GOVERNANCE_TOPIC))))
                .contains(PipelineBarrier.Reason.PARENT_GOVERNANCE);
        assertThat(PipelineBarrier.check(plain(block("orders", TopicCommandRules.TOPIC))))
                .contains(PipelineBarrier.Reason.TOPIC_REGISTRY);
    }

    /** D4.3 (r4): a pending handoff can activate at the parent's commit with no governance message in it. */
    @Test
    void d4_3APendingHandoff() {
        assertThat(PipelineBarrier.check(parent(block("orders"), NOTHING, true, true, false, false, false, true)))
                .contains(PipelineBarrier.Reason.HANDOFF);
    }

    @Test
    void d4_4AnAuthenticatedSnapshotSession() {
        assertThat(PipelineBarrier.check(parent(block("orders"), NOTHING, true, true, false, true, false, false)))
                .contains(PipelineBarrier.Reason.SNAPSHOT_SESSION);
    }

    @Test
    void d4_5ACustomSequencerMode() {
        assertThat(PipelineBarrier.check(parent(block("orders"), NOTHING, true, true, true, false, false, false)))
                .contains(PipelineBarrier.Reason.SEQUENCER_MODE);
    }

    /** An effect result is a system input; it bars the parent through the effect records it incorporates. */
    @Test
    void anEffectResultTopicAloneIsJudgedByItsRecords() {
        assertThat(PipelineBarrier.carried(FxResultBody.TOPIC)).isEmpty();
    }

    @Test
    void d2aTheScanNeverSelectsGovernance() {
        assertThat(PipelineBarrier.governance(message(GovernedMembership.TOPIC))).isTrue();
        assertThat(PipelineBarrier.governance(message(TopicCommandRules.GOVERNANCE_TOPIC))).isTrue();
        assertThat(PipelineBarrier.governance(message("orders"))).isFalse();
    }

    @Test
    void everyReasonHasItsOwnCounterLabel() {
        Set<String> labels = Arrays.stream(PipelineBarrier.Reason.values()).map(PipelineBarrier.Reason::label)
                .collect(Collectors.toSet());
        assertThat(labels).hasSize(PipelineBarrier.Reason.values().length)
                .contains("lock", "governance", "handoff", "effects");
    }

    private static PipelineBarrier.Parent plain(AppBlock block) {
        return parent(block, NOTHING, true, true, false, false, false, false);
    }

    private static PipelineBarrier.Parent parent(AppBlock block, SystemInputKernel.Result inputs, boolean backend,
                                                 boolean machine, boolean sequencer, boolean snapshot,
                                                 boolean ready, boolean handoff) {
        return new PipelineBarrier.Parent(block, inputs, backend, machine, sequencer, snapshot, ready, handoff);
    }

    private static AppBlock block(String... topics) {
        List<AppMessage> messages = Arrays.stream(topics).map(PipelineBarrierTest::message).toList();
        return new AppBlock(AppBlock.BLOCK_VERSION, "barrier", 1, AppBlock.GENESIS_PREV_HASH, 0, new byte[0],
                1_700_000_000_000L, AppBlockCodec.messagesRoot(messages), new byte[32], messages, new byte[32],
                FinalityCert.empty());
    }

    private static int sequence;

    private static AppMessage message(String topic) {
        byte[] sender = new byte[32];
        long seq = ++sequence;
        byte[] body = bytes("body-" + seq);
        return AppMessage.builder().messageId(AppMessage.computeMessageId("barrier", topic, sender, seq,
                        4_000_000_000L, body)).chainId("barrier").topic(topic).sender(sender).senderSeq(seq)
                .expiresAt(4_000_000_000L).body(body).authScheme(0).authProof(new byte[64]).build();
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
