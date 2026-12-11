package org.yanoproject.x.framework.cardano;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.network.server.NodeServer;
import com.bloxbean.cardano.yaci.core.protocol.handshake.util.N2NVersionTableConstant;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.runtime.chain.InMemoryChainState;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.runtime.appchain.AppLedgerTestFixtures;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-069 T12 on a real three-node cluster (N2N transport, the ordered log, fixed proposer {@code a}, threshold 2),
 * once with {@code block.speculation=shadow} and once with {@code leader} on every node, and once with {@code full} on
 * {@code a} and {@code b} and {@code leader} on {@code c} (M3's first release keeps one serial member):
 *
 * <ul>
 *   <li>a backlog finalizes with blocks the leader built on its lane, and every node holds the same height, block
 *       hashes, state root, consensus profile, genesis and capability manifest;</li>
 *   <li>every block carries a finality certificate of at least the threshold, and a message finalized in a
 *       speculative block has an inclusion proof on every node;</li>
 *   <li>a forced view change mid-pipeline: the leader stops while its lane holds a child, the others change view
 *       and go on;</li>
 *   <li>catch-up after a restart: the leader comes back, catches up and speculates again;</li>
 *   <li>with {@code full}: the leader announces blocks early, {@code b} votes with pre-executed blocks, the serial
 *       member {@code c} raises no alert, and {@code b} is restarted while it holds a pre-executed block.</li>
 * </ul>
 *
 * <p>Each node's fast-commit start barrier (D2 r9) is held open, so the lane path runs whatever the loopback
 * timing.</p>
 *
 * <p>Anchoring needs an L1 and is not part of this harness; the release-QA cluster ids cover it (M4).</p>
 */
@Timeout(240)
class AppChainSpeculationClusterIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(AppChainSpeculationClusterIntegrationTest.class);
    private static final long MAGIC = 42;
    private static final String CHAIN_ID = "speculation-cluster";
    private static final long ROUND_TIMEOUT_MS = 1_500;
    private static final byte[] KEY_A = seed(91);
    private static final byte[] KEY_B = seed(92);
    private static final byte[] KEY_C = seed(93);

    @TempDir
    Path tempDir;

    private final Map<String, AppChainSubsystem> nodes = new LinkedHashMap<>();
    private final Map<String, NodeServer> servers = new LinkedHashMap<>();
    private final Map<String, Integer> ports = new LinkedHashMap<>();
    private Map<String, String> modes = Map.of();

    @AfterEach
    void tearDown() {
        nodes.values().forEach(node -> {
            try {
                node.close();
            } catch (Exception ignored) {
            }
        });
        servers.values().forEach(server -> {
            try {
                server.shutdown();
            } catch (Exception ignored) {
            }
        });
    }

    @Test
    void shadow() throws Exception {
        speculativeClusterAgreesSurvivesALeaderStopAndCatchesUp("shadow");
    }

    @Test
    void leader() throws Exception {
        speculativeClusterAgreesSurvivesALeaderStopAndCatchesUp("leader");
    }

    /** M3: a and b on full, c on leader, the serial verifier of the first release. */
    @Test
    void full() throws Exception {
        speculativeClusterAgreesSurvivesALeaderStopAndCatchesUp("full");
    }

    private void speculativeClusterAgreesSurvivesALeaderStopAndCatchesUp(String speculation) throws Exception {
        modes = "full".equals(speculation) ? Map.of("a", "full", "b", "full", "c", "leader")
                : Map.of("a", speculation, "b", speculation, "c", speculation);
        for (String name : List.of("a", "b", "c")) {
            ports.put(name, freePort());
        }
        for (String name : List.of("a", "b", "c")) {
            startNode(name);
        }
        awaitTrue("full mesh", () -> nodes.values().stream().allMatch(this::fullyConnected));

        List<String> ids = submitBacklog("first", 120);
        awaitTrue("the backlog finalizes everywhere", () -> allFinalized(ids));
        awaitTrue("tips agree", this::tipsAgree);
        Map<String, Object> speculationA = speculation(nodes.get("a"));
        log.info("{}: leader speculation after the backlog: {}", speculation, speculationA);
        assertThat((Long) speculationA.get("published")).as("blocks built on the lane were published")
                .isPositive();
        assertThat(speculationA.get("divergence")).isEqualTo(0L);
        assertThat(speculationA.get("tripped")).isEqualTo("");
        assertThat(speculation(nodes.get("b")).get("published")).as("members never speculate").isEqualTo(0L);
        assertSameChainAndIdentity();
        for (String id : ids.subList(ids.size() - 5, ids.size())) {
            for (AppChainSubsystem node : nodes.values()) {
                assertThat(node.stateProof(HexUtil.decodeHexString(id))).as("inclusion proof of %s", id)
                        .isPresent();
            }
        }
        if ("full".equals(speculation)) {
            fullModeAndAMemberRestartWithAPreExecutedBlock();
        }

        // A forced view change mid-pipeline: the leader stops while it builds the next block on its lane.
        List<String> second = submitBacklog("second", 80);
        awaitTrue("the leader builds on its lane", () -> (Long) speculation(nodes.get("a")).get("built")
                > (Long) speculationA.get("built"));
        long tipAtStop = nodes.get("b").tipHeight();
        nodes.remove("a").close();
        servers.remove("a").shutdown();
        AppChainSubsystem b = nodes.get("b");
        AppChainSubsystem c = nodes.get("c");
        awaitTrue("b and c finalize the second backlog without a", () -> second.stream().allMatch(id ->
                b.messageHeight(HexUtil.decodeHexString(id)).isPresent()
                        && c.messageHeight(HexUtil.decodeHexString(id)).isPresent()));
        boolean viewChanged = false;
        for (long height = tipAtStop + 1; height <= b.tipHeight(); height++) {
            AppBlock block = b.block(height).orElseThrow();
            viewChanged |= block.view() > 0 || block.cert().certifyingView(block.view()) > 0;
        }
        assertThat(viewChanged).as("a block after the stop finalized in a later view").isTrue();

        // Catch-up after a restart: a comes back on its own ledger, catches up and leads again.
        long tipWithoutA = b.tipHeight();
        startNode("a");
        AppChainSubsystem a = nodes.get("a");
        awaitTrue("a catches up", () -> a.tipHeight() >= tipWithoutA);
        awaitTrue("full mesh again", () -> nodes.values().stream().allMatch(this::fullyConnected));
        awaitTrue("the cluster is idle and agrees before the next backlog", () -> tipsAgree()
                && nodes.values().stream().allMatch(node -> node.status().get("poolSize") instanceof Number size
                && size.intValue() == 0));
        List<String> third = submitBacklog("third", 160);
        awaitTrue("the third backlog finalizes everywhere", () -> allFinalized(third));
        awaitTrue("tips agree after the restart", this::tipsAgree);
        log.info("{}: restarted leader speculation: {}; blocks after the restart: {}", speculation, speculation(a),
                blocksAfter(a, tipWithoutA));
        assertThat((Long) speculation(a).get("published")).as("the restarted leader speculates again: %s",
                speculation(a)).isPositive();
        assertThat(speculation(a).get("tripped")).isEqualTo("");
        assertThat(speculation(a).get("publicationRecords")).isEqualTo(List.of());
        assertSameChainAndIdentity();
    }

    /**
     * M3: early announcements happened, b voted with pre-executed blocks, c (leader) raised no alert. Then b is
     * restarted while it holds a pre-executed block: its cache and prepare buffer are in memory only, so it comes
     * back empty, catches up, and the next backlog finalizes everywhere with the same chain.
     */
    private void fullModeAndAMemberRestartWithAPreExecutedBlock() throws Exception {
        Map<String, Object> leaderStatus = speculation(nodes.get("a"));
        Map<String, Object> memberStatus = speculation(nodes.get("b"));
        log.info("full: leader {}; member {}; serial member {}", leaderStatus, memberStatus,
                speculation(nodes.get("c")));
        assertThat((Long) leaderStatus.get("announced")).as("a announced blocks early").isPositive();
        assertThat(nested(memberStatus, "preExecution", "built")).as("b pre-executed early blocks").isPositive();
        assertThat(nested(memberStatus, "preExecution", "hit")).as("b voted with them").isPositive();
        assertThat(nested(memberStatus, "preExecution", "mismatch")).isZero();
        assertThat(memberStatus.get("divergence")).isEqualTo(0L);
        assertThat(speculation(nodes.get("c")).get("serialVerifierAlerts")).isEqualTo(0L);
        assertThat(nested(speculation(nodes.get("c")), "preExecution", "built")).as("c executes serially")
                .isZero();

        // b gets no more commit votes or certificates, so the round it holds stays open: the next early block it
        // pre-executes is a child of that open round, still held when b is closed (finality is never released).
        long builtBefore = nested(memberStatus, "preExecution", "built");
        long tipBefore = nodes.get("b").tipHeight();
        nodes.get("b").withholdInboundConsensusForTesting(Set.of("~consensus/commit", "~consensus/cert"));
        List<String> during = submitBacklog("member-restart", 120);
        awaitTrue("b pre-executes the child of a round it cannot finalize", () ->
                nested(speculation(nodes.get("b")), "preExecution", "built") > builtBefore);
        long tipAtClose = nodes.get("b").tipHeight();
        awaitTrue("a finalizes b's open round while b cannot", () -> nodes.get("a").tipHeight() > tipAtClose);
        assertThat(nodes.get("b").tipHeight()).as("b's parent round is still open").isEqualTo(tipAtClose);
        log.info("full: b closed at tip {} (before the backlog {}) holding a pre-executed block; a at {}", tipAtClose,
                tipBefore, nodes.get("a").tipHeight());
        nodes.remove("b").close();
        servers.remove("b").shutdown();
        startNode("b");
        AppChainSubsystem b = nodes.get("b");
        awaitTrue("full mesh after b's restart", () -> nodes.values().stream().allMatch(this::fullyConnected));
        awaitTrue("the backlog finalizes everywhere after b's restart", () -> allFinalized(during));
        awaitTrue("tips agree after b's restart", this::tipsAgree);
        assertThat(speculation(b).get("tripped")).isEqualTo("");
        assertSameChainAndIdentity();
    }

    private static long nested(Map<String, Object> status, String group, String key) {
        return status.get(group) instanceof Map<?, ?> values && values.get(key) instanceof Number number
                ? number.longValue() : 0L;
    }

    private static List<String> blocksAfter(AppChainSubsystem node, long height) {
        List<String> blocks = new ArrayList<>();
        for (long at = height + 1; at <= node.tipHeight(); at++) {
            AppBlock block = node.block(at).orElseThrow();
            blocks.add(at + ":v" + block.view() + ":" + block.messages().size() + ":"
                    + HexUtil.encodeHexString(block.proposer()).substring(0, 8));
        }
        return blocks;
    }

    private List<String> submitBacklog(String prefix, int count) {
        List<String> ids = new ArrayList<>();
        List<AppChainSubsystem> submitters = List.of(nodes.get("b"), nodes.get("c"));
        for (int index = 0; index < count; index++) {
            AppChainSubsystem node = submitters.get(index % submitters.size());
            ids.add(node.submit("orders", (prefix + "-" + index).getBytes(StandardCharsets.UTF_8)));
        }
        return ids;
    }

    private boolean allFinalized(List<String> ids) {
        return ids.stream().allMatch(id -> nodes.values().stream()
                .allMatch(node -> node.messageHeight(HexUtil.decodeHexString(id)).isPresent()));
    }

    private boolean tipsAgree() {
        long tip = nodes.get("b").tipHeight();
        return nodes.values().stream().allMatch(node -> node.tipHeight() == tip);
    }

    /** Height, block hashes, certificates, state root, consensus profile, genesis and capability manifest. */
    private void assertSameChainAndIdentity() {
        AppChainSubsystem reference = nodes.get("b");
        long tip = reference.tipHeight();
        Map<String, Object> referenceStatus = reference.status();
        for (AppChainSubsystem node : nodes.values()) {
            assertThat(node.tipHeight()).isEqualTo(tip);
            assertThat(node.stateRoot()).isEqualTo(reference.stateRoot());
            Map<String, Object> status = node.status();
            for (String key : List.of("consensusProfile", "stateCommitment", "capabilityManifest")) {
                assertThat(String.valueOf(status.get(key))).as("%s on every node", key)
                        .isEqualTo(String.valueOf(referenceStatus.get(key)));
            }
            for (long height = 1; height <= tip; height++) {
                AppBlock block = node.block(height).orElseThrow();
                assertThat(AppBlockCodec.blockHash(block))
                        .isEqualTo(AppBlockCodec.blockHash(reference.block(height).orElseThrow()));
                assertThat(block.cert().signatures().size()).as("certificate at %d", height)
                        .isGreaterThanOrEqualTo(2);
            }
        }
    }

    private void startNode(String name) throws Exception {
        byte[] key = switch (name) {
            case "a" -> KEY_A;
            case "b" -> KEY_B;
            default -> KEY_C;
        };
        Set<String> members = Set.of(pubHex(KEY_A), pubHex(KEY_B), pubHex(KEY_C));
        List<AppChainConfig.AppPeer> peers = new ArrayList<>();
        ports.forEach((other, port) -> {
            if (!other.equals(name)) {
                peers.add(new AppChainConfig.AppPeer("localhost", port));
            }
        });
        AppChainConfig config = AppChainConfig.builder(CHAIN_ID)
                .signingKeyHex(HexUtil.encodeHexString(key))
                .memberKeysHex(members)
                .peers(peers)
                .proposerKeyHex(pubHex(KEY_A))
                .threshold(2)
                .blockIntervalMs(300)
                .maxBlockMessages(20)
                .pluginSettings(Map.of(
                        "consensus.round-timeout-ms", Long.toString(ROUND_TIMEOUT_MS),
                        "block.speculation", modes.get(name),
                        "block.min-interval-ms", "0"))
                .stateCommitmentIdentity(AppChainIntegrationFixtures.MPF)
                .build();
        AppChainSubsystem node = new AppChainSubsystem(config, MAGIC, null, null,
                tempDir.resolve("ledger-" + name).toString(), log);
        nodes.put(name, node);
        NodeServer server = new NodeServer(ports.get(name),
                N2NVersionTableConstant.v11AndAboveWithAppLayer(MAGIC, false, 0, false),
                new InMemoryChainState(), null, null, node.serverAgentFactories());
        servers.put(name, server);
        Thread thread = new Thread(server::start, "speculation-cluster-" + name);
        thread.setDaemon(true);
        thread.start();
        Thread.sleep(800);
        node.start();
        // T12 exercises speculation itself, not the node-local fast-commit timing (D2 r9), which on loopback rounds
        // would mostly build serially.
        AppLedgerTestFixtures.openFastCommitGate(node);
    }

    private boolean fullyConnected(AppChainSubsystem node) {
        return node.status().get("peers") instanceof Map<?, ?> peers && peers.size() == 2
                && peers.values().stream().allMatch(Boolean.TRUE::equals);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> speculation(AppChainSubsystem node) {
        Object sequencer = node.status().get("sequencer");
        return sequencer instanceof Map<?, ?> status && status.get("speculation") instanceof Map<?, ?> speculation
                ? (Map<String, Object>) speculation : Map.of();
    }

    private static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for: " + what);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static byte[] seed(int fill) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) fill);
        return seed;
    }

    private static String pubHex(byte[] privateKey) {
        return HexUtil.encodeHexString(KeyGenUtil.getPublicKeyFromPrivateKey(privateKey));
    }
}
