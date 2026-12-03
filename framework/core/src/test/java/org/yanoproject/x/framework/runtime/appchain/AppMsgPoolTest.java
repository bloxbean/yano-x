package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AppMsgPoolTest {

    /** A message the proposer cannot include yet stays pooled and does not crowd out later ones. */
    @Test
    void unselectableMessagesStayPooledWithoutBlockingTheQueue() {
        AppMsgPool pool = new AppMsgPool(16);
        List<AppMessage> waiting = List.of(message(1, "joiner-1"), message(2, "joiner-2"));
        AppMessage ready = message(3, "member");
        waiting.forEach(pool::add);
        pool.add(ready);

        List<AppMessage> drained = pool.drainCandidates(2, Long.MAX_VALUE,
                candidate -> !waiting.contains(candidate));

        assertThat(drained).containsExactly(ready);
        assertThat(pool.size()).isEqualTo(3);
    }

    /** ADR 008.1.1 I1.2b: a local submission stops at its soft limit; a relayed copy may fill the pool. */
    @Test
    void softLimitRefusesBelowCapacityWhileTheDefaultLimitFillsThePool() {
        AppMsgPool pool = new AppMsgPool(4);
        for (int seq = 1; seq <= 3; seq++) {
            assertThat(pool.add(message(seq, "local-" + seq), 3)).isEqualTo(AppMsgPool.AddResult.ADDED);
        }
        assertThat(pool.add(message(4, "local-4"), 3)).isEqualTo(AppMsgPool.AddResult.FULL);
        assertThat(pool.add(message(5, "relayed"))).isEqualTo(AppMsgPool.AddResult.ADDED);
        assertThat(pool.add(message(6, "relayed-2"))).isEqualTo(AppMsgPool.AddResult.FULL);
        assertThat(pool.add(message(7, "over-capacity"), 100)).as("a limit never exceeds the capacity")
                .isEqualTo(AppMsgPool.AddResult.FULL);
    }

    /** ADR 008.1.1 I1.2b: at commit, entries at or below a raised floor leave the pool; others stay. */
    @Test
    void removeAtOrBelowFloorsDropsOnlyStaleSeqsOfTheRaisedDomains() {
        AppMsgPool pool = new AppMsgPool(16);
        byte[] other = new byte[32];
        other[0] = 7;
        AppMessage stale = message(5, "stale");
        AppMessage atFloor = message(6, "at-floor");
        AppMessage live = message(7, "live");
        AppMessage otherSender = message(other, 3, "other");
        List.of(stale, atFloor, live, otherSender).forEach(pool::add);

        List<AppMessage> removed = pool.removeAtOrBelowFloors(
                Map.of(ByteBuffer.wrap(new byte[32]), 6L));

        assertThat(removed).containsExactly(stale, atFloor);
        assertThat(pool.contains(live.getMessageIdHex())).isTrue();
        assertThat(pool.contains(otherSender.getMessageIdHex())).as("its floor did not move").isTrue();
        assertThat(pool.removeAtOrBelowFloors(Map.of())).isEmpty();
    }

    private static AppMessage message(long seq, String body) {
        return message(new byte[32], seq, body);
    }

    private static AppMessage message(byte[] sender, long seq, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        long expiresAt = System.currentTimeMillis() / 1000 + 600;
        return AppMessage.builder()
                .messageId(AppMessage.computeMessageId("pool-chain", "t", sender, seq, expiresAt, bytes))
                .chainId("pool-chain").topic("t").sender(sender).senderSeq(seq)
                .expiresAt(expiresAt).body(bytes).authScheme(0).authProof(new byte[64]).build();
    }
}
