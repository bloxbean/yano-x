package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ADR-068 §8 on real engines: what a member's own consensus records mean after its view install is gone (a resync
 * deletes the donor's {@code consensus_current_*}, so the member starts in view 0 at its open height).
 */
@Timeout(120)
class ResyncConsensusRecordsTest extends ThreeMemberEngineHarness {

    /**
     * B and C install view 1 and B proposes; its justification moves A to view 1, where A votes for B's value. A
     * then loses its view install and restarts in view 0, where it leads. Its lock is in a later view: it proposes no fresh value and times out like a follower.
     */
    @Test
    void lockInALaterViewKeepsTheRestartedViewZeroLeaderFromProposing() throws Exception {
        startGroup();
        installTogether(B, C, 1);
        pools[B].add(message(signers.get(B), "y", 1));
        awaitProposal(B);
        int fromA = outbox.get(A).size();
        deliverLast(B, A, ConsensusCodec.TOPIC_PROPOSE);
        await("A prepares B's value in view 1", () -> topicsSince(A, fromA).contains(ConsensusCodec.TOPIC_PREPARE));
        assertThat(ByteBuffer.wrap(ledgers.get(A).metaBytes("vote_lock_view_1")).getLong()).isEqualTo(1L);

        crashLosingTheViewInstall(A);
        assertThat(currentView(A)).isZero();
        pools[A].add(message(signers.get(A), "a fresh value", 2));
        int sinceRestart = outbox.get(A).size();
        long until = System.currentTimeMillis() + 3 * ROUND_TIMEOUT_MS;
        while (System.currentTimeMillis() < until) {
            engines[A].proposeTick();
            Thread.sleep(25);
        }

        assertThat(topicsSince(A, sinceRestart)).as("no second value at height 1 below its lock's view")
                .doesNotContain(ConsensusCodec.TOPIC_PROPOSE)
                .contains(ConsensusCodec.TOPIC_TIMEOUT);
        assertThat(ByteBuffer.wrap(ledgers.get(A).metaBytes("vote_lock_view_1")).getLong()).isEqualTo(1L);
    }

    /**
     * A restarted member whose durable timeout survived resends that timeout's exact signed bytes, even when the
     * prepared records it was built from are gone; it never signs a second timeout for the same view.
     */
    @Test
    void restartedMemberResendsItsDurableTimeoutBytes() throws Exception {
        startGroup();
        proposeAndPrepareWith(B);
        timeOutToward(A, 1);
        byte[] original = lastTimeoutBytes(A);
        assertThat(CertifiedConsensusCodec.decodeTimeout(original).preparedQc()).isNotEmpty();

        stop(A);
        AppLedgerStore ledger = ledgers.get(A);
        for (String key : List.of("consensus_highest_prepared_1", "consensus_prepared_value_1",
                "consensus_current_height", "consensus_current_view", "consensus_current_justification")) {
            ledger.metaDeleteSync(key);
        }
        createEngine(A);
        int sinceRestart = outbox.get(A).size();
        awaitNewTimeout(A, sinceRestart);

        assertThat(lastTimeoutBytes(A)).as("the durable timeout's exact bytes").isEqualTo(original);
        assertThat(ledger.metaBytes(ownTimeoutKey(A, 1))).isEqualTo(original);
    }

    /**
     * A prepared X at height 2 and timed out with that certificate; then its store is replaced by C's snapshot (tip
     * 1) with A's sidecar. A sends the same timeout bytes again, and once view 1 installs, its next timeout still
     * reports the prepared certificate.
     */
    @Test
    void timeoutAndPreparedCertificateSurviveAResync() throws Exception {
        startGroup();
        finalizeNextHeightFromAWithC(1);
        pools[A].add(message(signers.get(A), "x2", 2));
        awaitProposal(A);
        int fromC = outbox.get(C).size();
        deliverLast(A, C, ConsensusCodec.TOPIC_PROPOSE);
        await("C prepares", () -> topicsSince(C, fromC).contains(ConsensusCodec.TOPIC_PREPARE));
        deliverLast(C, A, ConsensusCodec.TOPIC_PREPARE);
        await("A records the prepared certificate",
                () -> ledgers.get(A).metaBytes("consensus_highest_prepared_2") != null);
        timeOutToward(A, 1);
        byte[] original = lastTimeoutBytes(A);
        assertThat(CertifiedConsensusCodec.decodeTimeout(original).preparedQc()).isNotEmpty();

        // Offline: C's stopped store is the snapshot; A exports its own records against it and is replaced.
        stopAndClose(A);
        stopAndClose(C);
        Path snapshot = directory.resolve("snapshot");
        AppChainCutover.snapshot(storeDir(C), snapshot, CHAIN, signers.get(C));
        ResyncSidecar sidecar = AppChainCutover.exportSidecar(storeDir(A), CHAIN, signers.get(A).publicKeyHex(),
                snapshot);
        assertThat(sidecar.meta).containsKeys("consensus_highest_prepared_2", "consensus_prepared_value_2",
                "consensus_timeout_2_1_" + signers.get(A).publicKeyHex(), "vote_lock_2");
        Path archived = directory.resolve("ledger-a-archived");
        Files.move(storeDir(A), archived);
        copyTree(snapshot, storeDir(A));
        AppLedgerStore restored = new AppLedgerStore(storeDir(A).toString(), mock(Logger.class),
                TestStateCommitments.MPF);
        ResyncSidecar.apply(restored, restored.tipHeight(), ResyncSidecar.read(storeDir(A)));
        ledgers.set(A, restored);
        createEngine(A);
        reopen(C);

        int sinceRestart = outbox.get(A).size();
        awaitNewTimeout(A, sinceRestart);
        assertThat(lastTimeoutBytes(A)).as("the same signed timeout").isEqualTo(original);

        timeOutToward(C, 1);
        deliverLast(C, A, ConsensusCodec.TOPIC_TIMEOUT);
        await("A installs view 1", () -> currentView(A) == 1);
        timeOutToward(A, 2);
        CertifiedConsensusCodec.Timeout next = lastTimeout(A);
        assertThat(next.targetView()).isEqualTo(2L);
        assertThat(next.preparedQc()).as("A still reports its prepared certificate").isNotEmpty();
        assertThat(CertifiedConsensusCodec.decodeQc(next.preparedQc()).view()).isZero();
    }

    private void awaitNewTimeout(int member, int since) throws InterruptedException {
        await("a timeout from " + member + " after its restart", () -> {
            if (topicsSince(member, since).contains(ConsensusCodec.TOPIC_TIMEOUT)) {
                return true;
            }
            engines[member].proposeTick();
            return false;
        });
    }

    private byte[] lastTimeoutBytes(int member) {
        List<AppMessage> sent = outbox.get(member);
        for (int index = sent.size() - 1; index >= 0; index--) {
            if (ConsensusCodec.TOPIC_TIMEOUT.equals(sent.get(index).getTopic())) {
                return sent.get(index).getBody();
            }
        }
        throw new AssertionError("no timeout from " + member);
    }

    private static void copyTree(Path source, Path target) throws Exception {
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination);
                }
            }
        }
    }
}
