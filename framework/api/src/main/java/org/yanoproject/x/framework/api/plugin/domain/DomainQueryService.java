package org.yanoproject.x.framework.api.plugin.domain;

import org.yanoproject.x.framework.api.appchain.AppQueryPath;
import org.yanoproject.x.framework.api.appchain.AppQueryResult;
import org.yanoproject.x.framework.api.appchain.outcomes.OutcomeProofLookup;

import java.util.List;
import java.util.OptionalInt;
import java.util.OptionalLong;

/** Query-only view of the app chains hosted by this node. */
public interface DomainQueryService {
    int MAX_CHAIN_IDS = 256;
    int MAX_CHAIN_ID_LENGTH = 160;
    int MAX_PATH_LENGTH = AppQueryPath.MAX_LENGTH;
    int MAX_PATH_SEGMENTS = AppQueryPath.MAX_SEGMENTS;
    int MAX_REQUEST_BYTES = 64 * 1024;

    /** Returns a stable snapshot of hosted chain ids in deterministic order. */
    List<String> chainIds();

    /**
     * Queries the host-selected state machine for {@code chainId} against one
     * root-fixed committed view. The returned result names the machine and
     * committed root selected by the host.
     */
    AppQueryResult query(String chainId, String path, byte[] params);

    /**
     * ADR-059 §7 framework addition 15: the composed proof of the outcome record of {@code source} (a machine or
     * component id) with {@code lookupKey}, against the chain's latest committed root, as
     * {@code GET .../outcomes/{source}/{lookupKeyHex}/proof} serves it. Without {@code recordHeight} and
     * {@code ordinal} the record is found through the node's lookup index, and a miss is
     * {@link OutcomeProofLookup.Status#NOT_INDEXED} (never an authenticated absence); with them (a saved record), the
     * node can tell rows retention removed ({@link OutcomeProofLookup.Status#PRUNED}). An integrity failure is raised
     * as an {@link IllegalStateException}. The default knows no outcomes.
     */
    default OutcomeProofLookup outcomeProof(String chainId, String source, byte[] lookupKey,
                                            OptionalLong recordHeight, OptionalInt ordinal) {
        return OutcomeProofLookup.of(OutcomeProofLookup.Status.NOT_INDEXED);
    }
}
