package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionListener;
import com.bloxbean.cardano.yaci.helper.PeerClient;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.yanoproject.p2p.peer.PeerEndpoint;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SharedSessionClientTest {
    private static final PeerEndpoint PEER = new PeerEndpoint("upstream", 3001, 42);
    private static final Point RESTART = new Point(42, "ab".repeat(32));

    private final TestPeer peer = new TestPeer();
    private final SharedAppTransport transport = new SharedAppTransport(
            AppMsgSubmissionConfig.builder().chainIds(Set.of("c")).build(),
            Set.of(PEER.displayName()), LoggerFactory.getLogger(getClass()));
    private final PeerClient shared = transport.wrap((endpoint, point) -> peer).create(PEER, RESTART);

    @Test
    void attachResetCannotRaceTheHostToTheFirstIntersection() {
        shared.connect(null, null);
        assertThat(peer.sent).isEmpty();
        shared.startHeaderSync(RESTART, true);
        assertThat(peer.sent).containsExactly(RESTART);
        assertThat(shared.isChainSyncPaused()).isFalse();
        peer.getAppProtocolManager().getAppChainSyncAgent().disconnected();
        assertThat(shared.isChainSyncPaused()).isFalse();
        assertThat(shared.getAppProtocolManager()).isSameAs(peer.getAppProtocolManager());
    }

    @Test
    void hostOwnedPauseSurvivesStartup() {
        shared.connect(null, null);
        shared.pauseChainSync();
        shared.startHeaderSync(RESTART, true);
        assertThat(peer.sent).isEmpty();
        shared.resumeChainSync();
        assertThat(peer.sent).containsExactly(RESTART);
    }

    @Test
    void failedStartDoesNotReleaseATentativeIntersection() {
        shared.connect(null, null);
        assertThatThrownBy(() -> shared.startHeaderSync(null, true)).isInstanceOf(IllegalArgumentException.class);
        assertThat(peer.sent).isEmpty();
    }

    @Test
    void noSyntheticResetNeedsNoPauseAndOtherPeersPassThrough() {
        peer.attachReset = false;
        shared.connect(null, null);
        shared.startHeaderSync(RESTART, true);
        assertThat(peer.sent).containsExactly(RESTART);
        assertThat(peer.pauses).isZero();
        var other = new PeerEndpoint("other", 3001, 42);
        assertThat(transport.wrap((endpoint, point) -> peer).create(other, RESTART)).isSameAs(peer);
    }

    @Test
    void newPeerOperationsMustBeForwarded() throws ReflectiveOperationException {
        for (var method : PeerClient.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())) {
                assertThat(SharedSessionClient.class.getDeclaredMethod(method.getName(), method.getParameterTypes()))
                        .isNotNull();
            }
        }
    }

    /** Model pre18 attach calling disconnected on protocol 103 before the eager handshake send. */
    private static final class TestPeer extends PeerClient {
        private final List<Point> sent = new ArrayList<>();
        private boolean attachReset = true;
        private boolean paused;
        private int pauses;
        private Point point = Point.ORIGIN;

        TestPeer() {
            super(PEER.host(), PEER.port(), PEER.protocolMagic(), Point.ORIGIN);
        }

        @Override
        public void connect(BlockChainDataListener listener, TxSubmissionListener submissions) {
            if (attachReset) {
                getAppProtocolManager().getAppChainSyncAgent().disconnected();
                if (!paused) sent.add(point);
            }
        }

        @Override
        public void startHeaderSync(Point from, boolean pipelined) {
            if (from == null) throw new IllegalArgumentException();
            point = from;
            if (!paused) sent.add(point);
        }

        @Override public boolean isChainSyncPaused() { return paused; }
        @Override public void pauseChainSync() { pauses++; paused = true; }

        @Override
        public void resumeChainSync() {
            if (paused) sent.add(point);
            paused = false;
        }
    }
}
