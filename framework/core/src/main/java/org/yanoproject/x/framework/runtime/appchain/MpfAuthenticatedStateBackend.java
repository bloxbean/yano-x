package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbNodeStore;
import com.bloxbean.cardano.vds.mpf.rocksdb.gc.GcOptions;
import com.bloxbean.cardano.vds.mpf.rocksdb.gc.GcReport;
import com.bloxbean.cardano.vds.mpf.rocksdb.gc.strategy.OnDiskMarkSweepStrategy;
import org.rocksdb.RocksDBException;
import org.rocksdb.WriteBatch;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.state.AuthenticatedStateBackend;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.PreparedStateCommit;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentProfiles;
import org.yanoproject.x.framework.api.appchain.state.StateIntegrityReport;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.state.StateSnapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;

/** CCL MPF adapter with side-effect-free candidates and external-batch preparation. */
final class MpfAuthenticatedStateBackend implements AuthenticatedStateBackend {
    private static final byte[] EMPTY_ROOT = new byte[32];
    /**
     * ADR-069 D2 and Q5: speculation chains at most one candidate on a prepared parent. The operation itself takes
     * any parent chain; this policy, not the API, limits the depth.
     */
    static final int SPECULATION_DEPTH = 1;

    private final AppLedgerStore ledger;
    private final RocksDbNodeStore durableNodes;
    private final StateCommitmentIdentity identity;
    private final StateCommitFaultInjector faults;
    /** Candidates/proofs are readers; destructive reachability GC is the sole writer. */
    private final StampedLock access = new StampedLock();
    /** Export leases (ADR-059 addition 14, design A.2): heights a running export reads, which pruning keeps. */
    private final Set<ExportLease> leases = ConcurrentHashMap.newKeySet();
    /**
     * ADR-069 D3a rule 1: pruners that are waiting for or holding the write lock. Raised before the write lock is
     * requested, so a chained child never joins the readers a queued pruner waits for.
     */
    private final AtomicInteger prunesPending = new AtomicInteger();
    /** The longest parent chain a chained candidate may have (ADR-069 D2: {@link #SPECULATION_DEPTH}). */
    private final int maxChainDepth;

    MpfAuthenticatedStateBackend(
            AppLedgerStore ledger,
            RocksDbNodeStore durableNodes,
            StateCommitmentIdentity identity,
            StateCommitFaultInjector faults
    ) {
        this(ledger, durableNodes, identity, faults, SPECULATION_DEPTH);
    }

    /** With another chain-depth policy: only tests use a depth above {@link #SPECULATION_DEPTH}. */
    MpfAuthenticatedStateBackend(
            AppLedgerStore ledger,
            RocksDbNodeStore durableNodes,
            StateCommitmentIdentity identity,
            StateCommitFaultInjector faults,
            int maxChainDepth
    ) {
        if (maxChainDepth < 1) {
            throw new IllegalArgumentException("chained-candidate depth must be positive");
        }
        this.maxChainDepth = maxChainDepth;
        this.ledger = Objects.requireNonNull(ledger, "ledger");
        this.durableNodes = Objects.requireNonNull(durableNodes, "durableNodes");
        this.identity = Objects.requireNonNull(identity, "identity");
        this.faults = Objects.requireNonNull(faults, "faults");
        if (!StateCommitmentProfiles.MPF.equals(identity.profile())) {
            throw new IllegalArgumentException("MPF backend requires mpf-blake2b256-v1");
        }
        long watermark = ledger.mpfProofPruneWatermark();
        long completed = ledger.mpfProofGcCompletedWatermark();
        if (watermark < 1 || completed < 0 || completed > watermark
                || (ledger.tipHeight() > 0 && watermark > ledger.tipHeight())) {
            throw new IllegalStateException("Invalid retained MPF proof watermark " + watermark);
        }
    }

    @Override
    public StateCommitmentIdentity identity() {
        return identity;
    }

