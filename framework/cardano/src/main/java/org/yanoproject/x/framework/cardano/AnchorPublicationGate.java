package org.yanoproject.x.framework.cardano;

import org.slf4j.Logger;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationStatus;
import org.yanoproject.x.framework.publication.ObjectDigest;
import org.yanoproject.x.framework.publication.PublicationFormat;
import org.yanoproject.x.framework.publication.PublicationPointerV1;
import org.yanoproject.x.framework.cardano.StatePublicationWorker.Export;
import org.yanoproject.x.framework.cardano.StatePublicationWorker.Point;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * The anchor's publish-before-anchoring rules (ADR-059 D8g §7, design §5): target selection on the leader and the
 * sign-time check on every co-signing member. It runs inside {@link ScriptAnchorService} and drives the
 * {@link StatePublicationWorker}; it never blocks the anchor lock: every export, write and read runs on its executor,
 * and a member that has not finished answers PENDING (no signature) and is asked again by the leader's next nudge.
 *
 * <p><b>Leader (D1, G1, trigger c).</b> One pinned target until its advance is L1-confirmed or abandoned after
 * {@code 2 × verify-timeout-ms}. The target is the machine's hint (the resume height) when it names one, else the tip,
 * capped at {@value #STEP_CAP_BYTES} bytes: when the change set to it is larger, the leader interpolates
 * {@code base + span × cap / size × 0.8}, measures that height once, and halves the distance to the base on a miss.
 * The leader anchors only a target it published and read back from {@code min-retrievable} stores; meanwhile, and
 * after a failed round, the anchor service sends pure heartbeats.</p>
 *
 * <p><b>Members (option B, D4).</b> A member compares the pointer with its own change set (hash, size, base and
 * CIDs): a mismatch is REFUSED ({@code PUBLICATION_MISMATCH}), recomputed every time. Then it reads the change set
 * from {@code min-retrievable} distinct stores, its own mirror included. Only VERIFIED is cached; a failed read stays
 * PENDING with a backoff from 30 s doubling to 5 min.</p>
 *
 * <p><b>Attestation (G8).</b> The leader attaches a checkpoint attestation only after its own publication and read-back
 * of that checkpoint, only to change sets of at most 64 MiB that are not catch-up steps, only in the first two rounds
 * of a target, and gives the checkpoint up after three targets. A member signs field 7 only when it names its own
 * export; a member with no export and no way to make one records {@code NO_EXPORT} and does not sign.</p>
 *
 * <p><b>Override (design A.6).</b> A per-member, persisted, time-boxed (at most 24 h) floor of one store, never zero,
 * and only for a pointer that matches the member's own change set. Every overridden signature is logged.</p>
 */
final class AnchorPublicationGate implements AutoCloseable {
    /** G1: the leader's step cap; members check only the 4 GiB format limit. */
    static final long STEP_CAP_BYTES = 1L << 30;
    /** G8: field 7 only on change sets of at most this size. */
    static final long ATTESTATION_MAX_CHANGE_SET_BYTES = 64L << 20;
    static final int ATTESTATION_ROUNDS_PER_TARGET = 2;
    static final int ATTESTATION_MAX_TARGETS = 3;
    static final long BACKOFF_MIN_MS = 30_000;
    static final long BACKOFF_MAX_MS = 300_000;
    static final long OVERRIDE_MAX_MS = 24L * 60 * 60 * 1000;
    static final String META_OVERRIDE_UNTIL = "anchor_publication_override_until_ms";
    static final String META_OVERRIDE_REASON = "anchor_publication_override_reason";
    private static final int MAX_CACHED = 256;
    private static final HexFormat HEX = HexFormat.of();

    /** Durable node-local meta (the ledger's), for the override. */
    interface Meta {
        long getLong(String key, long fallback);

        byte[] getBytes(String key);

        void put(Map<String, Long> longs, Map<String, byte[]> bytes);
    }

    enum Verdict { SIGN, PENDING, REFUSED, NO_EXPORT }

    /** A member's answer, with a reason for refusals and local reasons. */
    record Check(Verdict verdict, String reason) {
        static Check sign() {
            return new Check(Verdict.SIGN, "");
        }

        static Check pending(String reason) {
            return new Check(Verdict.PENDING, reason);
        }
    }

    /** A published target the leader may anchor. */
    record Ready(Point base, Point target, Export export, boolean catchUp) {
    }

    private final String chainId;
    private final StatePublicationWorker worker;
    private final AnchorPublicationSettings settings;
    private final Executor executor;
    private final LongSupplier clock;
    private final LongFunction<byte[]> rootAt;
    private final Meta meta;
    private final Logger log;
    private final long stepCapBytes;

    // leader
    private volatile Pinned pinned;
    private volatile boolean lastRoundFailed;
    private volatile byte[] previousHash;
    private volatile byte[] previousTargetRoot;
    private volatile AttestationPlan attestation;
    private final AtomicLong publicationFailures = new AtomicLong();
    /** Advances whose pointer carried field 7, by target height: confirmed means attested. */
    private final Map<Long, Point> attestingByHeight = new ConcurrentHashMap<>();

    // member
    private final Map<String, MemberJob> jobs = new ConcurrentHashMap<>();
    private final Map<String, Boolean> verified = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_CACHED;
                }
            });
    private final Map<String, Long> checkpointHeights = new ConcurrentHashMap<>();
    private volatile String lastRefusal;
    private volatile String lastNoExport;
    private final AtomicLong mismatches = new AtomicLong();
    private final AtomicLong overriddenSignatures = new AtomicLong();

    AnchorPublicationGate(String chainId, StatePublicationWorker worker, AnchorPublicationSettings settings,
                          Executor executor, LongSupplier clock, LongFunction<byte[]> rootAt,
                          Meta meta, Logger log) {
        this(chainId, worker, settings, executor, clock, rootAt, meta, log, STEP_CAP_BYTES);
    }

    AnchorPublicationGate(String chainId, StatePublicationWorker worker, AnchorPublicationSettings settings,
                          Executor executor, LongSupplier clock, LongFunction<byte[]> rootAt,
                          Meta meta, Logger log, long stepCapBytes) {
        this.chainId = Objects.requireNonNull(chainId, "chainId");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.rootAt = Objects.requireNonNull(rootAt, "rootAt");
        this.meta = Objects.requireNonNull(meta, "meta");
        this.log = Objects.requireNonNull(log, "log");
        if (stepCapBytes < 1) {
            throw new IllegalArgumentException("step cap");
        }
        this.stepCapBytes = stepCapBytes;
    }

    StatePublicationWorker worker() {
        return worker;
    }

    // ================================================================== leader

    /**
     * The leader's published target, or empty while none is ready. Pins a new target when none is pinned and
     * {@code due}; keeps a pinned one until it is anchored or abandoned (D1); re-bases it when the spent anchor
     * changed underneath (an L1 rollback of the base).
     */
    Optional<Ready> leaderTarget(Point spent, long anchoredHeight, long tip, boolean due, OptionalLong hint) {
        long now = clock.getAsLong();
        Pinned current = pinned;
        if (current != null) {
            if (anchoredHeight >= current.target.height()) {
                pinned = null;
                current = null;
            } else if (now - current.pinnedAt > 2 * settings.verifyTimeoutMs()) {
                log.warn("App-chain '{}': pinned anchor target {} abandoned after 2 x verify-timeout-ms", chainId,
                        current.target.height());
                pinned = null;
                current = null;
            } else if (spent.height() != current.base.height() || !Arrays.equals(spent.root(),
                    current.base.root())) {
                if (spent.height() < current.target.height()) {
                    log.warn("App-chain '{}': the spent anchor moved; re-publishing target {} against the new base"
                            + " {}", chainId, current.target.height(), spent.height());
                    current = new Pinned(spent, current.target, current.catchUp, current.pinnedAt, true);
                    pinned = current;
                    start(current);
                } else {
                    pinned = null;
                    current = null;
                }
            }
        }
        if (current == null) {
            if (!due || tip <= spent.height()) {
                return Optional.empty();
            }
            long goal = hint.isPresent() && hint.getAsLong() > spent.height() && hint.getAsLong() <= tip
                    ? hint.getAsLong() : tip;
            byte[] root = rootAt.apply(goal);
            if (root == null) {
                return Optional.empty();
            }
            current = new Pinned(spent, new Point(goal, root), false, now, false);
            pinned = current;
            lastRoundFailed = false;
            start(current);
        } else if (current.state == State.FAILED && now >= current.nextAttemptAt) {
            start(current);
        }
        Pinned ready = pinned;
        return ready != null && ready.state == State.READY
                ? Optional.of(new Ready(ready.base, ready.target, ready.export, ready.catchUp)) : Optional.empty();
    }

    /** The pinned target, for status and tests. */
    Optional<Point> pinnedTarget() {
        Pinned current = pinned;
        return current == null ? Optional.empty() : Optional.of(current.target);
    }

    private void start(Pinned job) {
        synchronized (job) {
            if (job.state == State.WORKING || job.state == State.READY) {
                return;
            }
            job.state = State.WORKING;
        }
        executor.execute(() -> runLeaderJob(job));
    }

    private void runLeaderJob(Pinned job) {
        try {
            if (!job.sized) {
                Point target = stepTarget(job.base, job.target);
                job.catchUp = job.catchUp || target.height() != job.target.height();
                job.target = target;
                job.sized = true;
            }
            Export export = job.export != null && job.export.base().height() == job.base.height()
                    ? job.export : worker.exportChangeSet(job.base, job.target);
            if (export.digest().size() > PublicationFormat.MAX_OBJECT_BYTES) {
                throw new IllegalStateException("the change set exceeds the 4 GiB format limit");
            }
            job.export = export;
            if (worker.checkpointRoot(job.base.height(), job.target.height())) {
                worker.leaseCheckpoint(job.target.height(), job.target.root());
            }
            StatePublicationWorker.Readback readback = worker.publish(export, true);
            int required = effectiveMinRetrievable();
            if (readback.counted() >= required) {
                worker.record(export);
                job.state = State.READY;
                job.failures = 0;
                log.info("App-chain '{}': change set {}..{} ({} bytes) published and read back from {} stores",
                        chainId, job.base.height(), job.target.height(), export.digest().size(), readback.counted());
            } else {
                failed(job, "read back from " + readback.counted() + " of " + required + " required stores");
            }
        } catch (Exception failure) {
            failed(job, failure.getClass().getSimpleName());
        }
    }

    private void failed(Pinned job, String reason) {
        job.failures++;
        job.nextAttemptAt = clock.getAsLong() + backoff(job.failures);
        job.state = State.FAILED;
        publicationFailures.incrementAndGet();
        worker.requestBackfill();
        log.warn("App-chain '{}': publication of anchor target {} failed ({}); heartbeats continue", chainId,
                job.target.height(), reason);
    }

    /**
     * G1: the highest-fitting target is not needed, only one that fits. Interpolates once from the size of the change
     * set to the goal, measures that height, and halves the distance to the base on a miss; a single block is the
     * floor (bounded by the 4 GiB format limit).
     */
    Point stepTarget(Point base, Point goal) {
        long size = worker.changeSetSize(base, goal);
        if (size <= stepCapBytes) {
            return goal;
        }
        long span = goal.height() - base.height();
        long height = base.height() + Math.max(1, (long) (span * ((double) stepCapBytes / size) * 0.8));
        while (true) {
            Point candidate = point(height);
            if (height == base.height() + 1 || worker.changeSetSize(base, candidate) <= stepCapBytes) {
                log.warn("App-chain '{}': the change set to {} is {} bytes, over the step cap; catching up to {} first",
                        chainId, goal.height(), size, height);
                return candidate;
            }
            height = base.height() + Math.max(1, (height - base.height()) / 2);
        }
    }

    private Point point(long height) {
        byte[] root = rootAt.apply(height);
        if (root == null) {
            throw new IllegalStateException("no committed block at height " + height);
        }
        return new Point(height, root);
    }

    /**
     * The pointer of one co-sign round for {@code ready}. Field 7 follows G8: only a checkpoint the leader published
     * and read back, only for a change set of at most 64 MiB that is not a catch-up step, only in the first two rounds
     * of a target, and at most three targets per checkpoint.
     */
    PublicationPointerV1 pointerForRound(Ready ready) {
        PublicationPointerV1 pointer = PublicationPointerV1.of(ready.export().digest(), ready.base().root(),
                worker.anyIpfs());
        byte[] previous = previousHash;
        byte[] previousRoot = previousTargetRoot;
        if (previous != null && previousRoot != null && Arrays.equals(previousRoot, ready.base().root())) {
            pointer = pointer.withPreviousHash(previous);
        }
        Optional<StatePublicationWorker.Checkpoint> checkpoint = worker.newestReadyCheckpoint();
        if (checkpoint.isEmpty()) {
            return pointer;
        }
        AttestationPlan plan = attestation;
        if (plan == null || !Arrays.equals(plan.root, checkpoint.get().root())) {
            plan = new AttestationPlan(checkpoint.get().root(), checkpoint.get().height());
            attestation = plan;
        }
        if (plan.givenUp || ready.catchUp()
                || ready.export().digest().size() > ATTESTATION_MAX_CHANGE_SET_BYTES) {
            return pointer;
        }
        if (plan.targetHeight != ready.target().height()) {
            plan.targetHeight = ready.target().height();
            plan.targets++;
            plan.rounds = 0;
            if (plan.targets > ATTESTATION_MAX_TARGETS) {
                plan.givenUp = true;
                log.warn("App-chain '{}': checkpoint at height {} was not attested within {} targets; given up, the"
                        + " next checkpoint supersedes it", chainId, plan.height, ATTESTATION_MAX_TARGETS);
                return pointer;
            }
        }
        if (plan.rounds >= ATTESTATION_ROUNDS_PER_TARGET) {
            return pointer;
        }
        plan.rounds++;
        attestingByHeight.put(ready.target().height(), new Point(plan.height, plan.root));
        return pointer.withAttestation(PublicationPointerV1.Attestation.of(checkpoint.get().manifest()));
    }

    /** A target round ended below threshold: the next due anchor may be a heartbeat. */
    void roundFailed() {
        lastRoundFailed = true;
    }

    boolean lastRoundFailed() {
        return lastRoundFailed;
    }

    void heartbeatSent() {
        lastRoundFailed = false;
    }

    // ================================================================== member

    /**
     * {@code verifyAdvance} passed for the non-heartbeat advance from {@code spentHeight} to {@code target}: a
     * checkpoint root is leased now (G10), so its export survives pruning until it is L1-stable.
     */
    void advanceVerified(long spentHeight, Point target) {
        if (worker.checkpointRoot(spentHeight, target.height())) {
            checkpointHeights.put(target.hex(), target.height());
            worker.leaseCheckpoint(target.height(), target.root());
        }
    }

    /**
     * The sign-time check of a non-heartbeat advance (option B). The pointer's base already equals the spent anchor's
     * root (the caller checks it with the auxiliary-data rules).
     */
    Check check(Point spent, Point target, PublicationPointerV1 pointer) {
        String key = worker.identity().namespaceHex() + ":" + spent.hex() + "-" + target.hex();
        MemberJob job = jobs.computeIfAbsent(key, ignored -> new MemberJob(spent, target));
        if (job.export == null) {
            if (clock.getAsLong() >= job.nextAttemptAt) {
                runMember(job);
            }
            if (job.export == null) {
                return Check.pending("own change set " + (job.running ? "being exported" : "not exported yet"));
            }
        }
        ObjectDigest own = job.export.digest();
        if (!pointer.names(own) || !Arrays.equals(pointer.baseRoot(), spent.root())) {
            return refused("PUBLICATION_MISMATCH: the pointer names other bytes than this member's own change set");
        }
        for (byte[] cid : pointer.cids()) {
            if (!Arrays.equals(cid, own.cid())) {
                return refused("PUBLICATION_MISMATCH: the pointer's CID differs from this member's in-house CID");
            }
        }
        Optional<PublicationPointerV1.Attestation> attested = pointer.attestation();
        if (attested.isPresent()) {
            Check attestationCheck = checkAttestation(attested.get());
            if (attestationCheck.verdict() != Verdict.SIGN) {
                return attestationCheck;
            }
        }
        String verifiedKey = key + ":" + HEX.formatHex(own.contentHash());
        boolean overridden = false;
        if (!verified.containsKey(verifiedKey)) {
            int required = effectiveMinRetrievable();
            if (job.lastCounted < required) {
                if (!job.running && clock.getAsLong() >= job.nextAttemptAt) {
                    runMember(job);
                }
                if (job.lastCounted < required) {
                    return Check.pending("read back from " + job.lastCounted + " of " + required + " stores");
                }
            }
            overridden = job.lastCounted < settings.minRetrievable();
            if (!overridden) {
                verified.put(verifiedKey, Boolean.TRUE);
            }
        }
        if (overridden) {
            overriddenSignatures.incrementAndGet();
            worker.requestBackfill();
            log.warn("App-chain '{}': signing anchor target {} under the publication override (read back from {}"
                    + " store, override until {})", chainId, target.height(), job.lastCounted, overrideUntil());
        }
        worker.record(job.export);
        return Check.sign();
    }

    private void runMember(MemberJob job) {
        synchronized (job) {
            if (job.running) {
                return;
            }
            job.running = true;
        }
        executor.execute(() -> {
            try {
                if (job.export == null) {
                    job.export = worker.exportChangeSet(job.base, job.target);
                }
                StatePublicationWorker.Readback readback = worker.publish(job.export, settings.mirror());
                job.lastCounted = readback.counted();
                if (readback.counted() < effectiveMinRetrievable()) {
                    job.failures++;
                    job.nextAttemptAt = clock.getAsLong() + backoff(job.failures);
                } else {
                    job.failures = 0;
                }
            } catch (Exception failure) {
                job.failures++;
                job.nextAttemptAt = clock.getAsLong() + backoff(job.failures);
                log.warn("App-chain '{}': own change set {}..{} unavailable (errorType={})", chainId,
                        job.base.height(), job.target.height(), failure.getClass().getSimpleName());
            } finally {
                job.running = false;
            }
        });
    }

    private Check checkAttestation(PublicationPointerV1.Attestation attestation) {
        byte[] root = attestation.root();
        Optional<StatePublicationWorker.Checkpoint> own = worker.checkpoint(root);
        if (own.isEmpty()) {
            return noExport("no lease or record of the attested checkpoint " + HEX.formatHex(root));
        }
        return switch (own.get().state()) {
            case READY -> PublicationPointerV1.Attestation.of(own.get().manifest()).equals(attestation)
                    ? Check.sign()
                    : refused("PUBLICATION_MISMATCH: the attested checkpoint manifest differs from this member's"
                    + " own export");
            case LEASED -> {
                worker.exportCheckpointNow(root);
                Optional<StatePublicationWorker.Checkpoint> now = worker.checkpoint(root);
                if (now.isPresent() && now.get().state() == StatePublicationWorker.Checkpoint.State.READY) {
                    yield PublicationPointerV1.Attestation.of(now.get().manifest()).equals(attestation)
                            ? Check.sign() : refused("PUBLICATION_MISMATCH: the attested checkpoint manifest"
                            + " differs from this member's own export");
                }
                yield Check.pending("own checkpoint export started");
            }
            case EXPORTING -> Check.pending("own checkpoint export running");
            case FAILED -> noExport("this member cannot export the attested checkpoint at height "
                    + own.get().height());
        };
    }

    private Check refused(String reason) {
        mismatches.incrementAndGet();
        lastRefusal = reason;
        log.warn("App-chain '{}': co-sign refused: {}", chainId, reason);
        return new Check(Verdict.REFUSED, reason);
    }

    private Check noExport(String reason) {
        lastNoExport = reason;
        log.warn("App-chain '{}': NO_EXPORT (no signature): {}", chainId, reason);
        return new Check(Verdict.NO_EXPORT, reason);
    }

    // ================================================================== confirmations, override, status

    /** An advance to {@code height} with {@code root} is L1-confirmed (leader or follower). */
    void anchored(long height, byte[] root) {
        Point checkpoint = attestingByHeight.remove(height);
        if (checkpoint != null) {
            worker.checkpointAttested(checkpoint.height(), checkpoint.root());
            AttestationPlan plan = attestation;
            if (plan != null && Arrays.equals(plan.root, checkpoint.root())) {
                attestation = null;
            }
        }
        attestingByHeight.keySet().removeIf(pending -> pending <= height);
        Pinned current = pinned;
        if (current != null && current.export != null && current.target.height() == height) {
            previousHash = current.export.digest().contentHash();
            previousTargetRoot = current.target.root();
        }
        jobs.values().removeIf(job -> job.target.height() <= height);
    }

    /** A member signed an advance whose pointer carried field 7: its confirmation attests the checkpoint. */
    void signedAttestation(long targetHeight, PublicationPointerV1.Attestation attested) {
        Long height = checkpointHeights.get(HEX.formatHex(attested.root()));
        if (height != null) {
            attestingByHeight.put(targetHeight, new Point(height, attested.root()));
        }
    }

    int effectiveMinRetrievable() {
        return overrideUntil().isPresent() ? 1 : settings.minRetrievable();
    }

    OptionalLong overrideUntil() {
        long until = meta.getLong(META_OVERRIDE_UNTIL, 0L);
        return until > clock.getAsLong() ? OptionalLong.of(until) : OptionalLong.empty();
    }

    /** Sets this member's override (design A.6): at most 24 h ahead, a reason required, replaces any earlier one. */
    void setOverride(long untilMs, String reason) {
        long now = clock.getAsLong();
        if (untilMs <= now || untilMs > now + OVERRIDE_MAX_MS) {
            throw new IllegalArgumentException("untilMs must be in the next 24 hours");
        }
        if (reason == null || reason.isBlank() || reason.length() > 256) {
            throw new IllegalArgumentException("a reason of at most 256 characters is required");
        }
        meta.put(Map.of(META_OVERRIDE_UNTIL, untilMs),
                Map.of(META_OVERRIDE_REASON, reason.trim().getBytes(StandardCharsets.UTF_8)));
        worker.requestBackfill();
        log.warn("App-chain '{}': publication override set until {}: min-retrievable is 1 for this member"
                + " (reason: {})", chainId, untilMs, reason.trim());
    }

    boolean clearOverride() {
        boolean active = overrideUntil().isPresent();
        meta.put(Map.of(META_OVERRIDE_UNTIL, 0L), Map.of(META_OVERRIDE_REASON, new byte[0]));
        worker.requestBackfill();
        log.warn("App-chain '{}': publication override cleared", chainId);
        return active;
    }

    AnchorPublicationStatus status() {
        return worker.status(overrideUntil());
    }

    Map<String, Object> statusMap() {
        Map<String, Object> status = new LinkedHashMap<>(worker.statusMap());
        status.put("minRetrievable", settings.minRetrievable());
        status.put("effectiveMinRetrievable", effectiveMinRetrievable());
        overrideUntil().ifPresent(until -> {
            status.put("overrideActive", true);
            status.put("overrideUntilMs", until);
            byte[] reason = meta.getBytes(META_OVERRIDE_REASON);
            if (reason != null && reason.length > 0) {
                status.put("overrideReason", new String(reason, StandardCharsets.UTF_8));
            }
        });
        status.put("overriddenSignatures", overriddenSignatures.get());
        status.put("publicationMismatches", mismatches.get());
        status.put("publicationFailures", publicationFailures.get());
        Pinned current = pinned;
        if (current != null) {
            status.put("targetHeight", current.target.height());
            status.put("targetState", current.state.name());
            status.put("targetCatchUp", current.catchUp);
        }
        String refusal = lastRefusal;
        if (refusal != null) {
            status.put("lastPublicationRefusal", refusal);
        }
        String noExport = lastNoExport;
        if (noExport != null) {
            status.put("lastNoExport", noExport);
        }
        return status;
    }

    void tick(long stableAnchoredHeight) {
        worker.tick(stableAnchoredHeight);
    }

    @Override
    public void close() {
        if (executor instanceof ExecutorService service) {
            service.shutdownNow();
        }
        worker.close();
    }

    static long backoff(int failures) {
        long delay = BACKOFF_MIN_MS;
        for (int i = 1; i < failures && delay < BACKOFF_MAX_MS; i++) {
            delay *= 2;
        }
        return Math.min(delay, BACKOFF_MAX_MS);
    }

    private enum State { NEW, WORKING, READY, FAILED }

    private static final class Pinned {
        final Point base;
        volatile Point target;
        volatile boolean catchUp;
        final long pinnedAt;
        volatile boolean sized;
        volatile Export export;
        volatile State state = State.NEW;
        volatile int failures;
        volatile long nextAttemptAt;

        Pinned(Point base, Point target, boolean catchUp, long pinnedAt, boolean sized) {
            this.base = base;
            this.target = target;
            this.catchUp = catchUp;
            this.pinnedAt = pinnedAt;
            this.sized = sized;
        }
    }

    private static final class MemberJob {
        final Point base;
        final Point target;
        volatile Export export;
        volatile boolean running;
        volatile int lastCounted;
        volatile int failures;
        volatile long nextAttemptAt;

        MemberJob(Point base, Point target) {
            this.base = base;
            this.target = target;
        }
    }

    private static final class AttestationPlan {
        final byte[] root;
        final long height;
        long targetHeight = -1;
        int targets;
        int rounds;
        boolean givenUp;

        AttestationPlan(byte[] root, long height) {
            this.root = root;
            this.height = height;
        }
    }
}
