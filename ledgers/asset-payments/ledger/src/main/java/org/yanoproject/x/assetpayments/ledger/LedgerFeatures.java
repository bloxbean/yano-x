package org.yanoproject.x.assetpayments.ledger;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.DataItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1;
import org.yanoproject.x.assetpayments.contracts.PaymentsGovernanceV1.Feature;
import org.yanoproject.x.assets.contracts.AssetAccounts;
import org.yanoproject.x.assets.contracts.internal.AssetCbor;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * ADR-078 D7: ledger rules added after a chain started are turned on at a height its members agreed on. The members'
 * {@code FEATURE_ACTIVATE} commands keep the list {@code ap/features}; this class reads it at the start of every block
 * and at startup, and stops a build that does not know a feature the block needs, so an old build never executes new
 * rules differently.
 *
 * <p>A later rule adds its id to {@link #KNOWN} and applies in the blocks where it is recorded at or below their
 * height. Ids are never reused.
 */
final class LedgerFeatures {
    private static final Logger LOG = LoggerFactory.getLogger(LedgerFeatures.class);

    /** The features this build implements. None yet: every rule of this release is a base rule. */
    static final Set<Long> KNOWN = Set.of();

    private final Set<Long> known;
    private volatile String lastWarning = "";

    LedgerFeatures(Set<Long> known) {
        this.known = Set.copyOf(known);
    }

    static List<Feature> recorded(AssetAccounts.Store state) {
        return state.get(AssetPaymentsContract.featuresKey()).map(PaymentsGovernanceV1::decodeFeatures)
                .orElse(List.of());
    }

    /**
     * Called before anything of block {@code height} executes, and at startup for the next block.
     *
     * @throws IllegalStateException when a feature active at {@code height} is unknown to this build. The host logs a
     *                               failed block or startup by error type only, so the reason is logged here.
     */
    void requireKnown(AssetAccounts.Store state, long height) {
        List<Feature> unknown = recorded(state).stream().filter(feature -> !known.contains(feature.id())).toList();
        List<Feature> needed = unknown.stream().filter(feature -> feature.height() <= height).toList();
        if (!needed.isEmpty()) {
            String reason = "asset-payments: this build does not know " + describe(needed) + ", which block " + height
                    + " needs. This node stops executing blocks; install a build that knows it and restart (ADR-078 D7)";
            warnOnce(reason, true);
            throw new IllegalStateException(reason);
        }
        warnOnce(unknown.isEmpty() ? "" : "asset-payments: the members recorded " + describe(unknown) + ", which this"
                + " build does not know. Upgrade this node before that height, or it stops executing blocks"
                + " (ADR-078 D7)", false);
    }

    /** Logs a changed message only: a stopped node retries its block, and a pending feature waits for many. */
    private void warnOnce(String message, boolean error) {
        if (message.equals(lastWarning)) return;
        lastWarning = message;
        if (message.isEmpty()) return;
        if (error) LOG.error("{}", message);
        else LOG.warn("{}", message);
    }

    private static String describe(List<Feature> features) {
        return features.stream().map(feature -> "feature " + feature.id() + " (active from height " + feature.height()
                + ")").collect(Collectors.joining(", "));
    }

    // ------------------------------------------------------------------ the node's view

    /** The query of {@link View}: no parameters. Node-local: it names what this node's build knows. */
    static final String QUERY = "asset-payments/features";

    /** {@code [min_activation_lag, [* known_id], recorded]}, {@code recorded} as {@code ap/features} or empty. */
    record View(long minActivationLag, List<Long> known, List<Feature> recorded) {
        boolean knows(long featureId) {
            return known.contains(featureId);
        }

        static View decode(byte[] bytes) {
            List<DataItem> items = AssetCbor.decodeArray(bytes, 3).getDataItems();
            List<Long> known = new ArrayList<>();
            for (DataItem item : AssetCbor.array(items.get(1), 0, Integer.MAX_VALUE).getDataItems()) {
                known.add(AssetCbor.uintLong(item));
            }
            byte[] recorded = AssetCbor.bytes(items.get(2), 0, Integer.MAX_VALUE);
            return new View(AssetCbor.uintLong(items.get(0)), List.copyOf(known),
                    recorded.length == 0 ? List.of() : PaymentsGovernanceV1.decodeFeatures(recorded));
        }
    }

    byte[] view(AssetAccounts.Store state, long minActivationLag) {
        Array array = new Array();
        array.add(AssetCbor.uint(minActivationLag));
        Array ids = new Array();
        known.stream().sorted().forEach(id -> ids.add(AssetCbor.uint(id)));
        array.add(ids);
        array.add(AssetCbor.bstr(state.get(AssetPaymentsContract.featuresKey()).orElse(new byte[0])));
        return AssetCbor.encode(array);
    }
}