    @Override
    public CandidateState beginCandidate(long baseHeight, byte[] baseRoot, long targetHeight) {
        long stamp = access.readLock();
        try {
            byte[] expectedRoot = committedRoot();
            if (baseHeight != ledger.tipHeight() || !Arrays.equals(expectedRoot, baseRoot)) {
                throw new IllegalArgumentException(
                        "candidate base differs from the finalized MPF head");
            }
            if (targetHeight != Math.addExact(baseHeight, 1)) {
                throw new IllegalArgumentException(
                        "candidate target height must immediately follow its base");
            }
            MpfCandidate candidate = new MpfCandidate(
                    baseHeight, expectedRoot, targetHeight, stamp, List.of());
            faults.at(StateCommitFaultInjector.FaultPoint.AFTER_CANDIDATE_OPEN);
            return candidate;
        } catch (RuntimeException | Error failure) {
            access.unlockRead(stamp);
            throw failure;
        }
    }

    /**
     * ADR-069 D3: a candidate for {@code targetHeight} whose base is {@code parent}, a prepared but uncommitted commit
     * of this backend, or empty when it cannot be opened without waiting (D3a rule 1).
     *
     * <p>The candidate reads its own writes, then each ancestor's prepared node map, nearest first, then the durable
     * node store. A prepared map is immutable and shared, so the candidate keeps reading it after its parent closes,
     * whether the parent committed or was discarded. Its prepared commit records the parent's target height and root
     * as its base: once the parent is the finalized head, it stages and commits through the unchanged ledger path,
     * which refuses it while its base is not the committed tip.
     *
     * <p>It never blocks on the backend lock: it takes its read stamp with {@code tryReadLock}, and is not opened
     * (empty) while the write lock is held, while a pruner waits for it, or once the parent has closed. A parent
     * chain longer than the depth policy (ADR-069 D2) is refused.
     *
     * @throws IllegalArgumentException when {@code parent} is not a prepared commit of this backend, or
     *                                  {@code targetHeight} does not follow it
     * @throws IllegalStateException    when the chain would exceed the depth policy
     */
    Optional<CandidateState> tryBeginCandidateOn(PreparedStateCommit parent, long targetHeight) {
        if (!(parent instanceof MpfPreparedCommit prepared) || prepared.owner() != this) {
            throw new IllegalArgumentException("chained candidate parent is not a prepared commit of this backend");
        }
        if (targetHeight != Math.addExact(prepared.targetHeight(), 1)) {
            throw new IllegalArgumentException(
                    "candidate target height must immediately follow its base");
        }
        // The stamp first: a parent that closed meanwhile may have let a pruner take the write lock.
        long stamp = access.tryReadLock();
        if (stamp == 0) {
            return Optional.empty();
        }
        try {
            List<Layer> published = prepared.layers(); // a volatile read: never waits for the parent's staging
            if (prunesPending.get() > 0 || published == null) {
                access.unlockRead(stamp); // a prune is pending, or the parent closed: no child (D3a rule 1)
                return Optional.empty();
            }
            List<Layer> ancestors = withoutDurable(published);
            if (ancestors.size() > maxChainDepth) {
                throw new IllegalStateException("chained candidate exceeds the speculation depth of "
                        + maxChainDepth);
            }
            MpfCandidate candidate = new MpfCandidate(prepared.targetHeight(), prepared.stateRoot(), targetHeight,
                    stamp, ancestors);
            faults.at(StateCommitFaultInjector.FaultPoint.AFTER_CANDIDATE_OPEN);
            return Optional.of(candidate);
        } catch (RuntimeException | Error failure) {
            access.unlockRead(stamp);
            throw failure;
        }
    }

    /**
     * {@code layers} without the ones already durable: once a layer's height and root are the committed tip, it and
     * every older layer are in the node store (a block's nodes and its tip commit in one batch). A child of a parent
     * whose own parent has committed therefore chains on one layer, and consecutive heights stay within depth 1.
     * Reading the tip height and root as two reads can only miss a match, which keeps a layer whose bytes are the
     * durable ones anyway.
     */
    private List<Layer> withoutDurable(List<Layer> layers) {
        long tip = ledger.tipHeight();
        byte[] root = committedRoot();
        for (int index = 0; index < layers.size(); index++) {
            Layer layer = layers.get(index);
            if (layer.height() == tip && Arrays.equals(layer.root(), root)) {
                return layers.subList(0, index);
            }
        }
        return layers;
    }

