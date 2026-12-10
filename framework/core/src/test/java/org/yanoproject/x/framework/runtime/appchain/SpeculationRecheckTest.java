package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.A;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.B;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.C;
import static org.yanoproject.x.framework.runtime.appchain.SpeculationCluster.await;

/**
 * ADR-069 D6d: the publication rechecks the members will run, against the committed parent. A speculative child whose
 * messages expire while its parent is voted is not published (every member would reject it); the leader builds the
 * height serially from what is still valid, and no member rejects anything (no view change).
 */
@Timeout(60)
class SpeculationRecheckTest {

    @TempDir
    Path directory;

    private SpeculationCluster cluster;

    @AfterEach
    void tearDown() throws Exception {
        if (cluster != null) {
            cluster.close();
            cluster.assertEveryBatchClosed();
            cluster.assertVotesAttestCommittedParents();
        }
    }

    @Test
    void aChildWhoseMessagesExpiredIsNotPublished() throws Exception {
        cluster = new SpeculationCluster(directory);
        cluster.set(AppChainEngine.MIN_INTERVAL_SETTING, "0");
        cluster.set("block.speculation", "leader", A);
        cluster.start();
        cluster.holdRule = (from, to, envelope) -> to == A && cluster.heightOf(envelope) == 1
                && (ConsensusCodec.TOPIC_COMMIT.equals(envelope.getTopic())
                || ConsensusCodec.TOPIC_CERT.equals(envelope.getTopic()));
        cluster.fill(1, 10); // height 1
        long expiresAt = System.currentTimeMillis() / 1_000 + 2;
        for (int seq = 11; seq <= 15; seq++) {
            AppMessage shortLived = SpeculationCluster.signed(cluster.signers.get(A), "orders",
                    ("short-" + seq).getBytes(), seq, expiresAt);
            for (AppMsgPool pool : cluster.pools) {
                pool.add(shortLived);
            }
        }
        cluster.fill(16, 5); // still valid at publication
        cluster.engines[A].proposeTick();
        await("A builds the child of height 1", () -> cluster.metrics(A).builtCount() == 1);
        await("the short-lived messages expire", 10_000,
                () -> System.currentTimeMillis() / 1_000 > expiresAt + 1);
        cluster.holdRule = (from, to, envelope) -> false;
        cluster.releaseHeld();
        cluster.awaitAll("height 2 finalizes from a serial block", 2);

        assertThat(cluster.metrics(A).discardedCount("ttl")).isEqualTo(1);
        assertThat(cluster.metrics(A).publishedCount()).isZero();
        assertThat(cluster.ledgers.get(A).block(2).orElseThrow().messages())
                .noneMatch(message -> new String(message.getBody()).startsWith("short-"));
        for (int member : new int[]{A, B, C}) {
            assertThat(cluster.currentView(member)).as("no member rejected a block").isZero();
        }
        assertThat(cluster.engines[B].tipHeight()).isEqualTo(cluster.engines[A].tipHeight());
    }
}
