package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionAgent;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** A shared link is one FIFO (ADR 008.1.1): no hand-off lets a newer message pass an older one. */
@Timeout(30)
class SharedAppPeerLinkOrderTest {
    private static final String KEY = "apphost:13337";

    @Test
    void graceFlushAndNewEnqueueReachTheSharedSessionInOrder() throws Exception {
        BlockingTransport transport = new BlockingTransport();
        AppMessage queued = SharedTransportTestFakes.message("q1");
        AppMessage next = SharedTransportTestFakes.message("m2");
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        transport.up = false;
        link.enqueue(queued);                       // grace queue
        transport.up = true;
        transport.blockOn = queued;

        CompletableFuture<Void> flush = CompletableFuture.runAsync(link::ensureConnectedAsync);
        assertThat(transport.entered.await(5, TimeUnit.SECONDS)).isTrue();  // q1 is being handed over
        CompletableFuture<Void> enqueue = CompletableFuture.runAsync(() -> link.enqueue(next));
        Thread.sleep(100);
        assertThat(enqueue).as("a newer message waits for the hand-off in progress").isNotDone();

        transport.release.countDown();
        flush.get(5, TimeUnit.SECONDS);
        enqueue.get(5, TimeUnit.SECONDS);
        assertThat(transport.accepted()).containsExactly(queued, next);
    }

    @Test
    void fullSharedQueueHoldsNewerMessagesBehindTheHead() {
        BlockingTransport transport = new BlockingTransport();
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        AppMessage first = SharedTransportTestFakes.message("m1");
        AppMessage second = SharedTransportTestFakes.message("m2");
        AppMessage third = SharedTransportTestFakes.message("m3");

        transport.full = true;
        link.enqueue(first);
        link.enqueue(second);
        assertThat(transport.accepted()).isEmpty();

        transport.full = false;
        link.enqueue(third);
        assertThat(transport.accepted()).containsExactly(first, second, third);
    }

    @Test
    void fallbackReceivesTheGraceQueueBeforeAnyNewerMessage() throws Exception {
        BlockingTransport transport = new BlockingTransport();
        transport.up = false;
        AppMessage queued = SharedTransportTestFakes.message("q1");
        AppMessage next = SharedTransportTestFakes.message("m2");
        RecordingLink fallback = new RecordingLink(queued);
        SharedAppPeerLink link = link(transport, () -> fallback);
        link.enqueue(queued);
        link.ensureConnectedAsync();                // the grace window starts

        CompletableFuture<Void> activation = CompletableFuture.runAsync(link::ensureConnectedAsync);
        assertThat(fallback.entered.await(5, TimeUnit.SECONDS)).isTrue();  // q1 is being drained
        CompletableFuture<Void> enqueue = CompletableFuture.runAsync(() -> link.enqueue(next));
        Thread.sleep(100);
        assertThat(enqueue).as("a newer message waits for the drain").isNotDone();

        fallback.release.countDown();
        activation.get(5, TimeUnit.SECONDS);
        enqueue.get(5, TimeUnit.SECONDS);
        assertThat(fallback.received()).containsExactly(queued, next);
    }

