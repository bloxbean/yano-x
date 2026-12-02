package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yanoproject.x.assetpayments.contracts.AssetPaymentsContract;
import org.yanoproject.x.assetpayments.contracts.PaymentsRecords;
import org.yanoproject.x.assets.cardano.support.settlement.ResolvedOutput;
import org.yanoproject.x.assets.cardano.support.settlement.UserExits;
import org.yanoproject.x.assets.contracts.Hash32;
import org.yanoproject.x.assets.contracts.PayoutConfirmation;
import org.yanoproject.x.assets.contracts.ProofKeyLayout;
import org.yanoproject.x.assets.contracts.SettlementQueries;
import org.yanoproject.x.framework.publication.DisclosedValues;
import org.yanoproject.x.framework.publication.PrehashedTrie;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.RebuildClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * The state at the root in use, rebuilt from L1 and published data alone (ADR-059 D8g §7, {@code published} mode):
 * served as a {@link Nodes} source, so discovery and every exit builder read it exactly as they read a node. The root
 * in use is the live anchor's, or in exit mode the frozen root; the anchor thread is walked back from the live anchor
 * output on L1 ({@link AnchorThreadWalk}), the attested checkpoint and change sets are fetched from the stores
 * ({@link PublishedStores}), every object's bytes are checked against L1, and the rebuilt root must equal the root
 * in use. The rebuild runs lazily, once per root.
 *
 * <ul>
 *   <li>{@code proof}: a node-shaped envelope at the rebuilt height only: {@code PRESENT} with the disclosed value
 *       and the trie's inclusion wire, or {@code ABSENT} with its absence wire. A redacted key is not served (its
 *       value is not public); no exit path reads one.</li>
 *   <li>{@code query}: the four settlement views discovery reads, computed as the ledger computes them
 *       ({@code AssetPaymentsStateMachine.query}) over the disclosed state: {@code claim}, {@code claim-count},
 *       {@code claim-by-sequence} and {@code registry}.</li>
 *   <li>{@code plugin}: nothing; published data has no domain API, so discovery pages the disclosed claim index.</li>
 * </ul>
 * Nothing here is trusted for value: like a node's, each proof is checked again against the root taken from L1.
 */
