package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionAgent;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** AgentOffer tells a full ordinary lane (retry in order) from a refusal for good, per lane (ADR-060 D1). */
class AgentOfferTest {
    private static final int ORDINARY_LIMIT = 2;
    private static final int PRIORITY_LIMIT = 2;

    @Test
    void fullOrdinaryLaneAsksForARetry() {
        AppMsgSubmissionAgent agent = agent();
        assertThat(AgentOffer.offer(agent, ordinary(1), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.ACCEPTED);
        assertThat(AgentOffer.offer(agent, ordinary(2), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.ACCEPTED);

        assertThat(AgentOffer.offer(agent, ordinary(3), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.RETRY);
    }

    @Test
    void duplicateIsRejected() {
        AppMsgSubmissionAgent agent = agent();
        AppMessage message = ordinary(1);
        assertThat(AgentOffer.offer(agent, message, ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.ACCEPTED);

        assertThat(AgentOffer.offer(agent, message, ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.REJECTED);
    }

    @Test
    void fullPriorityLaneRejectsInsteadOfHoldingBack() {
        AppMsgSubmissionAgent agent = agent();
        assertThat(AgentOffer.offer(agent, priority(1), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.ACCEPTED);
        assertThat(AgentOffer.offer(agent, priority(2), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.ACCEPTED);

        assertThat(AgentOffer.offer(agent, priority(3), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.REJECTED);
    }

    @Test
    void pendingPriorityEntriesDoNotFillTheOrdinaryLane() {
        AppMsgSubmissionAgent agent = agent();
        AgentOffer.offer(agent, priority(1), ORDINARY_LIMIT);
        AgentOffer.offer(agent, priority(2), ORDINARY_LIMIT);
        assertThat(AgentOffer.offer(agent, ordinary(1), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.ACCEPTED);
        assertThat(agent.getQueueSize()).isGreaterThanOrEqualTo(ORDINARY_LIMIT);

        assertThat(AgentOffer.offer(agent, ordinary(2), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.ACCEPTED);
        assertThat(AgentOffer.offer(agent, ordinary(3), ORDINARY_LIMIT)).isEqualTo(AgentOffer.Result.RETRY);
    }

    private static AppMsgSubmissionAgent agent() {
        return new AppMsgSubmissionAgent(AppMsgSubmissionConfig.builder()
                .chainIds(Set.of("c1"))
                .maxPendingMessages(ORDINARY_LIMIT)
                .maxPendingPriorityMessages(PRIORITY_LIMIT)
                .priority(m -> AppChainSystemTopics.isPriorityDiffusion(m.getTopic()))
                .build());
    }

    private static AppMessage ordinary(int sequence) {
        return message(sequence, "app/topic");
    }

    private static AppMessage priority(int sequence) {
        return message(1000 + sequence, "~consensus/vote");
    }

    private static AppMessage message(int sequence, String topic) {
        byte[] id = new byte[32];
        ByteBuffer.wrap(id).putInt(28, sequence);
        return AppMessage.builder()
                .messageId(id)
                .chainId("c1")
                .topic(topic)
                .sender(new byte[32])
                .senderSeq(sequence)
                .expiresAt(System.currentTimeMillis() / 1000 + 600)
                .body(("m" + sequence).getBytes(StandardCharsets.UTF_8))
                .build();
    }
}