    /**
     * ADR-060 D1: with the shared agent's ordinary lane full, a priority topic passes the held-back ordinary
     * messages and lands in the priority lane at once; the ordinary ones still arrive in order.
     */
    @Test
    void priorityTopicBypassesAFullSharedOrdinaryLane() throws Exception {
        AgentBackedTransport transport = new AgentBackedTransport(3);
        SharedAppPeerLink link = link(transport, () -> new RecordingLink(null));
        for (int i = 1; i <= 5; i++) {
            link.enqueue(message(i, "app/topic"));
        }
        assertThat(transport.ordinarySeqs()).containsExactly(1L, 2L, 3L);

        AppMessage vote = message(100, "~consensus/vote");
        link.enqueue(vote);
        assertThat(transport.agent.getPriorityQueueSize()).isEqualTo(1);
        assertThat(transport.ordinarySeqs()).containsExactly(1L, 2L, 3L);

        List<Long> delivered = new ArrayList<>(transport.acknowledgeOrdinary());
        link.ensureConnectedAsync();                // the periodic tick re-offers the held-back head
        delivered.addAll(transport.acknowledgeOrdinary());
        assertThat(delivered).containsExactly(1L, 2L, 3L, 4L, 5L);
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

    private static SharedAppPeerLink link(SharedAppTransport transport,
                                          Supplier<AppPeerLink> fallback) {
        return new SharedAppPeerLink(transport, KEY, KEY, fallback, 0, LoggerFactory.getLogger("test"));
    }

    /** Shared session that can be full, and can hold one hand-off until released. */
    private static final class BlockingTransport extends SharedAppTransport {
        volatile boolean up = true;
        volatile boolean full;
        volatile AppMessage blockOn;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final List<AppMessage> accepted = new ArrayList<>();

        BlockingTransport() {
            super(AppMsgSubmissionConfig.builder().chainIds(Set.of("c1")).build(), Set.of(KEY),
                    LoggerFactory.getLogger("blocking-transport"));
        }

        @Override
        boolean isUp(String endpointKey) {
            return up;
        }

        @Override
        AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
            if (!up || full) {
                return AgentOffer.Result.RETRY;
            }
            if (message == blockOn) {
                entered.countDown();
                awaitQuietly(release);
            }
            synchronized (accepted) {
                accepted.add(message);
            }
            return AgentOffer.Result.ACCEPTED;
        }

        @Override
        boolean requestCatchUp(String endpointKey, String chainId, long fromHeight, long toHeight,
                               AppPeerClient.CatchUpHandler handler) {
            return false;
        }

        List<AppMessage> accepted() {
            synchronized (accepted) {
                return List.copyOf(accepted);
            }
        }
    }

    /** Shared session backed by a real agent with a small ordinary lane, offered as SharedAppTransport does. */
    private static final class AgentBackedTransport extends SharedAppTransport {
        private final int ordinaryLimit;
        final AppMsgSubmissionAgent agent;

        AgentBackedTransport(int ordinaryLimit) {
            this(AppMsgSubmissionConfig.builder().chainIds(Set.of("c1"))
                    .maxPendingMessages(ordinaryLimit)
                    .priority(m -> AppChainSystemTopics.isPriorityDiffusion(m.getTopic()))
                    .build());
        }

        private AgentBackedTransport(AppMsgSubmissionConfig config) {
            super(config, Set.of(KEY), LoggerFactory.getLogger("agent-backed-transport"));
            this.ordinaryLimit = config.getMaxPendingMessages();
            this.agent = new AppMsgSubmissionAgent(config);
        }

        @Override
        boolean isUp(String endpointKey) {
            return true;
        }

        @Override
        AgentOffer.Result enqueue(String endpointKey, AppMessage message) {
            return AgentOffer.offer(agent, message, ordinaryLimit);
        }

        @SuppressWarnings("unchecked")
        private Map<Object, AppMessage> ordinaryLane() throws Exception {
            var field = AppMsgSubmissionAgent.class.getDeclaredField("pendingOrdinary");
            field.setAccessible(true);
            return (Map<Object, AppMessage>) field.get(agent);
        }

        List<Long> ordinarySeqs() throws Exception {
            return ordinaryLane().values().stream().map(AppMessage::getSenderSeq).toList();
        }

        /** Stands in for the peer acknowledging the whole ordinary lane; returns the seqs in order. */
        List<Long> acknowledgeOrdinary() throws Exception {
            List<Long> seqs = ordinarySeqs();
            ordinaryLane().clear();
            return seqs;
        }
    }

    /** Fallback link that can hold one enqueue until released. */
    private static final class RecordingLink implements AppPeerLink {
        private final AppMessage blockOn;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        private final List<AppMessage> received = new ArrayList<>();

        RecordingLink(AppMessage blockOn) {
            this.blockOn = blockOn;
        }

        @Override
        public String peerId() {
            return "fallback";
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public void enqueue(AppMessage message) {
            if (message == blockOn) {
                entered.countDown();
                awaitQuietly(release);
            }
            synchronized (received) {
                received.add(message);
            }
        }

        @Override
        public boolean requestCatchUp(String chainId, long fromHeight, long toHeight) {
            return false;
        }

        @Override
        public void ensureConnectedAsync() {
        }

        @Override
        public void keepAliveTick() {
        }

        @Override
        public void shutdown() {
        }

        @Override
        public String transport() {
            return "dedicated";
        }

        List<AppMessage> received() {
            synchronized (received) {
                return List.copyOf(received);
            }
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
