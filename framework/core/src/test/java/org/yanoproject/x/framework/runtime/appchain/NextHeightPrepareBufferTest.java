package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-069 D6b: the next-height prepare buffer's own rules, without an engine. */
class NextHeightPrepareBufferTest {

    private static byte[] hash(int fill) {
        byte[] hash = new byte[32];
        Arrays.fill(hash, (byte) fill);
        return hash;
    }

    private static AppMessage vote(String id) {
        return AppMessage.builder().messageId(hash(id.hashCode())).body(id.getBytes()).build();
    }

    @Test
    void onlyAHeldBlocksVotesAreBufferedOnePerMemberPerHeight() {
        NextHeightPrepareBuffer buffer = new NextHeightPrepareBuffer();
        assertThat(buffer.offer(5, hash(1), "b", vote("b1"))).as("nothing held yet").isFalse();
        buffer.hold(5, hash(1), hash(9));
        buffer.hold(5, hash(2), hash(9));
        assertThat(buffer.offer(5, hash(3), "b", vote("b-other"))).as("another hash").isFalse();
        assertThat(buffer.offer(5, hash(1), "b", vote("b1"))).isTrue();
        assertThat(buffer.offer(5, hash(1), "b", vote("b2"))).as("a second vote replaces nothing").isFalse();
        assertThat(buffer.offer(5, hash(2), "b", vote("b3"))).as("one per member per height").isFalse();
        assertThat(buffer.offer(5, hash(1), "c", vote("c1"))).isTrue();
        assertThat(buffer.size()).isEqualTo(2);
        assertThat(buffer.open(5, hash(1))).extracting(message -> new String(message.getBody()))
                .containsExactly("b1", "c1");
        assertThat(buffer.size()).isZero();
        assertThat(buffer.targets()).as("everything at the opened height is cleared").isZero();
    }

    @Test
    void aCommitKeepsOnlyTheCommittedBlocksChild() {
        NextHeightPrepareBuffer buffer = new NextHeightPrepareBuffer();
        buffer.hold(5, hash(1), hash(9)); // child of the block that commits
        buffer.hold(5, hash(2), hash(8)); // child of another parent
        buffer.hold(6, hash(3), hash(1));
        buffer.offer(5, hash(1), "b", vote("keep"));
        buffer.offer(5, hash(2), "c", vote("drop"));
        buffer.committed(4, hash(9));
        assertThat(buffer.holds(5, hash(1))).isTrue();
        assertThat(buffer.holds(5, hash(2))).isFalse();
        assertThat(buffer.holds(6, hash(3))).isFalse();
        assertThat(buffer.open(5, hash(1))).extracting(message -> new String(message.getBody()))
                .containsExactly("keep");
    }

    @Test
    void releasingAHeldBlockDropsItsVotes() {
        NextHeightPrepareBuffer buffer = new NextHeightPrepareBuffer();
        buffer.hold(5, hash(1), hash(9));
        buffer.offer(5, hash(1), "b", vote("b1"));
        buffer.release(5, hash(1));
        assertThat(buffer.size()).isZero();
        assertThat(buffer.holds(5, hash(1))).isFalse();
    }

    /**
     * ADR-070 D4 and I10: a block being rebuilt also keeps one commit per member and the first prepared certificate;
     * only a rebuild target does, they come back once (certificate first), and ending the rebuild without a round
     * clears them.
     */
    @Test
    void aRebuildTargetKeepsCommitsAndOnePreparedCertificate() {
        NextHeightPrepareBuffer buffer = new NextHeightPrepareBuffer();
        buffer.hold(5, hash(2), hash(9));
        assertThat(buffer.offerCommit(5, hash(2), "b", vote("held-commit"))).as("not a rebuild target").isFalse();
        assertThat(buffer.offerPrepared(5, hash(2), vote("held-qc"))).isFalse();
        buffer.holdForRebuild(5, hash(1), hash(9));
        assertThat(buffer.rebuilding(5, hash(1))).isTrue();
        assertThat(buffer.offer(5, hash(1), "b", vote("b-prepare"))).isTrue();
        assertThat(buffer.offerCommit(5, hash(1), "b", vote("b-commit"))).isTrue();
        assertThat(buffer.offerCommit(5, hash(1), "b", vote("b-commit-2"))).as("one commit per member").isFalse();
        assertThat(buffer.offerCommit(5, hash(1), "c", vote("c-commit"))).isTrue();
        assertThat(buffer.offerPrepared(5, hash(1), vote("qc-1"))).isTrue();
        assertThat(buffer.offerPrepared(5, hash(1), vote("qc-2"))).as("one prepared certificate").isFalse();
        assertThat(buffer.certifiedSize()).isEqualTo(3);
        assertThat(buffer.takeCertified(5, hash(1))).extracting(message -> new String(message.getBody()))
                .containsExactly("qc-1", "b-commit", "c-commit");
        assertThat(buffer.takeCertified(5, hash(1))).isEmpty();
        assertThat(buffer.open(5, hash(1))).extracting(message -> new String(message.getBody()))
                .containsExactly("b-prepare");
        assertThat(buffer.certifiedSize()).isZero();
    }

    @Test
    void aRebuildThatEndsWithoutARoundClearsItsEarlyVotes() {
        NextHeightPrepareBuffer buffer = new NextHeightPrepareBuffer();
        buffer.holdForRebuild(5, hash(1), hash(9));
        buffer.offer(5, hash(1), "b", vote("b-prepare"));
        buffer.offerCommit(5, hash(1), "b", vote("b-commit"));
        buffer.offerPrepared(5, hash(1), vote("qc"));
        buffer.release(5, hash(1));
        assertThat(buffer.size()).isZero();
        assertThat(buffer.certifiedSize()).isZero();
        assertThat(buffer.rebuilding(5, hash(1))).isFalse();
        assertThat(buffer.offerCommit(5, hash(1), "c", vote("late"))).isFalse();
    }
}