public final class PublishedState implements Nodes {
    private static final Logger LOG = LoggerFactory.getLogger(PublishedState.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** How long one read of the root in use from L1 serves. */
    static final long TARGET_TTL_MS = 10_000;
    /** How long a failed rebuild of one root is reported before it is tried again. */
    static final long FAILURE_TTL_MS = 30_000;

    /** One rebuilt state. */
    record Rebuilt(long height, byte[] root, PrehashedTrie trie, Index disclosed, Optional<byte[]> checkpointRoot,
                   int changeSetsApplied) {
    }

    private record Target(long height, byte[] root, ResolvedOutput newest) {
    }

    private final ExitPlanner planner;
    private final PublishedStores stores;
    private final Path scratch;
    private final int maxSteps;
    private Rebuilt state;
    private Target target;
    private long targetAtMs;
    private String failure;
    private Target failed;
    private long failedAtMs;

    PublishedState(ExitPlanner planner, PublishedStores stores, Path scratch, int maxSteps) {
        this.planner = planner;
        this.stores = stores;
        this.scratch = scratch;
        this.maxSteps = maxSteps;
    }

    public PublishedStores stores() {
        return stores;
    }

    @Override
    public boolean configured() {
        return true;
    }

    @Override
    public synchronized Optional<JsonNode> proof(long height, byte[] key) {
        Rebuilt rebuilt = current();
        if (rebuilt.height() != height) return Optional.empty();
        byte[] path = Blake2bUtil.blake2bHash256(key);
        ObjectNode node = JSON.createObjectNode();
        node.put("key", Codec.hex(key));
        node.put("chainId", planner.deployment().manifest().chainId());
        node.put("stateRoot", Codec.hex(rebuilt.root()));
        node.put("committedHeight", height);
        node.put("source", "published");
        Optional<byte[]> wire = rebuilt.trie().proofWire(path);
        if (wire.isEmpty()) return Optional.empty();
        if (rebuilt.trie().valueHash(path).isPresent()) {
            Optional<byte[]> value = rebuilt.disclosed().get(key);
            if (value.isEmpty()) return Optional.empty();
            node.put("presence", "PRESENT");
            node.put("valueHex", Codec.hex(value.get()));
        } else {
            node.put("presence", "ABSENT");
        }
        node.put("proofWireHex", Codec.hex(wire.get()));
        return Optional.of(node);
    }

    @Override
    public synchronized Optional<byte[]> query(String path, byte[] params) {
        Rebuilt rebuilt = current();
        ProofKeyLayout layout = planner.deployment().layout();
        PayoutConfirmation records = new PayoutConfirmation(AssetPaymentsContract.PREFIX, "published",
                planner.deployment().domainId(), 86_400_000L, vault -> Optional.empty());
        byte[] request = params == null ? new byte[0] : params;
        try {
            return Optional.of(switch (path) {
                case SettlementQueries.CLAIM -> {
                    Hash32 claimId = Hash32.of(request);
                    yield SettlementQueries.encodeClaim(get(rebuilt, layout, records.claimLeafKey(claimId)),
                            get(rebuilt, layout, records.claimStatusKey(claimId)));
                }
                case SettlementQueries.CLAIM_COUNT -> SettlementQueries.encodeCount(get(rebuilt, layout,
                        AssetPaymentsContract.claimSequenceKey()).map(bytes -> PaymentsRecords.decodeU64s(bytes, 1)[0])
                        .orElse(0L));
                case SettlementQueries.CLAIM_BY_SEQUENCE -> get(rebuilt, layout, AssetPaymentsContract.claimIndexKey(
                        SettlementQueries.decodeSequence(request))).orElse(new byte[0]);
                case SettlementQueries.REGISTRY -> get(rebuilt, layout, AssetPaymentsContract.registryKey(
                        Hash32.of(request))).orElse(new byte[0]);
                default -> throw new UserExits.Refused("published data serves no query " + path);
            });
        } catch (UserExits.Refused refused) {
            throw refused;
        } catch (RuntimeException malformed) {
            throw new UserExits.Refused("published data cannot answer " + path + ": " + malformed.getMessage());
        }
    }

    private static Optional<byte[]> get(Rebuilt rebuilt, ProofKeyLayout layout, byte[] localKey) {
        return rebuilt.disclosed().get(layout.physicalKey(localKey));
    }

    @Override
    public Optional<JsonNode> plugin(String path) {
        return Optional.empty();
    }

    /** What the last rebuild found, for the manifest answer and logs. */
    public synchronized ObjectNode status() {
        ObjectNode out = JSON.createObjectNode();
        out.put("stores", stores.describe());
        if (state != null) {
            out.put("height", state.height());
            out.put("root", Codec.hex(state.root()));
            out.put("fromCheckpoint", state.checkpointRoot().isPresent());
            out.put("changeSetsApplied", state.changeSetsApplied());
        }
        if (failure != null) out.put("lastFailure", failure);
        return out;
    }

    /** The state at the root in use, rebuilt once per root. */
    synchronized Rebuilt current() {
        Target now = target();
        if (state != null && state.height() == now.height() && Arrays.equals(state.root(), now.root())) return state;
        if (failure != null && failed != null && failed.height() == now.height()
                && Arrays.equals(failed.root(), now.root()) && planner.now() - failedAtMs < FAILURE_TTL_MS) {
            throw new UserExits.Refused("published data: " + failure);
        }
        try {
            state = rebuild(now);
            failure = null;
            LOG.info("published data: rebuilt height {} (root {}) from {}{} change set(s)", state.height(),
                    Codec.hex(state.root()), state.checkpointRoot().map(root -> "the checkpoint at root "
                            + Codec.hex(root) + " and ").orElse("the empty trie and "), state.changeSetsApplied());
            return state;
        } catch (RuntimeException unusable) {
            failure = unusable.getMessage() == null ? unusable.toString() : unusable.getMessage();
            failed = now;
            failedAtMs = planner.now();
            LOG.warn("published data: cannot rebuild height {} (root {}): {}", now.height(), Codec.hex(now.root()),
                    failure);
            throw new UserExits.Refused("published data: " + failure);
        }
    }

    private Target target() {
        long now = planner.now();
        if (target != null && now - targetAtMs < TARGET_TTL_MS) return target;
        ExitPlanner.ChainView view = planner.chain();
        ExitPlanner.LiveAnchor live = view.anchor().orElseThrow(() -> new UserExits.Refused("published data: no"
                + " live anchor output on L1 to walk the anchor thread back from"));
        target = new Target(view.height(), view.root(), live.output());
        targetAtMs = now;
        return target;
    }

    private Rebuilt rebuild(Target target) {
        Deployment deployment = planner.deployment();
        byte[] datum = target.newest().inlineDatum().orElseThrow(() -> new UserExits.Refused("the live anchor"
                + " output has no datum"));
        PublicationIdentity identity = new PublicationIdentity(AnchorThreadWalk.datumChainId(datum),
                deployment.anchor().genesisId(), text(deployment.anchor().applicationId()),
                text(deployment.anchor().commitmentProfile()), deployment.anchor().formatFingerprint());
        Path dir;
        try {
            Files.createDirectories(scratch);
            dir = Files.createTempDirectory(scratch, "rebuild-");
        } catch (IOException e) {
            throw new UserExits.Refused("cannot create a scratch directory for published data: " + e.getMessage());
        }
        try {
            Index disclosed = new Index();
            RebuildClient client = new RebuildClient(identity, deployment.checkpointIntervalBlocks(), stores, dir);
            AnchorThreadWalk walk = new AnchorThreadWalk(planner.l1(), deployment, target.newest(), target.height(),
                    target.root(), maxSteps, stores::advertise);
            RebuildClient.Rebuilt rebuilt = client.rebuild(walk, target.root(), new PrehashedTrie.MemoryNodeStore(),
                    disclosed);
            return new Rebuilt(target.height(), target.root(), rebuilt.trie(), disclosed, rebuilt.checkpointRoot(),
                    rebuilt.changeSetsApplied());
        } finally {
            delete(dir);
        }
    }

    private static String text(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void delete(Path dir) {
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
        } catch (IOException ignored) {
            // a scratch directory
        }
    }

    /** The disclosed entries by path, looked up by original key. */
    static final class Index implements DisclosedValues {
        private final Map<String, DisclosedValues.Entry> byPath = new HashMap<>();

        @Override
        public void put(byte[] path, byte[] key, byte[] value) {
            byPath.put(Codec.hex(path), new DisclosedValues.Entry(key, value));
        }

        @Override
        public void remove(byte[] path) {
            byPath.remove(Codec.hex(path));
        }

        @Override
        public void clear() {
            byPath.clear();
        }

        Optional<byte[]> get(byte[] key) {
            DisclosedValues.Entry entry = byPath.get(Codec.hex(Blake2bUtil.blake2bHash256(key)));
            return entry != null && Arrays.equals(entry.key(), key) ? Optional.of(entry.value()) : Optional.empty();
        }

        int size() {
            return byPath.size();
        }
    }
}