    /** One uncommitted parent's prepared node map, with the height and root it produces. */
    private record Layer(long height, byte[] root, Map<ByteKey, Mutation> nodes) {
    }

    /** True while a pruner waits for or holds the write lock (ADR-069 D3a rule 1). */
    boolean prunePending() {
        return prunesPending.get() > 0;
    }

    @Override
    public Optional<StateSnapshot> snapshot(long height) {
        if (height < 0) {
            return Optional.empty();
        }
        if (height > 0 && height < oldestProvableHeight()) {
            return Optional.empty();
        }
        if (height == 0) {
            return Optional.of(new StateSnapshot(identity, 0, EMPTY_ROOT));
        }
        return ledger.committedStateRoot(height)
                .map(root -> new StateSnapshot(identity, height, root));
    }

    @Override
    public Optional<byte[]> get(long height, byte[] canonicalKey) {
        Objects.requireNonNull(canonicalKey, "canonicalKey");
        long stamp = access.readLock();
        try {
            return snapshot(height).flatMap(snapshot -> {
                if (height == 0) {
                    return Optional.empty();
                }
                return Optional.ofNullable(new MpfTrie(durableNodes, snapshot.stateRoot())
                        .get(canonicalKey));
            });
        } finally {
            access.unlockRead(stamp);
        }
    }

    @Override
    public Optional<StateProof> prove(long height, byte[] canonicalKey) {
        Objects.requireNonNull(canonicalKey, "canonicalKey");
        long stamp = access.readLock();
        try {
            return snapshot(height).flatMap(snapshot -> {
                if (height == 0) {
                    return Optional.empty();
                }
                MpfTrie trie = new MpfTrie(durableNodes, snapshot.stateRoot());
                Optional<byte[]> proof = trie.getProofWire(canonicalKey);
                if (proof.isEmpty()) {
                    return Optional.empty();
                }
                byte[] value = trie.get(canonicalKey);
                return Optional.of(new StateProof(
                        snapshot,
                        canonicalKey,
                        value,
                        value != null ? StateProof.Presence.PRESENT : StateProof.Presence.ABSENT,
                        identity.profile().proofEncodingId(),
                        proof.orElseThrow()));
            });
        } finally {
            access.unlockRead(stamp);
        }
    }

    @Override
    public StateIntegrityReport verifyIntegrity() {
        long stamp = access.readLock();
        try {
            long height = ledger.tipHeight();
            byte[] root = committedRoot();
            boolean rootPresent = Arrays.equals(root, EMPTY_ROOT) || durableNodes.get(root) != null;
            boolean valid = ledger.verifyIntegrity() && rootPresent;
            return new StateIntegrityReport(identity, height, root, valid,
                    valid
                            ? "tip block, committed MPF root, and root node agree"
                            : "tip block, committed MPF root, or root node differ");
        } finally {
            access.unlockRead(stamp);
        }
    }

    @Override
    public long oldestProvableHeight() {
        return ledger.tipHeight() == 0 ? 0 : ledger.mpfProofPruneWatermark();
    }

    /**
     * Recomputes, under the backend's write lock (no candidate open, so no block can commit meanwhile), the height to
     * prune below from the committed state at the locked tip: a retention decision read before the lock may predate a
     * block that changed it.
     */
    @FunctionalInterface
    interface LockedRetention {
        long retainFrom(long tip, AppStateReader committed);
    }

    @Override
    public int pruneBefore(long retainFromHeight) {
        return pruneBefore(retainFromHeight, null);
    }

