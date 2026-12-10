package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionAgent;

import java.util.Set;

/**
 * Offers one message to a protocol-100 agent and tells a full queue, which the link retries in order before
 * anything newer (ADR 008.1.1), from a refusal the agent would repeat forever, which the link drops so it
 * cannot block the messages behind it.
 */
final class AgentOffer {
    /** The bound of {@code new AppMsgSubmissionAgent(config)}, which the L1 session's shared agent uses. */
    static final int DEFAULT_AGENT_QUEUE_LIMIT = 1000;

    enum Result {
        /** Queued on the agent. */
        ACCEPTED,
        /** Not queued now (full queue, or the session is down); offer it again before anything newer. */
        RETRY,
        /** Never accepted: expired, outside the negotiated chains or the size limit, or already queued. */
        REJECTED
    }

    private AgentOffer() {
    }

    static Result offer(AppMsgSubmissionAgent agent, AppMessage message, int queueLimit) {
        if (message.isExpired(System.currentTimeMillis() / 1000)) {
            return Result.REJECTED;
        }
        Set<String> negotiated = agent.getNegotiatedChainIds();
        if (negotiated != null && !negotiated.contains(message.getChainId())) {
            return Result.REJECTED;
        }
        if (agent.getQueueSize() >= queueLimit) {
            return Result.RETRY;
        }
        if (agent.enqueueMessage(message)) {
            return Result.ACCEPTED;
        }
        // Refused below the bound: a duplicate still queued, an oversized message or an unconfigured chain.
        // Only a queue another link filled meanwhile (the shared agent) is worth another offer.
        return agent.getQueueSize() >= queueLimit ? Result.RETRY : Result.REJECTED;
    }
}
