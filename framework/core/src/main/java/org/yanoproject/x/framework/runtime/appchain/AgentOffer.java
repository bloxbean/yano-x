package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionAgent;

import java.util.Set;

/**
 * Offers one message to a protocol-100 agent and tells a full ordinary lane, which the link retries in order
 * before anything newer (ADR 008.1.1), from a refusal the agent would repeat forever, which the link drops so it
 * cannot block the messages behind it. Priority topics (ADR-060 D1) are never held back, so they never get
 * {@link Result#RETRY}.
 */
final class AgentOffer {

    enum Result {
        /** Queued on the agent. */
        ACCEPTED,
        /** Not queued now (full ordinary lane, or the session is down); offer it again before anything newer. */
        RETRY,
        /** Never accepted: expired, outside the negotiated chains or the size limit, already queued, or a priority
         *  message refused by a full priority lane. */
        REJECTED
    }

    private AgentOffer() {
    }

    /**
     * @param ordinaryLimit the agent's ordinary-lane capacity: the {@code maxQueueSize} it was built with, which
     *                      is its config's {@code maxPendingMessages} unless overridden
     */
    static Result offer(AppMsgSubmissionAgent agent, AppMessage message, int ordinaryLimit) {
        if (message.isExpired(System.currentTimeMillis() / 1000)) {
            return Result.REJECTED;
        }
        Set<String> negotiated = agent.getNegotiatedChainIds();
        if (negotiated != null && !negotiated.contains(message.getChainId())) {
            return Result.REJECTED;
        }
        if (AppChainSystemTopics.isPriorityDiffusion(message.getTopic())) {
            return agent.enqueueMessage(message) ? Result.ACCEPTED : Result.REJECTED;
        }
        if (ordinaryLaneSize(agent) >= ordinaryLimit) {
            return Result.RETRY;
        }
        if (agent.enqueueMessage(message)) {
            return Result.ACCEPTED;
        }
        // Refused below the bound: a duplicate still queued, an oversized message or an unconfigured chain.
        // Only a lane another link filled meanwhile (the shared agent) is worth another offer.
        return ordinaryLaneSize(agent) >= ordinaryLimit ? Result.RETRY : Result.REJECTED;
    }

    /**
     * The agent's queue size counts both lanes. The two reads are not atomic: a misread costs only an extra
     * enqueue attempt, whose result decides, or a retry on the next acknowledgement or tick.
     */
    private static int ordinaryLaneSize(AppMsgSubmissionAgent agent) {
        int total = agent.getQueueSize();
        return total - agent.getPriorityQueueSize();
    }
}