    /**
     * {@link #pruneBefore(long)}, with {@code recheck} applied under the write lock: the prune goes no further than it
     * allows, and prunes nothing when it allows nothing or only heights already pruned.
     */
    int pruneBefore(long requestedHeight, LockedRetention recheck) {
        // ADR-069 D3a rule 1: announce the pruner before it queues, so no chained child joins the readers it waits for.
        prunesPending.incrementAndGet();
        long stamp;
        try {
            stamp = access.writeLock();
        } catch (RuntimeException | Error failure) {
            prunesPending.decrementAndGet();
            throw failure;
        }
        int deleted;
        long retainFromHeight = requestedHeight;
        try {
            long tip = ledger.tipHeight();
            long current = oldestProvableHeight();
            if (recheck != null) {
                long allowed = recheck.retainFrom(tip, lockedReader(tip));
                if (allowed < retainFromHeight) {
                    if (allowed <= 0 || allowed <= current) {
                        return 0;
                    }
                    retainFromHeight = allowed;
                }
            }
            // Export leases, honored under the write lock: no export loses the roots it is walking.
            long leased = lowestActiveLease(tip);
            if (leased < retainFromHeight) {
                if (leased <= current) {
                    return 0;
                }
                retainFromHeight = leased;
            }
            if (retainFromHeight < current) {
                throw new IllegalArgumentException(
                        "MPF proof pruning cannot restore an older proof height");
            }
            if (retainFromHeight < 1 || retainFromHeight > tip) {
                throw new IllegalArgumentException(
                        "MPF proof retain height must be between 1 and the finalized tip");
            }
            if (retainFromHeight == current
                    && ledger.mpfProofGcCompletedWatermark() >= retainFromHeight) {
                return 0;
            }

            List<StateSnapshot> retained = new ArrayList<>();
            for (long height = retainFromHeight; height <= tip; height++) {
                long retainedHeight = height;
                retained.add(ledger.block(retainedHeight)
                        .map(AppBlock::stateRoot)
                        .map(root -> new StateSnapshot(identity, retainedHeight, root))
                        .orElseThrow(() -> new IllegalStateException(
                                "Missing finalized app block while retaining MPF root at height "
                                        + retainedHeight)));
            }

            // Advance the visible boundary first. A process death can under-claim retained
            // roots, but can never advertise a root that a partly completed sweep removed.
            if (retainFromHeight > current) {
                ledger.advanceMpfProofPruneWatermark(retainFromHeight);
            }
            GcOptions options = new GcOptions();
            options.useSnapshot = true;
            options.deleteBatchSize = 10_000;
            GcReport report;
            try {
                report = new OnDiskMarkSweepStrategy().run(
                        durableNodes, null,
                        ignored -> retained.stream().map(StateSnapshot::stateRoot).toList(),
                        options);
            } catch (Exception failure) {
                throw new RuntimeException("MPF reachability pruning failed", failure);
            }
            verifyRetainedRoots(retained);
            deleted = report.deleted > Integer.MAX_VALUE
                    ? Integer.MAX_VALUE : Math.toIntExact(report.deleted);
        } finally {
            access.unlockWrite(stamp);
            prunesPending.decrementAndGet();
        }
        // RocksDB compaction is concurrency-safe and need not extend the exclusive
        // candidate/proof pause imposed by the reachability mark-and-sweep itself.
        ledger.compactMpfNodes();
        ledger.completeMpfProofGc(retainFromHeight);
        return deleted;
    }

    /**
     * Registers an export lease on {@code height} under a brief read lock, after checking that its proofs are still
     * retained (design A.2). Pruning then keeps every height from the lowest active lease on, until the lease is
     * closed or the tip passes {@code tipAtAcquire + maxAgeBlocks}, when it expires and pruning ignores it.
     *
     * @throws IllegalStateException when {@code height} is no longer provable: the export must restart at a newer
     *                               height
     */
    ExportLease acquireExportLease(long height, long maxAgeBlocks) {
        if (maxAgeBlocks < 1) {
            throw new IllegalArgumentException("lease age must be positive");
        }
        long stamp = access.readLock();
        try {
            long tip = ledger.tipHeight();
            if (height < 1 || height > tip || height < oldestProvableHeight()) {
                throw new IllegalStateException("state at height " + height + " is not retained (provable "
                        + oldestProvableHeight() + ".." + tip + ")");
            }
            long expiresAfterTip = tip > Long.MAX_VALUE - maxAgeBlocks ? Long.MAX_VALUE : tip + maxAgeBlocks;
            ExportLease lease = new ExportLease(height, expiresAfterTip);
            leases.add(lease);
            return lease;
        } finally {
            access.unlockRead(stamp);
        }
    }

