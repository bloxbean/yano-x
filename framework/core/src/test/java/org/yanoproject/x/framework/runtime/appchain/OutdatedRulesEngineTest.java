package org.yanoproject.x.framework.runtime.appchain;

import org.junit.jupiter.api.Test;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.effects.AppEffectEmitter;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-078 D7: a member whose state machine refuses to execute a block, because its build lacks a rule that is active
 * at that height, neither votes for the block nor commits it, alone or from a certificate. The others go on, and the
 * member catches up to their state once its build is replaced.
 */
class OutdatedRulesEngineTest extends ThreeMemberEngineHarness {
    private static final long ACTIVE_FROM = 3;

    /** The members whose build lacks the rule active from {@link #ACTIVE_FROM}. */
    private final Set<Integer> outdated = new HashSet<>(Set.of(C));

    @Test
    void anOutdatedMemberNeitherVotesNorCommitsAndCatchesUpOnceUpgraded() throws Exception {
        stateMachineFactory = member -> new Rules(!outdated.contains(member));
        engineSetup = (member, engine) -> {
            Set<String> grown = new HashSet<>(members);
            grown.add("ee".repeat(32));
            groups[member].appendEpoch(2, grown, 2); // a membership change before the rule's height
        };
        startGroup();
        for (long height = 1; height < ACTIVE_FROM; height++) {
            finalizeNextHeightFromAWithC(height); // the outdated member still votes
            certified(B, height);
            assertThat(ledgers.get(B).block(height).orElseThrow().stateRoot())
                    .isEqualTo(ledgers.get(C).block(height).orElseThrow().stateRoot());
        }

        pools[A].add(message(signers.get(A), "v3", ACTIVE_FROM));
        AppBlock block = awaitProposal(A);
        assertThat(block.height()).isEqualTo(ACTIVE_FROM);
        int sent = outbox.get(C).size();
        deliverLast(A, C, ConsensusCodec.TOPIC_PROPOSE);
        finalizeLeaderProposalWith(A, B);
        deliverLast(A, C, ConsensusCodec.TOPIC_PREPARED);
        engines[C].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(A).block(ACTIVE_FROM)
                .orElseThrow())));
        engines[C].heldNextHeightProposalIds(); // read on the engine thread, so after all of these
        assertThat(topicsSince(C, sent)).doesNotContain(ConsensusCodec.TOPIC_PREPARE, ConsensusCodec.TOPIC_COMMIT,
                ConsensusCodec.TOPIC_PROPOSE);
        assertThat(engines[C].tipHeight()).isEqualTo(ACTIVE_FROM - 1);

        stopAndClose(C);
        outdated.clear();
        reopen(C);
        certified(C, ACTIVE_FROM);
        assertThat(ledgers.get(C).tipHash()).isEqualTo(ledgers.get(A).tipHash());
        assertThat(ledgers.get(C).block(ACTIVE_FROM).orElseThrow().stateRoot())
                .isEqualTo(ledgers.get(B).block(ACTIVE_FROM).orElseThrow().stateRoot());
    }

    /** {@code member} commits A's block at {@code height} from its certificate. */
    private void certified(int member, long height) throws Exception {
        engines[member].onCertifiedBlocks(List.of(AppBlockCodec.serialize(ledgers.get(A).block(height)
                .orElseThrow())));
        await("member " + member + " commits height " + height, () -> engines[member].tipHeight() == height);
    }

    /** Writes each height; one that is not {@code current} stops at the rule's height. */
    private record Rules(boolean current) implements AppStateMachine {
        @Override
        public String id() {
            return "consensus-hardening";
        }

        @Override
        public void apply(AppBlockExecutionContext context, AppStateWriter writer, AppEffectEmitter effects) {
            long height = context.block().height();
            if (height >= ACTIVE_FROM && !current) throw new IllegalStateException("a rule this build lacks");
            writer.put("height".getBytes(StandardCharsets.UTF_8),
                    Long.toString(height).getBytes(StandardCharsets.UTF_8));
        }
    }
}
