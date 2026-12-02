package org.yanoproject.x.framework.cardano;

import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;
import org.yanoproject.x.framework.publication.CheckpointManifest;
import org.yanoproject.x.framework.publication.DisclosureRules;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationFormat;
import org.yanoproject.x.framework.publication.PublicationIdentity;
import org.yanoproject.x.framework.publication.PublicationKeys;
import org.yanoproject.x.framework.publication.UnixFsCid;
import org.yanoproject.x.framework.runtime.appchain.StateExporter;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * The state-publication worker (ADR-059 §7 framework addition 14, design §4.1 and §5.3): the publisher, the mirror,
 * checkpoints and backfill, behind a narrow interface. {@link ScriptAnchorService} keeps target selection and the
 * sign-time check ({@link AnchorPublicationGate}); this component only exports this node's own published state,
 * writes it to this node's stores and reads it back.
 *
 * <ul>
 *   <li><b>Change sets.</b> {@link #exportChangeSet} writes this node's own change set between two retained roots to
 *       a local spool file. {@link #publish} writes it to every writable store (the leader publishes, members
 *       mirror) and reads it back from every store, counting the distinct targets whose bytes match.</li>
 *   <li><b>Checkpoints.</b> A lease is taken when the advance is built or verified
 *       ({@link #leaseCheckpoint}); the export runs once that advance is L1-stable ({@link #tick}) or on demand, is
 *       published and read back, and is skipped when its lease is lost (G5, G10).</li>
 *   <li><b>Backfill.</b> Every change set this node published or verified since the latest attested checkpoint is
 *       kept and re-published to every store that lacks it, after an override or an outage (G6). While an
 *       {@code independent} store lacks one, the trust label shows the reduced guarantee (G12).</li>
 * </ul>
 *
 * <p>Developer note for the runbook ({@code docs/appchain/STATE_PUBLICATION.md}, P6): the spool directory is a
 * rebuildable cache next to the ledger, never authoritative state; deleting it only costs re-exports.</p>
 */
final class StatePublicationWorker implements AutoCloseable {
    /** Reads of a change set accept at most the format limit. */
    static final long MAX_OBJECT_BYTES = PublicationFormat.MAX_OBJECT_BYTES;
    private static final byte[] ZERO_ROOT = new byte[32];
    private static final HexFormat HEX = HexFormat.of();
    private static final String INDEX = "published.idx";
    private static final String ATTESTED = "attested.idx";
    static final long BACKFILL_INTERVAL_MS = 60_000;

    /** A root at a height; height 0 with the zero root is the bootstrap's empty trie. */
    record Point(long height, byte[] root) {
        Point {
            Objects.requireNonNull(root, "root");
            if (root.length != 32 || height < 0) {
                throw new IllegalArgumentException("invalid point");
            }
            root = root.clone();
        }

        @Override
        public byte[] root() {
            return root.clone();
        }

        boolean empty() {
            return height == 0;
        }

        String hex() {
            return HEX.formatHex(root);
        }
    }

    /** This node's own change set, spooled. */
    record Export(Point base, Point target, ObjectDigest digest, Path file, String key) {
    }

    /**
     * What a read-back found.
     *
     * @param counted      distinct targets, counted by target id, whose bytes match (on a mainnet domain, file
     *                     targets never count)
     * @param cidMismatch  IPFS targets whose Kubo reported another CID: unavailable for this object
     * @param unreachable  targets that failed to write or read
     */
    record Readback(int counted, Set<String> matching, Set<String> cidMismatch, Set<String> unreachable) {
    }

    /** A checkpoint this node leased, and how far its export got. */
    record Checkpoint(long height, byte[] root, State state, CheckpointManifest manifest) {
        enum State { LEASED, EXPORTING, READY, FAILED }
    }

    private final String chainId;
    private final PublicationIdentity identity;
    private final DisclosureRules rules;
    private final long checkpointInterval;
    private final StateExporter exporter;
    private final PublicationStores stores;
    private final boolean mainnet;
    private final int minRetrievable;
    private final Path spool;
    private final Executor background;
    private final LongSupplier clock;
    private final Logger log;

    private final Map<String, Export> exports = new ConcurrentHashMap<>();
    private final Map<String, CheckpointJob> checkpoints = new ConcurrentHashMap<>();
    private final List<Recorded> recorded = new ArrayList<>();
    private final AtomicBoolean backfillRunning = new AtomicBoolean();
    private final AtomicLong lastBackfillAt = new AtomicLong(Long.MIN_VALUE / 2);
    private volatile boolean backfillPending;
    private volatile boolean independentLagging;
    private volatile long lastPublishedMs;
    private volatile long lastChangeSetBytes;
    private final Map<String, Boolean> storeUp = new ConcurrentHashMap<>();
    private final Set<String> cidMismatches = ConcurrentHashMap.newKeySet();
    private volatile Point attested;
    /** The leader publishes checkpoints and needs them read back before it attests; members compare their own. */
    private volatile boolean checkpointLeader = true;
    private volatile boolean mirror = true;

    StatePublicationWorker(String chainId, PublicationIdentity identity, DisclosureRules rules,
                           long checkpointInterval, StateExporter exporter, PublicationStores stores, boolean mainnet,
                           int minRetrievable, Path spool, Executor background, LongSupplier clock, Logger log) {
        this.chainId = Objects.requireNonNull(chainId, "chainId");
        this.identity = Objects.requireNonNull(identity, "identity");
        this.rules = Objects.requireNonNull(rules, "rules");
        this.checkpointInterval = checkpointInterval;
        this.exporter = Objects.requireNonNull(exporter, "exporter");
        this.stores = Objects.requireNonNull(stores, "stores");
        this.mainnet = mainnet;
        this.minRetrievable = minRetrievable;
        this.spool = Objects.requireNonNull(spool, "spool");
        this.background = Objects.requireNonNull(background, "background");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.log = Objects.requireNonNull(log, "log");
        try {
            Files.createDirectories(spool);
        } catch (IOException failure) {
            throw new UncheckedIOException("cannot create the publication spool directory", failure);
        }
        loadIndexes();
    }

    /**
     * This node's role for checkpoints: the leader writes and reads back before it may attest; a member writes only
     * when it mirrors, and its own export is what it compares with an attestation.
     */
    void role(boolean leader, boolean mirrors) {
        this.checkpointLeader = leader;
        this.mirror = mirrors;
    }

    PublicationIdentity identity() {
        return identity;
    }

    long checkpointInterval() {
        return checkpointInterval;
    }

    boolean anyIpfs() {
        return stores.targets().stream().anyMatch(PublicationStores.Target::ipfs);
    }

    /** True when the advance from {@code spent} to {@code target} makes {@code target}'s root a checkpoint root. */
    boolean checkpointRoot(long spent, long target) {
        return checkpointInterval > 0 && target > spent && Math.floorDiv(target, checkpointInterval)
                > Math.floorDiv(spent, checkpointInterval);
    }

    // ------------------------------------------------------------------ change sets

    /** The size of the change set between two retained roots, without keeping its bytes (the G1 step search). */
    long changeSetSize(Point base, Point target) {
        return exporter.writeChangeSet(identity, rules, base.height(), base.root(), target.height(), target.root(),
                OutputStream.nullOutputStream()).size();
    }

    /** This node's own change set between two retained roots, spooled; cached per {@code (base, target)}. */
    Export exportChangeSet(Point base, Point target) throws IOException {
        String key = PublicationKeys.changeSet(identity, base.root(), target.root());
        Export cached = exports.get(key);
        if (cached != null && Files.isRegularFile(cached.file())) {
            return cached;
        }
        Path file = spoolFile(key);
        Path temporary = Files.createTempFile(spool, "export-", ".part");
        try {
            ObjectDigest digest;
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(temporary))) {
                digest = exporter.writeChangeSet(identity, rules, base.height(), base.root(), target.height(),
                        target.root(), out);
            }
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Export export = new Export(base, target, digest, file, key);
            exports.put(key, export);
            lastChangeSetBytes = digest.size();
            return export;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** A change set this node already spooled, or empty. */
    Optional<Export> spooled(byte[] baseRoot, byte[] targetRoot) {
        return Optional.ofNullable(exports.get(PublicationKeys.changeSet(identity, baseRoot, targetRoot)));
    }

    /**
     * Writes {@code export} to every writable store when {@code write} (the leader publishes; a member mirrors), then
     * reads it back from every store. Only distinct targets whose bytes hash and size-match count; an IPFS target
     * whose Kubo reports a different CID is unavailable for this object and never counts.
     */
    Readback publish(Export export, boolean write) {
        Set<String> cidMismatch = new LinkedHashSet<>();
        Set<String> unreachable = new LinkedHashSet<>();
        if (write) {
            for (PublicationStores.Target target : stores.targets()) {
                if (!target.store().canWrite()) {
                    continue;
                }
                try {
                    StatePublicationStore.PutResult result = target.store().put(export.key(), export.file(),
                            export.digest().contentHash(), export.digest().size(), export.digest().cid());
                    String expected = UnixFsCid.toText(export.digest().cid());
                    if (result.reportedCid().isPresent() && !result.reportedCid().get().equals(expected)) {
                        cidMismatch.add(target.alias());
                        if (cidMismatches.add(target.alias())) {
                            log.warn("App-chain '{}': store '{}' reported a CID other than the in-house one; that"
                                    + " IPFS target is unavailable for published state until it matches",
                                    chainId, target.alias());
                        }
                    } else if (result.reportedCid().isPresent()) {
                        cidMismatches.remove(target.alias());
                    }
                } catch (IOException | RuntimeException failure) {
                    unreachable.add(target.alias());
                    log.warn("App-chain '{}': publication write to store '{}' failed (errorType={})", chainId,
                            target.alias(), failure.getClass().getSimpleName());
                }
            }
        }
        Set<String> matching = new LinkedHashSet<>();
        for (PublicationStores.Target target : stores.targets()) {
            if (cidMismatch.contains(target.alias()) || target.ipfs() && cidMismatches.contains(target.alias())) {
                continue;
            }
            boolean match = readsBack(target, export.key(), export.digest());
            storeUp.put(target.alias(), match);
            if (match) {
                matching.add(target.alias());
            } else {
                unreachable.add(target.alias());
            }
        }
        int counted = (int) stores.targets().stream()
                .filter(target -> matching.contains(target.alias()))
                .filter(target -> !mainnet || !target.file())
                .map(PublicationStores.Target::targetId).distinct().count();
        if (write && counted >= minRetrievable) {
            lastPublishedMs = clock.getAsLong();
        }
        return new Readback(counted, matching, cidMismatch, unreachable);
    }

    private boolean readsBack(PublicationStores.Target target, String key, ObjectDigest expected) {
        try {
            Optional<InputStream> opened = target.store().open(key, Optional.of(expected.cid()),
                    expected.size() + 1);
            if (opened.isEmpty()) {
                return false;
            }
            try (InputStream in = opened.get()) {
                return ObjectDigest.of(in, expected.size()).sameBytes(expected);
            }
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    // ------------------------------------------------------------------ checkpoints

    /**
     * Takes the export lease of a checkpoint root, when the advance is built (leader) or {@code verifyAdvance} passes
     * (member). The lease lapses after {@code 2 × K} blocks (G10); a lease that cannot be taken skips the checkpoint.
     * Older checkpoints not yet exported are superseded.
     */
    void leaseCheckpoint(long height, byte[] root) {
        if (checkpointInterval <= 0) {
            return;
        }
        String id = HEX.formatHex(root);
        if (checkpoints.containsKey(id)) {
            return;
        }
        StateExporter.Lease lease;
        try {
            lease = exporter.lease(height, 2 * checkpointInterval);
        } catch (RuntimeException notRetained) {
            log.warn("App-chain '{}': the checkpoint at height {} cannot be leased; it is skipped", chainId, height);
            return;
        }
        checkpoints.put(id, new CheckpointJob(height, root.clone(), lease));
        // Keep the two newest; an older one whose export never started is superseded.
        List<CheckpointJob> ordered = new ArrayList<>(checkpoints.values());
        ordered.sort((a, b) -> Long.compare(b.height, a.height));
        for (int i = 2; i < ordered.size(); i++) {
            CheckpointJob old = ordered.get(i);
            checkpoints.remove(HEX.formatHex(old.root));
            old.lease.close();
        }
    }

    /** The checkpoint at {@code root}, when this node leased it. */
    Optional<Checkpoint> checkpoint(byte[] root) {
        CheckpointJob job = checkpoints.get(HEX.formatHex(root));
        return job == null ? Optional.empty() : Optional.of(job.view());
    }

    /** The newest checkpoint this node exported, published and read back, not yet attested. */
    Optional<Checkpoint> newestReadyCheckpoint() {
        Point latest = attested;
        return checkpoints.values().stream()
                .filter(job -> job.state == Checkpoint.State.READY)
                .filter(job -> latest == null || job.height > latest.height())
                .max((a, b) -> Long.compare(a.height, b.height))
                .map(CheckpointJob::view);
    }

    /** Starts the export of a leased checkpoint now (a member asked to attest it), unless it runs or ran. */
    void exportCheckpointNow(byte[] root) {
        CheckpointJob job = checkpoints.get(HEX.formatHex(root));
        if (job != null) {
            job.start();
        }
    }

    /** A checkpoint is attested on L1 by a confirmed advance: change sets before it are no longer backfilled. */
    synchronized void checkpointAttested(long height, byte[] root) {
        Point point = new Point(height, root);
        if (attested != null && attested.height() >= height) {
            return;
        }
        attested = point;
        recorded.removeIf(entry -> entry.target.height() <= height);
        persistIndexes();
        log.info("App-chain '{}': checkpoint at height {} attested on L1", chainId, height);
    }

    // ------------------------------------------------------------------ backfill

    /** Records a change set this node published, verified or signed, until a later checkpoint is attested. */
    synchronized void record(Export export) {
        if (attested != null && export.target().height() <= attested.height()) {
            return;
        }
        for (Recorded entry : recorded) {
            if (entry.key.equals(export.key())) {
                return;
            }
        }
        recorded.add(new Recorded(export.base(), export.target(), export.digest(), export.key()));
        persistIndexes();
    }

    /** Asks the next tick to re-check every store at once (after an override or a failed publication). */
    void requestBackfill() {
        lastBackfillAt.set(Long.MIN_VALUE / 2);
    }

    /**
     * Periodic work: exports checkpoints whose advance is L1-stable, releases lapsed leases, and runs backfill at most
     * every {@value #BACKFILL_INTERVAL_MS} ms.
     */
    void tick(long stableAnchoredHeight) {
        for (CheckpointJob job : List.copyOf(checkpoints.values())) {
            if (!job.lease.active() && job.state != Checkpoint.State.READY) {
                job.fail("its export lease lapsed (more than two checkpoint intervals)");
            } else if (job.state == Checkpoint.State.LEASED && job.height <= stableAnchoredHeight) {
                job.start();
            }
        }
        long now = clock.getAsLong();
        long last = lastBackfillAt.get();
        if (now - last >= BACKFILL_INTERVAL_MS && lastBackfillAt.compareAndSet(last, now)
                && backfillRunning.compareAndSet(false, true)) {
            background.execute(() -> {
                try {
                    backfill();
                } catch (RuntimeException failure) {
                    log.warn("App-chain '{}': publication backfill failed (errorType={})", chainId,
                            failure.getClass().getSimpleName());
                } finally {
                    backfillRunning.set(false);
                }
            });
        }
    }

    /**
     * Re-publishes every recorded change set to every writable store that lacks it, from this node's own spool
     * (re-exported when the spool lost it), and recomputes the backfill flags.
     */
    void backfill() {
        List<Recorded> entries;
        synchronized (this) {
            entries = List.copyOf(recorded);
        }
        boolean pending = false;
        boolean lagging = false;
        for (Recorded entry : entries) {
            Set<String> readable = new LinkedHashSet<>();
            Path source = null;
            for (PublicationStores.Target target : stores.targets()) {
                if (readsBack(target, entry.key, entry.digest)) {
                    readable.add(target.alias());
                    continue;
                }
                if (!target.store().canWrite()) {
                    continue;
                }
                if (source == null) {
                    source = source(entry);
                }
                if (source == null) {
                    continue;
                }
                try {
                    target.store().put(entry.key, source, entry.digest.contentHash(), entry.digest.size(),
                            entry.digest.cid());
                    if (readsBack(target, entry.key, entry.digest)) {
                        readable.add(target.alias());
                    }
                } catch (IOException | RuntimeException failure) {
                    // stays pending
                }
            }
            long counted = stores.targets().stream().filter(target -> readable.contains(target.alias()))
                    .filter(target -> !mainnet || !target.file())
                    .map(PublicationStores.Target::targetId).distinct().count();
            if (counted < minRetrievable) {
                pending = true;
            }
            if (stores.targets().stream().anyMatch(target -> target.config().independent()
                    && !readable.contains(target.alias()))) {
                lagging = true;
            }
        }
        if (pending != backfillPending || lagging != independentLagging) {
            log.warn("App-chain '{}': publication backfill pending={}, independent store lagging={}", chainId,
                    pending, lagging);
        }
        backfillPending = pending;
        independentLagging = lagging;
    }

    private Path source(Recorded entry) {
        Export export = exports.get(entry.key);
        if (export != null && Files.isRegularFile(export.file())) {
            return export.file();
        }
        try {
            Export again = exportChangeSet(entry.base, entry.target);
            return again.digest().sameBytes(entry.digest) ? again.file() : null;
        } catch (IOException | RuntimeException notRetained) {
            // The heights are no longer retained here: fetch verified bytes from a store that has them.
            for (PublicationStores.Target target : stores.targets()) {
                try {
                    Optional<InputStream> opened = target.store().open(entry.key, Optional.of(entry.digest.cid()),
                            entry.digest.size() + 1);
                    if (opened.isEmpty()) {
                        continue;
                    }
                    Path file = spoolFile(entry.key);
                    try (InputStream in = opened.get()) {
                        Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
                    }
                    try (InputStream check = Files.newInputStream(file)) {
                        if (ObjectDigest.of(check, entry.digest.size()).sameBytes(entry.digest)) {
                            return file;
                        }
                    }
                    Files.deleteIfExists(file);
                } catch (IOException | RuntimeException unavailable) {
                    // try the next store
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ status

    AnchorPublicationStatus status(OptionalLong overrideUntilMs) {
        return new AnchorPublicationStatus(backfillPending, independentLagging, overrideUntilMs);
    }

    Map<String, Object> statusMap() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("lastPublishedMs", lastPublishedMs);
        status.put("changeSetBytes", lastChangeSetBytes);
        status.put("backfillPending", backfillPending);
        status.put("independentStoreLagging", independentLagging);
        Map<String, Object> up = new LinkedHashMap<>();
        stores.targets().forEach(target -> up.put(target.alias(), storeUp.getOrDefault(target.alias(), true)));
        status.put("storeUp", up);
        if (!cidMismatches.isEmpty()) {
            status.put("cidMismatch", List.copyOf(cidMismatches));
        }
        Point latest = attested;
        if (latest != null) {
            status.put("attestedCheckpointHeight", latest.height());
        }
        List<Map<String, Object>> views = new ArrayList<>();
        checkpoints.values().forEach(job -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("height", job.height);
            view.put("state", job.state.name());
            views.add(view);
        });
        status.put("checkpoints", views);
        return status;
    }

    boolean backfillPending() {
        return backfillPending;
    }

    boolean independentLagging() {
        return independentLagging;
    }

    @Override
    public void close() {
        if (background instanceof ExecutorService service) {
            service.shutdownNow();
        }
        checkpoints.values().forEach(job -> job.lease.close());
        checkpoints.clear();
        stores.close();
    }

    // ------------------------------------------------------------------ internals

    private Path spoolFile(String key) {
        return spool.resolve(key.replace('/', '_'));
    }

    private record Recorded(Point base, Point target, ObjectDigest digest, String key) {
    }

    private final class CheckpointJob {
        final long height;
        final byte[] root;
        final StateExporter.Lease lease;
        volatile Checkpoint.State state = Checkpoint.State.LEASED;
        volatile CheckpointManifest manifest;

        CheckpointJob(long height, byte[] root, StateExporter.Lease lease) {
            this.height = height;
            this.root = root;
            this.lease = lease;
        }

        Checkpoint view() {
            return new Checkpoint(height, root.clone(), state, manifest);
        }

        synchronized void start() {
            if (state != Checkpoint.State.LEASED) {
                return;
            }
            state = Checkpoint.State.EXPORTING;
            background.execute(this::run);
        }

        void fail(String reason) {
            if (state == Checkpoint.State.FAILED) {
                return;
            }
            state = Checkpoint.State.FAILED;
            lease.close();
            log.warn("App-chain '{}': checkpoint at height {} skipped: {}", chainId, height, reason);
        }

        private void run() {
            try {
                Map<Integer, Path> parts = new LinkedHashMap<>();
                String rootHex = HEX.formatHex(root);
                CheckpointManifest written = exporter.writeCheckpoint(identity, rules, lease, root, index -> {
                    Path part = spool.resolve("cp-" + rootHex + "-part-" + index);
                    parts.put(index, part);
                    return new BufferedOutputStream(Files.newOutputStream(part));
                });
                Path manifestFile = spool.resolve("cp-" + rootHex + "-manifest");
                Files.write(manifestFile, written.encode());
                List<CheckpointManifest.PartRef> refs = written.parts();
                boolean leads = checkpointLeader;
                boolean ok = true;
                if (leads || mirror) {
                    ok = publishObject(PublicationKeys.manifest(identity, root), manifestFile, written.digest());
                    for (int i = 0; ok && i < refs.size(); i++) {
                        ok = publishObject(PublicationKeys.part(identity, root, i), parts.get(i),
                                refs.get(i).digest());
                    }
                }
                manifest = written;
                if (!ok && leads) {
                    fail("fewer than min-retrievable stores serve it");
                    return;
                }
                if (!ok) {
                    log.warn("App-chain '{}': mirroring the checkpoint at height {} reached fewer than"
                            + " min-retrievable stores; backfill retries", chainId, height);
                }
                state = Checkpoint.State.READY;
                lease.close();
                log.info("App-chain '{}': checkpoint at height {} exported, published and read back ({} parts)",
                        chainId, height, refs.size());
            } catch (IOException | RuntimeException failure) {
                fail("its export failed (" + failure.getClass().getSimpleName() + ")");
            }
        }

        private boolean publishObject(String key, Path file, ObjectDigest digest) {
            Export object = new Export(null, null, digest, file, key);
            return publish(object, true).counted() >= minRetrievable;
        }
    }

    // ------------------------------------------------------------------ persistence

    private synchronized void loadIndexes() {
        try {
            Path attestedFile = spool.resolve(ATTESTED);
            if (Files.isRegularFile(attestedFile)) {
                String[] fields = Files.readString(attestedFile, StandardCharsets.US_ASCII).trim().split(" ");
                if (fields.length == 2) {
                    attested = new Point(Long.parseLong(fields[0]), HEX.parseHex(fields[1]));
                }
            }
            Path index = spool.resolve(INDEX);
            if (Files.isRegularFile(index)) {
                for (String line : Files.readAllLines(index, StandardCharsets.US_ASCII)) {
                    String[] f = line.trim().split(" ");
                    if (f.length != 7) {
                        continue;
                    }
                    Point base = new Point(Long.parseLong(f[0]), HEX.parseHex(f[1]));
                    Point target = new Point(Long.parseLong(f[2]), HEX.parseHex(f[3]));
                    ObjectDigest digest = new ObjectDigest(HEX.parseHex(f[4]), Long.parseLong(f[5]),
                            HEX.parseHex(f[6]));
                    recorded.add(new Recorded(base, target, digest,
                            PublicationKeys.changeSet(identity, base.root(), target.root())));
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            log.warn("App-chain '{}': the publication spool index is unreadable; backfill starts empty (errorType={})",
                    chainId, unreadable.getClass().getSimpleName());
            recorded.clear();
        }
    }

    private void persistIndexes() {
        try {
            StringBuilder lines = new StringBuilder();
            for (Recorded entry : recorded) {
                lines.append(entry.base.height()).append(' ').append(entry.base.hex()).append(' ')
                        .append(entry.target.height()).append(' ').append(entry.target.hex()).append(' ')
                        .append(HEX.formatHex(entry.digest.contentHash())).append(' ').append(entry.digest.size())
                        .append(' ').append(HEX.formatHex(entry.digest.cid())).append('\n');
            }
            write(spool.resolve(INDEX), lines.toString());
            Point latest = attested;
            if (latest != null) {
                write(spool.resolve(ATTESTED), latest.height() + " " + latest.hex() + "\n");
            }
        } catch (IOException failure) {
            log.warn("App-chain '{}': the publication spool index could not be written (errorType={})", chainId,
                    failure.getClass().getSimpleName());
        }
    }

    private void write(Path file, String content) throws IOException {
        Path temporary = Files.createTempFile(spool, "index-", ".part");
        Files.writeString(temporary, content, StandardCharsets.US_ASCII);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    static boolean zeroRoot(byte[] root) {
        return Arrays.equals(root, ZERO_ROOT);
    }
}
