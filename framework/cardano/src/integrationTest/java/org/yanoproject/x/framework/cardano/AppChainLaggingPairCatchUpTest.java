package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.storage.ChainState;
import com.bloxbean.cardano.yaci.core.storage.ChainTip;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Minority-wedge regression (WAN cluster run 2): two members fall behind a
 * height the other three certified, and each lists the other lagging member
 * as its first app peer. Catch-up must still reach a peer that holds the
 * certified blocks instead of polling only the first connected peer, which
 * is just as far behind.
 */
@Timeout(150)
class AppChainLaggingPairCatchUpTest {

    private static final Logger log = LoggerFactory.getLogger(AppChainLaggingPairCatchUpTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "lagging-pair";

    private static final byte[] KEY_A = seed(41); // proposer
    private static final byte[] KEY_B = seed(42);
    private static final byte[] KEY_E = seed(45);
    private static final byte[] KEY_C = seed(43); // lagging
    private static final byte[] KEY_D = seed(44); // lagging

    @TempDir
    Path tempDir;

    private final List<NodeServer> servers = new ArrayList<>();
    private final List<AppChainSubsystem> subsystems = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (AppChainSubsystem subsystem : subsystems) {
            try {
                subsystem.stop();
            } catch (Exception ignored) {
            }
        }
        for (NodeServer server : servers) {
            try {
                server.shutdown();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    void laggingPairWhoseFirstPeerIsEachOther_catchesUpFromAMemberThatHoldsTheBlocks() throws Exception {
        String pubA = pubHex(KEY_A);
        Set<String> members = Set.of(pubA, pubHex(KEY_B), pubHex(KEY_C), pubHex(KEY_D), pubHex(KEY_E));
        int portA = freePort();
        int portB = freePort();
        int portC = freePort();
        int portD = freePort();
        int portE = freePort();

        // The quorum (3 of 5) finalizes without the lagging pair.
        AppChainSubsystem nodeA = create("a", KEY_A, members, pubA, portA, List.of(peer(portB), peer(portE)));
        AppChainSubsystem nodeB = create("b", KEY_B, members, pubA, portB, List.of(peer(portA), peer(portE)));
        AppChainSubsystem nodeE = create("e", KEY_E, members, pubA, portE, List.of(peer(portA), peer(portB)));
        nodeA.start();
        nodeB.start();
        nodeE.start();

        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            ids.add(nodeA.submit("history", ("msg-" + i).getBytes(StandardCharsets.UTF_8)));
            int expected = i;
            awaitTrue("block " + expected + " finalized by the quorum", 45_000,
                    () -> nodeA.tipHeight() >= expected && nodeB.tipHeight() >= expected
                            && nodeE.tipHeight() >= expected);
        }
        long certifiedTip = nodeA.tipHeight();

        // The lagging pair: each one's FIRST peer is the other lagging member
        // (as a <-> b in the WAN cluster); the second peer holds the blocks.
        AppChainSubsystem nodeC = create("c", KEY_C, members, pubA, portC, List.of(peer(portD), peer(portA)));
        AppChainSubsystem nodeD = create("d", KEY_D, members, pubA, portD, List.of(peer(portC), peer(portA)));
        // Note: links negotiate independently, so a tick may find only A connected; this test proves the
        // rotation is wired in end to end, and CatchUpPeerRotationTest pins the peer order deterministically.
        nodeC.start();
        nodeD.start();

        // Catch-up ticks every 5 s; 30 s is several ticks on both nodes.
        awaitTrue("lagging pair caught up to the certified tip", 30_000,
                () -> nodeC.tipHeight() >= certifiedTip && nodeD.tipHeight() >= certifiedTip);
        assertThat(nodeC.stateRoot()).isEqualTo(nodeA.stateRoot());
        assertThat(nodeD.stateRoot()).isEqualTo(nodeA.stateRoot());
        for (String id : ids) {
            assertThat(nodeC.messageHeight(HexUtil.decodeHexString(id))).isPresent();
            assertThat(nodeD.messageHeight(HexUtil.decodeHexString(id))).isPresent();
        }
        log.info("C status after catch-up: {}", nodeC.status());
    }

    private AppChainSubsystem create(String name, byte[] signingKey, Set<String> members,
                                     String proposerHex, int serverPort,
                                     List<AppChainConfig.AppPeer> peers) throws Exception {
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(signingKey))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(proposerHex)
                .threshold(3)
                .blockIntervalMs(500)
                .maxBlockMessages(100)
                .stateCommitmentIdentity(AppChainIntegrationFixtures.MPF)
                .build();
        AppChainSubsystem subsystem = new AppChainSubsystem(config, MAGIC, null, null,
                tempDir.resolve("ledger-" + name).toString(), log);
        subsystems.add(subsystem);
        NodeServer server = new NodeServer(serverPort,
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new MinimalChainState(), null, null, subsystem.serverAgentFactories());
        servers.add(server);
        Thread thread = new Thread(server::start);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(800);
        return subsystem;
    }

    private static void awaitTrue(String what, long timeoutMs, BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static AppChainConfig.AppPeer peer(int port) {
        return new AppChainConfig.AppPeer("localhost", port);
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String pubHex(byte[] privateKey) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(privateKey));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static class MinimalChainState implements ChainState {
        @Override public void storeBlock(byte[] blockHash, Long blockNumber, Long slot, byte[] block) {}
        @Override public byte[] getBlock(byte[] blockHash) { return null; }
        @Override public boolean hasBlock(byte[] blockHash) { return false; }
        @Override public void storeBlockHeader(byte[] blockHash, Long blockNumber, Long slot, byte[] blockHeader) {}
        @Override public byte[] getBlockHeader(byte[] blockHash) { return null; }
        @Override public byte[] getBlockByNumber(Long blockNumber) { return null; }
        @Override public byte[] getBlockHeaderByNumber(Long blockNumber) { return null; }
        @Override public Point findNextBlock(Point currentPoint) { return null; }
        @Override public Point findNextBlockHeader(Point currentPoint) { return null; }
        @Override public List<Point> findBlocksInRange(Point from, Point to) { return Collections.emptyList(); }
        @Override public Point findLastPointAfterNBlocks(Point from, long batchSize) { return null; }
        @Override public boolean hasPoint(Point point) { return false; }
        @Override public Point getFirstBlock() { return null; }
        @Override public Long getBlockNumberBySlot(Long slot) { return null; }
        @Override public Long getSlotByBlockNumber(Long slot) { return null; }
        @Override public void rollbackTo(Long slot) {}
        @Override public ChainTip getTip() { return null; }
        @Override public ChainTip getHeaderTip() { return null; }
    }
}