    /** The lowest height an active lease holds, dropping expired leases; {@code Long.MAX_VALUE} without one. */
    private long lowestActiveLease(long tip) {
        long lowest = Long.MAX_VALUE;
        for (ExportLease lease : leases) {
            if (tip > lease.expiresAfterTip) {
                lease.expired = true;
                leases.remove(lease);
            } else {
                lowest = Math.min(lowest, lease.height);
            }
        }
        return lowest;
    }

    /** One export lease: the height it keeps, until it is closed or expires. */
    final class ExportLease implements AutoCloseable {
        private final long height;
        private final long expiresAfterTip;
        private volatile boolean expired;

        private ExportLease(long height, long expiresAfterTip) {
            this.height = height;
            this.expiresAfterTip = expiresAfterTip;
        }

        long height() {
            return height;
        }

        /**
         * True while pruning still honors the lease: not closed, and the committed tip not past its deadline. Expiry
         * is visible from the tip at once, before any prune drops the lease.
         */
        boolean active() {
            return !expired && leases.contains(this) && ledger.tipHeight() <= expiresAfterTip;
        }

        /** The last committed tip at which the lease still holds. */
        long expiresAfterTip() {
            return expiresAfterTip;
        }

        @Override
        public void close() {
            leases.remove(this);
        }
    }

    /** The node store the walker reads; nodes are immutable by hash. */
    RocksDbNodeStore nodes() {
        return durableNodes;
    }

    /** The committed state at {@code tip}, read without the lock: only for a caller that holds it. */
    private AppStateReader lockedReader(long tip) {
        return new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                Objects.requireNonNull(key, "key");
                return tip == 0 ? Optional.empty() : snapshot(tip).flatMap(snapshot -> Optional.ofNullable(
                        new MpfTrie(durableNodes, snapshot.stateRoot()).get(key)));
            }

            @Override
            public byte[] stateRoot() {
                return committedRoot();
            }

