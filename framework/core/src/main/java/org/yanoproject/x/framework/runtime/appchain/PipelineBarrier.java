package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.topics.TopicCommandRules;

import java.util.Objects;
import java.util.Optional;

/**
 * ADR-069 D4: the pipeline barrier, a pure function of a block and of facts the caller samples. A block is plain only
 * if its commit changes nothing outside the MPF state that the next block's validation or execution reads; only then
 * may the next block be built on a candidate chained on it (D3) before it commits. A block that is not plain is not an
 * error: the next block is built after it commits, as without speculation, and the reason is counted (D11).
 */
final class PipelineBarrier {

    /** Topics of governed membership and of governed topic commands (ADR 008.3, ADR app-layer/039). */
    static final String GOVERNANCE_PREFIX = "~governance/";

    /** Why the next block is not built speculatively; {@link #label()} names the {@code speculation.barrier} reason. */
    enum Reason {
        /** D3: the backend cannot chain a candidate on a prepared parent (the classic JMT backend). */
        BACKEND("backend"),
        /** D9 and I3: the state machine has not declared that its execution may be speculated. */
        MACHINE("machine"),
        /** D4.5: a custom sequencer mode decides the proposer at view 0. */
        SEQUENCER_MODE("sequencer-mode"),
        /** D4.4: an authenticated snapshot session writes into the block batch, not the candidate. */
        SNAPSHOT_SESSION("snapshot-session"),
        /** D4.1: the block's system inputs staged effect records, read by the next block through {@code fxReader}. */
        EFFECTS("effects"),
        /** D4.1: the block's system inputs staged observation records, read through {@code observationReader}. */
        OBSERVATION_RECORDS("observation-records"),
        /** D4.2: the block carries an L1 observation, a mandatory input, an observation result or tick. */
        OBSERVATION_INPUTS("observation-inputs"),
        /** D4.2 (r4): the read-only system-work probe reports work ready for the next block. */
        SYSTEM_WORK("system-work"),
        /** D4.3: the block carries a governance message, which can change membership at the next height. */
        PARENT_GOVERNANCE("parent-governance"),
        /** D4.3: the block carries a topic-registry command. */
        TOPIC_REGISTRY("topic-registry"),
        /** D4.3 (r4): a membership handoff is pending, which the block's commit can activate (ADR-059 D8b). */
        HANDOFF("handoff"),
        /**
         * D2a: a sender's highest seq in the parent is below that sender's durable floor (possible with sender-seq
         * enforcement off). The commit's floor purge then removes more than the parent's own seqs show, so the
         * speculative window cannot reproduce the serial one.
         */
        SENDER_FLOOR("sender-floor"),
        /** D2a (r5): the serial selection would take a governance message, so the next block is built serially. */
        GOVERNANCE("governance"),
        /** D3a rule 1: the chained candidate could not take its read stamp without waiting, or a prune is pending. */
        LOCK("lock");

        private final String label;

        Reason(String label) {
            this.label = label;
        }

        /** The counter label, {@code speculation.barrier{<label>}} (D11). */
        String label() {
            return label;
        }
    }

    /**
     * What D4 reads about the parent block {@code block}. Every field is sampled by the caller before the speculative
     * build; this class reads nothing else.
     *
     * @param block            the parent block N, as executed
     * @param inputs           what N's system-input step produced (staged at N's commit), or null for nothing
     * @param chainableBackend the backend can chain a candidate on a prepared parent (D3)
     * @param machineOptedIn   the state machine declares {@code speculativeExecution()} (D9)
     * @param customSequencer  a custom sequencer mode decides the view-0 proposer (D4.5)
     * @param snapshotSession  an authenticated snapshot session is configured (D4.4)
     * @param systemWorkReady  the read-only system-work probe reports ready inputs (D4.2): it peeks, never drains
     * @param handoffPending   a governed membership handoff is pending on a handoff-gated chain (D4.3)
     */
    record Parent(AppBlock block,
                  SystemInputKernel.Result inputs,
                  boolean chainableBackend,
                  boolean machineOptedIn,
                  boolean customSequencer,
                  boolean snapshotSession,
                  boolean systemWorkReady,
                  boolean handoffPending) {
        Parent {
            Objects.requireNonNull(block, "block");
        }
    }

    private PipelineBarrier() {
    }

    /** The first reason {@code parent} is not plain, in the order of {@link Reason}; empty when it is plain. */
    static Optional<Reason> check(Parent parent) {
        if (!parent.chainableBackend()) {
            return Optional.of(Reason.BACKEND);
        }
        if (!parent.machineOptedIn()) {
            return Optional.of(Reason.MACHINE);
        }
        if (parent.customSequencer()) {
            return Optional.of(Reason.SEQUENCER_MODE);
        }
        if (parent.snapshotSession()) {
            return Optional.of(Reason.SNAPSHOT_SESSION);
        }
        SystemInputKernel.Result inputs = parent.inputs();
        if (inputs != null && inputs.effects() != null && !inputs.effects().isEmpty()) {
            return Optional.of(Reason.EFFECTS);
        }
        if (inputs != null && inputs.observations() != null && !inputs.observations().isEmpty()) {
            return Optional.of(Reason.OBSERVATION_RECORDS);
        }
        for (AppMessage message : parent.block().messages()) {
            Optional<Reason> carried = carried(message.getTopic());
            if (carried.isPresent()) {
                return carried;
            }
        }
        if (parent.systemWorkReady()) {
            return Optional.of(Reason.SYSTEM_WORK);
        }
        if (parent.handoffPending()) {
            return Optional.of(Reason.HANDOFF);
        }
        // D4.6 (r4): outcome records need no condition; the child reads no app_outcomes row before its own commit.
        return Optional.empty();
    }

    /** The barrier a message of {@code topic} in the parent block raises, if any. */
    static Optional<Reason> carried(String topic) {
        if (topic == null) {
            return Optional.empty();
        }
        if (topic.startsWith(L1Observation.TOPIC_PREFIX) || topic.startsWith(ObservationTopics.SEQUENCED_PREFIX)) {
            return Optional.of(Reason.OBSERVATION_INPUTS);
        }
        if (topic.startsWith(GOVERNANCE_PREFIX)) {
            return Optional.of(Reason.PARENT_GOVERNANCE);
        }
        if (TopicCommandRules.TOPIC.equals(topic)) {
            return Optional.of(Reason.TOPIC_REGISTRY);
        }
        return Optional.empty();
    }

    /** True for a message the speculative scan never selects (D2a, r5). */
    static boolean governance(AppMessage message) {
        return message.getTopic() != null && message.getTopic().startsWith(GOVERNANCE_PREFIX);
    }
}
