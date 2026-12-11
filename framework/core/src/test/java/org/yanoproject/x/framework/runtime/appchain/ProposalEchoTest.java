package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Run-7 early echo drop: the rules ProposalEcho applies to an inbound proposal's header. */
class ProposalEchoTest {
    private static final String PROPOSE = ConsensusCodec.TOPIC_PROPOSE;
    private static final String REPROPOSE = ConsensusCodec.TOPIC_REPROPOSE;

    private static byte[] block(long height, long view, int fill) {
        byte[] proposer = new byte[32];
        Arrays.fill(proposer, (byte) 7);
        byte[] filled = new byte[32];
        Arrays.fill(filled, (byte) fill);
        List<AppMessage> messages = List.of();
        return AppBlockCodec.serialize(new AppBlock(AppBlock.BLOCK_VERSION, "echo-chain", height, new byte[32], view,
                filled, 0, new byte[0], 1_700_000_000_000L + height, AppBlockCodec.messagesRoot(messages),
                new byte[32], messages, proposer, new byte[0], FinalityCert.empty()));
    }

    private static byte[] repropose(long targetView, byte[] blockBytes) {
        return CertifiedConsensusCodec.encodeRepropose(targetView, new byte[]{1, 2, 3}, blockBytes);
    }

    @Test
    void anEchoOfACommittedBlockIsDroppedForBothTopics() {
        byte[] committed = block(5, 0, 1);
        ProposalEcho.Snapshot noRound = new ProposalEcho.Snapshot(5, -1, -1, null);
        assertThat(ProposalEcho.judge(PROPOSE, committed, noRound)).isEqualTo(ProposalEcho.Verdict.FINALIZED);
        assertThat(ProposalEcho.judge(REPROPOSE, repropose(3, committed), noRound))
                .isEqualTo(ProposalEcho.Verdict.FINALIZED);
        assertThat(ProposalEcho.judge(PROPOSE, block(4, 2, 9), noRound)).isEqualTo(ProposalEcho.Verdict.FINALIZED);
    }

    @Test
    void anEchoOfThePendingRoundIsDroppedOnlyWhenHeightViewAndBytesMatch() {
        byte[] pending = block(6, 0, 1);
        ProposalEcho.Snapshot round = new ProposalEcho.Snapshot(5, 6, 0, pending);
        assertThat(ProposalEcho.judge(PROPOSE, pending, round)).isEqualTo(ProposalEcho.Verdict.PENDING_ECHO);
        assertThat(ProposalEcho.judge(PROPOSE, block(6, 0, 2), round)).as("another value at the same height")
                .isEqualTo(ProposalEcho.Verdict.PASS);
        assertThat(ProposalEcho.judge(PROPOSE, block(6, 1, 1), round)).as("another view")
                .isEqualTo(ProposalEcho.Verdict.PASS);
        // A re-proposal round votes in its target view: the echo of that exact re-proposal is dropped.
        ProposalEcho.Snapshot reproposed = new ProposalEcho.Snapshot(5, 6, 2, pending);
        assertThat(ProposalEcho.judge(REPROPOSE, repropose(2, pending), reproposed))
                .isEqualTo(ProposalEcho.Verdict.PENDING_ECHO);
    }

    @Test
    void aReproposalAtAHigherViewPasses() {
        byte[] pending = block(6, 0, 1);
        ProposalEcho.Snapshot round = new ProposalEcho.Snapshot(5, 6, 0, pending);
        assertThat(ProposalEcho.judge(REPROPOSE, repropose(1, pending), round)).isEqualTo(ProposalEcho.Verdict.PASS);
    }

    @Test
    void withNoRoundPendingAnEchoAtTheOpenHeightPasses() {
        // ADR-069 D6a recovery: an echo of this leader's recorded block reaches the engine; so does a held next-height
        // proposal (tip + 2).
        ProposalEcho.Snapshot noRound = new ProposalEcho.Snapshot(5, -1, -1, null);
        assertThat(ProposalEcho.judge(PROPOSE, block(6, 0, 1), noRound)).isEqualTo(ProposalEcho.Verdict.PASS);
        assertThat(ProposalEcho.judge(PROPOSE, block(7, 0, 1), noRound)).isEqualTo(ProposalEcho.Verdict.PASS);
        assertThat(ProposalEcho.judge(REPROPOSE, repropose(1, block(6, 0, 1)), noRound))
                .isEqualTo(ProposalEcho.Verdict.PASS);
    }

    @Test
    void unreadableBodiesOtherTopicsAndNoSnapshotFallThrough() {
        ProposalEcho.Snapshot round = new ProposalEcho.Snapshot(9, -1, -1, null);
        assertThat(ProposalEcho.judge(PROPOSE, new byte[]{(byte) 0x9f, 1}, round)).isEqualTo(ProposalEcho.Verdict.PASS);
        assertThat(ProposalEcho.judge(PROPOSE, new byte[0], round)).isEqualTo(ProposalEcho.Verdict.PASS);
        assertThat(ProposalEcho.judge(ConsensusCodec.TOPIC_PREPARE, block(1, 0, 1), round))
                .isEqualTo(ProposalEcho.Verdict.PASS);
        assertThat(ProposalEcho.judge(PROPOSE, block(1, 0, 1), ProposalEcho.Snapshot.NONE))
                .isEqualTo(ProposalEcho.Verdict.PASS);
    }
}