            @Override
            public long committedHeight() {
                return tip;
            }
        };
    }

    private void verifyRetainedRoots(List<StateSnapshot> retained) {
        byte[] markerKey = StateCommitmentIdentity.markerKey();
        byte[] markerValue = identity.canonicalBytes();
        for (StateSnapshot snapshot : retained) {
            MpfTrie trie = new MpfTrie(durableNodes, snapshot.stateRoot());
            byte[] value = trie.get(markerKey);
            Optional<byte[]> proof = trie.getProofWire(markerKey);
            if (!Arrays.equals(value, markerValue) || proof.isEmpty()
                    || !trie.verifyProofWire(snapshot.stateRoot(), markerKey, markerValue,
                    true, proof.orElseThrow())) {
                throw new IllegalStateException(
                        "Retained MPF root failed verification at height " + snapshot.height());
            }
        }
    }

    private byte[] committedRoot() {
        byte[] root = ledger.stateRoot();
        return root != null ? root : EMPTY_ROOT.clone();
    }

    private final class MpfCandidate implements CandidateState {
        private final long baseHeight;
        private final byte[] baseRoot;
        private final long targetHeight;
        /** The prepared node maps of the uncommitted parents, nearest first; empty on the finalized head. */
        private final List<Layer> ancestors;
        private final OverlayNodeStore overlay;
        private final MpfTrie trie;
        private long accessStamp;
        private boolean closed;

        private MpfCandidate(long baseHeight, byte[] baseRoot, long targetHeight,
                             long accessStamp, List<Layer> ancestors) {
            this.baseHeight = baseHeight;
            this.baseRoot = baseRoot.clone();
            this.targetHeight = targetHeight;
            this.accessStamp = accessStamp;
            this.ancestors = ancestors;
            this.overlay = new OverlayNodeStore(durableNodes, ancestors);
            this.trie = baseHeight == 0 && Arrays.equals(baseRoot, EMPTY_ROOT)
                    ? new MpfTrie(overlay)
                    : new MpfTrie(overlay, baseRoot);
        }

        @Override
        public long baseHeight() {
            return baseHeight;
        }

        @Override
        public byte[] baseRoot() {
            return baseRoot.clone();
        }

        @Override
        public long targetHeight() {
            return targetHeight;
        }

        @Override
        public Optional<byte[]> get(byte[] key) {
            ensureOpen();
            return Optional.ofNullable(trie.get(requireKey(key)));
        }

        @Override
        public void put(byte[] key, byte[] value) {
            ensureOpen();
            trie.put(requireKey(key), Objects.requireNonNull(value, "value"));
        }

        @Override
        public void delete(byte[] key) {
            ensureOpen();
            trie.delete(requireKey(key));
        }

        @Override
        public byte[] stateRoot() {
            ensureOpen();
            byte[] root = trie.getRootHash();
            return root != null ? root : EMPTY_ROOT.clone();
        }

        @Override
        public StagedStateCommit prepare() {
            ensureOpen();
            faults.at(StateCommitFaultInjector.FaultPoint.BEFORE_PREPARE);
            byte[] root = stateRoot();
            Map<ByteKey, Mutation> mutations = overlay.freeze();
            // The candidate keeps its stamp until the prepared commit exists: a failed construction leaves it with
            // this open candidate, whose discard releases it (I12).
            StagedStateCommit prepared = new MpfPreparedCommit(
                    baseHeight, baseRoot, targetHeight, root, mutations, ancestors, accessStamp);
            closed = true;
            accessStamp = 0; // ownership moves to the prepared commit
            try {
                faults.at(StateCommitFaultInjector.FaultPoint.AFTER_PREPARE);
                return prepared;
            } catch (RuntimeException | Error failure) {
                prepared.close();
                throw failure;
            }
        }

        @Override
        public void discard() {
            if (!closed) {
                closed = true;
                overlay.clear();
                releaseAccess();
            }
        }

        @Override
        public boolean closed() {
            return closed;
        }

        private void ensureOpen() {
            if (closed) {
                throw new IllegalStateException("MPF candidate is closed");
            }
        }

        private long takeAccessStamp() {
            long stamp = accessStamp;
            accessStamp = 0;
            return stamp;
        }

        private void releaseAccess() {
            long stamp = takeAccessStamp();
            if (stamp != 0) {
                access.unlockRead(stamp);
            }
        }
    }

    private final class MpfPreparedCommit implements StagedStateCommit {
        private final long baseHeight;
        private final byte[] baseRoot;
        private final long targetHeight;
        private final byte[] stateRoot;
        /**
         * Immutable once prepared and shared by reference with any chained child (ADR-069 D3): closing drops this
         * reference and never clears the map, so a child keeps reading it.
         */
        private Map<ByteKey, Mutation> mutations;
        /** This commit's own uncommitted parents' maps, nearest first (ADR-069 D3). */
        private final List<Layer> ancestors;
        /** This commit's layer and its ancestors, for a chained child; null once closed. */
        private volatile List<Layer> published;
        private final int mutationCount;
        private long accessStamp;
        private boolean staged;
        private boolean closed;

        private MpfPreparedCommit(long baseHeight, byte[] baseRoot, long targetHeight,
                                  byte[] stateRoot, Map<ByteKey, Mutation> mutations,
                                  List<Layer> ancestors, long accessStamp) {
            this.baseHeight = baseHeight;
            this.baseRoot = baseRoot.clone();
            this.targetHeight = targetHeight;
            this.stateRoot = stateRoot.clone();
            this.mutations = Collections.unmodifiableMap(mutations);
            this.ancestors = ancestors;
            this.mutationCount = mutations.size();
            this.accessStamp = accessStamp;
            List<Layer> layers = new ArrayList<>(ancestors.size() + 1);
            layers.add(new Layer(targetHeight, this.stateRoot, this.mutations));
            layers.addAll(ancestors);
            this.published = List.copyOf(layers);
        }

        private MpfAuthenticatedStateBackend owner() {
            return MpfAuthenticatedStateBackend.this;
        }

        /**
         * The layers a child reads below its own writes, nearest first; null once closed. Published through a
         * volatile reference and read without this commit's monitor, which {@link #stage} holds across native batch
         * writes: a child that holds a read stamp never waits for it (D3a rule 1).
         */
        private List<Layer> layers() {
            return published;
        }

        @Override public StateCommitmentIdentity identity() { return identity; }
        @Override public long baseHeight() { return baseHeight; }
        @Override public byte[] baseRoot() { return baseRoot.clone(); }
        @Override public long targetHeight() { return targetHeight; }
        @Override public byte[] stateRoot() { return stateRoot.clone(); }
        @Override public int mutationCount() { return mutationCount; }
        @Override public boolean staged() { return staged; }

        @Override
        public synchronized void stage(WriteBatch batch) {
            Objects.requireNonNull(batch, "batch");
            if (closed || staged) {
                throw new IllegalStateException("prepared MPF commit is already consumed");
            }
            faults.at(StateCommitFaultInjector.FaultPoint.BEFORE_BACKEND_STAGE);
            try {
                for (Map.Entry<ByteKey, Mutation> entry : mutations.entrySet()) {
                    byte[] durableKey = durableNodes.keyPrefixer().prefix(entry.getKey().bytes());
                    Mutation mutation = entry.getValue();
                    if (mutation.delete()) {
                        batch.delete(durableNodes.nodesHandle(), durableKey);
                    } else {
                        batch.put(durableNodes.nodesHandle(), durableKey, mutation.value());
                    }
                }
            } catch (RocksDBException failure) {
                throw new RuntimeException("Failed to stage prepared MPF nodes", failure);
            }
            staged = true;
            faults.at(StateCommitFaultInjector.FaultPoint.AFTER_BACKEND_STAGE);
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                // ADR-069 D3: drop the references only; a chained child may still read this map.
                published = null;
                mutations = null;
                if (accessStamp != 0) {
                    access.unlockRead(accessStamp);
                    accessStamp = 0;
                }
            }
        }
    }

    private static final class OverlayNodeStore implements NodeStore {
        private final NodeStore durable;
        private final List<Layer> ancestors;
        private final LinkedHashMap<ByteKey, Mutation> mutations = new LinkedHashMap<>();

        private OverlayNodeStore(NodeStore durable, List<Layer> ancestors) {
            this.durable = durable;
            this.ancestors = ancestors;
        }

        @Override
        public byte[] get(byte[] key) {
            ByteKey lookup = new ByteKey(key);
            Mutation mutation = mutations.get(lookup);
            for (int layer = 0; mutation == null && layer < ancestors.size(); layer++) {
                mutation = ancestors.get(layer).nodes().get(lookup); // nearest uncommitted parent first (D3)
            }
            if (mutation != null) {
                return mutation.delete() ? null : mutation.value();
            }
            byte[] value = durable.get(key);
            return value != null ? value.clone() : null;
        }

        @Override
        public void put(byte[] key, byte[] value) {
            mutations.put(new ByteKey(key), new Mutation(false, value));
        }

        @Override
        public void delete(byte[] key) {
            mutations.put(new ByteKey(key), new Mutation(true, null));
        }

        private Map<ByteKey, Mutation> freeze() {
            LinkedHashMap<ByteKey, Mutation> frozen = new LinkedHashMap<>();
            mutations.forEach((key, value) -> frozen.put(key.copy(), value.copy()));
            mutations.clear();
            return frozen;
        }

        private void clear() {
            mutations.clear();
        }
    }

    private record Mutation(boolean delete, byte[] value) {
        private Mutation {
            value = value != null ? value.clone() : null;
            if (delete == (value != null)) {
                throw new IllegalArgumentException("node mutation delete/value differ");
            }
        }

        @Override public byte[] value() { return value != null ? value.clone() : null; }
        private Mutation copy() { return new Mutation(delete, value); }
    }

    private static final class ByteKey {
        private final byte[] bytes;
        private final int hashCode;

        private ByteKey(byte[] bytes) {
            this.bytes = Objects.requireNonNull(bytes, "bytes").clone();
            this.hashCode = Arrays.hashCode(this.bytes);
        }

        private byte[] bytes() { return bytes.clone(); }
        private ByteKey copy() { return new ByteKey(bytes); }

        @Override
        public boolean equals(Object other) {
            return other instanceof ByteKey key && Arrays.equals(bytes, key.bytes);
        }

        @Override public int hashCode() { return hashCode; }
    }

    private static byte[] requireKey(byte[] key) {
        byte[] copy = Objects.requireNonNull(key, "key").clone();
        if (copy.length == 0) {
            throw new IllegalArgumentException("authenticated-state key must not be empty");
        }
        return copy;
    }
}
