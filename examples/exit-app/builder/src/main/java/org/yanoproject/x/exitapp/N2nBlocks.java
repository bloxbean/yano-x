package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.yaci.core.network.NodeClientConfig;
import com.bloxbean.cardano.yaci.core.network.TCPNodeClient;
import com.bloxbean.cardano.yaci.core.protocol.Message;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgent;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.BlockfetchAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.BatchDone;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.MsgBlock;
import com.bloxbean.cardano.yaci.core.protocol.blockfetch.messages.NoBlocks;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgent;
import com.bloxbean.cardano.yaci.core.protocol.handshake.HandshakeAgentListener;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.Reason;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link SourceTxs.Blocks} over node-to-node block-fetch (Yaci): one short connection per block, a handshake at the
 * configured protocol magic, one {@code RequestRange(point, point)}, and the block's bytes as the peer sent them
 * ({@code [era, block]}). The block is not parsed here: {@link SourceTx} walks its bytes.
 */
final class N2nBlocks implements SourceTxs.Blocks {
    static final Duration TIMEOUT = Duration.ofSeconds(20);
    static final long CONNECT_TIMEOUT_MS = 5_000;

    private final String host;
    private final int port;
    private final long magic;
    private final Duration timeout;

    N2nBlocks(String host, int port, long magic, Duration timeout) {
        this.host = host;
        this.port = port;
        this.magic = magic;
        this.timeout = timeout;
    }

    @Override
    public String describe() {
        return "the N2N peer " + host + ":" + port;
    }

    @Override
    public byte[] block(L1.BlockPoint point) {
        CompletableFuture<byte[]> received = new CompletableFuture<>();
        Fetch fetch = new Fetch(received);
        HandshakeAgent handshake = new HandshakeAgent(N2NVersionTableConstant.v4AndAbove(magic));
        NodeClientConfig config = NodeClientConfig.builder().autoReconnect(false).maxRetryAttempts(0)
                .connectionTimeoutMs((int) Math.min(timeout.toMillis(), CONNECT_TIMEOUT_MS))
                .enableConnectionLogging(false).propagateStartupFailure(true).build();
        TCPNodeClient client = new TCPNodeClient(host, port, config, handshake, fetch);
        AtomicBoolean connected = new AtomicBoolean();
        fetch.addListener(new BlockfetchAgentListener() {
            @Override
            public void onDisconnect() {
                // The session also signals a disconnect while it sets up the connection, before the handshake.
                if (connected.get()) {
                    received.completeExceptionally(new L1.Unavailable(describe() + " closed the connection"));
                }
            }
        });
        handshake.addListener(new HandshakeAgentListener() {
            @Override
            public void handshakeOk() {
                connected.set(true);
                Point at = new Point(point.slot(), point.blockHash());
                fetch.resetPoints(at, at);
                fetch.sendNextMessage();
            }

            @Override
            public void handshakeError(Reason reason) {
                received.completeExceptionally(new L1.Unavailable(describe() + " refused the handshake at magic "
                        + magic + ": " + reason));
            }
        });
        try {
            client.start();
            return received.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new L1.Unavailable("interrupted");
        } catch (TimeoutException slow) {
            throw new L1.Unavailable(describe() + " did not deliver block " + point.blockHash() + " within "
                    + timeout.toSeconds() + " s");
        } catch (ExecutionException failed) {
            throw failed.getCause() instanceof L1.Unavailable unavailable ? unavailable
                    : new L1.Unavailable(describe() + " failed: " + failed.getCause(), failed.getCause());
        } catch (RuntimeException unreachable) {
            throw new L1.Unavailable(describe() + " is unreachable: " + unreachable.getMessage(), unreachable);
        } finally {
            client.shutdown();
        }
    }

    /** Block-fetch that keeps each block's raw bytes and does not parse them. */
    private static final class Fetch extends BlockfetchAgent {
        private final CompletableFuture<byte[]> received;

        Fetch(CompletableFuture<byte[]> received) {
            this.received = received;
        }

        @Override
        public void processResponse(Message message) {
            switch (message) {
                case null -> {
                }
                case MsgBlock block -> received.complete(block.getBytes());
                case NoBlocks none -> received.completeExceptionally(new L1.Unavailable(
                        "the N2N peer does not have the block (NoBlocks)"));
                case BatchDone done -> {
                    received.completeExceptionally(new L1.Unavailable("the N2N peer sent no block"));
                    super.processResponse(message);
                }
                default -> super.processResponse(message);
            }
        }
    }
}
