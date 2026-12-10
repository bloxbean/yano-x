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
}
