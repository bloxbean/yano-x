package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Catch-up must not poll only the first configured peer: a lagging member
 * whose first peer is equally behind would never reach the certified blocks.
 */
class CatchUpPeerRotationTest {

    @Test
    void everyConnectedPeerIsAskedWithinOneRotation() {
        FakePeer laggingFirst = new FakePeer("lagging", true);
        FakePeer down = new FakePeer("down", false);
        FakePeer ahead = new FakePeer("ahead", true);
        List<AppPeerLink> peers = List.of(laggingFirst, down, ahead);
        AtomicInteger cursor = new AtomicInteger();

        List<String> asked = new ArrayList<>();
        for (int tick = 0; tick < peers.size(); tick++) {
            AppPeerLink peer = AppLedgerRuntime.requestCatchUpRotating(peers, cursor, "chain", 15);
            asked.add(peer == null ? null : peer.peerId());
        }

        // Tick 0 starts at the lagging peer, tick 1 skips the disconnected one, tick 2 starts at "ahead".
        assertThat(asked).containsExactly("lagging", "ahead", "ahead");
        assertThat(down.requests).isZero();
        assertThat(ahead.lastFrom).isEqualTo(16);
        assertThat(ahead.lastTo).isEqualTo(65);
    }

    @Test
    void busyPeerIsSkippedAndNoPeersAsksNobody() {
        FakePeer busy = new FakePeer("busy", true);
        busy.accept = false;
        FakePeer idle = new FakePeer("idle", true);
        AtomicInteger cursor = new AtomicInteger();

        assertThat(AppLedgerRuntime.requestCatchUpRotating(List.of(busy, idle), cursor, "chain", 0))
                .isSameAs(idle);
        assertThat(AppLedgerRuntime.requestCatchUpRotating(List.of(), cursor, "chain", 0)).isNull();
    }

    @Test
    void aPeerWhoseSendFailsIsSkippedWithoutStoppingTheTick() {
        FakePeer closing = new FakePeer("closing", true);
        closing.fail = true;
        FakePeer healthy = new FakePeer("healthy", true);

        assertThat(AppLedgerRuntime.requestCatchUpRotating(List.of(closing, healthy), new AtomicInteger(),
                "chain", 0)).isSameAs(healthy);
    }

    private static final class FakePeer implements AppPeerLink {
        private final String id;
        private final boolean connected;
        private boolean accept = true;
        private boolean fail;
        private int requests;
        private long lastFrom;
        private long lastTo;

        FakePeer(String id, boolean connected) {
            this.id = id;
            this.connected = connected;
        }

        @Override public String peerId() { return id; }
        @Override public boolean isConnected() { return connected; }
        @Override public void enqueue(AppMessage message) { }

        @Override
        public boolean requestCatchUp(String chainId, long fromHeight, long toHeight) {
            requests++;
            if (fail) {
                throw new RejectedExecutionException("event loop terminated");
            }
            lastFrom = fromHeight;
            lastTo = toHeight;
            return accept;
        }

        @Override public void ensureConnectedAsync() { }
        @Override public void keepAliveTick() { }
        @Override public void shutdown() { }
        @Override public String transport() { return "fake"; }
    }
}
