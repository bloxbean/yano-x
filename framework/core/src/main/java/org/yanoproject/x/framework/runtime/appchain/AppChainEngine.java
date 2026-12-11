package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.model.AppMessage;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.rocksdb.WriteBatch;
import org.slf4j.Logger;
import org.yanoproject.runtime.util.LifecycleFailures;
import org.yanoproject.x.framework.api.appchain.AdmissionContext;
import org.yanoproject.x.framework.api.appchain.AppBlock;
import org.yanoproject.x.framework.api.appchain.AppBlockExecutionContext;
import org.yanoproject.x.framework.api.appchain.AppChainConfig;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfile;
import org.yanoproject.x.framework.api.appchain.AppChainConsensusProfileCommitment;
import org.yanoproject.x.framework.api.appchain.AppChainInfo;
import org.yanoproject.x.framework.api.appchain.AppChainMembershipEpoch;
import org.yanoproject.x.framework.api.appchain.AppLedgerOperatingProfile;
import org.yanoproject.x.framework.api.appchain.AppStateMachine;
import org.yanoproject.x.framework.api.appchain.AppStateReader;
import org.yanoproject.x.framework.api.appchain.AppStateWriter;
import org.yanoproject.x.framework.api.appchain.FinalityCert;
import org.yanoproject.x.framework.api.appchain.SequencedL1Observation;
import org.yanoproject.x.framework.api.appchain.codec.AppBlockCodec;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusContext;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusDigests;
import org.yanoproject.x.framework.api.appchain.consensus.ConsensusQuorum;
import org.yanoproject.x.framework.api.appchain.effects.FxResultBody;
import org.yanoproject.x.framework.api.appchain.l1view.L1Observation;
import org.yanoproject.x.framework.api.appchain.observation.ObservationTopics;
import org.yanoproject.x.framework.api.appchain.sequencer.SequencerMode;
import org.yanoproject.x.framework.api.appchain.signer.SignerProvider;
import org.yanoproject.x.framework.api.appchain.membership.MembershipHandoff;
import org.yanoproject.x.framework.api.appchain.snapshot.AuthenticatedSnapshotPage;
import org.yanoproject.x.framework.api.appchain.snapshot.SnapshotDescriptorV1;
import org.yanoproject.x.framework.api.appchain.state.AuthenticatedStateBackend;
import org.yanoproject.x.framework.api.appchain.state.CandidateState;
import org.yanoproject.x.framework.api.appchain.state.StateCommitmentIdentity;
import org.yanoproject.x.framework.api.appchain.state.StateProof;
import org.yanoproject.x.framework.api.appchain.topics.TopicChainSettings;
import org.yanoproject.x.framework.api.appchain.topics.TopicKeys;
import org.yanoproject.x.framework.api.appchain.topics.TopicState;
import org.yanoproject.x.framework.api.appchain.topics.TopicWire;
import org.yanoproject.x.framework.api.appchain.topics.TopicWireCodec;
import org.yanoproject.x.framework.api.appchain.topics.TopicWriteRules;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * ADR-036 two-phase app-chain consensus engine. Members independently execute
 * proposals, persist per-view prepare locks, form PreparedQC and commit quorums,
 * and recover through quorum-certified higher views. The engine is a serial
 * event loop and commits each finalized block, state root, and framework
 * cursor update in one RocksDB batch.
 *
 * <p>Public for the optional Cardano module within this framework release.
 * This is an implementation collaboration surface, not the Yano Host API
 * or a plugin extension contract.</p>
 */
public final class AppChainEngine implements AutoCloseable {

    /** Bound plugin-controlled exception metadata before it reaches operator logs. */
    private static final int MAX_CALLBACK_FAILURE_TYPE_CHARS = 256;

    private final AppChainConfig config;
    private final AppLedgerStore ledger;
    private final AppMsgPool pool;
    private final AppStateMachine stateMachine;
    private final SignerProvider signer;
    private final MemberGroup group;
    private final SequencerMode sequencerMode;
    private final long roundTimeoutMs;
    private final int timeoutMaxExponent;
    private final long maxFutureViewLead;
    /** Page size of the startup scan of this member's own timeout records at the open height. */
    private static final int TIMEOUT_SCAN_PAGE_SIZE = 1_024;
    /** ADR app-layer/039 D12: how far a fresh proposal's timestamp may lead the voter's clock. */
    private final long maxForwardSkewMs;
    /** ADR-059 framework addition 8: how far a fresh proposal's timestamp may trail the clock; 0 = off. */
    private final long maxBackwardSkewMs;
    /** Wall clock for block timestamps and the D12 forward bound (replaceable in tests). */
    private volatile LongSupplier wallClock = System::currentTimeMillis;
    /** Node-local: start the next block as soon as one commits while messages wait in the pool. */
    static final String PROPOSE_ON_COMMIT_SETTING = "block.propose-on-commit";
    /**
     * Node-local: earliest a block proposed on commit may follow its parent's timestamp. Unset means
     * {@code block.interval-ms}; 0 proposes at once. The fixed tick does not read it.
     */
    static final String MIN_INTERVAL_SETTING = "block.min-interval-ms";
    static final long MAX_MIN_INTERVAL_MS = 600_000;
    /** Proposals for the height after the round in flight that one member holds at most. */
    private static final int MAX_NEXT_HEIGHT_PROPOSALS = 8;
    /**
     * ADR-070 D13, node-local, leader side: {@code full} (the default) sends today's full-body proposal; {@code compact}
     * sends {@code ~consensus/propose-compact}. Every node accepts both formats at all times (I12); switch to
     * {@code compact} only after every node runs a build that accepts it.
     */
    static final String PROPOSAL_FORMAT_SETTING = "block.proposal-format";
    /** ADR-070 D8, node-local, member side: the gossip wait W, in percent of the round timeout (default 25). */
    static final String GOSSIP_WAIT_PERCENT_SETTING = "block.compact.gossip-wait-percent";
    static final int DEFAULT_GOSSIP_WAIT_PERCENT = 25;
    /** ADR-070: how often a member looks again for the bodies a rebuild still misses. */
    private static final long REBUILD_POLL_MS = 50;
    /** ADR-070 I11: need-full answers remembered, so each (height, view, block) is answered at most once. */
    private static final int MAX_NEED_FULL_ANSWERS = 64;
    /** ADR-070 D13: this node sends compact proposals when it leads. */
    private final boolean compactProposals;
    /** ADR-070 D8: the gossip wait W in percent of the round timeout. */
    private final int gossipWaitPercent;
    /** ADR-070 D14: compact-proposal counters, read from any thread. */
    private final CompactProposalMetrics compactMetrics = new CompactProposalMetrics();
    /**
     * ADR-070 D4, engine thread: the open height's compact proposal this member is rebuilding or has rebuilt; at most
     * one per {@code (height, view)}. Null when none.
     */
    private CompactRound compactRound;
    /** ADR-070 D8 and I10, engine thread: the {@code (height, view, block)} keys this member sent need-full for. */
    private final Set<String> needFullSent = new LinkedHashSet<>();
    /** ADR-070 D8 and I11, engine thread: the {@code (height, view, block)} keys this proposer answered. */
    private final Set<String> needFullAnswered = new LinkedHashSet<>();
    private final boolean proposeOnCommit;
    private final long minIntervalMs;
    /** ADR-069 D10: node-local, read at start, excluded from every digest (off, shadow, leader or full). */
    private final BlockSpeculation speculation;
    /**
     * ADR-069 D8: the execution lane, one thread ({@code app-chain-exec-<chain>}) that runs at most one speculative
     * execution at a time; null while {@code block.speculation} is {@code off}. The engine thread never executes while
     * the lane does (I6): before any engine-thread execution it discards the held speculation, which waits for the
     * lane. In M2 the lane always runs the plain serial apply path (see {@link #executeSpeculation}).
     */
    private final ExecutorService lane;
    /** ADR-069 D11: speculation counters, read from any thread. */
    private final SpeculationMetrics speculationMetrics = new SpeculationMetrics();
    /** ADR-069 D2 start barrier {@code fast-commit} (r9): speculate only while the commit round-trip is the longer. */
    private volatile FastCommitGate fastCommitGate = new FastCommitGate();
    /** ADR-069 D9: set when a divergence stops speculation on this node until it restarts. */
    private volatile boolean speculationTripped;
    /**
     * Engine thread: the speculative child of the open round's block, or of the block that just committed and whose
     * child is not yet published (depth 1, D2). Null when none is held.
     */
    private HeldSpeculation heldSpeculation;
    /** The engine's event-loop thread, once created. */
    private volatile Thread engineThread;
    /** Lane tasks not yet discarded or taken, so a stopping engine finishes those the lane dropped (D3a rule 4). */
    private final Set<SpeculativeTask<AppliedBlock>> laneTasks = ConcurrentHashMap.newKeySet();
    /**
     * ADR-069 D6c, engine thread: a member's pre-executions of the next leader's early blocks, by height (at most one
     * per height and two in all). Each is bound to its exact inputs and consumed on first use.
     */
    private final TreeMap<Long, PreExecution> preExecutions = new TreeMap<>();
    /** ADR-069 D6b, engine thread: prepare votes for a block this node holds before its round opens. */
    private final NextHeightPrepareBuffer prepareBuffer = new NextHeightPrepareBuffer();
    /** Engine thread: ids of #155-held proposals released at the last commit, not yet seen to open a round (D11). */
    private final Set<String> releasedHeldProposals = new HashSet<>();
    /** Engine thread: proposals deferred so far, so a proposal handler can tell a deferral from a rejection. */
    private long proposalDeferrals;
    /**
     * ADR-069 D6b, engine thread: the certificate notice of a block this node holds at the height after its next one
     * (its announced block, or a held early proposal), handled again once its parent commits here; or of a held block
     * at the next height whose round has not opened yet, handled again once that round opens. With a threshold
     * below the membership the other members can finalize that block before this node has committed its parent; their
     * commit votes are then lost to it, and this notice is what lets it commit without a view timeout.
     */
    private AppMessage heldCertNotice;
    /** Engine thread: the {@code height:hash} of a publication record whose serial re-execution failed (D6a rule 4). */
    private String unpublishableRecord = "";
    /** Engine thread: the {@code height:reason} of the last unpublishable publication record logged. */
    private String unpublishableRecordLogged = "";
    /** Height at which this proposer last logged that its own clock trails a fresh block's stamp; -1 = none. */
    private long clockBehindLoggedHeight = -1;
    /** Partial rounds observed competing with our lock (008.2 §0 residual case). */
    private final java.util.concurrent.atomic.AtomicLong splitVotesObserved =
            new java.util.concurrent.atomic.AtomicLong();
    /** Proposals rejected for exceeding block.max-bytes (block-bytes fix). */
    private final java.util.concurrent.atomic.AtomicLong oversizedProposalsRejected =
            new java.util.concurrent.atomic.AtomicLong();
    private final int maxBlockMessages;
    private final long maxBlockBytes;
    private final long proposalMaxBytes;
    private final EffectsSettings effectsSettings;
    private final ConsensusProfileGuard consensusProfileGuard;
    private final StateCommitmentGuard stateCommitmentGuard;
    private final AuthenticatedStateBackend stateBackend;
    private final SystemInputKernel systemInputKernel;
    private final java.util.Optional<AuthenticatedSnapshotRuntime> authenticatedSnapshots;
    private final FxKernel.FxReader fxReader;
    private final ObservationKernel.Reader observationReader;
    private final int maxObservationTicks;
    private final Supplier<WriteBatch> writeBatchFactory;
    /** Sends a body on a system topic to the group (via the subsystem's diffusion). */
    private final BiFunction<String, byte[], AppMessage> broadcast;
    private final Logger log;

    private final ScheduledExecutorService executor;
    /**
     * Terminal engine-lifetime signal. Unlike {@link #close()}, this does not
     * complete until the serial event loop has stopped and its staged round
     * has been discarded. Callers that own the ledger/plugin classloader use
     * this as the safe teardown fence.
     */
    private final CompletableFuture<Void> closeCompletion = new CompletableFuture<>();
    private final Object closeLock = new Object();
    private boolean closeStarted;

    /** In-flight round at height tip+1 (proposer and follower views). */
    private PendingRound pendingRound;

    private volatile BiConsumer<AppBlock, byte[]> onBlockFinalized;
    /** Mutations that must share the exact finalized-block RocksDB batch. */
    private volatile BiConsumer<AppBlock, WriteBatch> blockCommitHook = (block, batch) -> { };
    private volatile Consumer<AppBlock> blockInFlightHook = block -> { };
    /** Called once a round's prepared QC is durable, with whether the round re-proposes a recovered value. */
    private volatile BiConsumer<AppBlock, Boolean> blockPreparedHook = (block, recoveredValue) -> { };
    private volatile BiConsumer<AppBlock, AppStateWriter> frameworkStateHook =
            (block, state) -> { };
    /** Stable L1 reference for proposals; null supplier or null value = no L1 ref (zeros). */
    private volatile Supplier<L1Ref> l1RefSupplier;
    /** Follower-side check of a proposed L1 ref against this node's own L1 view (I1.3). */
    private volatile L1RefValidator l1RefValidator;
    /** Follower-side check of proposed ~l1/* observations (008.4 I3.2); null = accept. */
    private volatile ObservationValidator observationValidator;
    /** Durable system inputs selected ahead of the ordinary, expiring message pool. */
    private volatile MandatoryInputProvider mandatoryInputProvider = reference -> List.of();
    /** Read-only: a mandatory input is due at or below a stable slot (ADR-069 D6a record path). */
    private volatile LongPredicate mandatoryInputDue = slot -> false;
    /** Locally ready certified results; optional and never a follower completeness rule. */
    private volatile ObservationResultInputProvider observationResultInputProvider =
            (height, limit) -> List.of();
    /** Complete-prefix check; unlike per-item validation this detects omission. */
    private volatile ObservationPrefixValidator observationPrefixValidator;
    private volatile Consumer<AppMessage> unencodableMandatoryInputHandler = ignored -> { };
    /** Height-specific identity committed by every v3 proposal. */
    private volatile LongFunction<byte[]> consensusContextProvider = height -> new byte[32];
    private long currentView;
    private byte[] currentJustification = new byte[0];
    private long heightStartedAt = System.currentTimeMillis();
    /** When this non-leader first saw non-pool work (a lock, a peer's timeout, system inputs); -1 while none. */
    private long otherWorkObservedAt = -1;
    /** When this non-leader first saw pooled messages; -1 while its pool is empty. */
    private long poolWorkObservedAt = -1;
    /** When this member last sent its own timeout vote, for re-gossip until the view installs. */
    private long ownTimeoutSentAt;
    /** When this member last re-sent its installed NewView in reply to a stale timeout. */
    private long newViewResentAt;
    /** The (height, view) whose missing prepared value was last logged, so the leader logs it once per view. */
    private String missingPreparedValueLogged = "";
    /**
     * The (height, view) whose recovered value failed locally at this leader (re-execution to another state root, or
     * an execution failure). The leader does not retry it every tick; it times out like a follower.
     */
    private String faultedRecoveredValue = "";
    /** The height whose undecodable vote-lock envelope was last logged. */
    private long undecodableLockLogged = -1;
    /** The height whose undecodable stored prepared value was last logged. */
    private long undecodablePreparedValueLogged = -1;
    /**
     * The height the view state above (view, justification, timeout votes, deferrals, round start) belongs to.
     * It trails the durable tip only when a commit failed after its durable write; see reconcileWithDurableTip.
     */
    private long viewHeight;
    private boolean ownTimeoutVoteRestoreChecked;
    private final Map<Long, Map<String, CertifiedConsensusCodec.SignedTimeout>> timeoutVotes =
            new HashMap<>();
    private final Set<String> finalityResponses = new HashSet<>();
    /** Fail-closed readiness gate for deterministic external inputs used while voting. */
    private volatile BooleanSupplier votingHealth = () -> true;
    /**
     * ADR-068 D7 cutover target tip {@code T} and its block hash. Until its own tip reaches {@code T}, this member
     * sends no proposal, re-proposal, vote, prepared certificate, timeout or NewView; it reaches {@code T} by
     * certified catch-up only. Zero for a chain created on this version.
     */
    private volatile long cutoverTargetHeight;
    private volatile byte[] cutoverTargetHash = new byte[0];
    /** ADR-068 D7: the one legacy height above {@code T}, and its re-proposal body bound {@code P + R(n) + 64}. */
    private volatile long legacyHeight;
    private volatile long legacyReproposeMaxBytes;
    /** ADR-068 D7: the membership after {@code T} the cutover checked; empty for a chain created on this version. */
    private volatile Set<String> membersAfterTarget = Set.of();
    private volatile int thresholdAfterTarget;
    /** Engine thread: the cutover gate has opened (tip at or above T, on T's hash, D11 floor holds). */
    private boolean cutoverGateOpen = true;
    /** Engine thread: why the gate stays closed at or above T, logged once; null while it can still open. */
    private String cutoverHalt;
    /**
     * True while ready system inputs (stable L1 observations, certified observation results) await a block. Reads
     * only: it must never build, sign or sequence an input. Consulted by a non-leader's round timer.
     */
    private volatile BooleanSupplier systemWorkProbe = () -> false;
    /** Proposals deferred because their l1-ref is ahead of the local L1 view: id → first deferral time. */
    private final Map<String, Long> deferredProposals = new HashMap<>();
    /**
     * Proposals for the height after the one this member has not committed yet, handled again as soon as it commits
     * (the bounded deferral retry stays the fallback). Holds at most {@link #MAX_NEXT_HEIGHT_PROPOSALS}.
     */
    private final Map<String, HeldProposal> nextHeightProposals = new LinkedHashMap<>();

    /** A #155-held proposal, with its block hash and parent hash (ADR-069 D6b, D6c). */
    private record HeldProposal(long height, AppMessage envelope, byte[] blockHash, byte[] prevHash) {
    }

    public record L1Ref(long slot, byte[] blockHash) {
    }

    /** Verdict of checking a proposed (slot, hash) against the local L1 view. */
    public enum L1RefVerdict {
        /** Present in the local stable window with the same hash. */
        OK,
        /** Slot known locally with a DIFFERENT hash, or in-window slot absent — fabricated/rolled-back ref. */
        MISMATCH,
        /** Beyond the local view (or not yet deep enough) — retry after the local L1 advances. */
        AHEAD,
        /** Older than the local window (restart) — fall back to monotonicity only. */
        UNKNOWN
    }

    interface L1RefValidator {
        L1RefVerdict check(long slot, byte[] blockHash);
    }

    /**
     * Follower-side check of one proposed {@code ~l1/*} observation message
     * against this node's own recomputed observations (008.4 I3.2). Same
     * verdict semantics as {@link L1RefValidator}.
     */
    public interface ObservationValidator {
        L1RefVerdict check(SequencedL1Observation observation, boolean historicalCatchUp);
    }

    public interface MandatoryInputProvider {
        List<AppMessage> inputs(L1Ref reference);
    }

    interface ObservationResultInputProvider {
        List<AppMessage> inputs(long candidateHeight, int limit);
    }

    public interface ObservationPrefixValidator {
        /**
         * @param certifiedValue true for a re-proposal of exact QC-certified bytes (ADR-068 D3): completeness is not
         *                       re-run, included observations are judged at the block's own L1 reference, and
         *                       UNKNOWN is acceptable
         */
        L1RefVerdict check(AppBlockExecutionContext executionContext, boolean certifiedValue);
    }

    void setL1RefSupplier(Supplier<L1Ref> supplier) {
        this.l1RefSupplier = supplier;
    }

    void setL1RefValidator(L1RefValidator validator) {
        this.l1RefValidator = validator;
    }

    public void setObservationValidator(ObservationValidator validator) {
        this.observationValidator = validator;
    }

    public void setMandatoryInputProvider(MandatoryInputProvider provider) {
        this.mandatoryInputProvider = Objects.requireNonNull(provider, "provider");
    }

    /**
     * ADR-069 D6a on the record path: true when a mandatory L1 input is due at or below the given stable slot, read
     * without draining (the members' completeness rule for a block at that L1 reference). Reads only.
     */
    public void setMandatoryInputDue(LongPredicate dueAtOrBelow) {
        this.mandatoryInputDue = Objects.requireNonNull(dueAtOrBelow, "dueAtOrBelow");
    }

    void setObservationResultInputProvider(ObservationResultInputProvider provider) {
        this.observationResultInputProvider = Objects.requireNonNull(provider, "provider");
    }

    public void setObservationPrefixValidator(ObservationPrefixValidator validator) {
        this.observationPrefixValidator = validator;
    }

    public void setUnencodableMandatoryInputHandler(Consumer<AppMessage> handler) {
        this.unencodableMandatoryInputHandler = Objects.requireNonNull(handler, "handler");
    }

    public void setConsensusContextProvider(LongFunction<byte[]> provider) {
        this.consensusContextProvider = Objects.requireNonNull(provider, "provider");
    }

    public byte[] configuredConsensusContextDigest(long height, byte[] observerProfileDigest) {
        return consensusContextDigest(config, group, stateBackend.identity().genesisId(),
                consensusProfileGuard.profile(), observerProfileDigest,
                systemInputKernel.observationProfileDigest(), height);
    }

    /**
     * The consensus context digest of {@code height}: the membership epoch and threshold in effect at
     * that height, the genesis id and the consensus, observer and observation profiles. The engine and
     * the startup tip check both use this one computation, so a header is judged by the same rule live,
     * in catch-up and at startup.
     */
    static byte[] consensusContextDigest(AppChainConfig config, MemberGroup group, byte[] genesisId,
                                         AppChainConsensusProfile consensusProfile,
                                         byte[] observerProfileDigest, byte[] observationProfileDigest,
                                         long height) {
        MemberGroup.Epoch epoch = group.epochAt(height);
        List<byte[]> members = epoch.members().stream()
                .sorted()
                .map(HexUtil::decodeHexString)
                .toList();
        ConsensusQuorum quorum = new ConsensusQuorum(epoch.members().size(),
                epoch.threshold(), MemberGroup.maxByzantineMembers(config));
        return AppLedgerOperatingProfile.from(config.pluginSettings()).bindContext(new ConsensusContext(3,
                config.chainId(), genesisId, height, quorum, members,
                AppChainConsensusProfileCommitment.digest(consensusProfile),
                observerProfileDigest, observationProfileDigest).digest());
    }

    public void setVotingHealth(BooleanSupplier votingHealth) {
        this.votingHealth = Objects.requireNonNull(votingHealth, "votingHealth");
    }

    /**
     * ADR-068 D7: bind this engine to the cutover marker beside its store, before the first tick or message. With a
     * target {@code T > 0}, voting stays disabled until the member's own tip is {@code T} and the block there has
     * the agreed hash, and the D11 floor holds for the membership in effect after it. A legacy height (the one
     * prepared value the old build left at {@code T + 1}) admits its re-proposal up to {@code legacyMaxBytes}.
     */
    void setCutover(long targetHeight, byte[] targetHash, long legacyHeight, long legacyMaxBytes) {
        setCutover(targetHeight, targetHash, legacyHeight, legacyMaxBytes, Set.of(), 0);
    }

    /**
     * As {@link #setCutover(long, byte[], long, long)}, with the membership after {@code T} the cutover checked. The
     * gate does not open while the membership in effect after {@code T} differs from it.
     */
    void setCutover(long targetHeight, byte[] targetHash, long legacyHeight, long legacyMaxBytes,
                    Set<String> membersAfter, int thresholdAfter) {
        if (targetHeight < 0 || legacyHeight < 0 || legacyMaxBytes < 0
                || legacyHeight > 0 && legacyHeight != targetHeight + 1) {
            throw new IllegalArgumentException("Invalid cutover target");
        }
        Set<String> expectedMembers = Set.copyOf(membersAfter);
        executor.execute(() -> {
            cutoverTargetHeight = targetHeight;
            cutoverTargetHash = targetHash == null ? new byte[0] : targetHash.clone();
            this.legacyHeight = legacyHeight;
            legacyReproposeMaxBytes = legacyMaxBytes;
            membersAfterTarget = expectedMembers;
            thresholdAfterTarget = thresholdAfter;
            cutoverGateOpen = targetHeight == 0;
            cutoverHalt = null;
        });
    }

    /**
     * ADR-068 D7/D11 gate on every vote this member could send: open once its tip has reached the cutover target
     * {@code T}, the block at {@code T} carries the agreed hash, and the reserve floor holds for the membership in
     * effect after the tip and for every scheduled epoch. Engine thread only.
     */
    private boolean votingAllowed() {
        if (cutoverGateOpen) {
            return true;
        }
        long tip = ledger.tipHeight();
        if (tip < cutoverTargetHeight || cutoverHalt != null) {
            return false;
        }
        byte[] atTarget = ledger.block(cutoverTargetHeight).map(AppBlockCodec::blockHash).orElse(null);
        String halt = null;
        if (!Arrays.equals(atTarget, cutoverTargetHash)) {
            halt = "the block at the cutover target height " + cutoverTargetHeight
                    + " is not the agreed target block";
        } else if (!membersAfterTarget.isEmpty()
                && (!membersAfterTarget.equals(group.membersAt(cutoverTargetHeight + 1))
                || thresholdAfterTarget != group.thresholdAt(cutoverTargetHeight + 1))) {
            halt = "the membership in effect after the cutover target height " + cutoverTargetHeight
                    + " is not the one the cutover checked";
        } else {
            halt = floorViolationFrom(config, group, tip + 1);
            if (halt == null) {
                halt = pendingHandoffFloorViolation(config, governance);
            }
        }
        if (halt != null) {
            cutoverHalt = halt;
            log.error("App-chain '{}': voting stays disabled at the cutover target: {}", config.chainId(), halt);
            return false;
        }
        cutoverGateOpen = true;
        log.info("App-chain '{}': reached the cutover target height {}; voting enabled", config.chainId(),
                cutoverTargetHeight);
        return true;
    }

    /**
     * ADR-068 D11 floor for the membership of a pending anchor handoff (ADR-059 D8b), or null when it holds or none is
     * pending. A handoff committed before the cutover activates later without a floor check, so the cutover plan
     * halts on it and the voting gate stays closed: the operator withdraws it with a governed handoff cancel first.
     */
    static String pendingHandoffFloorViolation(AppChainConfig config, GovernedMembership governance) {
        MembershipHandoff handoff = governance != null ? governance.pendingHandoff().orElse(null) : null;
        if (handoff == null) {
            return null;
        }
        String violation = reserveFloorViolation(config, handoff.members().size());
        return violation == null ? null : pendingHandoffHalt(violation, handoff.committedHeight());
    }

    /** The halt for a pending anchor handoff whose membership breaks the D11 floor. */
    static String pendingHandoffHalt(String violation, long committedHeight) {
        return violation + " (the membership of the anchor handoff committed at height " + committedHeight
                + " and still pending, which would activate without a floor check): withdraw it with a governed "
                + "handoff cancel before the cutover";
    }

    /**
     * ADR-068 D11 floor for the membership in effect at {@code height} and every epoch scheduled after it, or null
     * when it holds for all of them.
     */
    static String floorViolationFrom(AppChainConfig config, MemberGroup group, long height) {
        MemberGroup.Epoch inEffect = group.epochAt(height);
        for (MemberGroup.Epoch epoch : group.history()) {
            if (epoch == inEffect || epoch.fromHeight() > height) {
                String violation = reserveFloorViolation(config, epoch.members().size());
                if (violation != null) {
                    return violation + " (membership from height " + Math.max(epoch.fromHeight(), height) + ")";
                }
            }
        }
        return null;
    }

    public void setSystemWorkProbe(BooleanSupplier probe) {
        this.systemWorkProbe = Objects.requireNonNull(probe, "probe");
    }

    public void setBlockCommitHook(BiConsumer<AppBlock, WriteBatch> hook) {
        this.blockCommitHook = Objects.requireNonNull(hook, "hook");
    }

    public void setBlockInFlightHook(Consumer<AppBlock> hook) {
        this.blockInFlightHook = Objects.requireNonNull(hook, "hook");
    }

    public void setBlockPreparedHook(BiConsumer<AppBlock, Boolean> hook) {
        this.blockPreparedHook = Objects.requireNonNull(hook, "hook");
    }

    public void setFrameworkStateHook(BiConsumer<AppBlock, AppStateWriter> hook) {
        this.frameworkStateHook = Objects.requireNonNull(hook, "hook");
    }

    AuthenticatedSnapshotPage
    authenticatedSnapshots(String seriesId, String cursor, int limit) {
        return authenticatedSnapshots.map(runtime -> runtime.list(
                seriesId, cursor, limit, ledger.tipHeight())).orElseThrow(() ->
                new UnsupportedOperationException("Authenticated snapshot catalog is unavailable"));
    }

    Optional<SnapshotDescriptorV1>
    authenticatedSnapshot(String seriesId, long sequence) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.descriptor(
                seriesId, sequence, ledger.tipHeight()));
    }

    Optional<SnapshotDescriptorV1>
    authenticatedSnapshotForAdmin(String seriesId, long sequence) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.descriptorForAdmin(
                seriesId, sequence, ledger.tipHeight()));
    }

    Optional<StateProof>
    authenticatedSnapshotStateProof(
            SnapshotDescriptorV1 descriptor,
            byte[] key) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.stateProof(descriptor, key));
    }

    <T> T withAuthenticatedSnapshotProofPermit(Supplier<T> operation) {
        return authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).withProofPermit(operation);
    }

    Optional<StateProof>
    authenticatedSnapshotStateProofAdmitted(
            SnapshotDescriptorV1 descriptor,
            byte[] key) {
        return authenticatedSnapshots.flatMap(runtime -> runtime.stateProofAdmitted(descriptor, key));
    }

    Map<String, Object> authenticatedSnapshotStatus() {
        return authenticatedSnapshots.map(runtime -> runtime.status(ledger.tipHeight()))
                .orElse(Map.of("enabled", false));
    }

    public void markAuthenticatedSnapshotsDisputed(String reason) {
        authenticatedSnapshots.ifPresent(runtime -> runtime.markDisputed(reason));
    }

    Optional<SnapshotDescriptorV1>
    authenticatedSnapshotRetentionCandidate() {
        return authenticatedSnapshots.flatMap(runtime -> runtime.retentionCandidate(ledger.tipHeight()));
    }

    AuthenticatedSnapshotRuntime authenticatedSnapshotRuntime() {
        return authenticatedSnapshots.orElse(null);
    }

    java.nio.file.Path archiveAuthenticatedSnapshot(
            SnapshotDescriptorV1 descriptor,
            String archivePath) {
        return authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).archive(descriptor, archivePath);
    }

    void restoreAuthenticatedSnapshot(
            SnapshotDescriptorV1 descriptor,
            String archivePath) {
        authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).restore(descriptor, archivePath);
    }

    int evictAuthenticatedSnapshot(
            SnapshotDescriptorV1 descriptor) {
        return authenticatedSnapshots.orElseThrow(() -> new UnsupportedOperationException(
                "Authenticated snapshots are disabled")).evict(descriptor);
    }

    AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log) {
        this(config, ledger, pool, stateMachine, signer, group, sequencerMode,
                roundTimeoutMs, maxBlockMessages, maxBlockBytes, broadcast, log,
                WriteBatch::new, resolveConsensus(config));
    }

    /** Normal runtime path verifies the provider context and kernel use one effective profile. */
    AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log,
                   EffectsSettings providerEffectsSettings,
                   AppChainConsensusProfile providerProfile) {
        this(config, ledger, pool, stateMachine, signer, group, sequencerMode,
                roundTimeoutMs, maxBlockMessages, maxBlockBytes, broadcast, log,
                WriteBatch::new, resolveConsensus(
                        config, providerEffectsSettings, providerProfile));
    }

    private static ResolvedConsensus resolveConsensus(AppChainConfig config) {
        EffectsSettings settings = EffectsSettings.from(config);
        return new ResolvedConsensus(settings, settings.consensusProfile(config));
    }

    private static ResolvedConsensus resolveConsensus(
            AppChainConfig config,
            EffectsSettings providerEffectsSettings,
            AppChainConsensusProfile providerProfile) {
        Objects.requireNonNull(providerEffectsSettings, "providerEffectsSettings");
        AppChainConsensusProfile normalized = providerEffectsSettings.consensusProfile(config);
        if (!normalized.equals(providerProfile)) {
            throw new IllegalArgumentException(
                    "state-machine context and kernel consensus profiles differ");
        }
        return new ResolvedConsensus(providerEffectsSettings, providerProfile);
    }

    private record ResolvedConsensus(
            EffectsSettings settings, AppChainConsensusProfile profile) {
    }

    /** Package-private batch factory seam for native-resource ownership regressions. */
    AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log,
                   Supplier<WriteBatch> writeBatchFactory) {
        this(config, ledger, pool, stateMachine, signer, group, sequencerMode,
                roundTimeoutMs, maxBlockMessages, maxBlockBytes, broadcast, log,
                writeBatchFactory, resolveConsensus(config));
    }

    private AppChainEngine(AppChainConfig config,
                   AppLedgerStore ledger,
                   AppMsgPool pool,
                   AppStateMachine stateMachine,
                   SignerProvider signer,
                   MemberGroup group,
                   SequencerMode sequencerMode,
                   long roundTimeoutMs,
                   int maxBlockMessages,
                   long maxBlockBytes,
                   BiFunction<String, byte[], AppMessage> broadcast,
                   Logger log,
                   Supplier<WriteBatch> writeBatchFactory,
                   ResolvedConsensus resolvedConsensus) {
        this.config = config;
        this.ledger = ledger;
        this.pool = pool;
        this.stateMachine = stateMachine;
        this.signer = signer;
        this.group = group;
        this.sequencerMode = sequencerMode;
        this.roundTimeoutMs = roundTimeoutMs;
        this.timeoutMaxExponent = Integer.parseInt(config.pluginSettings().getOrDefault(
                "consensus.timeout-max-exponent", "5"));
        this.maxFutureViewLead = Long.parseLong(config.pluginSettings().getOrDefault(
                "consensus.max-future-view-lead", "8"));
        if (roundTimeoutMs <= 0 || timeoutMaxExponent < 0 || timeoutMaxExponent > 20
                || maxFutureViewLead < 1 || maxFutureViewLead > 64) {
            throw new IllegalArgumentException("Invalid certified-consensus timeout bounds");
        }
        this.proposeOnCommit = parseBooleanSetting(config, PROPOSE_ON_COMMIT_SETTING, true);
        String minInterval = config.pluginSettings().get(MIN_INTERVAL_SETTING);
        if (minInterval == null || minInterval.isBlank()) {
            this.minIntervalMs = config.blockIntervalMs(); // the derived default follows the interval, however long
        } else {
            this.minIntervalMs = Long.parseLong(minInterval.trim());
            if (minIntervalMs < 0 || minIntervalMs > MAX_MIN_INTERVAL_MS) {
                throw new IllegalArgumentException(MIN_INTERVAL_SETTING + " must be 0.." + MAX_MIN_INTERVAL_MS);
            }
        }
        this.maxBlockMessages = maxBlockMessages;
        this.maxBlockBytes = maxBlockBytes;
        this.proposalMaxBytes = maxBlockBytes - config.finalityCertHeadroomBytes();
        if (proposalMaxBytes <= 0) {
            throw new IllegalArgumentException("block.max-bytes leaves no room for a v1 finality cert");
        }
        this.broadcast = broadcast;
        this.log = log;
        this.writeBatchFactory = Objects.requireNonNull(writeBatchFactory, "writeBatchFactory");
        this.effectsSettings = resolvedConsensus.settings();
        this.maxForwardSkewMs = resolvedConsensus.profile().blockMaxForwardSkewMs();
        this.maxBackwardSkewMs = resolvedConsensus.profile().blockMaxBackwardSkewMs();
        this.speculation = BlockSpeculation.fromSettings(config.pluginSettings(), proposeOnCommit,
                maxBackwardSkewMs);
        this.compactProposals = parseProposalFormat(config);
        this.gossipWaitPercent = parseGossipWaitPercent(config);
        this.consensusProfileGuard = new ConsensusProfileGuard(
                resolvedConsensus.profile());
        this.consensusProfileGuard.verifyRetained(ledger, config.chainId());
        this.stateBackend = ledger.stateBackend();
        this.stateCommitmentGuard = new StateCommitmentGuard(stateBackend.identity());
        this.stateCommitmentGuard.verifyRetained(ledger, config.chainId());
        ObservationSettings observationSettings = ObservationSettings.from(config, group);
        ledger.requireObservationLedgerRunnable();
        this.maxObservationTicks = observationSettings.profile().logicalTimeVersion() == 2
                ? observationSettings.profile().maxTicksPerBlock() : 0;
        ObservationProfileGuard observationProfileGuard = new ObservationProfileGuard(
                observationSettings.profile());
        observationProfileGuard.verifyRetained(ledger, config.chainId());
        if (observationSettings.profile().enabled()) {
            ObservationKernel observationKernel = new ObservationKernel(
                    observationSettings.profile(), stateBackend.identity().genesisId(),
                    config.chainId(), AppChainConsensusProfileCommitment.digest(
                    consensusProfileGuard.profile()), MemberGroup.maxByzantineMembers(config),
                    height -> {
                        MemberGroup.Epoch epoch = group.epochAt(height);
                        return new AppChainMembershipEpoch(
                                epoch.fromHeight(), new ArrayList<>(epoch.members()),
                                epoch.threshold());
                    }, observationSettings.verifierRegistry());
            this.systemInputKernel = new SystemInputKernel(effectsSettings,
                    consensusProfileGuard, observationProfileGuard, observationKernel,
                    topicKernel(resolvedConsensus.profile()));
        } else {
            this.systemInputKernel = new SystemInputKernel(effectsSettings,
                    consensusProfileGuard, observationProfileGuard, null,
                    topicKernel(resolvedConsensus.profile()));
        }
        AuthenticatedSnapshotSettings snapshotSettings = AuthenticatedSnapshotSettings.from(config);
        this.authenticatedSnapshots = AuthenticatedSnapshotRuntime.create(
                ledger, stateBackend.identity(), snapshotSettings,
                stateMachine.authenticatedSnapshotSeries(),
                stateMachine.authenticatedSnapshotSourceCommitments(),
                Boolean.parseBoolean(config.pluginSettings().getOrDefault(
                        StateCommitmentIdentity
                                .L1_PROOF_REQUIRED_SETTING, "false")), config.chainId());
        this.fxReader = ledger.fxReader();
        this.observationReader = ledger.observationReader();
        if (!effectsSettings.enabled() && ledger.fxOpenCount() > 0) {
            // One-way switch (ADR-010 F12): the expiry sweep only runs while
            // effects are enabled, so disabling with open effects would strand
            // their buckets forever (sweep reads only bucket(height)).
            throw new IllegalStateException("App-chain '" + config.chainId() + "' has "
                    + ledger.fxOpenCount() + " open effect(s) but effects.enabled=false — "
                    + "effects cannot be disabled once in use");
        }
        stateMachine.init(new CommittedStateReader(), new AppChainInfo(
                config.chainId(), signer.publicKeyHex(), group.size()));
        // Initialize the configured state-machine before acquiring the engine
        // executor. A failed plugin init must not leak an unpublished engine
        // thread from this constructor.
        this.executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "app-chain-engine-" + config.chainId());
            t.setDaemon(true);
            engineThread = t;
            return t;
        }) {
            @Override
            protected void afterExecute(Runnable task, Throwable failure) {
                super.afterExecute(task, failure);
                // ScheduledThreadPoolExecutor wraps even execute(Runnable) in a
                // FutureTask. Without inspecting it, a VM-fatal plugin failure
                // is retained by a discarded Future and never reaches the
                // worker's uncaught-exception path.
                rethrowIfJvmFatal(completedTaskFailure(task, failure));
            }

            @Override
            protected void terminated() {
                try {
                    AppChainEngine.this.finishCloseAfterExecutorTermination();
                } finally {
                    super.terminated();
                }
            }
        };
        // ADR-069 D8: a thread is created only when the first speculative execution is submitted.
        this.lane = speculation.speculates() ? newLane(config.chainId()) : null;
        if (speculation == BlockSpeculation.FULL) {
            log.warn("App-chain '{}': block.speculation=full (ADR-069 M3). Its first release requires at least one "
                    + "member of this chain on block.speculation=leader, a serial verifier that alerts on any "
                    + "state-root mismatch", config.chainId());
        }
        long retainedHeight = ledger.metaLong("consensus_current_height", 0);
        if (retainedHeight == ledger.tipHeight() + 1) {
            currentView = ledger.metaLong("consensus_current_view", 0);
            byte[] justification = ledger.metaBytes("consensus_current_justification");
            currentJustification = justification != null ? justification : new byte[0];
        }
        viewHeight = ledger.tipHeight() + 1;
        restoreTimeoutHighWater(viewHeight);
        if (effectsSettings.enabled()) {
            log.info("App-chain '{}': effects enabled (max-per-block={}, max-payload-bytes={}, "
                    + "default-gate={}, outcome-commitment={})", config.chainId(),
                    effectsSettings.maxPerBlock(), effectsSettings.maxPayloadBytes(),
                    effectsSettings.defaultGate(), effectsSettings.outcomeCommitment());
        }
    }

    void setOnBlockFinalized(BiConsumer<AppBlock, byte[]> callback) {
        this.onBlockFinalized = callback;
    }

    /** ADR-069 D8: the execution lane, one daemon thread with an unbounded queue that holds at most one task. */
    private static ExecutorService newLane(String chainId) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "app-chain-exec-" + chainId);
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Mode-specific observability (window/proposer/etc.). */
    Map<String, Object> sequencerStatus() {
        Map<String, Object> status = new java.util.LinkedHashMap<>(sequencerMode.status());
        // Platform-owned canonical identity. A plugin cannot omit or spoof the
        // selected mode in operational status with its auxiliary status map.
        status.put("mode", sequencerMode.id());
        status.put("consensusProtocol", "certified-v2");
        status.put("currentView", currentView);
        status.put("roundTimeoutMs", currentRoundTimeoutMs());
        status.put("leader", leaderFor(ledger.tipHeight() + 1, currentView));
        status.put("cutoverTargetHeight", cutoverTargetHeight);
        status.put("speculation", speculationStatus());
        status.put("compactProposals", compactMetrics.snapshot(compactProposals ? "compact" : "full"));
        return status;
    }

    /**
     * ADR-069 D11 and D6a rule 8: the speculation counters, and every outstanding publication record above the
     * committed tip. A leader must not be downgraded to a build without ADR-069 while one is outstanding.
     */
    Map<String, Object> speculationStatus() {
        Map<String, Object> status = speculationMetrics.snapshot(speculation.value());
        List<Long> outstanding = new ArrayList<>();
        try {
            long tip = ledger.tipHeight();
            for (String key : ledger.metaKeys(PublicationRecord.KEY_PREFIX)) {
                long height = Long.parseLong(key.substring(PublicationRecord.KEY_PREFIX.length()));
                if (height > tip) {
                    outstanding.add(height);
                }
            }
        } catch (RuntimeException unreadable) {
            status.put("publicationRecordsError", unreadable.getClass().getSimpleName());
        }
        status.put("publicationRecords", List.copyOf(outstanding));
        return status;
    }

    SpeculationMetrics speculationMetrics() {
        return speculationMetrics;
    }

    /** ADR-070 D14: the compact-proposal counters. */
    CompactProposalMetrics compactMetrics() {
        return compactMetrics;
    }

    /** Test seam: the D2 fast-commit barrier's history (engine thread; before the first block in practice). */
    void setFastCommitGate(FastCommitGate gate) {
        executor.execute(() -> fastCommitGate = Objects.requireNonNull(gate, "gate"));
    }

    /**
     * True on this engine's event-loop thread, where finalized-block listeners run. Work that waits for the state
     * backend's write lock must not run there: a speculative child may hold a read stamp that only this thread can
     * release (ADR-069 D3a).
     */
    boolean onEngineThread() {
        return Thread.currentThread() == engineThread;
    }

    long splitVotesObserved() {
        return splitVotesObserved.get();
    }

    long oversizedProposalsRejected() {
        return oversizedProposalsRejected.get();
    }

    long tipHeight() {
        return ledger.tipHeight();
    }

    /** The {@code block.speculation} value this engine started with (ADR-069 D10). */
    BlockSpeculation speculation() {
        return speculation;
    }

    // ------------------------------------------------------------------
    // Entry points (thread-safe: hop onto the engine loop)
    // ------------------------------------------------------------------

    /** Proposer tick: propose the next block if messages are pending and no round is open. */
    void proposeTick() {
        executor.execute(this::doProposeTick);
    }

    /** Inbound consensus message (already envelope-verified + membership-checked). */
    void onConsensusMessage(AppMessage message) {
        executor.execute(() -> doHandleConsensusMessage(message));
    }

    /**
     * Catch-up path (protocol 103): apply already-finalized blocks fetched from
     * a peer. Each block is fully verified — hash chain, proposer, message
     * envelopes, re-executed state root, and the finality certificate — before
     * committing. Invalid blocks stop the batch (fail closed).
     */
    void onCertifiedBlocks(List<byte[]> blockCbors) {
        executor.execute(() -> {
            for (byte[] blockCbor : blockCbors) {
                try {
                    reconcileWithDurableTip();
                    if (blockCbor == null || blockCbor.length == 0
                            || blockCbor.length > config.blockMaxBytes()) {
                        log.warn("Catch-up block exceeds the configured v3 byte profile — "
                                + "stopping batch");
                        return;
                    }
                    AppBlock block = AppBlockCodec.deserializeCanonical(
                            blockCbor, config.blockMaxBytes());
                    if (block.height() <= ledger.tipHeight()) {
                        continue; // already have it
                    }
                    if (!applyCertifiedBlock(block)) {
                        return;
                    }
                } catch (Throwable e) {
                    log.warn("Catch-up block rejected (errorType={})",
                            callbackFailureType(e));
                    rethrowIfJvmFatal(e);
                    return;
                }
            }
        });
    }

    private boolean applyCertifiedBlock(AppBlock block) {
        if (!validBlockProfile(block, "Catch-up block", false)) {
            return false;
        }
        long expectedHeight = ledger.tipHeight() + 1;
        if (block.height() != expectedHeight) {
            log.warn("Catch-up block height {} but expected {} — stopping batch",
                    block.height(), expectedHeight);
            return false;
        }
        if (!Arrays.equals(block.prevHash(), ledger.tipHash())) {
            log.warn("Catch-up block prev-hash mismatch at height {} — rejecting", block.height());
            return false;
        }
        AppBlock parent = tipBlock();
        if (block.timestamp() < timestampOf(parent)) {
            log.warn("Catch-up block timestamp precedes its parent at height {} — rejecting",
                    block.height());
            return false;
        }
        // Certified history is mode-independent (ADR 008.2 §2.4): the threshold
        // cert is the legitimacy proof; the proposer just has to be a member at
        // that height. Live window rules were enforced by the voters back then.
        String catchUpProposerHex = HexUtil.encodeHexString(block.proposer()).toLowerCase(Locale.ROOT);
        if (!group.containsAt(catchUpProposerHex, block.height())) {
            log.warn("Catch-up block proposer is not a member at height {} — rejecting", block.height());
            return false;
        }
        if (!Arrays.equals(block.messagesRoot(), AppBlockCodec.messagesRoot(block.messages()))) {
            log.warn("Catch-up block messages-root mismatch — rejecting");
            return false;
        }
        if (!Arrays.equals(block.consensusContextDigest(),
                consensusContextProvider.apply(block.height()))) {
            log.warn("Catch-up consensus context mismatch at height {} — rejecting",
                    block.height());
            return false;
        }
        if (!validHistoricalJustification(block)) {
            log.warn("Catch-up consensus justification is invalid at height {} — rejecting",
                    block.height());
            return false;
        }
        if (!verifyCatchUpL1Ref(block, parent)) {
            return false;
        }
        // ADR-068 D2: execution never sees the certificate; holders of different certificates for the same block
        // execute it alike.
        AppBlock executionBlock = block.withCert(FinalityCert.empty());
        AppBlockExecutionContext executionContext = executionContext(executionBlock, "Catch-up block");
        if (executionContext == null || !verifyCatchUpObservations(executionContext)) {
            return false;
        }
        Set<AppMessage> signed = signedEnvelopes(block.messages());
        for (AppMessage message : block.messages()) {
            // No TTL check here: these messages were finalized before expiry
            if (!validFinalizedMessageProfile(message)
                    || !message.hasValidMessageId()
                    || !verifyMemberSignature(message, block.height(), signed.contains(message))
                    || !authorizedResultMessage(message)) {
                log.warn("Catch-up block contains an invalid message at height {} — rejecting",
                        block.height());
                return false;
            }
        }
        if (!verifySenderSeqs(block, "Catch-up block")) {
            return false;
        }
        byte[] blockHash = AppBlockCodec.blockHash(block);
        if (!verifyCert(block.cert(), block)) {
            log.warn("Catch-up block cert verification FAILED at height {} — rejecting", block.height());
            return false;
        }

        // A certified block supersedes any local in-flight round at this height. ADR-069 D7 and I7: any speculation
        // is discarded first; certified history always executes serially.
        if (pendingRound != null && pendingRound.block.height() == block.height()) {
            discardRound("catch-up");
        } else if (heldSpeculation != null) {
            discardSpeculation("catch-up", null);
        }

        try (AppliedBlock applied = applyBlock(executionBlock, executionContext)) {
            if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
                log.warn("Catch-up block state-root mismatch at height {} — rejecting", block.height());
                rootMismatchSeen(block, "catch-up block");
                return false;
            }
            ledger.stageFx(applied.batch, block.height(), applied.systemInputs.effects());
            ledger.stageObservations(applied.batch, block.height(), applied.systemInputs.observations());
            ledger.stageOutcomes(applied.batch, block.height(), applied.systemInputs.outcomes());
            blockCommitHook.accept(block, applied.batch);
            ledger.commitBlock(block, blockHash, applied.stateCommit, applied.batch,
                    governanceWrites(block));
        } catch (RuntimeException | Error failure) {
            reconcileAfterFailedCommit(failure);
            throw failure;
        }
        finishHeight(block, blockHash);
        log.info("Catch-up: applied certified block at height {}", block.height());
        return true;
    }

    // ------------------------------------------------------------------
    // Proposer side
    // ------------------------------------------------------------------

    private void doProposeTick() {
        try {
            reconcileWithDurableTip();
            if (!votingAllowed()) {
                discardCommittedParentSpeculation("gates");
                return;
            }
            restoreOwnTimeoutVoteOnce();
            if (!votingHealthy()) {
                discardCommittedParentSpeculation("gates");
                return;
            }
            if (pendingRound != null) {
                if (System.currentTimeMillis() - pendingRound.startedAt > currentRoundTimeoutMs()) {
                    log.warn("App-chain round at height {} view {} timed out ({} of {} prepares)",
                            pendingRound.block.height(), currentView,
                            pendingRound.prepares.size(), group.threshold());
                    broadcastTimeout(pendingRound.block.height(), currentView + 1);
                    return;
                } else {
                    return; // round in flight
                }
            }

            long height = ledger.tipHeight() + 1;

            // Partial-round recovery (ANY member, any mode — ADR 008.2 §2.3):
            // once we voted at this height our one vote is spent; keep
            // re-gossiping the locked original proposal (+ our vote) until it
            // finalizes, and never VOTE for a competing block.
            Optional<AppLedgerStore.PrepareVoteLock> existingLock =
                    ledger.prepareVoteLock(height);
            if (currentView == 0 && existingLock.isPresent() && existingLock.get().view() == 0
                    && publicationRecordNames(height, existingLock.get().blockHash())) {
                // ADR-069 D6a: this leader's own speculative block, locked before a restart. Its record decides:
                // the root and every D6d check again before its stored envelope is sent, or nothing and a timeout.
                proposeUnderPublicationRecord(height);
                return;
            }
            if (existingLock.isPresent() && existingLock.get().view() > currentView) {
                // This member already voted in a later view at this height (its view install was lost, or a resync
                // restored the lock without it). It never leads a fresh value below that view: it times out like a
                // follower until the view catches up, as the follower and re-proposal paths refuse.
                if (System.currentTimeMillis() - heightStartedAt > currentRoundTimeoutMs()) {
                    broadcastTimeout(height, currentView + 1);
                }
                return;
            }
            if (existingLock.isPresent() && existingLock.get().view() == currentView) {
                regossipLockedProposal(height, existingLock.get().blockHash());
                if (System.currentTimeMillis() - heightStartedAt > currentRoundTimeoutMs()) {
                    broadcastTimeout(height, currentView + 1);
                }
                return;
            }

            boolean localLeader = currentView == 0 && usesCustomSequencerMode()
                    ? sequencerMode.shouldProposeNow(height)
                    : signer.publicKeyHex().equalsIgnoreCase(leaderFor(height, currentView));
            AppBlock reproposal = null;
            CertifiedConsensusCodec.QuorumCertificate requiredValue = localLeader ? installedPreparedQc() : null;
            if (requiredValue != null && faultedRecoveredValue.equals(height + ":" + currentView)) {
                localLeader = false; // logged when the fault occurred
            } else if (requiredValue != null) {
                // ADR-068 D3: the new view requires the prepared value, re-proposed with its exact origin bytes. A
                // leader that holds neither the stored value nor its vote-locked proposal never builds a fresh value
                // (every follower would reject it); it times out like a follower instead.
                reproposal = preparedBytes(height, requiredValue);
                if (reproposal == null) {
                    String logged = height + ":" + currentView;
                    if (!logged.equals(missingPreparedValueLogged)) {
                        missingPreparedValueLogged = logged;
                        log.warn("Not proposing at height {} view {}: the new view requires a prepared value this "
                                + "member does not hold", height, currentView);
                    }
                    localLeader = false;
                }
            }
            if (!localLeader) {
                // A leader whose view requires a prepared value it does not hold has work: a quorum prepared that
                // value, so the height is not idle; it times out like a follower and never builds a fresh value.
                followerTimeoutTick(height, existingLock.isPresent() || requiredValue != null);
                return;
            }
            if (reproposal != null) {
                if (!repropose(height, reproposal)
                        && System.currentTimeMillis() - heightStartedAt > currentRoundTimeoutMs()) {
                    broadcastTimeout(height, currentView + 1);
                }
                return;
            }
            if (currentView == 0) {
                // ADR-069 D6a: a publication record naming the committed tip binds this height's view-0 proposal,
                // whatever block.speculation says now.
                if (proposeUnderPublicationRecord(height)) {
                    return;
                }
                // ADR-069 D6 (M2): a speculative child of the block that just committed, if it is still exact.
                if (publishSpeculation(height) != Publication.BUILD_SERIALLY) {
                    return; // published, or a closed gate stops this tick: nothing serial is built or signed
                }
            }

            Supplier<L1Ref> refSupplier = l1RefSupplier;
            L1Ref l1Ref = refSupplier != null ? refSupplier.get() : null;
            // A proposer must satisfy the same mandatory L1-reference rule as
            // its followers before it applies or vote-locks a candidate. A
            // freshly restored node may have app messages ready before its
            // process-local stable-L1 window has refilled. Publishing such a
            // candidate creates a permanently invalid partial-round lock that
            // continues to re-gossip after the L1 window becomes available.
            if (config.l1StabilityDepth() > 0 && l1Ref == null) {
                return;
            }
            byte[] prevHash = ledger.tipHash();
            // The voters' fresh-value forward-skew rule, against this proposer's own clock: a clock that
            // stepped back after stamping the parent must not sign a block its own vote rule would refuse.
            // Checked first, before any input is gathered; the next tick or commit tries again.
            // The parent's timestamp is read once, from ledger metadata, and reused below.
            long parentTimestamp = ledger.tipTimestamp();
            if (parentAheadOfOwnClock(height, wallClock.getAsLong(), parentTimestamp)) {
                return;
            }
            List<AppMessage> mandatoryInputs = List.copyOf(mandatoryInputProvider.inputs(l1Ref));
            int available = Math.max(0, maxBlockMessages - mandatoryInputs.size());
            List<AppMessage> observationResults = List.copyOf(
                    observationResultInputProvider.inputs(height, available));
            if (observationResults.size() > available || observationResults.stream()
                    .anyMatch(message -> !ObservationTopics.RESULT.equals(message.getTopic()))) {
                throw new IllegalStateException(
                        "Observation result provider returned invalid system inputs");
            }
            // D12: never stamp below the parent, or a proposer whose clock
            // trails the parent's would build an invalid block. Stamped after the
            // inputs are gathered (time spent there must not age the block against
            // the voters' backward-skew bound) and before selection, so topic
            // admission judges with the block's own time. The forward rule is
            // checked again with the same sample.
            long now = wallClock.getAsLong();
            if (parentAheadOfOwnClock(height, now, parentTimestamp)) {
                return;
            }
            long timestamp = Math.max(now, parentTimestamp);
            L1Ref ref = l1Ref;
            long serialBuildStart = System.nanoTime();
            List<AppMessage> candidates = withoutFloorBreakingApprovals(height,
                    selectMessages(height, timestamp, mandatoryInputs, observationResults,
                            freshProposalMaxBytes(height)),
                    messages -> buildCandidateBlock(height, prevHash, ref, timestamp, messages));
            if (candidates.isEmpty()) {
                return;
            }
            AppBlock candidate = buildCandidateBlock(height, prevHash, l1Ref, timestamp, candidates);
            // Trim so the serialized block fits the fresh-value limit P - R(n) (ADR-068 D11): its re-proposal,
            // with a NewView of up to R(n) bytes, must still fit the transport. Deferred messages stay pooled for
            // the next block (block-bytes fix).
            long freshLimit = freshProposalMaxBytes(height);
            if (AppBlockCodec.serialize(candidate).length > freshLimit) {
                candidates = fitToBlockBytes(height, prevHash, l1Ref, timestamp,
                        candidates, mandatoryInputs.size(), freshLimit);
                if (candidates.isEmpty()) {
                    log.warn("App-chain '{}': cannot fit even one message under the fresh proposal limit ({}) "
                            + "at height {} — skipping this round", config.chainId(),
                            freshLimit, height);
                    return;
                }
                candidate = buildCandidateBlock(height, prevHash, l1Ref, timestamp, candidates);
            }
            if (AppBlockCodec.serialize(candidate).length > freshLimit) {
                log.error("App-chain '{}' produced a proposal above its v3 byte budget at height {}",
                        config.chainId(), height);
                return;
            }

            AppliedBlock applied = applyBlock(candidate);
            fastCommitGate.recordSerialBuild(System.nanoTime() - serialBuildStart); // D2 fast-commit
            proposeApplied(applied.block, applied, null, false, false);
        } catch (Throwable e) {
            Throwable outcome = discardRoundAfterFailure(e);
            log.error("App-chain propose tick failed (errorType={})",
                    callbackFailureType(outcome));
            rethrowIfJvmFatal(outcome);
        }
    }

    /**
     * The unchanged tail of a fresh proposal (ADR-069 D6, step 2): publish the round, persist the lock, sign the
     * prepare, send the proposal and persist its envelope, then vote. {@code applied} is owned from here on.
     *
     * @param record      the publication record of a speculative or recorded block, or null (D6a)
     * @param recorded    true when {@code record} is already durable: it is not written again, and its stored
     *                    envelope, while unexpired, is re-sent instead of a newly signed one (D6a rule 3)
     * @param speculative true when the block's state root came from the lane, for the D9 recheck of a rejected round
     */
    private boolean proposeApplied(AppBlock block, AppliedBlock applied, PublicationRecord record, boolean recorded,
                                   boolean speculative) {
        long height = block.height();
        byte[] blockHash;
        try {
            blockHash = AppBlockCodec.blockHash(block);
        } catch (Throwable failure) {
            throw closeAppliedAfterFailure(applied, failure);
        }
        PendingRound round = publishPendingRound(block, blockHash, applied, currentView);
        round.proposedHere = true;
        round.speculative = speculative;
        if (!votingAllowed() || !votingHealthy()) {
            // ADR-069 D6d: a gate that closed while the block executed. Nothing is written, locked or signed.
            discardRound("gates");
            return false;
        }
        if (record != null && !recorded) {
            // ADR-069 D6a rule 1: durable before anything is signed or relayed.
            record.writeSync(ledger);
        }
        blockInFlightHook.accept(block);
        byte[] bytes = AppBlockCodec.serialize(block);
        // Persist before signing: at most one prepare for this height/view. ADR-070 D10: a leader that may send a
        // compact envelope (its format, or a recorded compact envelope it re-sends) writes its lock and the full bytes
        // in one synced batch before the broadcast, so it can answer need-full after a restart.
        if (compactProposals || recorded && recordedEnvelopeIsCompact(record)) {
            ledger.putVoteLockWithValue(height, round.view, blockHash, null, bytes);
        } else {
            ledger.putVoteLock(height, round.view, blockHash);
        }
        byte[] signature = signer.sign(certifiedVoteDigest(
                CertifiedConsensusCodec.Phase.PREPARE, round));
        round.prepares.put(signer.publicKeyHex(), signature);

        round.sentNanos = System.nanoTime(); // D2 fast-commit: the round-trip starts at the send
        AppMessage proposalEnvelope = recorded ? resendRecordedEnvelope(record) : null;
        boolean resent = proposalEnvelope != null;
        if (!resent) {
            proposalEnvelope = sendProposal(block, bytes);
        }
        round.sentCompact = proposalEnvelope != null
                && ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(proposalEnvelope.getTopic());
        if (proposalEnvelope != null) {
            // Enables re-gossip of the partial round across timeouts/restarts.
            byte[] encodedEnvelope = ConsensusCodec.encodeEnvelope(proposalEnvelope);
            ledger.putVoteLockEnvelope(height, encodedEnvelope);
            if (record != null && !resent) {
                // D6a rule 1: the relayed envelope joins the record. Not synced: the vote-lock copy above is.
                ledger.metaPutBytes(PublicationRecord.key(height), record.withEnvelope(encodedEnvelope).encode());
            }
        }
        log.info("Proposed app block: height={}, view={}, msgs={}, hash={}",
                height, currentView, block.messages().size(),
                HexUtil.encodeHexString(blockHash));
        broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
        replayBufferedPrepares(round);
        maybePrepare();
        scheduleSpeculation(round);
        return true;
    }

    /**
     * ADR-069 D6a rule 3: the record's stored envelope (or the vote lock's, when it carries the same bytes), relayed
     * again as it is, or null when it is missing, expired or cannot be relayed; the caller then signs a new envelope
     * over the same bytes. Called only after the root check and the D6d rechecks have passed.
     */
    private AppMessage resendRecordedEnvelope(PublicationRecord record) {
        Consumer<AppMessage> relay = envelopeRelay;
        Optional<byte[]> stored = record.storedEnvelope();
        if (stored.isEmpty()) {
            stored = ledger.voteLockEnvelope(record.height()); // the record's own copy was not written yet
        }
        if (relay == null || stored.isEmpty()) {
            return null;
        }
        try {
            AppMessage envelope = ConsensusCodec.decodeEnvelope(stored.get());
            // ADR-070 §8: a stored compact envelope is the same block when it describes the recorded bytes exactly.
            boolean sameBlock = ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())
                    ? record.sameBlock(envelope.getBody())
                    : ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())
                    && CompactProposalCodec.describes(envelope.getBody(), record.block(), proposalMaxBytes);
            if (!sameBlock || envelope.isExpired(System.currentTimeMillis() / 1000)) {
                return null;
            }
            relay.accept(envelope);
            return envelope;
        } catch (RuntimeException undecodable) {
            return null;
        }
    }

    /** ADR-070 §8: the envelope a recorded block would be re-sent with (D6a rule 3) is a compact one. */
    private boolean recordedEnvelopeIsCompact(PublicationRecord record) {
        Optional<byte[]> stored = record.storedEnvelope();
        if (stored.isEmpty()) {
            stored = ledger.voteLockEnvelope(record.height());
        }
        try {
            return stored.isPresent() && ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(
                    ConsensusCodec.decodeEnvelope(stored.get()).getTopic());
        } catch (RuntimeException undecodable) {
            return false;
        }
    }

    /**
     * True when a fresh block at {@code height}, stamped at least at its parent's time, would lead {@code now} by
     * more than the forward-skew bound; logged once per height.
     */
    private boolean parentAheadOfOwnClock(long height, long now, long parentTimestamp) {
        if (parentTimestamp <= now + maxForwardSkewMs) {
            return false;
        }
        if (clockBehindLoggedHeight != height) {
            clockBehindLoggedHeight = height;
            log.warn("Not proposing height {}: the parent's timestamp is more than {} ms ahead of this node's clock",
                    height, maxForwardSkewMs);
        }
        return true;
    }

    /** True when this member proposes at {@code height} in the current view (the proposer tick's rule). */
    private boolean localLeader(long height) {
        return currentView == 0 && usesCustomSequencerMode()
                ? sequencerMode.shouldProposeNow(height)
                : signer.publicKeyHex().equalsIgnoreCase(leaderFor(height, currentView));
    }

    /**
     * Backlog path of the proposer cadence. When a block commits while messages wait in the pool, the view-0 leader
     * of the next height starts it {@code block.min-interval-ms} after the committed block's timestamp (by default
     * {@code block.interval-ms}; 0 = at once), or at once if that time has passed, instead of at the next fixed
     * tick. The delay never exceeds {@code block.interval-ms}: the parent's timestamp may come from another member's
     * clock and run ahead of this one. The fixed tick stays the idle path and the safety net and does not read the
     * minimum, and an empty pool schedules nothing. Block size still self-limits through {@code block.max-messages}
     * and the byte cap. Timing is node-local: members judge the proposal by the same rules whenever it arrives.
     */
    private void scheduleProposalAfterCommit(AppBlock committed, byte[] committedHash) {
        if (!proposeOnCommit || pool.size() == 0) {
            if (heldSpeculation != null) {
                discardSpeculationQuietly("no-work"); // its messages left the pool
            }
            return;
        }
        long height = committed.height() + 1;
        HeldSpeculation held = heldSpeculation;
        // ADR-069 D6 (M2): a held speculative child already honoured block.min-interval-ms when it started (D2), and
        // is published at once.
        boolean speculated = held != null && held.height == height && Arrays.equals(held.parentHash, committedHash);
        long delayMs = minIntervalMs == 0 || speculated ? 0 : Math.clamp(
                committed.timestamp() + minIntervalMs - wallClock.getAsLong(), 0, config.blockIntervalMs());
        Runnable task = () -> proposeAfterCommit(height);
        try {
            if (delayMs == 0) {
                executor.execute(task);
            } else {
                executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
            }
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // The engine is stopping; nothing to propose.
        }
    }

    /** Runs the proposer tick for {@code height} if nothing has moved since the commit and this member leads. */
    private void proposeAfterCommit(long height) {
        try {
            if (ledger.tipHeight() + 1 != height || pendingRound != null || currentView != 0
                    || pool.size() == 0 || !localLeader(height)) {
                HeldSpeculation held = heldSpeculation;
                if (held != null && held.height == height) {
                    discardSpeculationQuietly("stale"); // this member will not publish it at that height
                }
                return; // another path already moved on, or this member is not the next leader
            }
        } catch (Throwable failure) {
            log.warn("Proposal after commit at height {} skipped (errorType={})", height,
                    callbackFailureType(failure));
            rethrowIfJvmFatal(failure);
            return;
        }
        doProposeTick();
    }

    /**
     * Pacemaker of a member that is not the current leader. The round timer runs only while this member knows of
     * work the leader has not finalized: a prepare lock at this height (any view), a prepared value its view
     * requires (passed as {@code lockedAtHeight}), a peer's timeout for a higher view, ready system inputs, or
     * pooled messages. Pooled and non-pool work each start their own timer when first
     * seen (never before the round began), so an idle chain never times out its view and the first block after an
     * idle gap comes from the configured leader. Once this member has voted, it re-sends that vote every round
     * timeout until the view installs, whether or not its own work has drained since.
     *
     * <p>With pooled messages as the only work, an expired timer is not yet a vote: on every tick the member runs
     * the leader's own selection (which drops what no leader would propose) and votes only once the oldest
     * proposable message has been pooled for a full round timeout. Messages the leader rightly refuses never
     * delay a vote on valid work for long, and a message that only just arrived never counts against a live
     * leader. A selection that fails leaves the pool as unresolved work, and the expired timer votes.
     */
    private void followerTimeoutTick(long height, boolean lockedAtHeight) {
        long now = System.currentTimeMillis();
        boolean otherWork = lockedAtHeight || peerTimeoutAboveCurrentView() || systemWorkPending()
                || compactWorkPending(height);
        otherWorkObservedAt = otherWork ? (otherWorkObservedAt < 0 ? now : otherWorkObservedAt) : -1;
        boolean poolWork = pool.size() > 0;
        poolWorkObservedAt = poolWork ? (poolWorkObservedAt < 0 ? now : poolWorkObservedAt) : -1;
        if (timeoutVotes.getOrDefault(currentView + 1, Map.of()).containsKey(signer.publicKeyHex())) {
            // Already voted at this height: keep re-sending the same vote until the view installs, even if the
            // work that prompted it has drained from this member since.
            broadcastTimeout(height, currentView + 1);
            return;
        }
        if (!otherWork && !poolWork) {
            return; // idle: nothing for the leader to propose
        }
        long timeoutMs = currentRoundTimeoutMs();
        // Each kind of work has its own clock: pooled messages that no leader can propose yet must not leave an
        // expired timer that later system work or a peer's vote would act on at once.
        boolean overdue = (otherWork && now - Math.max(heightStartedAt, otherWorkObservedAt) > timeoutMs)
                || (poolWork && now - Math.max(heightStartedAt, poolWorkObservedAt) > timeoutMs
                && pooledWorkOverdue(height, timeoutMs));
        if (!overdue) {
            return; // still the leader's turn
        }
        log.info("App-chain round at height {} view {}: no block after {} ms with work pending — voting for view {}",
                height, currentView, timeoutMs, currentView + 1);
        broadcastTimeout(height, currentView + 1);
    }

    /**
     * True when the leader's own selection, run here, leaves a message pooled for at least {@code timeoutMs}, or
     * cannot be run. Within one call the selection is repeated while it only prunes (the batch limit stopped at
     * refused messages), at most once per message pooled at the start, so valid work behind many refused messages
     * is reached in one tick. Pruning the pool empty makes the member idle again.
     */
    private boolean pooledWorkOverdue(long height, long timeoutMs) {
        int budget = pool.size();
        List<AppMessage> proposable = List.of();
        for (int attempt = 0; attempt < budget; attempt++) {
            try {
                long timestamp = Math.max(wallClock.getAsLong(), timestampOf(tipBlock()));
                proposable = withoutFloorBreakingApprovals(height,
                        selectMessages(height, timestamp, List.of(), List.of(), freshProposalMaxBytes(height)),
                        messages -> buildCandidateBlock(height, ledger.tipHash(), null, timestamp, messages));
            } catch (Throwable failure) {
                rethrowIfJvmFatal(failure);
                log.warn("Follower selection at height {} failed — pooled messages count as unresolved work "
                        + "(errorType={})", height, callbackFailureType(failure));
                return true;
            }
            if (!proposable.isEmpty() || pool.size() == 0 || selectionPrunes == 0) {
                break; // something to judge, nothing left, or nothing pruned this pass
            }
        }
        if (proposable.isEmpty()) {
            if (pool.size() == 0) {
                poolWorkObservedAt = -1;
            }
            return false;
        }
        return pool.oldestAgeMillis(proposable) >= timeoutMs;
    }

    /**
     * After a restart, put this member's own persisted timeout vote for the current height and next view back
     * among the collected votes, so it is re-sent until that view installs even when nothing else here is pending
     * any more. Only a vote this member signed for exactly this height, view and consensus context is restored.
     */
    private void restoreOwnTimeoutVoteOnce() {
        if (ownTimeoutVoteRestoreChecked) {
            return;
        }
        long height = ledger.tipHeight() + 1;
        long targetView = currentView + 1;
        try {
            byte[] stored = ledger.metaBytes("consensus_timeout_" + height + "_" + targetView
                    + "_" + signer.publicKeyHex());
            if (stored == null) {
                ownTimeoutVoteRestoreChecked = true; // nothing to restore
                return;
            }
            CertifiedConsensusCodec.Timeout timeout = CertifiedConsensusCodec.decodeTimeout(stored);
            byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(), timeout.targetView(),
                    timeout.contextDigest(), timeout.preparedQc(), timeout.finalityCertificate());
            if (timeout.height() != height || timeout.targetView() != targetView
                    || !Arrays.equals(timeout.contextDigest(), consensusContextProvider.apply(height))
                    || !AppMessageSigner.verify(timeout.signature(), digest, signer.publicKey())) {
                ownTimeoutVoteRestoreChecked = true; // decided: not this height, view or context
                log.warn("Persisted own timeout vote at height {} for view {} does not match — not restored",
                        height, targetView);
                return;
            }
            timeoutVotes.computeIfAbsent(targetView, ignored -> new LinkedHashMap<>())
                    .putIfAbsent(signer.publicKeyHex(), new CertifiedConsensusCodec.SignedTimeout(
                            signer.publicKey(), timeout));
            ownTimeoutVoteRestoreChecked = true;
            ownTimeoutSentAt = 0; // re-sent on the next tick
            log.info("Restored own timeout vote at height {} for view {}", height, targetView);
        } catch (Throwable failure) {
            rethrowIfJvmFatal(failure);
            log.warn("Could not restore own timeout vote at height {} for view {} yet (errorType={})",
                    height, targetView, callbackFailureType(failure));
            return;
        }
        try {
            // Peer votes received before the restore may already complete the quorum with this one.
            maybeInstallNewView(height, targetView);
        } catch (Throwable failure) {
            rethrowIfJvmFatal(failure);
            log.warn("Restored own timeout vote at height {} for view {}, but the quorum check failed "
                    + "(errorType={})", height, targetView, callbackFailureType(failure));
        }
    }

    /** A valid timeout from another member for a view above the current one (join rule). */
    private boolean peerTimeoutAboveCurrentView() {
        String self = signer.publicKeyHex();
        for (Map.Entry<Long, Map<String, CertifiedConsensusCodec.SignedTimeout>> votes : timeoutVotes.entrySet()) {
            if (votes.getKey() > currentView) {
                for (String voter : votes.getValue().keySet()) {
                    if (!voter.equalsIgnoreCase(self)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean systemWorkPending() {
        try {
            return systemWorkProbe.getAsBoolean();
        } catch (Throwable failure) {
            // Fail toward liveness: an unreadable probe keeps the round timer running.
            log.warn("System-work probe failed (errorType={})", callbackFailureType(failure));
            rethrowIfJvmFatal(failure);
            return true;
        }
    }

    /**
     * {@code selected} without the approvals of each governed membership command whose activation in the block would
     * break the reserve floor: every follower refuses such a block (ADR-068 D11). Other governance commands stay, and
     * the dropped approvals leave the pool. The leader's proposal and a follower judging the leader's selection
     * (#145) both run it, so a follower never times out a leader for approvals no leader may propose.
     *
     * @param blockOf the block {@code selected} would form at this height (only its messages are judged)
     */
    private List<AppMessage> withoutFloorBreakingApprovals(long height, List<AppMessage> selected,
                                                           java.util.function.Function<List<AppMessage>, AppBlock>
                                                                   blockOf) {
        List<AppMessage> kept = selected;
        while (!kept.isEmpty()) {
            Set<String> breaking = floorBreakingCommands(kept, blockOf);
            if (breaking.isEmpty()) {
                break;
            }
            List<AppMessage> dropped = kept.stream().filter(message ->
                    GovernedMembership.TOPIC.equals(message.getTopic())
                            && breaking.contains(HexUtil.encodeHexString(message.getBody()))).toList();
            prunePooled(dropped);
            log.warn("Dropping {} approval(s) of {} governed membership command(s) at height {}: the change "
                    + "would break the reserve floor", dropped.size(), breaking.size(), height);
            List<AppMessage> current = kept;
            kept = current.stream().filter(message -> !dropped.contains(message)).toList();
        }
        return kept;
    }

    /** {@link #floorBreakingCommands(AppBlock)} of the block {@code messages} form, built only if they hold governance. */
    private Set<String> floorBreakingCommands(List<AppMessage> messages,
                                              java.util.function.Function<List<AppMessage>, AppBlock> blockOf) {
        if (governance == null || messages.stream()
                .noneMatch(message -> GovernedMembership.TOPIC.equals(message.getTopic()))) {
            return Set.of();
        }
        return floorBreakingCommands(blockOf.apply(messages));
    }

    /** Messages the last {@link #selectMessages} call actually removed from the pool. */
    private int selectionPrunes;

    private void prunePooled(List<AppMessage> messages) {
        selectionPrunes += pool.remove(messages);
    }

    private List<AppMessage> selectMessages(long candidateHeight,
                                            long blockTime,
                                            List<AppMessage> mandatoryInputs,
                                            List<AppMessage> observationResults,
                                            long blockBytes) {
        if (mandatoryInputs.size() > maxBlockMessages) {
            throw new IllegalStateException("OBSERVATION_PREFIX_EXCEEDS_BLOCK_COUNT");
        }
        selectionPrunes = 0;
        // A sender whose membership epoch is scheduled but not yet active at
        // this height stays pooled (and does not crowd out others) until it is.
        List<AppMessage> candidates = pool.drainCandidates(
                maxBlockMessages - mandatoryInputs.size() - observationResults.size(),
                blockBytes, message -> !awaitsMembership(message, candidateHeight));
        filterSelectable(candidates, candidateHeight, blockTime, committedSelectionView());
        List<AppMessage> selected = new ArrayList<>(mandatoryInputs.size()
                + observationResults.size() + candidates.size());
        selected.addAll(mandatoryInputs);
        selected.addAll(observationResults);
        selected.addAll(candidates);
        return selected;
    }

    /**
     * What the selection filters read outside the pool, and where a message the selection refuses goes. The serial
     * selection reads the committed tip and removes refused messages from the pool at once; the speculative one
     * (ADR-069 D2a) reads the state after the open round's block and only collects them.
     */
    private interface SelectionView {
        /** The message is already finalized. */
        boolean finalized(AppMessage message);

        /** The sender-seq floor of the message's domain. */
        long senderFloor(AppMessage message);

        /** The parent state topic and machine admission read. */
        AppStateReader parentState();

        /** The parent block's timestamp, for machine admission (ADR-059 addition 16). */
        long parentTimestamp();

        /** A message every leader refuses at this height. */
        void refuse(AppMessage message);

        /** A speculative selection logs refusals at debug only: it drops nothing, and may run every block. */
        default boolean speculative() {
            return false;
        }
    }

    /** Logs a refusal at INFO on the serial path and at DEBUG on the speculative one (it removes nothing). */
    private static void logRefusal(SelectionView view, String format, Object... arguments) {
        if (view.speculative()) {
            AppMessageLog.LOG.debug(format, arguments);
        } else {
            AppMessageLog.LOG.info(format, arguments);
        }
    }

    /** The serial selection's view: the committed tip, and refused messages leave the pool now. */
    private SelectionView committedSelectionView() {
        return new SelectionView() {
            @Override
            public boolean finalized(AppMessage message) {
                return ledger.messageHeight(message.getMessageId()).isPresent();
            }

            @Override
            public long senderFloor(AppMessage message) {
                return ledger.senderSeq(message);
            }

            @Override
            public AppStateReader parentState() {
                return new CommittedStateReader();
            }

            @Override
            public long parentTimestamp() {
                return ledger.tipTimestamp();
            }

            @Override
            public void refuse(AppMessage message) {
                prunePooled(List.of(message));
            }
        };
    }

    /**
     * The follower's per-message checks and admission (consensus guide §4.2 item 10), applied in place to
     * {@code candidates} at {@code candidateHeight}, so an honest leader never proposes a block every follower must
     * reject. What can never pass goes to {@link SelectionView#refuse}. Shared by the serial selection and the
     * speculative one, so both judge a message alike.
     */
    private void filterSelectable(List<AppMessage> candidates, long candidateHeight, long blockTime,
                                  SelectionView view) {
        // L1 observations have one framework-owned durable ingress. Stale
        // preview-era copies in the ordinary pool may never compete with or
        // duplicate the mandatory prefix.
        candidates.removeIf(message -> {
            if (message.getTopic() == null
                    || !message.getTopic().startsWith(L1Observation.TOPIC_PREFIX)) {
                return false;
            }
            view.refuse(message);
            return true;
        });
        // Generic results have a separate durable ready journal. They never
        // fall through the ordinary TTL-bound pool.
        candidates.removeIf(message -> {
            if (!ObservationTopics.RESULT.equals(message.getTopic())) {
                return false;
            }
            view.refuse(message);
            return true;
        });
        // Exclude anything already finalized (re-gossip after restart), and drop it from the pool: a seq-0 copy is
        // never purged by a floor and would otherwise hold the head of the pool
        candidates.removeIf(m -> {
            if (!view.finalized(m)) {
                return false;
            }
            view.refuse(m);
            return true;
        });
        // Apply the follower's per-message checks (consensus guide §4.2 item 10)
        // at the candidate height, so an honest leader never proposes a block
        // every follower must reject. What can never pass is dropped.
        long now = System.currentTimeMillis() / 1000;
        Set<AppMessage> signed = signedEnvelopes(candidates);
        candidates.removeIf(m -> {
            if (awaitsMembership(m, candidateHeight)) {
                return true; // stays pooled until the sender's epoch is active
            }
            if (validFinalizedMessageProfile(m) && m.hasValidMessageId() && !m.isExpired(now)
                    && verifyMemberSignature(m, candidateHeight, signed.contains(m))) {
                return false;
            }
            logRefusal(view, "Message {} dropped: invalid, expired or not member-signed for height {}",
                    m.getMessageIdHex(), candidateHeight);
            view.refuse(m);
            return true;
        });
        int ticks = 0;
        for (var iterator = candidates.iterator(); iterator.hasNext();) {
            AppMessage message = iterator.next();
            if (ObservationTopics.TICK.equals(message.getTopic()) && ++ticks > maxObservationTicks) {
                iterator.remove();
            }
        }
        // Sender-seq replay floor (I1.2): drop stale seqs; with enforcement on,
        // also keep per-sender seqs strictly increasing WITHIN the block so an
        // honest proposer never builds a block enforcing followers would reject
        Map<String, Long> senderFloor = new HashMap<>();
        candidates.removeIf(m -> {
            if (m.getSenderSeq() <= 0) {
                return false;
            }
            String senderHex = AppLedgerStore.senderSeqDomain(m);
            long floor = senderFloor.computeIfAbsent(senderHex,
                    h -> view.senderFloor(m));
            if (m.getSenderSeq() <= floor) {
                logRefusal(view, "Message {} dropped: stale sender-seq {} (floor {})",
                        m.getMessageIdHex(), m.getSenderSeq(), floor);
                view.refuse(m);
                return true;
            }
            if (config.enforceSenderSeq()) {
                senderFloor.put(senderHex, m.getSenderSeq());
            }
            return false;
        });
        // Designated result signers are a consensus-affecting chain policy.
        // Drop unauthorized results before an honest proposer spends block
        // capacity on a message the kernel will deterministically ignore.
        candidates.removeIf(m -> {
            if (authorizedResultMessage(m)) {
                return false;
            }
            logRefusal(view, "Effect result {} dropped: sender is not designated by effects.result.signers",
                    m.getMessageIdHex());
            view.refuse(m);
            return true;
        });
        // Application-level admission — framework system topics (~governance/*)
        // bypass it: state machines must not veto governance commands (008.3);
        // they skip these opaque bodies deterministically in apply(). Topic
        // registry commands get the framework's own admission (ADR-039 I19):
        // a block carrying an inadmissible one is invalid.
        TopicState parentTopics = new TopicState(view.parentState(),
                consensusProfileGuard.profile().maxMessageBytes());
        String generation = generationId();
        Set<String> statementsInBlock = new HashSet<>();
        // ADR-059 addition 16: proposal selection admits against the parent block's timestamp.
        long parentTimestamp = view.parentTimestamp();
        candidates.removeIf(m -> {
            TopicRegistryKernel.Verdict verdict = TopicRegistryKernel.judge(m, config.chainId(), generation,
                    blockTime, parentTopics, statementsInBlock);
            if (!verdict.allowed()) {
                logRefusal(view, "Topic message {} refused ({}) — dropped", m.getMessageIdHex(),
                        verdict.refusal());
                view.refuse(m);
                return true;
            }
            if (verdict.command() != null) {
                statementsInBlock.add(verdict.command()); // a registry command is single-use (D9)
            }
            if (m.getTopic() != null && m.getTopic().startsWith("~")) {
                return false;
            }
            TopicWriteRules.Result write = verdict.write();
            AppStateMachine.AdmissionResult result = stateMachine.validateForBlock(
                    verdict.machineMessage(), new AdmissionContext(
                            candidateHeight, view.parentState(), parentTimestamp));
            if (!result.isAccepted()) {
                // Admission reasons are plugin-controlled free text. Do not
                // copy a possibly secret-bearing reason into the default node
                // log; the message id is sufficient to correlate rejection.
                logRefusal(view, "Message {} rejected by state machine", m.getMessageIdHex());
                view.refuse(m);
                return true;
            }
            if (write.framed()) {
                statementsInBlock.add(write.statementHash()); // only kept messages count (D9)
            }
            return false;
        });
    }

    /**
     * ADR-069 D2a: the speculative selection for the child of {@code parent}, the open round's block, as the serial
     * selection would make it once {@code parent} commits. It is a separate path from {@link #selectMessages}, which
     * the follower's pacemaker also runs (#145), and it is read-only (I11):
     *
     * <ul>
     *   <li>it scans a bounded snapshot of the pool ({@link AppMsgPool#snapshotCandidates}), which neither sweeps
     *       nor removes; {@code parent}'s messages are left out before the count and byte limits;</li>
     *   <li>the messages the serial selection would remove are collected, to be removed only at publication;</li>
     *   <li>it reads the state after {@code parent} ({@code stateAfterParent}), {@code parent}'s timestamp, its
     *       message ids as finalized, and its highest sender seq per domain as the floor;</li>
     *   <li>it never calls the mandatory-input or observation-result provider: D4.2 bars a parent while anything is
     *       ready, judged by the read-only probe ({@link #speculationBarrier});</li>
     *   <li>it never selects a {@code ~governance/*} message: when the serial selection would take one, it reports
     *       {@link PipelineBarrier.Reason#GOVERNANCE} and selects nothing, so the child is built serially (r5).</li>
     * </ul>
     */
    SpeculativeSelection selectSpeculative(AppBlock parent, AppStateReader stateAfterParent, long blockTime,
                                           long blockBytes) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(stateAfterParent, "stateAfterParent");
        long candidateHeight = Math.addExact(parent.height(), 1);
        Set<String> parentIds = new HashSet<>();
        Map<String, Long> parentFloors = new HashMap<>();
        for (AppMessage message : parent.messages()) {
            parentIds.add(message.getMessageIdHex());
            if (message.getSenderSeq() > 0) {
                parentFloors.merge(AppLedgerStore.senderSeqDomain(message), message.getSenderSeq(), Math::max);
            }
        }
        // The parent's messages and what its commit's floor purge removes (the runtime's finalized callback) never
        // reach the serial window, so they are left out before the limits here too.
        Map<java.nio.ByteBuffer, Long> purgeFloors = AppMsgPool.commitFloorsOf(parent.messages());
        // With sender-seq enforcement off a valid parent may carry a seq below its sender's durable floor; the
        // commit's purge then reaches that floor, which the predicate below cannot see. Build serially instead.
        for (AppMessage message : parent.messages()) {
            Long parentMax = message.getSender() == null ? null
                    : purgeFloors.get(java.nio.ByteBuffer.wrap(message.getSender()));
            if (parentMax != null && AppLedgerStore.ordinarySeqDomain(message.getTopic())
                    && parentMax < ledger.senderSeq(message)) {
                return new SpeculativeSelection(List.of(), List.of(),
                        Optional.of(PipelineBarrier.Reason.SENDER_FLOOR));
            }
        }
        List<AppMessage> candidates = pool.snapshotCandidates(maxBlockMessages, blockBytes,
                System.currentTimeMillis() / 1000,
                message -> !parentIds.contains(message.getMessageIdHex())
                        && !AppMsgPool.purgedByCommitFloors(message, purgeFloors)
                        && !awaitsMembership(message, candidateHeight));
        List<AppMessage> refused = new ArrayList<>();
        filterSelectable(candidates, candidateHeight, blockTime, new SelectionView() {
            @Override
            public boolean finalized(AppMessage message) {
                return parentIds.contains(message.getMessageIdHex())
                        || ledger.messageHeight(message.getMessageId()).isPresent();
            }

            @Override
            public long senderFloor(AppMessage message) {
                return Math.max(ledger.senderSeq(message),
                        parentFloors.getOrDefault(AppLedgerStore.senderSeqDomain(message), 0L));
            }

            @Override
            public AppStateReader parentState() {
                return stateAfterParent;
            }

            @Override
            public long parentTimestamp() {
                return parent.timestamp();
            }

            @Override
            public void refuse(AppMessage message) {
                refused.add(message);
            }

            @Override
            public boolean speculative() {
                return true;
            }
        });
        if (candidates.stream().anyMatch(PipelineBarrier::governance)) {
            return new SpeculativeSelection(List.of(), refused, Optional.of(PipelineBarrier.Reason.GOVERNANCE));
        }
        return new SpeculativeSelection(candidates, refused, Optional.empty());
    }

    /**
     * ADR-069 D2a: a speculative selection. {@code deferredRemovals} are applied only at publication, and only for
     * messages still pooled; a discarded selection leaves the pool as it was.
     */
    record SpeculativeSelection(List<AppMessage> selected, List<AppMessage> deferredRemovals,
                                Optional<PipelineBarrier.Reason> barrier) {
        SpeculativeSelection {
            selected = List.copyOf(selected);
            deferredRemovals = List.copyOf(deferredRemovals);
            Objects.requireNonNull(barrier, "barrier");
        }

        /**
         * Whether a speculative block is built from this selection: no barrier and something selected. An empty
         * selection means no speculation (D2 item 6): the child is built after the parent commits, as without
         * speculation, and nothing is held for it.
         */
        boolean speculates() {
            return barrier.isEmpty() && !selected.isEmpty();
        }
    }

    /**
     * ADR-069 D4 for {@code parent}, the open round's block, with the facts this engine samples now: the backend, the
     * machine's opt-in (D9), the sequencer mode, the snapshot session, the pending handoff and the read-only
     * system-work probe (#145), which peeks at the L1 journal and the result runtime and never drains or signs.
     */
    Optional<PipelineBarrier.Reason> speculationBarrier(AppBlock parent, SystemInputKernel.Result parentInputs) {
        GovernedMembership current = governance;
        return PipelineBarrier.check(new PipelineBarrier.Parent(parent, parentInputs,
                stateBackend instanceof MpfAuthenticatedStateBackend, stateMachine.speculativeExecution(),
                usesCustomSequencerMode(), authenticatedSnapshots.isPresent(), systemWorkPending(),
                current != null && current.pendingHandoff().isPresent()));
    }

    // ------------------------------------------------------------------
    // ADR-069 M2: leader speculation (D2, D6, D6a, D6d, D7, D8, D9)
    // ------------------------------------------------------------------

    /**
     * A speculative child of {@link #parentRound}'s block (ADR-069 D2). Its selection ran on the engine thread; its
     * execution runs on the lane, on a candidate chained on the parent's prepared commit (D3). It is held in memory
     * only: building it wrote nothing durable, took no lock, signed and sent nothing (I8). It owns the chained
     * candidate until the lane takes it over ({@link #handedOver}), and then the lane's result (D3a).
     */
    private static final class HeldSpeculation {
        final PendingRound parentRound;
        final long height;
        final byte[] parentHash;
        /** The parent block's state root: the base root of the chained candidate. */
        final byte[] parentRoot;
        /** The child with a state-root placeholder, view 0 and no justification (D2b). */
        final AppBlock block;
        /** What the serial selection would have removed from the pool; removed only at publication (D2a). */
        final List<AppMessage> deferredRemovals;
        final CandidateState candidate;
        final AtomicBoolean handedOver = new AtomicBoolean();
        /** When the build started on the engine thread (D11). */
        final long startedNanos = System.nanoTime();
        /** The lane's execution time, once it finished (D11). */
        volatile long executionNanos = -1;
        /** The engine thread's selection time for this child (D2 fast-commit). */
        volatile long selectionNanos;
        SpeculativeTask<AppliedBlock> task;
        /**
         * Engine thread: announced before its parent committed (D6a, {@code full}). Its publication record binds: at
         * the parent's commit it goes out through the record path, those bytes or nothing.
         */
        boolean announced;

        HeldSpeculation(PendingRound parentRound, AppBlock block, List<AppMessage> deferredRemovals,
                        CandidateState candidate) {
            this.parentRound = parentRound;
            this.height = block.height();
            this.parentHash = parentRound.blockHash.clone();
            this.parentRoot = parentRound.block.stateRoot().clone();
            this.block = block;
            this.deferredRemovals = List.copyOf(deferredRemovals);
            this.candidate = candidate;
        }
    }

    /**
     * ADR-069 D6c: a member's pre-execution of the next leader's early block, on a candidate chained on the member's
     * own prepared parent. The key is the parent's block hash and state root, the block hash, and the digest of the
     * canonical certificate-free block bytes, which the entry also keeps and compares on use. It owns the chained
     * candidate until the lane takes it over, then the lane's result; it is consumed on first use.
     */
    private static final class PreExecution {
        final long height;
        final byte[] parentHash;
        final byte[] parentRoot;
        final byte[] blockHash;
        final byte[] bytes;
        final byte[] digest;
        final AppBlock block;
        final CandidateState candidate;
        final AtomicBoolean handedOver = new AtomicBoolean();
        SpeculativeTask<AppliedBlock> task;

        PreExecution(PendingRound parent, AppBlock block, byte[] blockHash, byte[] bytes, CandidateState candidate) {
            this.height = block.height();
            this.parentHash = parent.blockHash.clone();
            this.parentRoot = parent.block.stateRoot().clone();
            this.blockHash = blockHash.clone();
            this.bytes = bytes;
            this.digest = Blake2bUtil.blake2bHash256(bytes);
            this.block = block;
            this.candidate = candidate;
        }
    }

    /**
     * D6 step 2: starts the pre-execution of a #155-held early block when this member runs {@code full} (or
     * {@code shadow}, which compares), holds a round for the block's parent that it has executed, and the block
     * comes from the view-0 leader of its height seeded with that parent. The D4 barrier is applied to this member's
     * own parent, and the candidate is chained on its own prepared parent without waiting (D3a). Signs and writes
     * nothing (I8).
     */
    private void maybePreExecute() {
        PendingRound round = pendingRound;
        if (!speculation.preExecutes() || !speculationActive() || round == null || heldSpeculation != null
                || ledger.tipHeight() + 1 != round.block.height()) {
            return;
        }
        long height = round.block.height() + 1;
        if (preExecutions.containsKey(height)) {
            return; // at most one entry per height
        }
        for (HeldProposal held : nextHeightProposals.values()) {
            if (held.height() == height && Arrays.equals(held.prevHash(), round.blockHash)) {
                try {
                    startPreExecution(round, held);
                } catch (Throwable failure) {
                    rethrowIfJvmFatal(failure);
                    speculationMetrics.preExecutionBarrier("failed");
                    log.warn("App-chain '{}': pre-execution of height {} not started (errorType={})",
                            config.chainId(), height, callbackFailureType(failure));
                }
                return;
            }
        }
    }

    private void startPreExecution(PendingRound round, HeldProposal held) {
        // ADR-070 §8: a held compact proposal is pre-executed only once it is rebuilt from the pool and its inline
        // envelopes, and D3's checks pass; its round still rebuilds it again against the envelope it judges.
        boolean compact = ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(held.envelope().getTopic());
        byte[] heldBytes = compact ? rebuildHeld(held.envelope()) : held.envelope().getBody();
        if (heldBytes == null) {
            return; // not rebuilt yet: tried again on the next event, and never counted as an attempt
        }
        speculationMetrics.preExecutionAttempt();
        AppBlock block = AppBlockCodec.deserializeCanonical(heldBytes, proposalMaxBytes);
        long height = block.height();
        if (block.view() != 0 || block.justification().length != 0 || !block.cert().signatures().isEmpty()
                || !HexUtil.encodeHexString(block.proposer()).equalsIgnoreCase(leaderFor(height, 0, round.blockHash))) {
            speculationMetrics.preExecutionBarrier("not-leader");
            return;
        }
        if (!votingAllowed() || !votingHealthy()) {
            speculationMetrics.preExecutionBarrier("gates");
            return;
        }
        Optional<PipelineBarrier.Reason> barrier = speculationBarrier(round.block, round.applied.systemInputs);
        if (barrier.isPresent()) {
            speculationMetrics.preExecutionBarrier(barrier.get().label());
            return;
        }
        AppBlockExecutionContext context = executionContext(block, "Early proposal");
        if (context == null) {
            speculationMetrics.preExecutionBarrier("invalid");
            return;
        }
        Optional<CandidateState> opened = ((MpfAuthenticatedStateBackend) stateBackend)
                .tryBeginCandidateOn(round.applied.stateCommit, height);
        if (opened.isEmpty()) {
            speculationMetrics.preExecutionBarrier(PipelineBarrier.Reason.LOCK.label()); // D3a rule 1: never wait
            return;
        }
        PreExecution entry = new PreExecution(round, block, held.blockHash(), AppBlockCodec.serialize(block),
                opened.get());
        boolean kept = false;
        try {
            entry.task = SpeculativeTask.start(lane, () -> executePreExecution(entry, context));
            laneTasks.add(entry.task);
            if (lane.isShutdown()) {
                entry.task.abandonIfNotStarted();
            }
            preExecutions.put(height, entry);
            kept = true;
            while (preExecutions.size() > 2) {
                discardPreExecution(preExecutions.pollFirstEntry().getValue(), null);
            }
        } finally {
            if (!kept) {
                entry.candidate.discard();
            }
        }
    }

    /** Lane: the plain serial apply path on the chained candidate, never the parallel block executor (D8, M2). */
    private AppliedBlock executePreExecution(PreExecution entry, AppBlockExecutionContext context) {
        entry.handedOver.set(true);
        long start = System.nanoTime();
        AppliedBlock applied = applyOn(entry.block, context, entry.candidate);
        speculationMetrics.preExecutionBuilt(System.nanoTime() - start);
        return applied;
    }

    /**
     * D3a rule 2 for one entry: {@code closeParent} (the parent round, when the caller discards it too) first, then
     * the lane's work is cancelled or joined, then its result is closed.
     */
    private void discardPreExecution(PreExecution entry, Runnable closeParent) {
        laneTasks.remove(entry.task);
        Throwable failure = null;
        try {
            entry.task.discard(closeParent);
        } catch (Throwable discardFailure) {
            failure = discardFailure;
        }
        if (!entry.handedOver.get()) {
            try {
                entry.candidate.discard();
            } catch (Throwable closeFailure) {
                failure = mergeCleanupFailure(failure, closeFailure);
            }
        }
        if (failure != null) {
            rethrowIfJvmFatal(failure);
            log.warn("Discarding a pre-execution failed (errorType={})", callbackFailureType(failure));
        }
    }

    /** Discards every entry {@code which} selects (D3a order per entry; the parent is closed by the caller first). */
    private void discardPreExecutions(java.util.function.Predicate<PreExecution> which) {
        if (preExecutions.isEmpty()) {
            return;
        }
        List<PreExecution> discarded = new ArrayList<>();
        preExecutions.values().removeIf(entry -> {
            if (which.test(entry)) {
                discarded.add(entry);
                return true;
            }
            return false;
        });
        for (PreExecution entry : discarded) {
            discardPreExecution(entry, null);
        }
    }

    /**
     * D6c on use: the entry for {@code executionBlock}'s height is removed (consumed on first use) and its result
     * handed over only when its key is exactly the serial inputs: the committed tip's hash and root as its parent, the
     * same block hash, and the same canonical certificate-free bytes (digest, then byte for byte). Waits for the lane
     * if it is still executing (D8). Null on any difference or a failed execution: the caller executes serially (I4).
     */
    private AppliedBlock takePreExecution(AppBlock executionBlock, byte[] blockHash) {
        if (!speculation.preExecutes()) {
            return null;
        }
        PreExecution entry = preExecutions.remove(executionBlock.height());
        if (entry == null) {
            speculationMetrics.cacheNone();
            return null;
        }
        byte[] bytes = AppBlockCodec.serialize(executionBlock);
        byte[] committedRoot = ledger.stateRoot();
        boolean exact = speculationActive()
                && Arrays.equals(entry.parentHash, ledger.tipHash())
                && Arrays.equals(entry.parentRoot, committedRoot != null ? committedRoot : new byte[32])
                && Arrays.equals(entry.blockHash, blockHash)
                && Arrays.equals(entry.digest, Blake2bUtil.blake2bHash256(bytes))
                && Arrays.equals(entry.bytes, bytes);
        if (!exact) {
            discardPreExecution(entry, null);
            speculationMetrics.cacheMiss();
            return null;
        }
        long waitStart = System.nanoTime();
        AppliedBlock applied = entry.task.awaitAndTake();
        speculationMetrics.laneWait(System.nanoTime() - waitStart);
        if (applied == null) {
            discardPreExecution(entry, null);
            speculationMetrics.cacheMiss();
            return null;
        }
        laneTasks.remove(entry.task);
        return applied;
    }

    /**
     * Executes a proposal or re-proposal this member is about to vote on: the pre-executed result when D6c's key and
     * bytes match and its root is the header's, else serially on the committed parent (I4). A cached root that
     * differs from the header's is discarded and the block executed serially before any verdict; if the serial root
     * then differs from the cached one, the lane diverged and speculation trips off (D9). In {@code shadow} a matching
     * entry is always compared with a serial execution, whose result is used.
     */
    private AppliedBlock executeForVote(AppBlock block, AppBlock executionBlock, byte[] blockHash,
                                        AppBlockExecutionContext executionContext) {
        AppliedBlock cached = takePreExecution(executionBlock, blockHash);
        if (cached == null) {
            return applyBlock(executionBlock, executionContext);
        }
        boolean rootMatches = Arrays.equals(cached.block.stateRoot(), block.stateRoot());
        if (rootMatches && speculation != BlockSpeculation.SHADOW) {
            speculationMetrics.cacheHit();
            return cached;
        }
        byte[] cachedRoot = cached.block.stateRoot().clone();
        byte[] cachedInputs = stagedSystemInputs(cached);
        Throwable closeFailure = closeQuietly(cached, null); // its read stamp goes before the serial candidate opens
        if (closeFailure != null) {
            log.warn("Closing a pre-executed block failed (errorType={})", callbackFailureType(closeFailure));
        }
        if (!rootMatches) {
            speculationMetrics.cacheMismatch();
            log.warn("Pre-executed block at height {} has another state root than its header; executing it "
                    + "serially", block.height());
        }
        AppliedBlock serial = applyBlock(executionBlock, executionContext);
        if (Arrays.equals(serial.block.stateRoot(), cachedRoot)
                && Arrays.equals(stagedSystemInputs(serial), cachedInputs)) {
            if (rootMatches) {
                speculationMetrics.cacheHit(); // shadow: compared and equal
            }
        } else {
            speculationMetrics.divergence();
            tripSpeculation("the pre-executed block at height " + block.height()
                    + " differs from its serial execution");
        }
        return serial;
    }

    /**
     * ADR-069 D10 (Q6): a state root this node computed differs from a block's header. Counted on every node; on a
     * {@code leader} member, the serial verifier M3's first release requires on every chain, it is the alert: it
     * executes every block serially, so a mismatch it sees may be a correlated speculative bug the others agreed on.
     */
    private void rootMismatchSeen(AppBlock block, String what) {
        boolean alert = speculation == BlockSpeculation.LEADER;
        speculationMetrics.rootMismatch(alert);
        if (alert) {
            log.error("App-chain '{}': SERIAL VERIFIER ALERT: the {} at height {} (proposer {}) has a state root "
                            + "this serial member does not compute (ADR-069 D10); check the members running "
                            + "block.speculation=full", config.chainId(), what, block.height(),
                    HexUtil.encodeHexString(block.proposer()));
        }
    }

    /** The engine speculates: a value other than {@code off}, and not tripped (D9). */
    private boolean speculationActive() {
        return speculation.speculates() && lane != null && !speculationTripped;
    }

    /**
     * ADR-069 D9: stops speculation on this node until it restarts, discards what is held and raises the divergence
     * alert (logged at ERROR). A publication record keeps binding (D6a rule 4).
     */
    private void tripSpeculation(String reason) {
        if (!speculationTripped) {
            speculationTripped = true;
            speculationMetrics.tripped(reason);
            log.error("App-chain '{}': speculation DIVERGENCE ({}); block.speculation is off on this node until it "
                    + "restarts", config.chainId(), reason);
        }
        if (heldSpeculation != null) {
            discardSpeculationQuietly("tripped");
        }
        discardPreExecutions(entry -> true);
    }

    /**
     * D2 "when it starts": once this leader has proposed {@code round}'s block, at
     * {@code max(now, N.timestamp + block.min-interval-ms)}, the wait clamped to one block interval as on the
     * propose-on-commit path.
     */
    private void scheduleSpeculation(PendingRound round) {
        if (!speculationActive() || pendingRound != round) {
            return;
        }
        long delayMs = minIntervalMs == 0 ? 0 : Math.clamp(
                round.block.timestamp() + minIntervalMs - wallClock.getAsLong(), 0, config.blockIntervalMs());
        Runnable task = () -> maybeSpeculate(round);
        try {
            if (delayMs == 0) {
                executor.execute(task);
            } else {
                executor.schedule(task, delayMs, TimeUnit.MILLISECONDS);
            }
        } catch (RejectedExecutionException closing) {
            // The engine is stopping.
        }
    }

    /** Engine thread: starts the speculative child of {@code round} if it is still this leader's open round. */
    private void maybeSpeculate(PendingRound round) {
        if (pendingRound != round || heldSpeculation != null || !speculationActive()) {
            return; // the round moved on, or a child is already held (depth 1)
        }
        try {
            startSpeculation(round);
        } catch (Throwable failure) {
            rethrowIfJvmFatal(failure);
            speculationMetrics.barrier("failed");
            log.warn("App-chain '{}': speculative build of height {} not started (errorType={})", config.chainId(),
                    round.block.height() + 1, callbackFailureType(failure));
        }
    }

    /**
     * D2: judges the conditions on the engine thread, selects read-only (D2a), builds the child header (D2b) and hands
     * its execution to the lane (D8). Every condition that fails is counted as a barrier reason (D11).
     */
    private void startSpeculation(PendingRound round) {
        AppBlock parent = round.block;
        long height = Math.addExact(parent.height(), 1);
        speculationMetrics.attempt();
        String precondition = speculationPrecondition(round, height);
        if (precondition != null) {
            speculationMetrics.barrier(precondition);
            return;
        }
        if (!fastCommitGate.speculate()) {
            // D2 (r9): this leader's rounds commit faster than the lane would build; the serial path is faster.
            speculationMetrics.barrier("fast-commit");
            return;
        }
        Optional<PipelineBarrier.Reason> barrier = speculationBarrier(parent, round.applied.systemInputs);
        if (barrier.isPresent()) {
            speculationMetrics.barrier(barrier.get().label());
            return;
        }
        Supplier<L1Ref> refSupplier = l1RefSupplier;
        L1Ref l1Ref = refSupplier != null ? refSupplier.get() : null;
        if (config.l1StabilityDepth() > 0 && (l1Ref == null || l1Ref.slot() < parent.l1Slot())) {
            // Followers require a reference at least the parent's (verifyProposalL1Ref): build serially.
            speculationMetrics.barrier("l1-ref");
            return;
        }
        long now = wallClock.getAsLong();
        if (parent.timestamp() > now + maxForwardSkewMs) {
            speculationMetrics.barrier("clock");
            return;
        }
        long timestamp = Math.max(now, parent.timestamp());
        Optional<CandidateState> opened = ((MpfAuthenticatedStateBackend) stateBackend)
                .tryBeginCandidateOn(round.applied.stateCommit, height);
        if (opened.isEmpty()) {
            speculationMetrics.barrier(PipelineBarrier.Reason.LOCK.label()); // D3a rule 1: never wait
            return;
        }
        CandidateState candidate = opened.get();
        boolean held = false;
        try {
            long selectionStart = System.nanoTime();
            SpeculativeSelection selection = selectSpeculative(parent, readOnly(candidate, parent.height()),
                    timestamp, freshProposalMaxBytes(height));
            if (!selection.speculates()) {
                speculationMetrics.barrier(selection.barrier().map(PipelineBarrier.Reason::label).orElse("empty"));
                return;
            }
            AppBlock child = fitChild(height, round.blockHash, l1Ref, timestamp, selection.selected(),
                    freshProposalMaxBytes(height));
            if (child == null) {
                speculationMetrics.barrier("size");
                return;
            }
            HeldSpeculation speculative = new HeldSpeculation(round, child, selection.deferredRemovals(), candidate);
            speculative.selectionNanos = System.nanoTime() - selectionStart;
            // A lane that refuses the task (it is stopping) leaves a finished task; the candidate is then closed by
            // the discard, as it was never handed over. Under full, a finished build is judged for an early
            // announcement on the engine thread (D6a).
            Runnable finished = speculation.announcesEarly() ? () -> announceLater(speculative) : null;
            speculative.task = SpeculativeTask.start(lane, () -> executeSpeculation(speculative), finished);
            laneTasks.add(speculative.task);
            if (lane.isShutdown()) {
                speculative.task.abandonIfNotStarted(); // close() stopped the lane between the submit and here
            }
            heldSpeculation = speculative;
            held = true;
        } finally {
            if (!held) {
                candidate.discard();
            }
        }
    }

    /** Lane: hands the early-announcement judgement of a finished build to the engine thread (D6a). */
    private void announceLater(HeldSpeculation held) {
        try {
            executor.execute(() -> {
                try {
                    announceSpeculation(held);
                } catch (Throwable failure) {
                    rethrowIfJvmFatal(failure);
                    log.warn("App-chain '{}': early announcement of height {} failed (errorType={})",
                            config.chainId(), held.height, callbackFailureType(failure));
                }
            });
        } catch (RejectedExecutionException stopping) {
            // The engine is stopping: nothing is announced.
        }
    }

    /**
     * ADR-069 D6 (M3) and D6a, engine thread, {@code full} only: once the lane has built the child and while its
     * parent's round is still open, every publication check that does not need the parent's commit runs first
     * ({@link #announcementRecheck}); then the publication record is written durably, and only then is the proposal
     * envelope signed and sent. Nothing else is signed: no prepare, no vote lock, no round. From here the record
     * binds this leader at {@code (N+1, 0)}: those bytes or nothing (D6a rules 2–5). A check that fails announces
     * nothing; the child then waits for its parent's commit and is published as in M2.
     */
    private void announceSpeculation(HeldSpeculation held) {
        if (heldSpeculation != held || held.announced || !speculation.announcesEarly() || !speculationActive()
                || pendingRound != held.parentRound || ledger.tipHeight() + 1 != held.parentRound.block.height()) {
            return; // discarded, already announced, or the parent committed: the M2 publication applies
        }
        AppliedBlock built = held.task.peek();
        if (built == null) {
            return; // the build failed or was discarded
        }
        AppBlock block = built.block;
        String refused = announcementRecheck(block, held);
        if (refused != null) {
            speculationMetrics.announceRefused(refused);
            log.debug("Speculative block at height {} not announced early: {}", held.height, refused);
            return;
        }
        byte[] bytes = AppBlockCodec.serialize(block);
        byte[] blockHash = AppBlockCodec.blockHash(block);
        PublicationRecord record = new PublicationRecord(held.height, held.parentHash, bytes, null);
        // D6a rule 1: durable before anything is signed or relayed.
        record.writeSync(ledger);
        held.announced = true;
        prepareBuffer.hold(held.height, blockHash, held.parentHash); // D6b: members' early votes for it
        AppMessage envelope = sendProposal(block, bytes); // ADR-070 §8: the record keeps the full bytes
        if (envelope != null) {
            // The relayed envelope joins the record (rule 3 re-sends it). Not synced: a lost copy only means a new
            // envelope is signed over the same bytes.
            ledger.metaPutBytes(PublicationRecord.key(held.height),
                    record.withEnvelope(ConsensusCodec.encodeEnvelope(envelope)).encode());
        }
        speculationMetrics.announced(held.height);
        log.info("Announced speculative app block early: height={}, msgs={}, hash={}, parent={}", held.height,
                block.messages().size(), HexUtil.encodeHexString(blockHash),
                HexUtil.encodeHexString(held.parentHash));
    }

    /**
     * D6d before an early announcement: every check of {@link #publicationRecheck} that does not need the parent's
     * commit, against the open parent round instead of the committed tip. Null when the block may be announced.
     * Message expiry is judged one round timeout ahead, so a block announced now is not refused for its TTL at the
     * parent's commit (that would cost a view, rule 5). Once announced, a check that fails at publication is D6a
     * rule 5.
     */
    private String announcementRecheck(AppBlock block, HeldSpeculation held) {
        PendingRound parent = held.parentRound;
        long height = block.height();
        if (height != parent.block.height() + 1 || !Arrays.equals(block.prevHash(), parent.blockHash)
                || !Arrays.equals(held.parentRoot, parent.block.stateRoot())) {
            return "parent";
        }
        if (block.view() != 0 || block.justification().length != 0 || !block.cert().signatures().isEmpty()
                || !signer.publicKeyHex().equalsIgnoreCase(leaderFor(height, 0, parent.blockHash))) {
            return "leader";
        }
        if (!votingAllowed() || !votingHealthy()) {
            return "gates";
        }
        if (!Arrays.equals(block.consensusContextDigest(), consensusContextProvider.apply(height))) {
            return "context";
        }
        if (AppBlockCodec.serialize(block).length > freshProposalMaxBytes(height)) {
            return "size";
        }
        if (systemWorkPending()) {
            return "system-work";
        }
        long now = wallClock.getAsLong();
        if (block.timestamp() < parent.block.timestamp() || block.timestamp() > now + maxForwardSkewMs) {
            return "clock";
        }
        if (maxBackwardSkewMs > 0) {
            return "backward-skew"; // full refuses such a chain at start (Q2); never announce on one
        }
        long expiryHorizon = (System.currentTimeMillis() + roundTimeoutMs) / 1000;
        for (AppMessage message : block.messages()) {
            if (message.isExpired(expiryHorizon)) {
                return "ttl";
            }
        }
        if (pool.firstUnselectable(block.messages()) != null) {
            return "pool";
        }
        if (config.l1StabilityDepth() > 0) {
            L1RefValidator validator = l1RefValidator;
            L1RefVerdict verdict = validator != null
                    ? validator.check(block.l1Slot(), block.l1BlockHash()) : L1RefVerdict.UNKNOWN;
            if (block.l1Slot() <= 0 || block.l1Slot() < parent.block.l1Slot() || verdict != L1RefVerdict.OK) {
                return "l1-ref";
            }
        }
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) {
            return "profile";
        }
        if (!verifySenderSeqs(block, "Speculative block")) {
            return "sender-seq";
        }
        return null;
    }

    /** D2 items 2–4 and 8, or null when they hold; items 5–7 are D4's barrier, the selection and D3a. */
    private String speculationPrecondition(PendingRound round, long height) {
        if (!round.proposedHere || round.view != currentView) {
            return "not-own-round";
        }
        if (ledger.tipHeight() + 1 != round.block.height()) {
            return "parent";
        }
        if (!votingAllowed() || !votingHealthy()) {
            return "gates";
        }
        if (usesCustomSequencerMode()) {
            return PipelineBarrier.Reason.SEQUENCER_MODE.label();
        }
        if (!signer.publicKeyHex().equalsIgnoreCase(leaderFor(height, 0, round.blockHash))) {
            return "not-leader";
        }
        if (ledger.metaBytes(PublicationRecord.key(height)) != null) {
            return "record";
        }
        return null;
    }

    /** {@code candidate} as a reader of the state after its parent, before any write (D2 input table). */
    private static AppStateReader readOnly(CandidateState candidate, long parentHeight) {
        return new AppStateReader() {
            @Override
            public Optional<byte[]> get(byte[] key) {
                return candidate.get(key);
            }

            @Override
            public byte[] stateRoot() {
                return candidate.stateRoot();
            }

            @Override
            public long committedHeight() {
                return parentHeight;
            }
        };
    }

    /**
     * D2b: the speculative child carries view 0 and an empty justification, passed explicitly: while its parent's
     * round is open, {@link #currentView} and {@link #currentJustification} may belong to the parent's view change.
     */
    private AppBlock childBlock(long height, byte[] prevHash, L1Ref l1Ref, long timestamp,
                                List<AppMessage> messages) {
        return new AppBlock(
                AppBlock.BLOCK_VERSION,
                config.chainId(),
                height,
                consensusContextProvider.apply(height),
                0L,
                prevHash,
                l1Ref != null ? l1Ref.slot() : 0L,
                l1Ref != null ? l1Ref.blockHash() : new byte[0],
                timestamp,
                AppBlockCodec.messagesRoot(messages),
                new byte[32],
                messages,
                signer.publicKey(),
                new byte[0],
                FinalityCert.empty());
    }

    /**
     * The child under the fresh-value limit {@code P - R(n)} at its height (ADR-068 D11), trimmed as
     * {@link #fitToBlockBytes} trims but without touching the pool (D2a); null when not even one message fits.
     */
    private AppBlock fitChild(long height, byte[] prevHash, L1Ref l1Ref, long timestamp, List<AppMessage> selected,
                              long limit) {
        List<AppMessage> list = new ArrayList<>(selected);
        while (!list.isEmpty()) {
            AppBlock child = childBlock(height, prevHash, l1Ref, timestamp, list);
            int size = AppBlockCodec.serialize(child).length;
            if (size <= limit) {
                return child;
            }
            int drop = Math.max(1, (int) ((long) list.size() * (size - limit) / size));
            list = new ArrayList<>(list.subList(0, Math.max(0, list.size() - drop)));
        }
        return null;
    }

    /**
     * Lane: executes the held child on its chained candidate, through the same apply path as the engine thread. It
     * reads nothing the engine thread mutates: the candidate and its parent's immutable node map, the committed store
     * rows D4 keeps unchanged at the parent's commit, and the machine. M2 precedence with ADR-067: this is always the
     * plain serial apply path; the parallel block executor, when a node configures one, is never engaged on the lane.
     */
    private AppliedBlock executeSpeculation(HeldSpeculation held) {
        // Before the hand-over: if this fails, the candidate is still the engine's, and its discard closes it.
        AppBlockExecutionContext context = AppBlockExecutionContext.fromValidatedBlock(held.block);
        held.handedOver.set(true);
        long start = System.nanoTime();
        try {
            AppliedBlock applied = applyOn(held.block, context, held.candidate);
            held.executionNanos = System.nanoTime() - start;
            speculationMetrics.built(held.executionNanos);
            fastCommitGate.recordLaneBuild(held.selectionNanos + held.executionNanos);
            return applied;
        } catch (RuntimeException | Error failure) {
            speculationMetrics.laneFailed(System.nanoTime() - start);
            throw failure;
        }
    }

    /**
     * D3a rule 2: closes {@code closingRound} first (the parent round, when the discard takes it too), then cancels
     * the lane's work or waits for it, then closes the child. Without a held speculation it only closes the round.
     */
    private void discardSpeculation(String reason, PendingRound closingRound) {
        HeldSpeculation held = heldSpeculation;
        heldSpeculation = null;
        if (held == null) {
            if (closingRound != null) {
                closingRound.applied.close();
            }
            return;
        }
        speculationMetrics.discarded(reason);
        log.debug("Speculative block at height {} discarded: {}", held.height, reason);
        laneTasks.remove(held.task);
        Throwable failure = null;
        long waitStart = System.nanoTime();
        try {
            held.task.discard(closingRound == null ? null : closingRound.applied::close);
        } catch (Throwable discardFailure) {
            failure = discardFailure;
        }
        speculationMetrics.laneWait(System.nanoTime() - waitStart);
        if (!held.handedOver.get()) {
            try {
                held.candidate.discard(); // the lane never started: the chained candidate is still the engine's
            } catch (Throwable closeFailure) {
                failure = mergeCleanupFailure(failure, closeFailure);
            }
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure != null) {
            throw new IllegalStateException("Failed to discard a speculative block", failure);
        }
    }

    /**
     * A held child whose parent has committed and that this tick cannot publish (a closed gate) is discarded, so it
     * never holds its backend read stamp longer than a tick.
     */
    private void discardCommittedParentSpeculation(String reason) {
        if (heldSpeculation != null && pendingRound == null) {
            discardSpeculationQuietly(reason);
        }
    }

    /** {@link #discardSpeculation} where a cleanup failure must not stop the caller; it is logged. */
    private void discardSpeculationQuietly(String reason) {
        try {
            discardSpeculation(reason, null);
        } catch (RuntimeException failure) {
            log.warn("Discarding a speculative block failed (errorType={})", callbackFailureType(failure));
        }
    }

    /**
     * ADR-069 D6 (M2): publishes the held speculative child at {@code height} now that its parent has committed, if
     * its inputs are still the serial inputs and every D6d recheck passes against the committed parent. In
     * {@code shadow} the same bytes are also executed serially here, and the serial result is published. Waits for
     * the lane if it is still executing (D8: at most one block's execution).
     *
     * @return true when a proposal went out; false when nothing was held or it was discarded, and the caller then
     *         builds serially, as without speculation
     */
    private Publication publishSpeculation(long height) {
        HeldSpeculation held = heldSpeculation;
        if (held == null) {
            return Publication.BUILD_SERIALLY;
        }
        if (held.announced) {
            // Its record binds (D6a): only the record path may publish it. Reached only when the record is gone or
            // void; nothing is built or signed this tick, the next one judges the height again.
            discardSpeculationQuietly("record");
            return Publication.STOP;
        }
        if (held.height != height || !Arrays.equals(held.parentHash, ledger.tipHash()) || !speculationActive()) {
            discardSpeculation(speculationActive() ? "parent" : "tripped", null);
            return Publication.BUILD_SERIALLY;
        }
        heldSpeculation = null; // the engine takes it over
        long waitStart = System.nanoTime();
        AppliedBlock applied = held.task.awaitAndTake();
        laneTasks.remove(held.task);
        long waitNanos = System.nanoTime() - waitStart;
        speculationMetrics.laneWait(waitNanos);
        if (applied == null) {
            Throwable laneFailure = held.task.failure();
            held.task.discard(null);
            if (!held.handedOver.get()) {
                held.candidate.discard();
            }
            speculationMetrics.discarded(laneFailure != null ? "lane-failed" : "lock");
            if (laneFailure != null) {
                log.warn("App-chain '{}': speculative execution of height {} failed (errorType={}); building it "
                        + "serially", config.chainId(), height, callbackFailureType(laneFailure));
            }
            return Publication.BUILD_SERIALLY;
        }
        AppliedBlock serial = null;
        try {
            String recheck = publicationRecheck(applied.block, held.parentRoot, true);
            if (recheck != null) {
                speculationMetrics.discarded(recheck);
                log.debug("Speculative block at height {} not published: {}", height, recheck);
                // A closed gate stops the tick: a serial build would sign behind it.
                return "gates".equals(recheck) ? Publication.STOP : Publication.BUILD_SERIALLY;
            }
            boolean fromLane = speculation != BlockSpeculation.SHADOW;
            if (!fromLane) {
                // Capture what is compared, then release the child (its read stamp) before the serial candidate
                // opens, so the serial execution never waits behind a pruner queued for the child's stamp.
                byte[] speculativeRoot = applied.block.stateRoot().clone();
                byte[] speculativeInputs = stagedSystemInputs(applied);
                AppliedBlock lane = applied;
                applied = null;
                lane.close();
                // The same bytes executed serially on the committed parent, at the normal point. The lane is idle.
                serial = applyBlock(held.block);
                if (Arrays.equals(serial.block.stateRoot(), speculativeRoot)
                        && Arrays.equals(stagedSystemInputs(serial), speculativeInputs)) {
                    speculationMetrics.hit();
                } else {
                    speculationMetrics.divergence();
                    tripSpeculation("shadow: the speculative execution of height " + height
                            + " differs from its serial execution");
                }
                // D6d again after the serial execution, immediately before publication.
                String fresh = freshnessRecheck(serial.block);
                if (fresh != null) {
                    speculationMetrics.discarded(fresh);
                    return Publication.BUILD_SERIALLY;
                }
            } else {
                speculationMetrics.hit();
            }
            AppliedBlock published = fromLane ? applied : serial;
            AppBlock block = published.block;
            PublicationRecord record = new PublicationRecord(height, block.prevHash(),
                    AppBlockCodec.serialize(block), null);
            // D2a: the removals the serial selection would have made, for messages still pooled.
            selectionPrunes += pool.remove(held.deferredRemovals);
            // Ownership moves to proposeApplied only now: until here, a failure closes it in the finally below.
            applied = null;
            serial = null;
            if (!proposeApplied(block, published, record, false, fromLane)) {
                return Publication.STOP;
            }
            speculationMetrics.published(height);
            // D11, per block: when the build started relative to now, how long the lane executed, how long the
            // engine waited for it, and whether shadow's serial execution replaced the speculative result.
            log.info("Published speculative app block: height={}, mode={}, msgs={}, startedMsAgo={}, laneExecMs={}, "
                            + "laneWaitMs={}", height, speculation.value(), block.messages().size(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - held.startedNanos),
                    TimeUnit.NANOSECONDS.toMillis(Math.max(0, held.executionNanos)),
                    TimeUnit.NANOSECONDS.toMillis(waitNanos));
            return Publication.PUBLISHED;
        } finally {
            Throwable failure = closeQuietly(serial, closeQuietly(applied, null));
            if (failure != null) {
                log.warn("Closing a speculative execution failed (errorType={})", callbackFailureType(failure));
            }
        }
    }

    /** What {@link #publishSpeculation} did, and whether the tick may go on to build the height serially. */
    private enum Publication {
        /** The held child went out. */
        PUBLISHED,
        /** Nothing was held, or it was discarded: build serially, as without speculation. */
        BUILD_SERIALLY,
        /** A gate is closed (or closed during execution): nothing more this tick. */
        STOP
    }

    /**
     * D10 shadow: the canonical writes the block's system inputs stage at its commit (effect, observation and
     * outcome rows), as RocksDB records them in a batch. Staged into a scratch batch only; nothing is written.
     */
    private byte[] stagedSystemInputs(AppliedBlock applied) {
        try (WriteBatch scratch = new WriteBatch()) {
            long height = applied.block.height();
            ledger.stageFx(scratch, height, applied.systemInputs.effects());
            ledger.stageObservations(scratch, height, applied.systemInputs.observations());
            ledger.stageOutcomes(scratch, height, applied.systemInputs.outcomes());
            return scratch.data();
        } catch (org.rocksdb.RocksDBException failure) {
            throw new IllegalStateException("Failed to stage system inputs for comparison", failure);
        }
    }

    private static Throwable closeQuietly(AppliedBlock applied, Throwable failure) {
        if (applied == null) {
            return failure;
        }
        try {
            applied.close();
            return failure;
        } catch (Throwable closeFailure) {
            return mergeCleanupFailure(failure, closeFailure);
        }
    }

    /**
     * D6 and D6d: what a speculative or recorded block must still satisfy at publication, against the committed
     * parent; null when it may be published, else the reason it may not (a {@code discarded} label).
     *
     * <p>Its inputs must still be the serial ones: the committed tip is its parent ({@code prevHash}, and the base
     * root when {@code expectedParentRoot} is given), the height's consensus context and fresh-value limit are those
     * it was built with, no mandatory L1 prefix or observation result is ready (a serial build would include it), and,
     * when {@code requirePooled}, every message is still pooled and above its sender's committed floor. The leader's
     * own choices (timestamp, L1 reference) are judged by the rechecks its members will run: the forward and backward
     * clock bounds (the backward one at half the bound, Q2), TTL, and the L1 reference and window.</p>
     */
    /**
     * The time-sensitive part of D6d, run again after any serial execution and immediately before publication: no
     * mandatory or result input became ready, both clock bounds (the backward one at half the bound, Q2), and TTL.
     */
    private String freshnessRecheck(AppBlock block) {
        return freshnessRecheck(block, false);
    }

    /**
     * As {@link #freshnessRecheck(AppBlock)}; for a {@code recorded} block (D6a: those bytes or nothing) the input
     * rule is the members' own: no mandatory input due at or below the block's L1 reference. A result or an L1 input
     * that became ready later goes into the next block instead (the D4.2 barrier builds that one serially), so it never
     * costs the recorded block a view. An unrecorded speculation keeps the stricter rule, where a discard is free.
     */
    private String freshnessRecheck(AppBlock block, boolean recorded) {
        if (recorded ? mandatoryInputDue.test(block.l1Slot()) : systemWorkPending()) {
            return recorded ? "l1-prefix" : "system-work";
        }
        long now = wallClock.getAsLong();
        if (block.timestamp() < timestampOf(tipBlock()) || block.timestamp() > now + maxForwardSkewMs) {
            return "clock";
        }
        if (maxBackwardSkewMs > 0 && block.timestamp() < now - maxBackwardSkewMs / 2) {
            return "age-out";
        }
        long nowSeconds = System.currentTimeMillis() / 1000;
        for (AppMessage message : block.messages()) {
            if (message.isExpired(nowSeconds)) {
                return "ttl";
            }
        }
        return null;
    }

    private String publicationRecheck(AppBlock block, byte[] expectedParentRoot, boolean requirePooled) {
        return publicationRecheck(block, expectedParentRoot, requirePooled, false);
    }

    /** {@code recorded}: the block of a publication record, judged by {@link #freshnessRecheck(AppBlock, boolean)}. */
    private String publicationRecheck(AppBlock block, byte[] expectedParentRoot, boolean requirePooled,
                                      boolean recorded) {
        long height = block.height();
        if (ledger.tipHeight() + 1 != height || !Arrays.equals(block.prevHash(), ledger.tipHash())) {
            return "parent";
        }
        if (expectedParentRoot != null) {
            byte[] committedRoot = ledger.stateRoot();
            if (!Arrays.equals(expectedParentRoot, committedRoot != null ? committedRoot : new byte[32])) {
                return "parent";
            }
        }
        if (currentView != 0 || pendingRound != null
                || !signer.publicKeyHex().equalsIgnoreCase(leaderFor(height, 0))) {
            return "leader";
        }
        if (!votingAllowed() || !votingHealthy()) {
            return "gates";
        }
        if (!Arrays.equals(block.consensusContextDigest(), consensusContextProvider.apply(height))) {
            return "context";
        }
        if (AppBlockCodec.serialize(block).length > freshProposalMaxBytes(height)) {
            return "size";
        }
        String fresh = freshnessRecheck(block, recorded);
        if (fresh != null) {
            return fresh;
        }
        if (requirePooled && pool.firstUnselectable(block.messages()) != null) {
            return "pool"; // gone from the pool, or an observation tick a serial drain would sweep now
        }
        AppBlock parent = tipBlock();
        if (config.l1StabilityDepth() > 0) {
            L1RefValidator validator = l1RefValidator;
            L1RefVerdict verdict = validator != null
                    ? validator.check(block.l1Slot(), block.l1BlockHash()) : L1RefVerdict.UNKNOWN;
            if (block.l1Slot() <= 0 || block.l1Slot() < (parent != null ? parent.l1Slot() : 0L)
                    || verdict != L1RefVerdict.OK) {
                return "l1-ref";
            }
        }
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) {
            return "profile";
        }
        if (!verifySenderSeqs(block, "Speculative block")) {
            return "sender-seq";
        }
        return null;
    }

    /**
     * ADR-069 D6a rule 2: while a publication record names the committed tip as its parent, the only proposal this
     * leader makes at {@code (height, 0)} is the recorded bytes, re-executed serially on the committed parent (rule
     * 4) and rechecked (rule 5). A record naming another parent is void once that other parent is durably committed
     * (rule 6), which it is when it is the tip: it is deleted and the height proceeds without it.
     *
     * @return true when the record decided this tick (a proposal went out, or nothing may be proposed)
     */
    private boolean proposeUnderPublicationRecord(long height) {
        byte[] stored = ledger.metaBytes(PublicationRecord.key(height));
        if (stored == null) {
            return false;
        }
        PublicationRecord record;
        AppBlock block;
        try {
            record = PublicationRecord.decode(stored);
            block = AppBlockCodec.deserializeCanonical(record.block(), proposalMaxBytes);
        } catch (RuntimeException undecodable) {
            recordUnpublishable(height, "undecodable");
            return true; // the bytes are unknown: those bytes or nothing means nothing (fail closed)
        }
        if (!Arrays.equals(record.prevHash(), ledger.tipHash())) {
            ledger.metaDeleteSync(PublicationRecord.key(height)); // rule 6: another parent is durably committed
            log.info("Publication record at height {} is void: its parent is not the committed block", height);
            prepareBuffer.release(height, AppBlockCodec.blockHash(block));
            return false;
        }
        byte[] blockHash = AppBlockCodec.blockHash(block);
        String key = height + ":" + HexUtil.encodeHexString(blockHash);
        String failure;
        if (record.height() != height || block.height() != height || block.view() != 0
                || block.justification().length != 0 || !block.cert().signatures().isEmpty()
                || !Arrays.equals(block.prevHash(), record.prevHash())
                || !Arrays.equals(block.proposer(), signer.publicKey())) {
            failure = "invalid";
        } else if (key.equals(unpublishableRecord)) {
            failure = "root";
        } else {
            failure = publicationRecheck(block, null, false, true);
        }
        HeldSpeculation announced = heldSpeculation;
        if (announced != null && (!announced.announced || announced.height != height)) {
            announced = null; // not this record's block: any engine execution below discards it first
        }
        if (failure != null && announced != null) {
            discardSpeculationQuietly("record"); // rule 5: its bytes are not published now
        }
        if (failure == null) {
            // D6a at the parent's commit (M3): an announced child still held, built on exactly this parent, is the
            // recorded block already executed; it is published without a second execution.
            AppliedBlock applied = takeAnnouncedExecution(announced, block, blockHash);
            boolean fromLane = applied != null;
            // Rule 4: otherwise the in-memory speculation is gone; execute the recorded bytes serially on the
            // committed parent and compare the root with the recorded header's before anything is signed.
            try {
                if (applied == null) {
                    applied = applyBlock(block);
                }
            } catch (RuntimeException | Error executionFailure) {
                rethrowIfJvmFatal(executionFailure);
                // Rule 5: the record stays; this tick proposes nothing, and the deadline check below runs on every
                // failed attempt, so the view still times out.
                log.warn("Re-executing the recorded block at height {} failed (errorType={})", height,
                        callbackFailureType(executionFailure));
                recordUnpublishable(height, "execution");
                return true;
            }
            boolean handedOver = false;
            try {
                if (Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
                    // D6d again after the serial execution, before anything is signed or relayed. A recheck that
                    // fails (an unreadable store) is rule 5 too.
                    String fresh;
                    try {
                        fresh = freshnessRecheck(block, true);
                    } catch (RuntimeException | Error recheckFailure) {
                        rethrowIfJvmFatal(recheckFailure);
                        fresh = "recheck-failed";
                    }
                    if (fresh != null) {
                        recordUnpublishable(height, fresh);
                        return true;
                    }
                    handedOver = true; // proposeApplied owns applied from here on
                    if (fromLane) {
                        selectionPrunes += pool.remove(announced.deferredRemovals); // D2a, at publication
                    }
                    if (proposeApplied(block, applied, record, true, fromLane)) {
                        if (fromLane) {
                            speculationMetrics.hit();
                            speculationMetrics.published(height);
                        }
                        log.info("Proposed the recorded speculative block at height {} (publication record{})",
                                height, fromLane ? ", announced early" : "");
                    } else {
                        recordUnpublishable(height, "gates");
                    }
                    return true;
                }
            } finally {
                if (!handedOver) {
                    Throwable closeFailure = closeQuietly(applied, null);
                    if (closeFailure != null) {
                        log.warn("Closing the replayed recorded block failed (errorType={})",
                                callbackFailureType(closeFailure));
                    }
                }
            }
            unpublishableRecord = key;
            speculationMetrics.divergence();
            tripSpeculation("the recorded block at height " + height + " re-executes to another state root");
            failure = "root";
        }
        recordUnpublishable(height, failure);
        return true;
    }

    /**
     * The lane's execution of {@code announced}, handed over to the caller, when it is exactly the recorded
     * {@code block} on the committed parent: the same block hash and root (the record was written from this result),
     * its parent the committed tip with the committed root, and speculation still active. Otherwise null, with the held speculation discarded, so the
     * caller executes the recorded bytes serially (rule 4).
     */
    private AppliedBlock takeAnnouncedExecution(HeldSpeculation announced, AppBlock block, byte[] blockHash) {
        if (announced == null) {
            return null;
        }
        byte[] committedRoot = ledger.stateRoot();
        if (!speculationActive() || !Arrays.equals(announced.parentHash, ledger.tipHash())
                || !Arrays.equals(announced.parentRoot, committedRoot != null ? committedRoot : new byte[32])) {
            discardSpeculationQuietly(speculationActive() ? "parent" : "tripped");
            return null;
        }
        heldSpeculation = null; // the engine takes it over
        long waitStart = System.nanoTime();
        AppliedBlock applied = announced.task.awaitAndTake();
        speculationMetrics.laneWait(System.nanoTime() - waitStart);
        laneTasks.remove(announced.task);
        if (applied == null) {
            announced.task.discard(null);
            if (!announced.handedOver.get()) {
                announced.candidate.discard();
            }
            speculationMetrics.discarded(announced.task.failure() != null ? "lane-failed" : "lock");
            return null;
        }
        // The record's bytes were serialized from this very result, so its hash and root identify it.
        if (!Arrays.equals(AppBlockCodec.blockHash(applied.block), blockHash)
                || !Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
            Throwable closeFailure = closeQuietly(applied, null);
            if (closeFailure != null) {
                log.warn("Closing a speculative execution failed (errorType={})", callbackFailureType(closeFailure));
            }
            speculationMetrics.discarded("parent");
            return null;
        }
        return applied;
    }

    /**
     * True when a publication record at {@code height} names the committed tip as its parent and carries the block
     * whose hash is {@code blockHash}. An unreadable record counts as not naming it.
     */
    private boolean publicationRecordNames(long height, byte[] blockHash) {
        byte[] stored = ledger.metaBytes(PublicationRecord.key(height));
        if (stored == null) {
            return false;
        }
        try {
            PublicationRecord record = PublicationRecord.decode(stored);
            return Arrays.equals(record.prevHash(), ledger.tipHash()) && Arrays.equals(AppBlockCodec.blockHash(
                    AppBlockCodec.deserializeCanonical(record.block(), proposalMaxBytes)), blockHash);
        } catch (RuntimeException undecodable) {
            return false;
        }
    }

    /**
     * D6a rule 5: "those bytes or nothing". Nothing is signed for the recorded bytes and no other fresh value is
     * sent at {@code (height, 0)}. The record is pending work: at the round deadline this leader votes to time the
     * view out, so the chain moves to view 1 even when every follower is idle (#145).
     */
    private void recordUnpublishable(long height, String reason) {
        String logged = height + ":" + reason;
        if (!logged.equals(unpublishableRecordLogged)) {
            unpublishableRecordLogged = logged;
            speculationMetrics.discarded("record-" + reason);
            log.warn("App-chain '{}': not proposing at height {} view 0: its publication record cannot be published "
                    + "({}); the view will time out", config.chainId(), height, reason);
        }
        // A closed gate signs nothing, a timeout included: the deadline check resumes on the first tick that finds
        // voting healthy again (the record stays).
        if (System.currentTimeMillis() - heightStartedAt > currentRoundTimeoutMs()
                && votingAllowed() && votingHealthy()) {
            broadcastTimeout(height, currentView + 1);
        }
    }

    /**
     * D6a rule 7: the record of a committed height is deleted, and a record for the next height that names another
     * parent is void (rule 6). Local cleanup only: a record left behind binds nothing, because only the record at
     * {@code tip + 1} naming the tip is ever read.
     */
    private void cleanPublicationRecords(AppBlock committed, byte[] committedHash) {
        try {
            if (ledger.metaBytes(PublicationRecord.key(committed.height())) != null) {
                ledger.metaDelete(PublicationRecord.key(committed.height()));
            }
            byte[] next = ledger.metaBytes(PublicationRecord.key(committed.height() + 1));
            if (next != null && !Arrays.equals(PublicationRecord.decode(next).prevHash(), committedHash)) {
                ledger.metaDeleteSync(PublicationRecord.key(committed.height() + 1));
                log.info("Publication record at height {} is void: another block committed at its parent's height",
                        committed.height() + 1);
            }
        } catch (RuntimeException failure) {
            log.warn("Publication record cleanup after height {} failed (errorType={})", committed.height(),
                    callbackFailureType(failure));
        }
    }

    /**
     * ADR-069 D9 (ADR-067 D8's proposer rule): a round whose block this leader built speculatively ended without a
     * certificate. Its block is re-applied serially on the committed parent; another root counts a divergence and
     * trips speculation off. Local and advisory: no failure here reaches the caller.
     */
    private void recheckRejectedSpeculativeRound(PendingRound failedRound) {
        if (failedRound == null || !failedRound.speculative
                || ledger.tipHeight() != failedRound.block.height() - 1) {
            return;
        }
        try (AppliedBlock serial = applyBlock(failedRound.block.withCert(FinalityCert.empty()))) {
            if (!Arrays.equals(serial.block.stateRoot(), failedRound.block.stateRoot())) {
                speculationMetrics.divergence();
                tripSpeculation("the rejected speculative block at height " + failedRound.block.height()
                        + " re-executes serially to another state root");
            }
        } catch (RuntimeException | Error failure) {
            rethrowIfJvmFatal(failure);
            log.warn("Serial recheck of the rejected speculative block at height {} did not complete "
                    + "(errorType={})", failedRound.block.height(), callbackFailureType(failure));
        }
    }

    /** Build an unapplied candidate block (state-root placeholder) for the given messages. */
    private AppBlock buildCandidateBlock(long height, byte[] prevHash, L1Ref l1Ref,
                                         long timestamp, List<AppMessage> messages) {
        return new AppBlock(
                AppBlock.BLOCK_VERSION,
                config.chainId(),
                height,
                consensusContextProvider.apply(height),
                currentView,
                prevHash,
                l1Ref != null ? l1Ref.slot() : 0L,
                l1Ref != null ? l1Ref.blockHash() : new byte[0],
                timestamp,
                AppBlockCodec.messagesRoot(messages),
                new byte[32],                    // placeholder until applied
                messages,
                signer.publicKey(),
                currentJustification,
                FinalityCert.empty());
    }

    /** The highest prepared QC of the installed NewView, or null when the view admits a fresh value. */
    private CertifiedConsensusCodec.QuorumCertificate installedPreparedQc() {
        if (currentView == 0 || currentJustification.length == 0) {
            return null;
        }
        return highestPrepared(CertifiedConsensusCodec.decodeNewView(currentJustification));
    }

    /**
     * The exact origin bytes of the value {@code qc} certifies, else null (ADR-068 D3): the stored prepared value, or
     * else the proposal or re-proposal this member vote-locked. Both must carry the QC's block hash and value hash. The
     * vote-lock envelope's TTL does not matter here: the QC certifies the bytes, not the envelope. An undecodable
     * record counts as not held, so the leader times out instead of failing on it every tick.
     */
    private AppBlock preparedBytes(long height, CertifiedConsensusCodec.QuorumCertificate qc) {
        byte[] encoded = ledger.metaBytes("consensus_prepared_value_" + height);
        if (encoded != null) {
            AppBlock prepared = null;
            try {
                prepared = AppBlockCodec.deserializeCanonical(encoded, proposalMaxBytes);
            } catch (RuntimeException undecodable) {
                if (undecodablePreparedValueLogged != height) {
                    undecodablePreparedValueLogged = height;
                    log.warn("The stored prepared value at height {} cannot be decoded; it is not used", height);
                }
            }
            if (prepared != null && certifiedBy(prepared, height, qc)) {
                return prepared;
            }
        }
        Optional<byte[]> locked = ledger.voteLockEnvelope(height);
        if (locked.isEmpty()) {
            return null;
        }
        AppBlock proposal;
        try {
            AppMessage envelope = ConsensusCodec.decodeEnvelope(locked.get());
            if (ConsensusCodec.TOPIC_PROPOSE.equals(envelope.getTopic())) {
                proposal = AppBlockCodec.deserializeCanonical(envelope.getBody(), proposalMaxBytes);
            } else if (ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())) {
                // ADR-070 D10: a compact vote lock keeps the full bytes it voted for, checked against its envelope.
                byte[] value = ledger.metaBytes(AppLedgerStore.lockedValueKey(height));
                if (value == null || !CompactProposalCodec.describes(envelope.getBody(), value, proposalMaxBytes)) {
                    return null;
                }
                proposal = AppBlockCodec.deserializeCanonical(value, proposalMaxBytes);
            } else if (ConsensusCodec.TOPIC_REPROPOSE.equals(envelope.getTopic())) {
                proposal = CertifiedConsensusCodec.decodeRepropose(envelope.getBody(), reproposeMaxBytes(height),
                        proposalMaxBytes).block();
            } else {
                return null;
            }
        } catch (RuntimeException undecodable) {
            if (undecodableLockLogged != height) {
                undecodableLockLogged = height;
                log.warn("The vote-locked proposal at height {} cannot be decoded; it is not used as the "
                        + "prepared value", height);
            }
            return null;
        }
        return certifiedBy(proposal, height, qc) ? proposal : null;
    }

    private static boolean certifiedBy(AppBlock block, long height, CertifiedConsensusCodec.QuorumCertificate qc) {
        return block.height() == height && block.cert().signatures().isEmpty()
                && Arrays.equals(AppBlockCodec.blockHash(block), qc.blockHash())
                && Arrays.equals(AppBlockCodec.valueHash(block), qc.valueHash());
    }

    /**
     * ADR-068 D11 live membership rule: the governed membership commands (hex of their bodies) whose activation in
     * {@code block} would break the reserve floor. Every member decides alike from the committed governance state and
     * membership.
     */
    private Set<String> floorBreakingCommands(AppBlock block) {
        GovernedMembership current = governance;
        if (current == null || block.messages().stream()
                .noneMatch(message -> GovernedMembership.TOPIC.equals(message.getTopic()))) {
            return Set.of();
        }
        Set<String> breaking = new java.util.LinkedHashSet<>();
        for (GovernedMembership.Activation activation : current.simulateActivations(block)) {
            if (reserveFloorViolation(config, activation.effect().members().size()) != null) {
                breaking.add(activation.commandHex());
            }
        }
        return breaking;
    }

    /**
     * ADR-068 D11: the largest re-proposal body at {@code height}, the origin block bound plus the framing {@code W};
     * at the one legacy height of a cutover (D7) the old build's value may need its full NewView on top,
     * {@code P + R(n) + 64}.
     */
    private long reproposeMaxBytes(long height) {
        long bound = proposalMaxBytes + CertifiedConsensusCodec.REPROPOSE_FRAMING_BYTES;
        return height == legacyHeight ? Math.max(bound, legacyReproposeMaxBytes) : bound;
    }

    /** ADR-068 D11: the fresh-value limit at {@code height}, {@code P - R(n)} for its membership. */
    public long freshProposalMaxBytes(long height) {
        return freshProposalMaxBytes(proposalMaxBytes, group.membersAt(height).size());
    }

    /**
     * ADR-068 D11 {@code R(n) = n * (MAX_TIMEOUT_BYTES + 48) + 64}: the normative upper bound of a canonical NewView
     * certificate for {@code members} members. {@code R(32)} is 296,512 bytes.
     */
    public static long newViewReserve(int members) {
        return (long) members * (CertifiedConsensusCodec.MAX_TIMEOUT_BYTES + 48L) + 64L;
    }

    /** ADR-068 D11: {@code P - R(n)}, the largest fresh proposal for {@code members} members. */
    public static long freshProposalMaxBytes(long proposalMaxBytes, int members) {
        return proposalMaxBytes - newViewReserve(members);
    }

    /** ADR-068 D11: the QC-less NewView a fresh view &gt; 0 block carries, bounded by 192 bytes per timeout. */
    static long qcLessNewViewBound(int members) {
        return (long) members * 192L + 64L;
    }

    /**
     * ADR-068 D11 floor, or null when it holds: {@code P - R(n) >= maxMessageBytes + BLOCK_ENVELOPE_HEADROOM_BYTES
     * + (n * 192 + 64)}, so a fresh block at any view keeps room for one maximal message.
     */
    public static String reserveFloorViolation(AppChainConfig config, int members) {
        return reserveFloorViolation(config.proposalMaxBytes(), config.maxMessageBytes(), members);
    }

    /** {@link #reserveFloorViolation(AppChainConfig, int)} from the two sizes it depends on. */
    static String reserveFloorViolation(long proposalMaxBytes, int maxMessageBytes, int members) {
        long fresh = freshProposalMaxBytes(proposalMaxBytes, members);
        long required = (long) maxMessageBytes + AppChainConfig.BLOCK_ENVELOPE_HEADROOM_BYTES
                + qcLessNewViewBound(members);
        return fresh >= required ? null : "REPROPOSE_RESERVE_EXCEEDS_BLOCK_BUDGET: with " + members
                + " member(s) a fresh proposal may use " + fresh + " bytes, below the " + required
                + " needed for one maximal message and its NewView";
    }

    /**
     * Leader side of ADR-068 D3: re-propose the exact origin bytes of the prepared value in the current view, with
     * the installed NewView. The round votes in the current view; the block keeps its origin view, proposer and
     * justification, so the value keeps its one block hash.
     */
    /**
     * @return true when the re-proposal went out; false when this leader does not re-propose this tick (its own
     *         lock, its L1 view or a local fault), in which case it times out like a follower at the view deadline
     */
    private boolean repropose(long height, AppBlock block) {
        byte[] blockHash = AppBlockCodec.blockHash(block);
        Optional<AppLedgerStore.PrepareVoteLock> lock = ledger.prepareVoteLock(height);
        if (lock.isPresent() && (lock.get().view() > currentView || lock.get().view() == currentView
                && !Arrays.equals(lock.get().blockHash(), blockHash))) {
            splitVotesObserved.incrementAndGet();
            log.warn("Not re-proposing at height {} view {}: durable lock at view {}", height, currentView,
                    lock.get().view());
            return false;
        }
        // The leader runs the exact-value L1 rules its followers run (ADR-068 D3) before it locks or signs:
        // MISMATCH means it does not re-propose; AHEAD means it waits for its L1 view.
        AppBlockExecutionContext executionContext = executionContext(block, "Re-proposal");
        L1RefVerdict l1 = executionContext == null ? L1RefVerdict.MISMATCH
                : recoveredValueL1Verdict(block, tipBlock(), executionContext);
        if (l1 == L1RefVerdict.AHEAD) {
            log.debug("Not re-proposing at height {} view {} yet: its L1 evidence is ahead of the local L1 view",
                    height, currentView);
            return false;
        }
        if (l1 == L1RefVerdict.MISMATCH) {
            String logged = height + ":" + currentView;
            if (!logged.equals(missingPreparedValueLogged)) {
                missingPreparedValueLogged = logged;
                log.warn("Not re-proposing at height {} view {}: the prepared value contradicts this member's L1 "
                        + "view", height, currentView);
            }
            return false;
        }
        AppliedBlock applied;
        try {
            applied = applyBlock(block, executionContext);
        } catch (RuntimeException | Error failure) {
            rethrowIfJvmFatal(failure);
            faultedRecoveredValue = height + ":" + currentView;
            log.error("Not re-proposing at height {} view {}: re-executing the prepared value failed here "
                    + "(errorType={})", height, currentView, callbackFailureType(failure));
            return false;
        }
        if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
            // Execution never sees view, proposer or certificate of the recovered block, so this is a local fault.
            applied.close();
            faultedRecoveredValue = height + ":" + currentView;
            log.error("Not re-proposing at height {} view {}: the prepared value re-executes to another state root "
                    + "here", height, currentView);
            return false;
        }
        if (!votingHealthy()) {
            // An external observation source became unhealthy during re-execution: do not lock, sign or publish.
            applied.close();
            return false;
        }
        PendingRound round = publishPendingRound(block, blockHash, applied, currentView);
        blockInFlightHook.accept(block);
        // Persist before signing: at most one prepare for this height/view.
        ledger.putVoteLock(height, round.view, blockHash);
        round.prepares.put(signer.publicKeyHex(),
                signer.sign(certifiedVoteDigest(CertifiedConsensusCodec.Phase.PREPARE, round)));
        round.sentNanos = System.nanoTime(); // D2 fast-commit: the round-trip starts at the send
        AppMessage envelope = broadcast.apply(ConsensusCodec.TOPIC_REPROPOSE,
                CertifiedConsensusCodec.encodeRepropose(currentView, currentJustification,
                        AppBlockCodec.serialize(block)));
        if (envelope != null) {
            ledger.putVoteLockEnvelope(height, ConsensusCodec.encodeEnvelope(envelope));
        }
        log.info("Re-proposed prepared app block: height={}, view={}, origin view={}, hash={}",
                height, currentView, block.view(), HexUtil.encodeHexString(blockHash));
        round.proposedHere = true;
        broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
        replayBufferedPrepares(round);
        maybePrepare();
        // ADR-069 D7: a re-proposal keeps N's bytes, so its child may be speculated again (view 0, D2b).
        scheduleSpeculation(round);
        return true;
    }

    /**
     * Drop trailing messages until the serialized block fits {@code maxBlockBytes}.
     * Drops proportionally to the overflow so it converges in a couple of passes;
     * the removed messages remain in the pool for the next block.
     */
    private List<AppMessage> fitToBlockBytes(long height, byte[] prevHash, L1Ref l1Ref,
                                             long timestamp, List<AppMessage> candidates,
                                             int mandatoryCount, long limit) {
        List<AppMessage> list = new ArrayList<>(candidates);
        while (list.size() > Math.max(mandatoryCount, 1)) {
            int size = AppBlockCodec.serialize(
                    buildCandidateBlock(height, prevHash, l1Ref, timestamp, list)).length;
            if (size <= limit) {
                break;
            }
            int drop = Math.max(1, (int) ((long) list.size()
                    * (size - limit) / size));
            drop = Math.min(drop, list.size() - mandatoryCount);
            list = new ArrayList<>(list.subList(0, list.size() - drop));
        }
        while (mandatoryCount > 1 && AppBlockCodec.serialize(
                buildCandidateBlock(height, prevHash, l1Ref, timestamp, list)).length
                > limit) {
            mandatoryCount--;
            list = new ArrayList<>(list.subList(0, mandatoryCount));
        }
        if (!list.isEmpty() && AppBlockCodec.serialize(
                buildCandidateBlock(height, prevHash, l1Ref, timestamp, list)).length
                > limit) {
            if (mandatoryCount > 0) {
                unencodableMandatoryInputHandler.accept(list.getFirst());
                throw new IllegalStateException("OBSERVATION_UNENCODABLE");
            }
            AppMessage impossible = list.getFirst();
            pool.remove(List.of(impossible));
            log.warn("App-chain '{}': message {} cannot fit in an otherwise empty v1 block "
                            + "under the proposal byte budget ({}) — dropping it",
                    config.chainId(), impossible.getMessageIdHex(), limit);
            return List.of();
        }
        if (list.size() < candidates.size()) {
            log.info("App-chain '{}': proposal trimmed to fit block.max-bytes — {} of {} messages "
                    + "(the rest stay pooled for the next block)",
                    config.chainId(), list.size(), candidates.size());
        }
        return list;
    }

    // ------------------------------------------------------------------
    // Message handling (proposer + follower)
    // ------------------------------------------------------------------

    private void doHandleConsensusMessage(AppMessage message) {
        try {
            reconcileWithDurableTip();
            if (!votingAllowed()) {
                // ADR-068 D7: below the cutover target this member only answers for heights it has finalized.
                if (ConsensusCodec.TOPIC_TIMEOUT.equals(message.getTopic())) {
                    CertifiedConsensusCodec.Timeout timeout = CertifiedConsensusCodec.decodeTimeout(message.getBody());
                    if (timeout.height() <= ledger.tipHeight()) {
                        respondWithKnownFinality(message, timeout);
                    }
                }
                return;
            }
            switch (message.getTopic()) {
                case ConsensusCodec.TOPIC_PROPOSE -> handleProposal(message, message.getBody());
                case ConsensusCodec.TOPIC_PROPOSE_COMPACT -> handleCompactProposal(message);
                case ConsensusCodec.TOPIC_NEED_FULL -> handleNeedFull(message);
                case ConsensusCodec.TOPIC_REPROPOSE -> handleRepropose(message);
                case ConsensusCodec.TOPIC_PREPARE -> handlePrepare(message);
                case ConsensusCodec.TOPIC_PREPARED -> handlePrepared(message);
                case ConsensusCodec.TOPIC_COMMIT -> handleCommit(message);
                case ConsensusCodec.TOPIC_TIMEOUT -> handleTimeout(message);
                case ConsensusCodec.TOPIC_NEW_VIEW -> handleNewView(message);
                case ConsensusCodec.TOPIC_CERT -> handleCertNotice(message);
                default -> log.debug("Ignoring unknown consensus topic: {}", message.getTopic());
            }
        } catch (Throwable e) {
            log.error("Error handling consensus message on {} (errorType={})",
                    message.getTopic(), callbackFailureType(e));
            rethrowIfJvmFatal(e);
        }
    }

    /**
     * Judges a proposal. ADR-069 D6c: once a block decodes at the open height in an envelope its proposer sent, every
     * outcome except a live deferral (a rejection, an exhausted deferral, a vote with a serial execution) leaves no
     * pre-execution entry for its bytes, so none keeps its read stamp on an idle chain.
     */
    private void handleProposal(AppMessage envelope, byte[] blockBytes) {
        long deferrals = proposalDeferrals;
        authenticProposal = null;
        try {
            judgeProposal(envelope, blockBytes);
        } finally {
            AppBlock judged = authenticProposal;
            authenticProposal = null;
            if (judged != null && proposalDeferrals == deferrals) {
                PreExecution entry = preExecutions.get(judged.height());
                if (entry != null && Arrays.equals(entry.bytes, AppBlockCodec.serialize(judged))) {
                    preExecutions.remove(judged.height());
                    discardPreExecution(entry, null);
                }
            }
        }
    }

    /** Engine thread: the open-height proposal {@link #judgeProposal} found authentic, until it returns. */
    private AppBlock authenticProposal;

    /**
     * Today's proposal path. {@code blockBytes} is the full block: the envelope's body for {@code ~consensus/propose},
     * or the block rebuilt from a compact envelope (ADR-070 D4 step 4), which is then the proposer's envelope: the
     * one deferred, persisted with the vote lock and re-gossiped.
     */
    private void judgeProposal(AppMessage envelope, byte[] blockBytes) {
        long judgeStart = System.nanoTime();
        boolean compact = ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic());
        // ADR-070 I9: for a compact envelope these limits apply to the rebuilt block, not to the compact body.
        if (blockBytes == null || blockBytes.length == 0 || blockBytes.length > proposalMaxBytes) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Proposal exceeds the v3 proposal byte budget ({} > {}) — rejecting",
                    blockBytes == null ? 0 : blockBytes.length, proposalMaxBytes);
            if (compact) {
                compactMetrics.rejected("size");
            }
            return;
        }
        AppBlock block = AppBlockCodec.deserializeCanonical(blockBytes, proposalMaxBytes);
        if (!validBlockProfile(block, "Proposal", true)) {
            return;
        }
        long expectedHeight = ledger.tipHeight() + 1;

        if (block.height() <= ledger.tipHeight()) {
            return; // already finalized
        }
        if (block.height() != expectedHeight && compact) {
            return; // ADR-070: only the open height is rebuilt; the compact handler holds and defers the envelope
        }
        if (block.height() != expectedHeight) {
            // Ahead of our tip: our commit of height-1 may simply be in flight.
            // The transport never re-delivers an acked message id in a session,
            // so dropping here would lose the proposal PERMANENTLY (catch-up
            // cannot fetch unfinalized heights) — defer and retry instead.
            if (block.height() == expectedHeight + 1 && Arrays.equals(block.proposer(), envelope.getSender())
                    && !Arrays.equals(block.proposer(), signer.publicKey()) && leadsHeldHeight(block)) {
                // An echo of this leader's own early proposal is not held: its record publishes it (D6a).
                holdNextHeightProposal(block, envelope);
                maybePreExecute();
            }
            deferProposal(envelope, block, "ahead of local tip (expected " + expectedHeight + ")");
            return;
        }
        if (Arrays.equals(block.proposer(), envelope.getSender())) {
            // ADR-069 D6c: from here every outcome but a live deferral ends this block's pre-execution entry.
            authenticProposal = block;
        }
        // ADR-068 D11: followers enforce the fresh-value limit P - R(n) in place of P, so every value a quorum can
        // prepare still fits its later re-proposal. Judged only at the open height: the membership of a later height
        // is final only once its parent commits (a governed change can take effect there).
        long freshLimit = freshProposalMaxBytes(block.height());
        if (blockBytes.length > freshLimit) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Proposal exceeds the fresh proposal limit ({} > {}) at height {} — rejecting",
                    blockBytes.length, freshLimit, block.height());
            if (compact) {
                compactMetrics.rejected("fresh-limit");
            }
            return;
        }
        if (!votingHealthy()) {
            deferProposal(envelope, block, "external observation source is unhealthy");
            return;
        }
        if (pendingRound != null && pendingRound.block.height() == block.height()
                && pendingRound.view == block.view()
                && Arrays.equals(pendingRound.blockHash, AppBlockCodec.blockHash(block))) {
            return; // already tracking this exact round (own proposal / re-gossip echo), ADR-068 D3 step 4
        }
        if (block.view() == 0 && currentView == 0 && pendingRound == null
                && Arrays.equals(block.proposer(), signer.publicKey())
                && publicationRecordNames(block.height(), AppBlockCodec.blockHash(block))) {
            // ADR-069 D6a: an echo of this leader's own recorded block is never voted on as a member would; the
            // record recovery rechecks it first.
            proposeUnderPublicationRecord(block.height());
            return;
        }
        // Authenticity: the envelope must be signed by the block's claimed
        // proposer — nobody can inject a block in another member's name
        if (!Arrays.equals(block.proposer(), envelope.getSender())) {
            log.warn("Proposal envelope sender does not match the block proposer — rejecting");
            return;
        }
        if (block.view() > currentView + maxFutureViewLead) {
            log.warn("Proposal at height {} is too far ahead of view {} — rejecting",
                    block.height(), currentView);
            return;
        }
        if (block.view() == 0 && usesCustomSequencerMode()) {
            SequencerMode.ProposalEligibility eligibility =
                    sequencerMode.checkProposal(block.proposer(), block.height());
            if (eligibility == SequencerMode.ProposalEligibility.DEFER) {
                deferProposal(envelope, block, "custom sequencer is not ready");
                return;
            }
            if (eligibility == SequencerMode.ProposalEligibility.REJECT) {
                log.warn("Proposal at height {} is not eligible under custom sequencer mode '{}' "
                        + "— rejecting", block.height(), sequencerMode.id());
                return;
            }
        } else if (!HexUtil.encodeHexString(block.proposer()).equalsIgnoreCase(
                leaderFor(block.height(), block.view()))) {
            log.warn("Proposal at height {} view {} is not from the deterministic leader — "
                    + "rejecting", block.height(), block.view());
            return;
        }
        if (!Arrays.equals(block.prevHash(), ledger.tipHash())) {
            log.warn("Proposal prev-hash mismatch at height {} — rejecting", block.height());
            return;
        }
        if (!Arrays.equals(block.messagesRoot(), AppBlockCodec.messagesRoot(block.messages()))) {
            log.warn("Proposal messages-root mismatch — rejecting");
            return;
        }
        if (!Arrays.equals(block.consensusContextDigest(),
                consensusContextProvider.apply(block.height()))) {
            log.warn("Proposal consensus context mismatch at height {} — rejecting",
                    block.height());
            return;
        }
        if (block.view() > currentView && block.justification().length > 0) {
            try {
                CertifiedConsensusCodec.NewViewCertificate certificate =
                        CertifiedConsensusCodec.decodeNewView(block.justification());
                if (validateNewView(certificate)) {
                    installNewView(certificate, block.justification());
                }
            } catch (RuntimeException malformedOrConflicting) {
                log.warn("Proposal carries invalid new-view evidence at height {} — rejecting",
                        block.height());
                return;
            }
        }
        if (block.view() != currentView
                || block.view() == 0 && block.justification().length != 0
                || block.view() > 0 && block.justification().length == 0) {
            log.warn("Proposal view or justification mismatch at height {} — rejecting",
                    block.height());
            return;
        }
        // ADR-068 D3: a propose is a fresh value only. At view > 0 its NewView must carry no prepared QC; a prepared
        // value is re-proposed with its origin bytes on ~consensus/repropose.
        if (block.view() > 0 && !freshValueAdmitted(block)) {
            log.warn("Proposal at height {} view {} violates the prepared-value rule — rejecting",
                    block.height(), block.view());
            return;
        }
        AppBlock parent = tipBlock();
        if (block.timestamp() < timestampOf(parent)) {
            log.warn("Proposal timestamp precedes its parent at height {} — rejecting", block.height());
            return;
        }
        // D12 vote rule: a fresh value may lead this voter's clock by at most the profile skew.
        // A fresh value only ahead of that bound goes to the bounded proposal retry: a parent stamped by a faster
        // clock can put an immediate next block just past a slower voter's bound, which a moment later it is not.
        // The bound itself is unchanged and is checked again on every retry, before any vote.
        if (block.timestamp() > wallClock.getAsLong() + maxForwardSkewMs) {
            log.warn("Proposal timestamp is more than {} ms ahead of the local clock at height {} "
                    + "— not voting yet", maxForwardSkewMs, block.height());
            deferProposal(envelope, block, "timestamp ahead of the local clock");
            return;
        }
        // ADR-059 framework addition 8 (opt-in): a fresh value may trail this voter's
        // clock by at most the profile's backward skew, so an idle chain's proposer
        // cannot backdate block time. A re-proposed prepared value is exempt: it arrives on
        // ~consensus/repropose (ADR-068 D3), which applies neither clock bound.
        if (maxBackwardSkewMs > 0
                && block.timestamp() < wallClock.getAsLong() - maxBackwardSkewMs) {
            log.warn("Proposal timestamp is more than {} ms behind the local clock at height {} "
                    + "— rejecting", maxBackwardSkewMs, block.height());
            return;
        }
        if (!verifyProposalL1Ref(envelope, block, parent)) {
            return;
        }
        // Every message inside the block must be a valid, member-signed envelope
        // whose body is within the per-message limit (the DoS guard now lives
        // here so the transport frame limit can be relaxed for whole-block
        // proposals — block-bytes fix). A propose is a fresh value only (ADR-068 D3), so every message must be
        // unexpired; a re-proposed prepared value is exempt from expiry on ~consensus/repropose.
        long now = System.currentTimeMillis() / 1000;
        Set<AppMessage> signed = signedEnvelopes(block.messages());
        for (AppMessage message : block.messages()) {
            if (!validFinalizedMessageProfile(message)
                    || !message.hasValidMessageId() || message.isExpired(now)
                    || !verifyMemberSignature(message, block.height(), signed.contains(message))) {
                log.warn("Proposal contains an invalid message at height {} — rejecting block",
                        block.height());
                return;
            }
            if (!authorizedResultMessage(message)) {
                log.warn("Proposal contains effect result {} from a non-designated signer — "
                        + "rejecting block", message.getMessageIdHex());
                return;
            }
        }
        AppBlock executionBlock = block.withCert(FinalityCert.empty());
        AppBlockExecutionContext executionContext = executionContext(executionBlock, "Proposal");
        if (executionContext == null || !verifyProposalObservations(envelope, executionContext)) {
            return;
        }
        if (!verifySenderSeqs(block, "Proposal")) {
            return;
        }
        Set<String> floorBreaking = floorBreakingCommands(block);
        if (!floorBreaking.isEmpty()) {
            log.warn("Proposal at height {} activates a governed membership change that breaks the reserve floor "
                    + "— not voting ({} command(s))", block.height(), floorBreaking.size());
            return;
        }

        byte[] blockHash = AppBlockCodec.blockHash(block);
        Optional<AppLedgerStore.PrepareVoteLock> lock =
                ledger.prepareVoteLock(block.height());
        if (lock.isPresent() && (lock.get().view() > block.view()
                || lock.get().view() == block.view()
                && !Arrays.equals(lock.get().blockHash(), blockHash))) {
            // Never prepare two values in one view or move a durable lock
            // backwards. A certified higher view may replace an unprepared
            // lower-view value under the NewView safe-value rule.
            splitVotesObserved.incrementAndGet();
            log.warn("Refusing prepare at height {} view {} due to durable lock at view {}",
                    block.height(), block.view(), lock.get().view());
            return;
        }

        // Independent re-execution: state root must match byte-for-byte
        if (pendingRound != null) {
            discardRound("proposal");
        } else if (heldSpeculation != null) {
            discardSpeculation("proposal", null);
        }
        AppliedBlock applied;
        long executionStart = System.nanoTime();
        try {
            applied = executeForVote(block, executionBlock, blockHash, executionContext);
        } catch (RuntimeException failure) {
            // D11: a proposal carrying a refused topic message is invalid, like an unauthorized result message
            TopicRefusedException refused = TopicRefusedException.causeOf(failure).orElseThrow(() -> failure);
            log.warn("Proposal at height {} carries a refused topic message ({}) — rejecting",
                    block.height(), refused.refusal());
            return;
        }
        // ADR-069 D11: the member's validation and execution time, recorded separately (V1 splits P with them).
        speculationMetrics.proposalJudged(executionStart - judgeStart, System.nanoTime() - executionStart);
        if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
            try (applied) {
                log.warn("Proposal state-root mismatch at height {} (local {} vs proposed {}) — rejecting",
                        block.height(),
                        HexUtil.encodeHexString(applied.block.stateRoot()),
                        HexUtil.encodeHexString(block.stateRoot()));
                rootMismatchSeen(block, "proposal");
            }
            return;
        }

        if (!votingHealthy()) {
            applied.close();
            deferProposal(envelope, block, "external observation source became unhealthy");
            return;
        }

        CompactRound rebuilt = compact ? compactRound : null;
        PendingRound round = publishPendingRound(block, blockHash, applied, block.view());
        try {
            blockInFlightHook.accept(block);
            if (compact) {
                // ADR-070 D10: the lock, the compact envelope and the full bytes in one synced batch, before the
                // prepare leaves.
                ledger.putVoteLockWithValue(block.height(), round.view, blockHash,
                        ConsensusCodec.encodeEnvelope(envelope), blockBytes);
            } else {
                ledger.putVoteLock(block.height(), round.view, blockHash);
                // Persist the original proposer-signed envelope for partial-round
                // re-gossip (ADR 008.2 §2.3)
                ledger.putVoteLockEnvelope(block.height(), ConsensusCodec.encodeEnvelope(envelope));
            }

            byte[] signature = signer.sign(certifiedVoteDigest(
                    CertifiedConsensusCodec.Phase.PREPARE, round));
            round.prepares.put(signer.publicKeyHex(), signature);
            broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
            log.info("Prepared app block: height={}, view={}, hash={}", block.height(),
                    block.view(),
                    HexUtil.encodeHexString(blockHash));
            if (rebuilt != null && rebuilt.height == block.height() && Arrays.equals(rebuilt.blockHash, blockHash)) {
                compactMetrics.prepared(block.height(), System.nanoTime() - rebuilt.arrivedNanos);
            }
            if (releasedHeldProposals.remove(envelope.getMessageIdHex())) {
                speculationMetrics.heldHit();
            }
            replayBufferedPrepares(round);
            maybePrepare();
            maybePreExecute();
        } catch (Throwable failure) {
            if (pendingRound == round) {
                failure = discardRoundAfterFailure(failure);
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Failed to handle app-chain proposal", failure);
        }
    }

    // ------------------------------------------------------------------
    // ADR-070: compact proposals (D2–D11)
    // ------------------------------------------------------------------

    /** ADR-070 D4: a member's rebuild of one compact proposal at the open height. */
    private enum CompactState {
        /** Bodies are missing; the member looks again as gossip delivers them, then asks for the full proposal. */
        WAITING,
        /** Only a full proposal can complete it (an auth-digest mismatch): no more lookups. */
        WAITING_FULL,
        /** Rebuilt; the unchanged proposal path runs on the bytes (or deferred them, and runs again on the retry). */
        REBUILT,
        /** The compact proposal or its rebuilt block was rejected: no vote on it. */
        REJECTED
    }

    /**
     * ADR-070 D4: the open height's compact proposal this member is rebuilding. Bound to one signed envelope: the
     * rebuilt bytes are the block that envelope describes (I1), and they are judged only with that envelope.
     */
    private static final class CompactRound {
        final AppMessage envelope;
        final String envelopeId;
        final long height;
        final long view;
        final byte[] blockHash;
        final CompactRebuilder rebuilder;
        /** D5 step 1: this member's durable locked bytes at the height, read once per rebuild. */
        final Function<byte[], AppMessage> durable;
        final long arrivedAtMs = System.currentTimeMillis();
        final long arrivedNanos = System.nanoTime();
        CompactState state = CompactState.WAITING;
        byte[] rebuiltBytes;
        boolean needFullSent;
        boolean polling;
        boolean firstLookupRecorded;

        CompactRound(AppMessage envelope, CompactProposalCodec.Compact compact, byte[] blockHash,
                     Function<byte[], AppMessage> durable) {
            this.durable = durable;
            this.envelope = envelope;
            this.envelopeId = envelope.getMessageIdHex();
            this.height = compact.header().height();
            this.view = compact.header().view();
            this.blockHash = blockHash;
            this.rebuilder = new CompactRebuilder(compact);
        }
    }

    /**
     * ADR-070 D4 on {@code ~consensus/propose-compact}: the checks that need no bodies (step 1, read-only but for
     * today's certified-view install), the messages root over the ids (step 2), then the rebuild (step 3), and on the
     * rebuilt bytes today's unchanged proposal path (step 4). A compact proposal for {@code tip + 2} goes to the #155
     * hold as a full one does.
     */
    private void handleCompactProposal(AppMessage envelope) {
        byte[] body = envelope.getBody();
        if (body == null || body.length == 0 || body.length > proposalMaxBytes) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Compact proposal exceeds the v3 proposal byte budget — rejecting");
            compactMetrics.rejected("size");
            return;
        }
        CompactProposalCodec.Compact compact;
        try {
            compact = CompactProposalCodec.decode(body, proposalMaxBytes);
        } catch (IllegalArgumentException malformed) {
            log.warn("Compact proposal is not a bounded canonical encoding — rejecting");
            compactMetrics.rejected("decode");
            return;
        }
        AppBlock header = compact.header();
        if (!validBlockProfile(header, "Compact proposal", true)
                || compact.messageCount() > config.maxBlockMessages()) {
            compactMetrics.rejected("profile");
            return;
        }
        long expected = ledger.tipHeight() + 1;
        if (header.height() < expected) {
            return; // already finalized
        }
        if (header.height() != expected) {
            if (header.height() == expected + 1 && Arrays.equals(header.proposer(), envelope.getSender())
                    && !Arrays.equals(header.proposer(), signer.publicKey()) && leadsHeldHeight(header)) {
                holdNextHeightProposal(header, envelope); // #155, as for a full proposal (D11)
                maybePreExecute();
            }
            deferProposal(envelope, header, "ahead of local tip (expected " + expected + ")");
            return;
        }
        byte[] blockHash = AppBlockCodec.blockHash(header);
        if (pendingRound != null && pendingRound.block.height() == header.height()
                && pendingRound.view == header.view() && Arrays.equals(pendingRound.blockHash, blockHash)) {
            return; // the echo guard: already tracking this exact round
        }
        CompactRound current = compactRound;
        if (current != null && current.height == header.height() && current.view == header.view()) {
            // D4: one rebuild per (height, view). The same envelope again (a deferral's retry, a re-gossip) resumes it.
            if (current.envelopeId.equals(envelope.getMessageIdHex())) {
                if (current.state == CompactState.REBUILT) {
                    judgeRebuilt(current);
                } else if (current.state == CompactState.WAITING) {
                    attemptRebuild(current);
                }
            }
            return;
        }
        if (header.view() == 0 && currentView == 0 && pendingRound == null
                && Arrays.equals(header.proposer(), signer.publicKey())
                && publicationRecordNames(header.height(), blockHash)) {
            proposeUnderPublicationRecord(header.height()); // ADR-069 D6a: an echo of this leader's recorded block
            return;
        }
        long deferrals = proposalDeferrals;
        String refused = compactHeaderRefusal(envelope, header);
        if (refused != null) {
            if (proposalDeferrals == deferrals) {
                compactMetrics.rejected(refused);
                discardPreExecutionAt(header.height()); // ADR-069 D6c: a terminal outcome
            }
            return;
        }
        if (!compact.rootMatchesIds()) {
            log.warn("Compact proposal messages-root mismatch at height {} — rejecting", header.height());
            compactMetrics.rejected("messages-root");
            discardPreExecutionAt(header.height());
            return;
        }
        if (current != null) {
            endCompactRound(current); // another height or view: that rebuild has ended
        }
        CompactRound round = new CompactRound(envelope, compact, blockHash, durableSource(header.height()));
        compactRound = round;
        compactMetrics.received();
        // D4: the prepares, commits and prepared certificate other members send for this block while it is rebuilt.
        prepareBuffer.holdForRebuild(round.height, blockHash, ledger.tipHash());
        attemptRebuild(round);
    }

    /**
     * D4 step 1: the checks of today's proposal path that need no bodies, in its order. Null when the compact proposal
     * is eligible at the open height in the current view; otherwise a fixed reason (a deferral is {@code "deferred"}).
     * Running them again in step 4 is harmless.
     */
    private String compactHeaderRefusal(AppMessage envelope, AppBlock header) {
        if (!Arrays.equals(header.proposer(), envelope.getSender())) {
            log.warn("Compact proposal envelope sender does not match the block proposer — rejecting");
            return "sender";
        }
        if (header.view() > currentView + maxFutureViewLead) {
            return "view";
        }
        if (header.view() == 0 && usesCustomSequencerMode()) {
            SequencerMode.ProposalEligibility eligibility =
                    sequencerMode.checkProposal(header.proposer(), header.height());
            if (eligibility == SequencerMode.ProposalEligibility.DEFER) {
                deferProposal(envelope, header, "custom sequencer is not ready");
                return "deferred";
            }
            if (eligibility == SequencerMode.ProposalEligibility.REJECT) {
                return "leader";
            }
        } else if (!HexUtil.encodeHexString(header.proposer()).equalsIgnoreCase(
                leaderFor(header.height(), header.view()))) {
            log.warn("Compact proposal at height {} view {} is not from the deterministic leader — rejecting",
                    header.height(), header.view());
            return "leader";
        }
        if (!Arrays.equals(header.prevHash(), ledger.tipHash())) {
            return "prev-hash";
        }
        if (!Arrays.equals(header.consensusContextDigest(), consensusContextProvider.apply(header.height()))) {
            return "context";
        }
        if (header.view() > currentView && header.justification().length > 0) {
            try {
                CertifiedConsensusCodec.NewViewCertificate certificate =
                        CertifiedConsensusCodec.decodeNewView(header.justification());
                if (validateNewView(certificate)) {
                    installNewView(certificate, header.justification()); // unchanged certified-view install
                }
            } catch (RuntimeException malformedOrConflicting) {
                return "justification";
            }
        }
        if (header.view() != currentView
                || header.view() == 0 && header.justification().length != 0
                || header.view() > 0 && header.justification().length == 0) {
            return "view";
        }
        if (header.view() > 0 && !freshValueAdmitted(header)) {
            return "prepared-value";
        }
        if (header.timestamp() < timestampOf(tipBlock())) {
            return "timestamp";
        }
        if (header.timestamp() > wallClock.getAsLong() + maxForwardSkewMs) {
            deferProposal(envelope, header, "timestamp ahead of the local clock");
            return "deferred";
        }
        return null;
    }

    /** D5: the member's own durable copy of the block it locked at {@code height}, by message id; a candidate only. */
    private Function<byte[], AppMessage> durableSource(long height) {
        Map<String, AppMessage> byId = new HashMap<>();
        byte[] locked = ledger.metaBytes(AppLedgerStore.lockedValueKey(height));
        if (locked != null) {
            try {
                for (AppMessage message : AppBlockCodec.deserializeCanonical(locked, proposalMaxBytes).messages()) {
                    byId.put(message.getMessageIdHex(), message);
                }
            } catch (RuntimeException undecodable) {
                // Not a source: the rebuild looks elsewhere.
            }
        }
        return id -> byId.isEmpty() ? null : byId.get(HexUtil.encodeHexString(id));
    }

    /** D5 steps 1–3: durable copies, then the pool (read only); inline envelopes are held from the start. */
    private void attemptRebuild(CompactRound round) {
        CompactRebuilder.Result result = round.rebuilder.attempt(List.of(round.durable,
                id -> pool.get(HexUtil.encodeHexString(id))));
        if (!round.firstLookupRecorded && result.outcome() != CompactRebuilder.Outcome.INVALID) {
            round.firstLookupRecorded = true;
            compactMetrics.firstLookup(round.height, round.view, round.rebuilder.compact().messageCount(),
                    round.rebuilder.missingAtFirstLookup(), round.rebuilder.missingBytesAtFirstLookup());
        }
        switch (result.outcome()) {
            case COMPLETE -> {
                round.state = CompactState.REBUILT;
                round.rebuiltBytes = result.bytes();
                compactMetrics.rebuilt(round.height, round.rebuilder.missingAtFirstLookup(),
                        System.nanoTime() - round.arrivedNanos);
                judgeRebuilt(round);
            }
            case MISSING -> pollRebuild(round);
            case AUTH_MISMATCH -> {
                // D3: some held body's signature bytes differ from the proposal's: only the full proposal will do.
                round.state = CompactState.WAITING_FULL;
                compactMetrics.authDigestMismatch();
                log.info("Compact proposal at height {} view {}: auth digest differs from the held bodies — asking "
                        + "for the full proposal", round.height, round.view);
                sendNeedFull(round);
                pollRebuild(round);
            }
            case INVALID -> {
                round.state = CompactState.REJECTED;
                compactMetrics.rejected(result.reason());
                prepareBuffer.release(round.height, round.blockHash);
                discardPreExecutionAt(round.height); // ADR-069 D6c: a terminal outcome
                log.warn("Compact proposal at height {} view {} is inconsistent ({}) — not voting", round.height,
                        round.view, result.reason());
            }
        }
    }

    /**
     * D4 step 4: today's {@code handleProposal} on the rebuilt bytes, with the compact envelope as the proposer's. A
     * deferral keeps the bytes for its retry; a rejection ends the rebuild without a vote.
     */
    private void judgeRebuilt(CompactRound round) {
        long deferrals = proposalDeferrals;
        handleProposal(round.envelope, round.rebuiltBytes);
        if (compactRound == round && proposalDeferrals == deferrals) {
            round.state = CompactState.REJECTED;
            compactMetrics.rejected("judged");
            prepareBuffer.release(round.height, round.blockHash);
        }
    }

    /** D8: looks for the missing bodies every {@link #REBUILD_POLL_MS}; after W, asks for the full proposal once. */
    private void pollRebuild(CompactRound round) {
        if (round.polling) {
            return;
        }
        round.polling = true;
        scheduleRebuildPoll(round);
    }

    private void scheduleRebuildPoll(CompactRound round) {
        try {
            executor.schedule(() -> {
                try {
                    rebuildPoll(round);
                } catch (Throwable failure) {
                    rethrowIfJvmFatal(failure);
                    log.warn("Compact rebuild at height {} failed (errorType={})", round.height,
                            callbackFailureType(failure));
                }
            }, REBUILD_POLL_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopping) {
            // The engine is stopping.
        }
    }

    private void rebuildPoll(CompactRound round) {
        reconcileWithDurableTip();
        if (compactRound != round || round.state != CompactState.WAITING
                && round.state != CompactState.WAITING_FULL) {
            return;
        }
        if (ledger.tipHeight() + 1 != round.height || currentView != round.view) {
            endCompactRound(round); // its view or height ended: no vote on it (I6)
            return;
        }
        if (round.state == CompactState.WAITING) {
            attemptRebuild(round);
        }
        if (compactRound == round && !round.needFullSent && (round.state == CompactState.WAITING_FULL
                || round.state == CompactState.WAITING
                && System.currentTimeMillis() - round.arrivedAtMs >= gossipWaitMs())) {
            sendNeedFull(round);
        }
        if (compactRound == round && (round.state == CompactState.WAITING
                || round.state == CompactState.WAITING_FULL)) {
            scheduleRebuildPoll(round);
        }
    }

    /** D8: W, a fixed fraction of the current round timeout, counted from the compact proposal's arrival. */
    private long gossipWaitMs() {
        long timeout = currentRoundTimeoutMs();
        return timeout > Long.MAX_VALUE / 100 ? timeout / 100 * gossipWaitPercent : timeout * gossipWaitPercent / 100;
    }

    /** D8 and I10: one flooded {@code ~consensus/need-full} per {@code (height, view, blockHash)}. */
    private void sendNeedFull(CompactRound round) {
        if (!votingAllowed()) {
            return; // nothing is consumed: the poll asks again once the gate opens
        }
        round.needFullSent = true;
        CompactProposalCodec.NeedFull request =
                new CompactProposalCodec.NeedFull(round.height, round.view, round.blockHash);
        if (!needFullSent.add(request.key())) {
            return;
        }
        broadcast.apply(ConsensusCodec.TOPIC_NEED_FULL, CompactProposalCodec.encodeNeedFull(request));
        compactMetrics.needFullSent(round.height);
        log.info("Compact proposal at height {} view {}: {} bodies still missing — asked for the full proposal",
                round.height, round.view, round.rebuilder.compact().messageCount() - round.rebuilder.held());
    }

    /** The rebuild ended without a round: its early votes go, and the pacemaker no longer counts it. */
    private void endCompactRound(CompactRound round) {
        if (compactRound == round) {
            compactRound = null;
        }
        prepareBuffer.release(round.height, round.blockHash);
        discardPreExecutionAt(round.height); // ADR-069 D6c: no round will take it; release its read stamp now
    }

    /** ADR-069 D6c: a terminal outcome at {@code height} ends that height's pre-execution, if any. */
    private void discardPreExecutionAt(long height) {
        PreExecution entry = preExecutions.remove(height);
        if (entry != null) {
            discardPreExecution(entry, null);
        }
    }

    /**
     * A round opened at {@code height}: the rebuild there has ended. When it opened on the rebuild's block before the
     * rebuild completed, a full proposal completed it (D4 step 3, the fallback).
     */
    private void compactRoundOpened(long height, byte[] blockHash) {
        CompactRound round = compactRound;
        if (round == null || round.height != height) {
            return;
        }
        compactRound = null;
        if (Arrays.equals(round.blockHash, blockHash)) {
            if (round.state == CompactState.WAITING || round.state == CompactState.WAITING_FULL) {
                compactMetrics.completedByFull(height);
            }
            // The round's own replay takes this block's early votes.
        } else {
            prepareBuffer.release(round.height, round.blockHash);
        }
    }

    /** D8 and I6: an eligible compact proposal not yet rebuilt is pacemaker work until its view ends. */
    private boolean compactWorkPending(long height) {
        CompactRound round = compactRound;
        return round != null && round.height == height && round.view == currentView
                && (round.state == CompactState.WAITING || round.state == CompactState.WAITING_FULL);
    }

    /**
     * D8 and I11, the proposer: the first valid need-full for a block this node proposed and still holds in full (its
     * open round, its vote lock's full bytes, or its ADR-069 publication record) is answered with today's full
     * {@code ~consensus/propose} over the same bytes, once per {@code (height, view, blockHash)}.
     */
    private void handleNeedFull(AppMessage envelope) {
        CompactProposalCodec.NeedFull request = CompactProposalCodec.decodeNeedFull(envelope.getBody());
        if (Arrays.equals(envelope.getSender(), signer.publicKey())) {
            return;
        }
        long tip = ledger.tipHeight();
        if (request.height() <= tip || request.height() > tip + 2) {
            return;
        }
        compactMetrics.needFullReceived();
        String key = request.key();
        if (needFullAnswered.contains(key)) {
            return; // answered once already (Q10)
        }
        byte[] bytes = fullBytesProposedHere(request);
        if (bytes == null) {
            return;
        }
        needFullAnswered.add(key);
        while (needFullAnswered.size() > MAX_NEED_FULL_ANSWERS) {
            needFullAnswered.remove(needFullAnswered.iterator().next());
        }
        broadcast.apply(ConsensusCodec.TOPIC_PROPOSE, bytes);
        compactMetrics.needFullAnswered(request.height(), bytes.length);
        log.info("Answered need-full at height {} view {} with the full proposal ({} bytes)", request.height(),
                request.view(), bytes.length);
    }

    /** The full bytes of the block {@code request} names, when this node proposed it and still holds it. */
    private byte[] fullBytesProposedHere(CompactProposalCodec.NeedFull request) {
        PendingRound round = pendingRound;
        if (round != null && round.proposedHere && round.block.height() == request.height()
                && round.block.view() == request.view() && Arrays.equals(round.blockHash, request.blockHash())
                && Arrays.equals(round.block.proposer(), signer.publicKey())) {
            // Only a block this node sent compact is answered; a full proposal (or the full fallback) already went
            // out whole and is never broadcast again.
            return round.sentCompact ? AppBlockCodec.serialize(round.block) : null;
        }
        byte[] locked = ledger.metaBytes(AppLedgerStore.lockedValueKey(request.height()));
        if (ownBlock(locked, request) && lockedEnvelopeIsCompact(request.height())) {
            return locked;
        }
        try {
            Optional<PublicationRecord> record = PublicationRecord.read(ledger, request.height());
            if (record.isPresent() && ownBlock(record.get().block(), request)
                    && recordedEnvelopeIsCompact(record.get())) {
                return record.get().block();
            }
        } catch (RuntimeException undecodable) {
            // Not held.
        }
        return null;
    }

    /** The envelope vote-locked at {@code height} is a compact proposal. */
    private boolean lockedEnvelopeIsCompact(long height) {
        try {
            return ledger.voteLockEnvelope(height).map(ConsensusCodec::decodeEnvelope)
                    .map(envelope -> ConsensusCodec.TOPIC_PROPOSE_COMPACT.equals(envelope.getTopic())).orElse(false);
        } catch (RuntimeException undecodable) {
            return false;
        }
    }

    private boolean ownBlock(byte[] bytes, CompactProposalCodec.NeedFull request) {
        if (bytes == null) {
            return false;
        }
        try {
            AppBlock block = AppBlockCodec.deserializeCanonical(bytes, proposalMaxBytes);
            return block.height() == request.height() && block.view() == request.view()
                    && block.cert().signatures().isEmpty() && Arrays.equals(block.proposer(), signer.publicKey())
                    && Arrays.equals(AppBlockCodec.blockHash(block), request.blockHash());
        } catch (RuntimeException undecodable) {
            return false;
        }
    }

    /**
     * Sends a fresh proposal of {@code block} ({@code bytes} its canonical form) in this node's format (D13): the
     * compact form when it is configured and smaller than the block (D2), else today's full proposal. The leader
     * prefills every message its own pool does not hold: the L1 inputs and observation results it built for this
     * block, and anything else members cannot have from gossip (D12).
     */
    private AppMessage sendProposal(AppBlock block, byte[] bytes) {
        if (!compactProposals) {
            return broadcast.apply(ConsensusCodec.TOPIC_PROPOSE, bytes);
        }
        long[] prefilledBytes = {0};
        byte[] compactBody = CompactProposalCodec.encode(block, message -> {
            boolean inline = !pool.contains(message.getMessageIdHex());
            if (inline) {
                prefilledBytes[0] += CompactProposalCodec.envelopeSize(message);
            }
            return inline;
        });
        if (compactBody.length >= bytes.length) {
            compactMetrics.formatFallback();
            return broadcast.apply(ConsensusCodec.TOPIC_PROPOSE, bytes);
        }
        AppMessage envelope = broadcast.apply(ConsensusCodec.TOPIC_PROPOSE_COMPACT, compactBody);
        compactMetrics.sent(block.height(), block.view(), block.messages().size(), compactBody.length,
                prefilledBytes[0], bytes.length);
        return envelope;
    }

    /** ADR-070: a held compact proposal's full bytes, rebuilt from the pool and its inline envelopes; or null. */
    private byte[] rebuildHeld(AppMessage envelope) {
        try {
            CompactProposalCodec.Compact compact = CompactProposalCodec.decode(envelope.getBody(), proposalMaxBytes);
            CompactRebuilder.Result result = new CompactRebuilder(compact).attempt(
                    List.of(id -> pool.get(HexUtil.encodeHexString(id))));
            return result.outcome() == CompactRebuilder.Outcome.COMPLETE ? result.bytes() : null;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /**
     * Follower side of ADR-068 D3. Steps 1 to 8 are read-only: they change no view, round, lock or pool state, so a
     * non-leader, stale or invalid re-proposal leaves the previous round intact. Step 9 installs the NewView (if it is
     * new), replaces a lower-view round, re-executes the origin block and votes in the target view.
     */
    private void handleRepropose(AppMessage envelope) {
        // 1. Bounded canonical decode (D11: P + W; at the cutover's legacy height P + R(n) + 64, D7).
        long bodyLimit = reproposeMaxBytes(ledger.tipHeight() + 1);
        if (envelope.getBody() == null || envelope.getBody().length == 0
                || envelope.getBody().length > bodyLimit) {
            oversizedProposalsRejected.incrementAndGet();
            log.warn("Re-proposal exceeds its byte budget ({} > {}) — rejecting",
                    envelope.getBody() == null ? 0 : envelope.getBody().length, bodyLimit);
            return;
        }
        CertifiedConsensusCodec.Repropose reproposal = CertifiedConsensusCodec.decodeRepropose(
                envelope.getBody(), bodyLimit, proposalMaxBytes);
        AppBlock block = reproposal.block();
        long targetView = reproposal.targetView();
        if (!validBlockProfile(block, "Re-proposal", true)) {
            return;
        }
        long height = ledger.tipHeight() + 1;
        if (block.height() < height) {
            return; // already finalized
        }
        if (block.height() != height) {
            deferProposal(envelope, block, "ahead of local tip (expected " + height + ")");
            return;
        }
        if (!votingHealthy()) {
            deferProposal(envelope, block, "external observation source is unhealthy");
            return;
        }
        // 2. The sender leads the target view, which is current or ahead within the lead.
        if (!HexUtil.encodeHexString(envelope.getSender()).equalsIgnoreCase(leaderFor(height, targetView))
                || targetView < currentView || targetView > currentView + maxFutureViewLead) {
            log.warn("Re-proposal at height {} for view {} is not from that view's leader or not within the view "
                    + "lead — rejecting", height, targetView);
            return;
        }
        // 3. A valid NewView for exactly (height, context, target view), with no finality and a prepared QC. It is
        // not installed yet.
        CertifiedConsensusCodec.NewViewCertificate certificate;
        CertifiedConsensusCodec.QuorumCertificate prepared;
        try {
            certificate = CertifiedConsensusCodec.decodeNewView(reproposal.justification());
            prepared = certificate.height() == height && certificate.targetView() == targetView
                    && validateNewViewEvidence(certificate) && highestFinality(certificate) == null
                    ? highestPrepared(certificate) : null;
        } catch (RuntimeException malformedOrConflicting) {
            prepared = null;
            certificate = null;
        }
        if (prepared == null) {
            log.warn("Re-proposal at height {} view {} carries no valid NewView with a prepared certificate "
                    + "— rejecting", height, targetView);
            return;
        }
        byte[] blockHash = AppBlockCodec.blockHash(block);
        // 4. An echo of the round already held.
        if (pendingRound != null && pendingRound.block.height() == height && pendingRound.view == targetView
                && Arrays.equals(pendingRound.blockHash, blockHash)) {
            return;
        }
        // 5. The exact bytes the prepared QC certifies.
        if (!Arrays.equals(blockHash, prepared.blockHash())
                || !Arrays.equals(AppBlockCodec.valueHash(block), prepared.valueHash())) {
            log.warn("Re-proposal at height {} view {} is not the block its prepared certificate names "
                    + "— rejecting", height, targetView);
            return;
        }
        // 6. Linkage, roots, context and messages, as for any proposal.
        AppBlock parent = tipBlock();
        if (!Arrays.equals(block.prevHash(), ledger.tipHash())
                || block.timestamp() < timestampOf(parent)
                || !Arrays.equals(block.messagesRoot(), AppBlockCodec.messagesRoot(block.messages()))
                || !Arrays.equals(block.consensusContextDigest(), consensusContextProvider.apply(height))) {
            log.warn("Re-proposal at height {} does not extend the local tip under this height's context "
                    + "— rejecting", height);
            return;
        }
        Set<AppMessage> signed = signedEnvelopes(block.messages());
        for (AppMessage message : block.messages()) {
            // No expiry check: the messages were live when the value was first voted, and a quorum certified it.
            if (!validFinalizedMessageProfile(message) || !message.hasValidMessageId()
                    || !verifyMemberSignature(message, height, signed.contains(message))
                    || !authorizedResultMessage(message)) {
                log.warn("Re-proposal contains an invalid message at height {} — rejecting block", height);
                return;
            }
        }
        if (!verifySenderSeqs(block, "Re-proposal")) {
            return;
        }
        // 7. The origin header is legitimate: its own view's leader and evidence, a member at this height.
        if (!validHistoricalJustification(block)
                || !group.containsAt(HexUtil.encodeHexString(block.proposer()), height)) {
            log.warn("Re-proposal at height {} carries an illegitimate origin header (view {}) — rejecting",
                    height, block.view());
            return;
        }
        // 8. L1 reference and observations, under the exact-value rules (no forward skew or expiry; UNKNOWN is
        // accepted on the strength of the prepared QC, AHEAD defers, MISMATCH rejects).
        AppBlock executionBlock = block.withCert(FinalityCert.empty());
        AppBlockExecutionContext executionContext = executionContext(executionBlock, "Re-proposal");
        if (executionContext == null) {
            return;
        }
        L1RefVerdict l1 = recoveredValueL1Verdict(block, parent, executionContext);
        if (l1 == L1RefVerdict.AHEAD) {
            deferAheadOfL1(envelope, block, "L1 evidence");
            return;
        }
        if (l1 == L1RefVerdict.MISMATCH) {
            deferredProposals.remove(envelope.getMessageIdHex());
            log.warn("Re-proposal at height {} contradicts this member's L1 view — rejecting", height);
            return;
        }
        Optional<AppLedgerStore.PrepareVoteLock> lock = ledger.prepareVoteLock(height);
        if (lock.isPresent() && (lock.get().view() > targetView || lock.get().view() == targetView
                && !Arrays.equals(lock.get().blockHash(), blockHash))) {
            splitVotesObserved.incrementAndGet();
            log.warn("Refusing prepare at height {} view {} due to durable lock at view {}",
                    height, targetView, lock.get().view());
            return;
        }
        // 9. Only now: install the NewView, replace a lower-view round, re-execute and vote in the target view. A
        // failure from here leaves the member in the new view with no round, as a standalone NewView would.
        if (targetView > currentView) {
            installNewView(certificate, reproposal.justification());
        }
        if (pendingRound != null) {
            discardRound("reproposal");
        } else if (heldSpeculation != null) {
            discardSpeculation("reproposal", null);
        }
        AppliedBlock applied;
        try {
            applied = executeForVote(block, executionBlock, blockHash, executionContext);
        } catch (RuntimeException failure) {
            TopicRefusedException refused = TopicRefusedException.causeOf(failure).orElseThrow(() -> failure);
            log.warn("Re-proposal at height {} carries a refused topic message ({}) — rejecting",
                    height, refused.refusal());
            return;
        }
        if (!Arrays.equals(applied.block.stateRoot(), block.stateRoot())) {
            try (applied) {
                log.warn("Re-proposal state-root mismatch at height {} (local {} vs proposed {}) — rejecting",
                        height, HexUtil.encodeHexString(applied.block.stateRoot()),
                        HexUtil.encodeHexString(block.stateRoot()));
                rootMismatchSeen(block, "re-proposal");
            }
            return;
        }
        if (!votingHealthy()) {
            applied.close();
            deferProposal(envelope, block, "external observation source became unhealthy");
            return;
        }
        PendingRound round = publishPendingRound(block, blockHash, applied, targetView);
        try {
            blockInFlightHook.accept(block);
            ledger.putVoteLock(height, round.view, blockHash);
            ledger.putVoteLockEnvelope(height, ConsensusCodec.encodeEnvelope(envelope));
            round.prepares.put(signer.publicKeyHex(),
                    signer.sign(certifiedVoteDigest(CertifiedConsensusCodec.Phase.PREPARE, round)));
            broadcastCertifiedVote(CertifiedConsensusCodec.Phase.PREPARE, round);
            log.info("Prepared re-proposed app block: height={}, view={}, origin view={}, hash={}", height,
                    targetView, block.view(), HexUtil.encodeHexString(blockHash));
            replayBufferedPrepares(round);
            maybePrepare();
            maybePreExecute();
        } catch (Throwable failure) {
            if (pendingRound == round) {
                failure = discardRoundAfterFailure(failure);
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Failed to handle app-chain re-proposal", failure);
        }
    }

    private boolean votingHealthy() {
        try {
            return votingHealth.getAsBoolean();
        } catch (Throwable failure) {
            log.warn("Voting health check failed closed (errorType={})",
                    callbackFailureType(failure));
            rethrowIfJvmFatal(failure);
            return false;
        }
    }

    /**
     * Re-gossip the locked original proposal while it remains valid. Once it
     * expires, quorum timeouts move the height through certified view change.
     */
    private long lastRegossipAt;

    private void regossipLockedProposal(long height, byte[] lockedHash) {
        if (System.currentTimeMillis() - lastRegossipAt < currentRoundTimeoutMs()) {
            return;
        }
        lastRegossipAt = System.currentTimeMillis();
        Optional<byte[]> stored = ledger.voteLockEnvelope(height);
        if (stored.isEmpty()) {
            return; // pre-008.2 lock — nothing to re-gossip (legacy restart artifact)
        }
        AppMessage envelope;
        try {
            envelope = ConsensusCodec.decodeEnvelope(stored.get());
        } catch (RuntimeException undecodable) {
            // Skip the re-gossip but keep the lock; the caller's timeout check still runs, so the view can advance.
            if (undecodableLockLogged != height) {
                undecodableLockLogged = height;
                log.warn("The vote-locked proposal at height {} cannot be decoded; it is not re-gossiped", height);
            }
            return;
        }
        if (envelope.isExpired(System.currentTimeMillis() / 1000)) {
            log.warn("Locked proposal at height {} has expired — partial round cannot be "
                    + "re-gossiped (see the rotation runbook)", height);
            return;
        }
        Consumer<AppMessage> relay = envelopeRelay;
        if (relay != null) {
            relay.accept(envelope);
        }
        // Rebuild the pending round; proposal handling re-broadcasts our
        // domain-separated prepare after restoring the persisted lock.
        doHandleConsensusMessage(envelope);
        log.info("Re-gossiped locked proposal at height {} (partial-round recovery)", height);
    }

    private volatile Consumer<AppMessage> envelopeRelay;

    void setEnvelopeRelay(Consumer<AppMessage> relay) {
        this.envelopeRelay = relay;
    }

    /** Chain-governed membership handler (ADR 008.3); null = static mode. */
    private volatile GovernedMembership governance;

    void setGovernance(GovernedMembership governance) {
        this.governance = governance;
    }

    /** Deterministic governance processing, atomic with the block commit. */
    private List<GovernedMembership.MetaWrite> governanceWrites(AppBlock block) {
        GovernedMembership current = governance;
        if (current == null) {
            return List.of();
        }
        GovernedMembership.Result result = current.processBlock(block);
        for (GovernedMembership.EpochEffect effect : result.effects()) {
            log.info("Governed membership epoch: from height {}, {} member(s), threshold {}",
                    effect.fromHeight(), effect.members().size(), effect.threshold());
        }
        return result.writes();
    }

    private void broadcastTimeout(long height, long targetView) {
        if (targetView > currentView + maxFutureViewLead) {
            return;
        }
        Map<String, CertifiedConsensusCodec.SignedTimeout> collected =
                timeoutVotes.computeIfAbsent(targetView, ignored -> new LinkedHashMap<>());
        CertifiedConsensusCodec.SignedTimeout own = collected.get(signer.publicKeyHex());
        if (own != null) {
            // Until the view installs, re-send the same signed vote in a fresh envelope every round timeout:
            // a peer that was away when it was first sent (its envelope since expired) still learns of it.
            // Receivers keep one vote per member and target view, so a repeat never counts twice.
            long now = System.currentTimeMillis();
            if (now - ownTimeoutSentAt >= currentRoundTimeoutMs()) {
                ownTimeoutSentAt = now;
                broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT, CertifiedConsensusCodec.encodeTimeout(own.timeout()));
                // If the collected votes already form a quorum, an earlier install of this view failed (its write
                // did not persist). Retry it here: no further vote may arrive when this member's own vote completed
                // the quorum.
                maybeInstallNewView(height, targetView);
                // Also re-send the installed view's NewView. A member still in a view far behind drops this
                // timeout beyond its future-view lead and, with no work of its own, sends no stale timeout that
                // would draw the NewView in reply. The NewView itself may move it past the lead.
                resendInstalledNewView();
            }
            return;
        }
        CertifiedConsensusCodec.Timeout durable = durableOwnTimeout(height, targetView);
        if (durable != null) {
            // Signed before a restart or a resync: send those exact bytes again; never sign a second timeout for
            // this height and target view.
            collected.put(signer.publicKeyHex(),
                    new CertifiedConsensusCodec.SignedTimeout(signer.publicKey(), durable));
            broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT, CertifiedConsensusCodec.encodeTimeout(durable));
            ownTimeoutSentAt = System.currentTimeMillis();
            maybeInstallNewView(height, targetView);
            return;
        }
        byte[] prepared = highestPreparedEvidence(height);
        byte[] context = consensusContextProvider.apply(height);
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(
                height, targetView, context, prepared, new byte[0]);
        CertifiedConsensusCodec.Timeout timeout = new CertifiedConsensusCodec.Timeout(
                height, targetView, context, prepared, new byte[0], signer.sign(digest));
        CertifiedConsensusCodec.SignedTimeout signed =
                new CertifiedConsensusCodec.SignedTimeout(signer.publicKey(), timeout);
        // Durable first: the commit gate reads these records, so the in-memory vote must never exist without them.
        // The high-water mark of this member's timeout targets at this height is written in the same batch.
        Map<String, byte[]> records = new LinkedHashMap<>();
        records.put(timeoutKey(height, targetView), CertifiedConsensusCodec.encodeTimeout(timeout));
        if (targetView > timeoutHighWater(height)) {
            records.put(timeoutHighWaterKey(height), ByteBuffer.allocate(Long.BYTES).putLong(targetView).array());
        }
        ledger.metaPutBytesAllSync(records);
        collected.put(signer.publicKeyHex(), signed);
        broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT,
                CertifiedConsensusCodec.encodeTimeout(timeout));
        ownTimeoutSentAt = System.currentTimeMillis();
        maybeInstallNewView(height, targetView);
    }

    /** This member's durable signed timeout for {@code (height, targetView)}, or null when it has none. */
    private CertifiedConsensusCodec.Timeout durableOwnTimeout(long height, long targetView) {
        byte[] stored = ledger.metaBytes(timeoutKey(height, targetView));
        if (stored == null) {
            return null;
        }
        try {
            CertifiedConsensusCodec.Timeout timeout = CertifiedConsensusCodec.decodeTimeout(stored);
            // Signed under another consensus context (membership at this height changed since): peers would
            // reject it, so a fresh one is signed.
            return timeout.height() == height && timeout.targetView() == targetView
                    && Arrays.equals(timeout.contextDigest(), consensusContextProvider.apply(height)) ? timeout : null;
        } catch (RuntimeException undecodable) {
            return null; // only a record that is not one; a valid one is never replaced
        }
    }

    private byte[] highestPreparedEvidence(long height) {
        if (pendingRound != null && pendingRound.block.height() == height
                && pendingRound.preparedQc != null) {
            return CertifiedConsensusCodec.encodeQc(pendingRound.preparedQc);
        }
        byte[] retained = ledger.metaBytes("consensus_highest_prepared_" + height);
        if (retained == null) {
            return new byte[0];
        }
        CertifiedConsensusCodec.QuorumCertificate qc =
                CertifiedConsensusCodec.decodeQc(retained);
        if (qc.phase() != CertifiedConsensusCodec.Phase.PREPARE
                || qc.height() != height
                || !Arrays.equals(qc.contextDigest(),
                consensusContextProvider.apply(height))
                || !verifyQc(qc)) {
            throw new IllegalStateException("Invalid persisted prepared certificate");
        }
        return retained;
    }

    private void handleTimeout(AppMessage envelope) {
        CertifiedConsensusCodec.Timeout timeout =
                CertifiedConsensusCodec.decodeTimeout(envelope.getBody());
        long expectedHeight = ledger.tipHeight() + 1;
        if (timeout.height() <= ledger.tipHeight()) {
            respondWithKnownFinality(envelope, timeout);
            return;
        }
        if (timeout.height() != expectedHeight
                || timeout.targetView() > currentView + maxFutureViewLead
                || !Arrays.equals(timeout.contextDigest(),
                consensusContextProvider.apply(expectedHeight))) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(),
                timeout.targetView(), timeout.contextDigest(), timeout.preparedQc(),
                timeout.finalityCertificate());
        if (!group.containsAt(voter, timeout.height())
                || !AppMessageSigner.verify(timeout.signature(), digest, envelope.getSender())
                || !validReferencedPreparedQc(timeout)
                || !validReferencedFinality(timeout)) {
            return;
        }
        if (timeout.targetView() <= currentView) {
            // The sender has not installed a view this member already has. Members stop re-sending their timeouts
            // once their view installs, so without a reply it could stay behind for good.
            resendInstalledNewView();
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate finality = referencedFinality(timeout);
        if (finality != null && adoptFinality(finality)) {
            return;
        }
        timeoutVotes.computeIfAbsent(timeout.targetView(), ignored -> new LinkedHashMap<>())
                .putIfAbsent(voter,
                        new CertifiedConsensusCodec.SignedTimeout(envelope.getSender(), timeout));
        maybeInstallNewView(timeout.height(), timeout.targetView());
    }

    /** Re-broadcast the installed view's NewView certificate in a fresh envelope, at most once per round timeout. */
    private void resendInstalledNewView() {
        if (currentJustification.length == 0) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - newViewResentAt < currentRoundTimeoutMs()) {
            return;
        }
        newViewResentAt = now;
        broadcast.apply(ConsensusCodec.TOPIC_NEW_VIEW, currentJustification.clone());
    }

    private void respondWithKnownFinality(AppMessage envelope,
                                          CertifiedConsensusCodec.Timeout timeout) {
        AppBlock block = ledger.block(timeout.height()).orElse(null);
        if (block == null || !block.cert().supportedScheme()) {
            return;
        }
        // ADR-068 D6: compare with the view the stored certificate was signed in, not the origin header view.
        long certifiedView = block.cert().certifyingView(block.view());
        if (timeout.targetView() <= certifiedView
                || timeout.targetView() > certifiedView + maxFutureViewLead
                || !Arrays.equals(timeout.contextDigest(), block.consensusContextDigest())) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(),
                timeout.targetView(), timeout.contextDigest(), timeout.preparedQc(),
                timeout.finalityCertificate());
        if (!group.containsAt(voter, timeout.height())
                || !AppMessageSigner.verify(timeout.signature(), digest, envelope.getSender())
                || !validReferencedPreparedQc(timeout)
                || !validReferencedFinality(timeout)) {
            return;
        }
        String responseKey = timeout.height() + ":" + timeout.targetView();
        if (!finalityResponses.add(responseKey)) {
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate finality = finalityQc(block);
        byte[] encodedFinality = CertifiedConsensusCodec.encodeQc(finality);
        byte[] responseDigest = CertifiedConsensusCodec.timeoutSigningDigest(
                timeout.height(), timeout.targetView(), block.consensusContextDigest(),
                new byte[0], encodedFinality);
        CertifiedConsensusCodec.Timeout response = new CertifiedConsensusCodec.Timeout(
                timeout.height(), timeout.targetView(), block.consensusContextDigest(),
                new byte[0], encodedFinality, signer.sign(responseDigest));
        broadcast.apply(ConsensusCodec.TOPIC_TIMEOUT,
                CertifiedConsensusCodec.encodeTimeout(response));
    }

    private boolean validReferencedPreparedQc(CertifiedConsensusCodec.Timeout timeout) {
        if (timeout.preparedQc().length == 0) {
            return true;
        }
        CertifiedConsensusCodec.QuorumCertificate qc =
                CertifiedConsensusCodec.decodeQc(timeout.preparedQc());
        return qc.phase() == CertifiedConsensusCodec.Phase.PREPARE
                && qc.height() == timeout.height()
                && qc.view() < timeout.targetView()
                && Arrays.equals(qc.contextDigest(), timeout.contextDigest())
                && verifyQc(qc);
    }

    private boolean validReferencedFinality(CertifiedConsensusCodec.Timeout timeout) {
        CertifiedConsensusCodec.QuorumCertificate qc = referencedFinality(timeout);
        return qc == null || qc.phase() == CertifiedConsensusCodec.Phase.COMMIT
                && qc.height() == timeout.height()
                && qc.view() < timeout.targetView()
                && Arrays.equals(qc.contextDigest(), timeout.contextDigest())
                && verifyQc(qc);
    }

    private CertifiedConsensusCodec.QuorumCertificate referencedFinality(
            CertifiedConsensusCodec.Timeout timeout) {
        return timeout.finalityCertificate().length == 0 ? null
                : CertifiedConsensusCodec.decodeQc(timeout.finalityCertificate());
    }

    /** The commit QC a finalized block's certificate represents, at its certifying view (ADR-068 D6). */
    private CertifiedConsensusCodec.QuorumCertificate finalityQc(AppBlock block) {
        return new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.COMMIT, block.height(), block.cert().certifyingView(block.view()),
                block.consensusContextDigest(), AppBlockCodec.blockHash(block),
                AppBlockCodec.valueHash(block), block.cert().signatures());
    }

    /**
     * Finalize the pending round or the stored prepared value with a finality QC. The match is on (height, block hash,
     * value hash), not on the view: a QC from another view for the same block is the same finality (ADR-068 D6). The
     * certificate's scheme comes from the QC: scheme 0 at the header view, scheme 1 with the QC's view otherwise.
     */
    private boolean adoptFinality(CertifiedConsensusCodec.QuorumCertificate qc) {
        PendingRound round = pendingRound;
        if (round != null && qc.height() == round.block.height()
                && Arrays.equals(qc.contextDigest(), round.block.consensusContextDigest())
                && Arrays.equals(qc.blockHash(), round.blockHash)
                && Arrays.equals(qc.valueHash(), AppBlockCodec.valueHash(round.block))) {
            if (qc.view() < round.block.view()) {
                return false;
            }
            commitRound(FinalityCert.of(round.block.view(), qc.view(), qc.signatures()));
            return true;
        }
        byte[] encoded = ledger.metaBytes("consensus_prepared_value_" + qc.height());
        if (encoded == null) {
            return false;
        }
        AppBlock prepared = AppBlockCodec.deserializeCanonical(encoded, proposalMaxBytes);
        if (!Arrays.equals(AppBlockCodec.blockHash(prepared), qc.blockHash())
                || !Arrays.equals(AppBlockCodec.valueHash(prepared), qc.valueHash())
                || qc.view() < prepared.view()) {
            return false;
        }
        return applyCertifiedBlock(prepared.withCert(
                FinalityCert.of(prepared.view(), qc.view(), qc.signatures())));
    }

    private void maybeInstallNewView(long height, long targetView) {
        Map<String, CertifiedConsensusCodec.SignedTimeout> collected =
                timeoutVotes.getOrDefault(targetView, Map.of());
        if (collected.size() < group.thresholdAt(height)) {
            return;
        }
        CertifiedConsensusCodec.NewViewCertificate certificate =
                new CertifiedConsensusCodec.NewViewCertificate(height, targetView,
                        consensusContextProvider.apply(height),
                        new ArrayList<>(collected.values()));
        byte[] encoded = CertifiedConsensusCodec.encodeNewView(certificate);
        broadcast.apply(ConsensusCodec.TOPIC_NEW_VIEW, encoded);
        CertifiedConsensusCodec.QuorumCertificate finality = highestFinality(certificate);
        if (finality != null) {
            adoptFinality(finality);
            return;
        }
        installNewView(certificate, encoded);
    }

    private void handleNewView(AppMessage envelope) {
        CertifiedConsensusCodec.NewViewCertificate certificate =
                CertifiedConsensusCodec.decodeNewView(envelope.getBody());
        // A full NewView quorum certificate may advance this member past the future-view lead limit: a member that
        // fell behind by more than the lead can only catch up this way. The limit still bounds single timeout votes
        // and proposals, which no quorum vouches for.
        if (certificate.height() == ledger.tipHeight() + 1 && certificate.targetView() >= currentView
                && validateNewViewEvidence(certificate)) {
            CertifiedConsensusCodec.QuorumCertificate finality = highestFinality(certificate);
            if (finality != null) {
                adoptFinality(finality);
                return;
            }
            installNewView(certificate, envelope.getBody());
        }
    }

    private boolean validateNewView(CertifiedConsensusCodec.NewViewCertificate certificate) {
        if (certificate.height() != ledger.tipHeight() + 1
                || certificate.targetView() < currentView
                || certificate.targetView() > currentView + maxFutureViewLead) {
            return false;
        }
        return validateNewViewEvidence(certificate);
    }

    private boolean validateNewViewEvidence(
            CertifiedConsensusCodec.NewViewCertificate certificate) {
        if (certificate.timeouts().size() < group.thresholdAt(certificate.height())
                || !Arrays.equals(certificate.contextDigest(),
                consensusContextProvider.apply(certificate.height()))) {
            return false;
        }
        for (CertifiedConsensusCodec.SignedTimeout signed : certificate.timeouts()) {
            CertifiedConsensusCodec.Timeout timeout = signed.timeout();
            String key = HexUtil.encodeHexString(signed.signer()).toLowerCase(Locale.ROOT);
            byte[] digest = CertifiedConsensusCodec.timeoutSigningDigest(timeout.height(),
                    timeout.targetView(), timeout.contextDigest(), timeout.preparedQc(),
                    timeout.finalityCertificate());
            if (!group.containsAt(key, certificate.height())
                    || timeout.height() != certificate.height()
                    || timeout.targetView() != certificate.targetView()
                    || !Arrays.equals(timeout.contextDigest(), certificate.contextDigest())
                    || !AppMessageSigner.verify(timeout.signature(), digest, signed.signer())
                    || !validReferencedPreparedQc(timeout)
                    || !validReferencedFinality(timeout)) {
                return false;
            }
        }
        return highestFinality(certificate) != null
                || highestPrepared(certificate) != null
                || certificate.timeouts().stream().allMatch(timeout ->
                timeout.timeout().preparedQc().length == 0
                        && timeout.timeout().finalityCertificate().length == 0);
    }

    private boolean validHistoricalJustification(AppBlock block) {
        if (block.view() == 0) {
            return block.justification().length == 0
                    && (usesCustomSequencerMode()
                    || HexUtil.encodeHexString(block.proposer()).equalsIgnoreCase(
                    leaderFor(block.height(), 0)));
        }
        if (block.justification().length == 0
                || !usesCustomSequencerMode()
                && !HexUtil.encodeHexString(block.proposer()).equalsIgnoreCase(
                leaderFor(block.height(), block.view()))) {
            return false;
        }
        try {
            CertifiedConsensusCodec.NewViewCertificate certificate =
                    CertifiedConsensusCodec.decodeNewView(block.justification());
            if (certificate.height() != block.height()
                    || certificate.targetView() != block.view()
                    || !Arrays.equals(certificate.contextDigest(),
                    block.consensusContextDigest())
                    || !validateNewViewEvidence(certificate)
                    || highestFinality(certificate) != null) {
                return false;
            }
            CertifiedConsensusCodec.QuorumCertificate highest = highestPrepared(certificate);
            return highest == null
                    || Arrays.equals(highest.valueHash(), AppBlockCodec.valueHash(block));
        } catch (RuntimeException malformedOrConflicting) {
            return false;
        }
    }

    /**
     * Whether a {@code propose} at view &gt; 0 carries a valid NewView for its own height and view that admits a fresh
     * value: no finality reference and no prepared QC (ADR-068 D3).
     */
    private boolean freshValueAdmitted(AppBlock block) {
        CertifiedConsensusCodec.NewViewCertificate certificate;
        try {
            certificate = CertifiedConsensusCodec.decodeNewView(block.justification());
            return certificate.height() == block.height()
                    && certificate.targetView() == block.view()
                    && validateNewView(certificate)
                    && highestFinality(certificate) == null
                    && highestPrepared(certificate) == null;
        } catch (RuntimeException malformedOrConflicting) {
            return false;
        }
    }

    /** The chain generation id every topic statement binds (ADR app-layer/039 D7), lowercase hex. */
    private String generationId() {
        return HexUtil.encodeHexString(stateBackend.identity().digest());
    }

    /**
     * The topic registry runs on governed-membership chains (ADR app-layer/039 D1, OQ11): they can enable
     * topics at genesis (YAML seed) or later by governance. Static chains cannot enable topics.
     */
    private TopicRegistryKernel topicKernel(AppChainConsensusProfile profile) {
        TopicRegistryKernel kernel = TopicRegistryKernel.forChain(config.chainId(), config.pluginSettings(),
                this::generationId, group, profile.maxMessageBytes(),
                maxBlockMessages);
        Optional<TopicWire.Settings> seed = TopicChainSettings.genesisSeed(config.pluginSettings());
        if (kernel != null && seed.isPresent() && ledger.tipHeight() >= 1) {
            // D1: the YAML seed is read only while applying block 1; compare it with what block 1 wrote.
            Optional<TopicWire.Settings> genesis = ledger.stateGet(TopicKeys.config())
                    .map(TopicWireCodec::decodeConfig)
                    .flatMap(current -> current.revision() == 1 ? Optional.of(current)
                            : ledger.stateGet(TopicKeys.history(TopicKeys.CONFIG_HISTORY_NAME, 1))
                                    .map(TopicWireCodec::decodeConfig))
                    .map(TopicWire.Config::settings);
            if (!genesis.equals(seed)) {
                log.warn("App-chain '{}': the topics seed in YAML differs from the chain's genesis topic "
                        + "configuration; it is ignored after block 1 (ADR app-layer/039 D1)", config.chainId());
            }
        }
        return kernel;
    }

    /** The committed tip, which is the parent of the next block; null before height 1. */
    private AppBlock tipBlock() {
        long tip = ledger.tipHeight();
        if (tip == 0) {
            return null;
        }
        return ledger.block(tip).orElseThrow(() ->
                new IllegalStateException("Committed app-chain tip block is unavailable at height " + tip));
    }

    /** ADR-070 D13: {@code block.proposal-format}, {@code full} (default) or {@code compact}; true for compact. */
    static boolean parseProposalFormat(AppChainConfig config) {
        String value = config.pluginSettings().get(PROPOSAL_FORMAT_SETTING);
        if (value == null || value.isBlank()) {
            return false;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "full" -> false;
            case "compact" -> true;
            default -> throw new IllegalArgumentException(PROPOSAL_FORMAT_SETTING + " must be full or compact");
        };
    }

    /** ADR-070 D8: {@code block.compact.gossip-wait-percent}, 0 to 100 of the round timeout (default 25). */
    static int parseGossipWaitPercent(AppChainConfig config) {
        String value = config.pluginSettings().get(GOSSIP_WAIT_PERCENT_SETTING);
        if (value == null || value.isBlank()) {
            return DEFAULT_GOSSIP_WAIT_PERCENT;
        }
        int percent = Integer.parseInt(value.trim());
        if (percent < 0 || percent > 100) {
            throw new IllegalArgumentException(GOSSIP_WAIT_PERCENT_SETTING + " must be 0..100");
        }
        return percent;
    }

    private static boolean parseBooleanSetting(AppChainConfig config, String key, boolean defaultValue) {
        String value = config.pluginSettings().get(key);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " must be true or false");
        };
    }

    /** D12 parent timestamp: genesis (no parent) is 0. */
    private static long timestampOf(AppBlock parent) {
        return parent != null ? parent.timestamp() : 0L;
    }

    void setWallClock(LongSupplier wallClock) {
        this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
    }

    private CertifiedConsensusCodec.QuorumCertificate highestPrepared(
            CertifiedConsensusCodec.NewViewCertificate certificate) {
        CertifiedConsensusCodec.QuorumCertificate selected = null;
        for (CertifiedConsensusCodec.SignedTimeout signed : certificate.timeouts()) {
            if (signed.timeout().preparedQc().length == 0) continue;
            CertifiedConsensusCodec.QuorumCertificate candidate =
                    CertifiedConsensusCodec.decodeQc(signed.timeout().preparedQc());
            if (selected == null || candidate.view() > selected.view()) {
                selected = candidate;
            } else if (candidate.view() == selected.view()
                    && (!Arrays.equals(candidate.blockHash(), selected.blockHash())
                    || !Arrays.equals(candidate.valueHash(), selected.valueHash()))) {
                throw new IllegalStateException("CONFLICTING_PREPARED_CERTIFICATES");
            }
        }
        return selected;
    }

    private CertifiedConsensusCodec.QuorumCertificate highestFinality(
            CertifiedConsensusCodec.NewViewCertificate certificate) {
        CertifiedConsensusCodec.QuorumCertificate selected = null;
        for (CertifiedConsensusCodec.SignedTimeout signed : certificate.timeouts()) {
            CertifiedConsensusCodec.QuorumCertificate candidate =
                    referencedFinality(signed.timeout());
            if (candidate == null) {
                continue;
            }
            if (selected == null) {
                selected = candidate;
            } else if (!Arrays.equals(candidate.blockHash(), selected.blockHash())
                    || !Arrays.equals(candidate.valueHash(), selected.valueHash())) {
                throw new IllegalStateException("CONFLICTING_FINALITY_CERTIFICATES");
            }
        }
        return selected;
    }

    private void installNewView(CertifiedConsensusCodec.NewViewCertificate certificate,
                                byte[] encoded) {
        if (certificate.targetView() <= currentView) {
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate highest = highestPrepared(certificate);
        // Durable first: if the write fails, this member keeps its old view and round, and retries on the next
        // timeout or NewView. It never runs in a view that a restart would not restore.
        ledger.metaPutAllSync(Map.of("consensus_current_height", certificate.height(),
                        "consensus_current_view", certificate.targetView()),
                Map.of("consensus_current_justification", encoded));
        PendingRound failedRound = pendingRound;
        discardRound("view-change");
        CompactRound rebuilding = compactRound;
        if (rebuilding != null && rebuilding.view < certificate.targetView()) {
            endCompactRound(rebuilding); // ADR-070 I6: its view ended without it; no vote on it
        }
        currentView = certificate.targetView();
        currentJustification = encoded.clone();
        heightStartedAt = System.currentTimeMillis();
        log.info("Installed certified app-chain view {} at height {}; leader={}",
                currentView, certificate.height(), leaderFor(certificate.height(), currentView));
        // ADR-069 D9 (ADR-067 D8's proposer rule): after the view is durable, so the check never delays it.
        recheckRejectedSpeculativeRound(failedRound);
    }

    private long currentRoundTimeoutMs() {
        int exponent = Math.toIntExact(Math.min(currentView, timeoutMaxExponent));
        long multiplier = 1L << exponent;
        return roundTimeoutMs > Long.MAX_VALUE / multiplier
                ? Long.MAX_VALUE : roundTimeoutMs * multiplier;
    }

    private String leaderFor(long height, long view) {
        return leaderFor(height, view, ledger.tipHash());
    }

    /**
     * The leader of {@code (height, view)} with {@code parentHash}, the hash of the block at {@code height - 1}, as
     * the seed of the non-fixed modes. ADR-069 D2 item 3 asks it for the child of a block that has not committed yet.
     */
    private String leaderFor(long height, long view, byte[] parentHash) {
        List<String> members = group.membersAt(height).stream().sorted().toList();
        int initial;
        if ("fixed".equals(sequencerMode.id()) && !config.proposerKeyHex().isBlank()) {
            initial = members.indexOf(config.proposerKeyHex().toLowerCase(Locale.ROOT));
            if (initial < 0) throw new IllegalStateException("Fixed proposer is not a member");
        } else {
            byte[] context = consensusContextProvider.apply(height);
            byte[] parent = parentHash;
            ByteBuffer seed = ByteBuffer.allocate(context.length + parent.length);
            seed.put(context).put(parent);
            byte[] digest = Blake2bUtil.blake2bHash256(seed.array());
            initial = Math.floorMod(ByteBuffer.wrap(digest).getLong(), members.size());
        }
        int viewOffset = (int) (view % members.size());
        return members.get((initial + viewOffset) % members.size());
    }

    private boolean usesCustomSequencerMode() {
        return !"fixed".equals(sequencerMode.id()) && !"rotating".equals(sequencerMode.id());
    }

    /**
     * ADR-069 §15 (the #155 hold): a proposal for the height after the open one is held only from the member that
     * leads that height and view, judged with the block's own parent hash as the seed. While this member has a round
     * open, the parent must also be that round's block: an honest leader only builds on the round in flight. A
     * faulty member can then no longer push the leader's held proposal out of the bounded hold. Custom sequencer modes
     * at view 0 are judged by their mode only once the height opens, so they are held as before.
     */
    private boolean leadsHeldHeight(AppBlock block) {
        if (block.view() == 0 && usesCustomSequencerMode()) {
            return true;
        }
        if (pendingRound != null && pendingRound.block.height() + 1 == block.height()
                && !Arrays.equals(pendingRound.blockHash, block.prevHash())) {
            return false;
        }
        try {
            return HexUtil.encodeHexString(block.proposer())
                    .equalsIgnoreCase(leaderFor(block.height(), block.view(), block.prevHash()));
        } catch (RuntimeException unknownMembership) {
            return false;
        }
    }

    /** Keep a proposal for the height after the open one, to handle it again the moment that height commits. */
    private void holdNextHeightProposal(AppBlock block, AppMessage envelope) {
        if (!nextHeightProposals.containsKey(envelope.getMessageIdHex())
                && nextHeightProposals.size() >= MAX_NEXT_HEIGHT_PROPOSALS) {
            HeldProposal evicted = nextHeightProposals.remove(nextHeightProposals.keySet().iterator().next());
            speculationMetrics.heldMiss(1);
            if (nextHeightProposals.values().stream().noneMatch(other -> other.height() == evicted.height()
                    && Arrays.equals(other.blockHash(), evicted.blockHash()))) {
                prepareBuffer.release(evicted.height(), evicted.blockHash()); // D6b: no longer held
            }
        }
        byte[] blockHash = AppBlockCodec.blockHash(block);
        nextHeightProposals.put(envelope.getMessageIdHex(),
                new HeldProposal(block.height(), envelope, blockHash, block.prevHash().clone()));
        prepareBuffer.hold(block.height(), blockHash, block.prevHash());
    }

    /**
     * After the tip advances (a committed round or a certified catch-up block), hand held proposals for the new
     * next height back to the event loop, and drop every held entry, including those the tip has passed.
     */
    private void releaseNextHeightProposals() {
        if (nextHeightProposals.isEmpty()) {
            return;
        }
        long next = ledger.tipHeight() + 1;
        List<AppMessage> ready = nextHeightProposals.values().stream()
                .filter(held -> held.height() == next).map(HeldProposal::envelope).toList();
        speculationMetrics.heldMiss(nextHeightProposals.size() - ready.size());
        ready.forEach(envelope -> releasedHeldProposals.add(envelope.getMessageIdHex()));
        nextHeightProposals.clear();
        try {
            for (AppMessage envelope : ready) {
                executor.execute(() -> doHandleConsensusMessage(envelope));
            }
        } catch (java.util.concurrent.RejectedExecutionException closing) {
            // The engine is stopping.
        }
    }

    /** Bounded retry for proposals we cannot judge yet (tip/clock/l1 not ready). */
    private void deferProposal(AppMessage envelope, AppBlock block, String reason) {
        long waitMs = Math.max(config.blockIntervalMs() * 4, 15_000);
        long firstDeferred = deferredProposals.computeIfAbsent(
                envelope.getMessageIdHex(), id -> System.currentTimeMillis());
        if (System.currentTimeMillis() - firstDeferred < waitMs) {
            proposalDeferrals++; // a live deferral; an exhausted one is terminal
            log.debug("Proposal at height {} deferred: {}", block.height(), reason);
            executor.schedule(() -> doHandleConsensusMessage(envelope), 500, TimeUnit.MILLISECONDS);
        } else {
            log.warn("Proposal at height {} still undecidable after {} ms ({}) — dropping",
                    block.height(), waitMs, reason);
            deferredProposals.remove(envelope.getMessageIdHex());
        }
    }

    private void handlePrepare(AppMessage envelope) {
        CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(envelope.getBody());
        if (!acceptCertifiedVote(envelope, vote, CertifiedConsensusCodec.Phase.PREPARE)) {
            bufferNextHeightPrepare(envelope, vote);
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        pendingRound.prepares.put(voter, vote.signature());
        maybePrepare();
    }

    /**
     * ADR-069 D6b: keeps a prepare that no open round accepts when it is for a block this node holds at the height
     * after its tip's next one (or at the next one while no round is open there): its announced block, a publication
     * record naming the committed tip, or a #155-held early proposal. One vote per member per height; nothing is
     * verified here, the replay runs the unchanged checks.
     */
    private void bufferNextHeightPrepare(AppMessage envelope, CertifiedConsensusCodec.Vote vote) {
        if (vote.phase() != CertifiedConsensusCodec.Phase.PREPARE || envelope.getSender() == null
                || vote.view() != 0 && !prepareBuffer.rebuilding(vote.height(), vote.blockHash())) {
            return; // ADR-070 D4: a block being rebuilt may be at any view
        }
        long tip = ledger.tipHeight();
        boolean next = vote.height() == tip + 1 && pendingRound == null;
        if (!next && vote.height() != tip + 2) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        if (voter.equals(signer.publicKeyHex().toLowerCase(Locale.ROOT)) || !group.containsAt(voter, vote.height())) {
            return;
        }
        if (next && !prepareBuffer.holds(vote.height(), vote.blockHash())
                && publicationRecordNames(vote.height(), vote.blockHash())) {
            prepareBuffer.hold(vote.height(), vote.blockHash(), ledger.tipHash()); // restored leader: its record
        }
        if (prepareBuffer.offer(vote.height(), vote.blockHash(), voter, envelope)) {
            speculationMetrics.votesBuffered();
            if (prepareBuffer.rebuilding(vote.height(), vote.blockHash())) {
                compactMetrics.earlyVoteBuffered();
            }
        }
    }

    /** D6b: the round for {@code round}'s height opened; its buffered prepares go through the unchanged checks. */
    private void replayBufferedPrepares(PendingRound round) {
        AppMessage certNotice = heldCertNotice;
        if (certNotice != null) {
            ConsensusCodec.CertNotice notice = ConsensusCodec.decodeCertNotice(certNotice.getBody());
            if (notice.height() == round.block.height() && Arrays.equals(notice.blockHash(), round.blockHash)) {
                heldCertNotice = null;
                try {
                    executor.execute(() -> doHandleConsensusMessage(certNotice)); // after this round's own steps
                } catch (RejectedExecutionException closing) {
                    // The engine is stopping.
                }
            } else if (notice.height() <= round.block.height()) {
                heldCertNotice = null; // another block's round opened at that height
            }
        }
        // ADR-070 D4: the prepared certificate and commits buffered while this block was rebuilt go through the
        // unchanged handlers once this round's own steps are done, signature checks included.
        List<AppMessage> certified = prepareBuffer.takeCertified(round.block.height(), round.blockHash);
        for (AppMessage early : certified) {
            try {
                executor.execute(() -> doHandleConsensusMessage(early));
            } catch (RejectedExecutionException closing) {
                break; // the engine is stopping
            }
        }
        compactMetrics.earlyVotesReplayed(certified.size());
        List<AppMessage> buffered = prepareBuffer.open(round.block.height(), round.blockHash);
        int replayed = 0;
        for (AppMessage envelope : buffered) {
            CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(envelope.getBody());
            if (pendingRound == round
                    && acceptCertifiedVote(envelope, vote, CertifiedConsensusCodec.Phase.PREPARE)) {
                round.prepares.put(HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT),
                        vote.signature());
                replayed++;
            }
        }
        speculationMetrics.votesReplayed(replayed);
    }

    /**
     * ADR-070 D4: a prepared certificate that arrives while this member has no round, for the block it is rebuilding,
     * is kept (one per block) and handled by the unchanged {@link #handlePrepared} once the round opens.
     */
    private void bufferEarlyPrepared(AppMessage envelope) {
        CertifiedConsensusCodec.QuorumCertificate qc = CertifiedConsensusCodec.decodeQc(envelope.getBody());
        if (qc.phase() == CertifiedConsensusCodec.Phase.PREPARE && qc.height() == ledger.tipHeight() + 1
                && prepareBuffer.offerPrepared(qc.height(), qc.blockHash(), envelope)) {
            compactMetrics.earlyVoteBuffered();
        }
    }

    /** ADR-070 D4: as {@link #bufferEarlyPrepared}, for commits: at most one per member of the height. */
    private void bufferEarlyCommit(AppMessage envelope, CertifiedConsensusCodec.Vote vote) {
        if (vote.phase() != CertifiedConsensusCodec.Phase.COMMIT || envelope.getSender() == null
                || vote.height() != ledger.tipHeight() + 1) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        if (!voter.equals(signer.publicKeyHex().toLowerCase(Locale.ROOT)) && group.containsAt(voter, vote.height())
                && prepareBuffer.offerCommit(vote.height(), vote.blockHash(), voter, envelope)) {
            compactMetrics.earlyVoteBuffered();
        }
    }

    private void maybePrepare() {
        if (pendingRound == null) {
            return;
        }
        long height = pendingRound.block.height();
        pendingRound.prepares.keySet().removeIf(voter -> !group.containsAt(voter, height));
        if (pendingRound.preparedQc != null
                || pendingRound.prepares.size() < group.thresholdAt(height)) {
            return;
        }
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (Map.Entry<String, byte[]> vote : pendingRound.prepares.entrySet()) {
            signatures.add(new FinalityCert.Signature(
                    HexUtil.decodeHexString(vote.getKey()), vote.getValue()));
        }
        CertifiedConsensusCodec.QuorumCertificate qc = new CertifiedConsensusCodec.QuorumCertificate(
                CertifiedConsensusCodec.Phase.PREPARE, height, pendingRound.view,
                pendingRound.block.consensusContextDigest(), pendingRound.blockHash,
                AppBlockCodec.valueHash(pendingRound.block), signatures);
        recordPrepared(qc);
        broadcast.apply(ConsensusCodec.TOPIC_PREPARED, CertifiedConsensusCodec.encodeQc(qc));
        enterCommit(qc);
    }

    private void handlePrepared(AppMessage envelope) {
        if (pendingRound == null) {
            bufferEarlyPrepared(envelope);
            return;
        }
        CertifiedConsensusCodec.QuorumCertificate qc =
                CertifiedConsensusCodec.decodeQc(envelope.getBody());
        if (!matchesPending(qc) || qc.phase() != CertifiedConsensusCodec.Phase.PREPARE
                || !verifyQc(qc)) {
            return;
        }
        recordPrepared(qc);
        enterCommit(qc);
    }

    /**
     * Persist the prepared certificate and its value in one synchronous batch, then record the certificate in the
     * round. A failed write leaves neither: a certificate whose value is missing could not be re-proposed later.
     */
    private void recordPrepared(CertifiedConsensusCodec.QuorumCertificate qc) {
        ledger.metaPutBytesAllSync(Map.of(
                "consensus_highest_prepared_" + qc.height(), CertifiedConsensusCodec.encodeQc(qc),
                "consensus_prepared_value_" + qc.height(), AppBlockCodec.serialize(pendingRound.block)));
        pendingRound.preparedQc = qc;
        blockPreparedHook.accept(pendingRound.block, pendingRound.view > pendingRound.block.view());
    }

    private void enterCommit(CertifiedConsensusCodec.QuorumCertificate qc) {
        PendingRound round = pendingRound;
        if (round == null || round.commits.containsKey(signer.publicKeyHex())) {
            return;
        }
        // ADR-068 D10: the gate binds the round view, not the block's origin view.
        if (timedOutView(round.block.height(), round.view)) {
            // A timeout already signed for this view or a later one may carry no prepared certificate, so a NewView
            // built on it can admit a fresh value. Committing here as well could finalize this value alongside it.
            // The prepared certificate stays recorded; the round still finalizes from the other members' commits.
            log.info("Not signing a commit at height {} view {}: this member has timed out that view",
                    round.block.height(), round.view);
            return;
        }
        byte[] signature = signer.sign(certifiedVoteDigest(
                CertifiedConsensusCodec.Phase.COMMIT, round));
        ledger.metaPutBytesSync("consensus_commit_vote_" + round.block.height()
                + "_" + round.view, round.blockHash);
        round.commits.put(signer.publicKeyHex(), signature);
        broadcastCertifiedVote(CertifiedConsensusCodec.Phase.COMMIT, round);
        maybeFinalize();
    }

    /**
     * Whether this member has durably signed a timeout at {@code height} for any view above {@code view}. A member
     * whose view install was lost restarts in an earlier view, so checking only {@code view + 1} is not enough. The
     * exact {@code view + 1} record also covers timeouts written before the high-water mark existed.
     */
    private boolean timedOutView(long height, long view) {
        return timeoutHighWater(height) > view || ledger.metaBytes(timeoutKey(height, view + 1)) != null;
    }

    private String timeoutKey(long height, long targetView) {
        return "consensus_timeout_" + height + "_" + targetView + "_" + signer.publicKeyHex();
    }

    /** Kept under the {@code consensus_timeout_<height>_} prefix, so a cleanup of that height's timeouts removes it. */
    private String timeoutHighWaterKey(long height) {
        return "consensus_timeout_" + height + "_high_" + signer.publicKeyHex();
    }

    /**
     * Raise the high-water mark to the highest target among this member's own timeout records at the open height.
     * A store written before the mark existed may hold a timeout toward a higher view with no record for
     * {@code view + 1}; the commit gate would miss it. Runs whenever a height becomes open (at construction, and
     * when a commit, a catch-up block or a reconciled height opens the next one), before this member votes there.
     */
    private void restoreTimeoutHighWater(long height) {
        long highest = highestOwnTimeoutTarget(ledger, height, signer.publicKeyHex(), TIMEOUT_SCAN_PAGE_SIZE);
        if (highest > timeoutHighWater(height)) {
            ledger.metaPutBytesSync(timeoutHighWaterKey(height),
                    ByteBuffer.allocate(Long.BYTES).putLong(highest).array());
            log.info("Restored the timeout high-water mark at height {} to view {}", height, highest);
        }
    }

    /**
     * The highest target among {@code signerHex}'s timeout records at {@code height}, 0 when none. The records are
     * scanned a page at a time, so no number of them at one open height can fail a restart.
     */
    static long highestOwnTimeoutTarget(AppLedgerStore ledger, long height, String signerHex, int pageSize) {
        String prefix = "consensus_timeout_" + height + "_";
        String suffix = "_" + signerHex;
        long highest = 0;
        String after = null;
        Map<String, byte[]> page;
        do {
            page = ledger.metaEntriesAfter(prefix, after, pageSize);
            for (String key : page.keySet()) {
                after = key;
                if (!key.endsWith(suffix)) {
                    continue;
                }
                String target = key.substring(prefix.length(), key.length() - suffix.length());
                if (!target.isEmpty() && target.chars().allMatch(Character::isDigit)) {
                    try {
                        highest = Math.max(highest, Long.parseLong(target));
                    } catch (NumberFormatException outOfRange) {
                        // Above Long.MAX_VALUE: not a view this member could have timed out toward.
                    }
                }
            }
        } while (page.size() == pageSize);
        return highest;
    }

    /** The highest view this member has durably timed out toward at {@code height}; 0 when none. */
    private long timeoutHighWater(long height) {
        byte[] stored = ledger.metaBytes(timeoutHighWaterKey(height));
        if (stored == null) {
            return 0;
        }
        if (stored.length != Long.BYTES) {
            throw new IllegalStateException("Invalid persisted timeout high-water mark at height " + height);
        }
        return ByteBuffer.wrap(stored).getLong();
    }

    private void handleCommit(AppMessage envelope) {
        CertifiedConsensusCodec.Vote vote = CertifiedConsensusCodec.decodeVote(envelope.getBody());
        if (pendingRound == null) {
            bufferEarlyCommit(envelope, vote);
            return;
        }
        if (!acceptCertifiedVote(envelope, vote, CertifiedConsensusCodec.Phase.COMMIT)
                || pendingRound.preparedQc == null) {
            return;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        pendingRound.commits.put(voter, vote.signature());
        maybeFinalize();
    }

    private void maybeFinalize() {
        if (pendingRound == null || pendingRound.preparedQc == null) {
            return;
        }
        long height = pendingRound.block.height();
        pendingRound.commits.keySet().removeIf(voter -> !group.containsAt(voter, height));
        if (pendingRound.commits.size() < group.thresholdAt(height)) {
            return;
        }
        List<FinalityCert.Signature> signatures = new ArrayList<>();
        for (Map.Entry<String, byte[]> vote : pendingRound.commits.entrySet()) {
            signatures.add(new FinalityCert.Signature(
                    HexUtil.decodeHexString(vote.getKey()), vote.getValue()));
        }
        // ADR-068 D5: scheme 0 when the round view is the header view, scheme 1 with the round view otherwise.
        FinalityCert cert = FinalityCert.of(pendingRound.block.view(), pendingRound.view, signatures);
        commitRound(cert);
        AppBlock committed = ledger.block(ledger.tipHeight()).orElseThrow();
        broadcast.apply(ConsensusCodec.TOPIC_CERT,
                ConsensusCodec.encodeCertNotice(committed.height(),
                        AppBlockCodec.blockHash(committed),
                        AppBlockCodec.serializeCert(cert)));
    }

    private boolean acceptCertifiedVote(AppMessage envelope,
                                        CertifiedConsensusCodec.Vote vote,
                                        CertifiedConsensusCodec.Phase phase) {
        PendingRound round = pendingRound;
        if (round == null || vote.phase() != phase
                || vote.height() != round.block.height()
                || vote.view() != round.view
                || !Arrays.equals(vote.contextDigest(), round.block.consensusContextDigest())
                || !Arrays.equals(vote.blockHash(), round.blockHash)
                || !Arrays.equals(vote.valueHash(), AppBlockCodec.valueHash(round.block))) {
            return false;
        }
        String voter = HexUtil.encodeHexString(envelope.getSender()).toLowerCase(Locale.ROOT);
        return group.containsAt(voter, vote.height())
                && AppMessageSigner.verify(vote.signature(),
                certifiedVoteDigest(phase, round), envelope.getSender());
    }

    private boolean matchesPending(CertifiedConsensusCodec.QuorumCertificate qc) {
        PendingRound round = pendingRound;
        return round != null && qc.height() == round.block.height()
                && qc.view() == round.view
                && Arrays.equals(qc.contextDigest(), round.block.consensusContextDigest())
                && Arrays.equals(qc.blockHash(), round.blockHash)
                && Arrays.equals(qc.valueHash(), AppBlockCodec.valueHash(round.block));
    }

    private boolean verifyQc(CertifiedConsensusCodec.QuorumCertificate qc) {
        if (qc.signatures().size() < group.thresholdAt(qc.height())) {
            return false;
        }
        byte[] digest = CertifiedConsensusCodec.signingDigest(qc.phase(), qc.height(),
                qc.view(), qc.contextDigest(), qc.blockHash(), qc.valueHash());
        return qc.signatures().stream().allMatch(signature -> {
            String key = HexUtil.encodeHexString(signature.signer()).toLowerCase(Locale.ROOT);
            return group.containsAt(key, qc.height())
                    && AppMessageSigner.verify(signature.signature(), digest, signature.signer());
        });
    }

    /** The digest a vote of {@code round} signs: the round view, never the block's origin view (ADR-068 D4). */
    private static byte[] certifiedVoteDigest(CertifiedConsensusCodec.Phase phase, PendingRound round) {
        return CertifiedConsensusCodec.signingDigest(phase, round.block.height(), round.view,
                round.block.consensusContextDigest(), round.blockHash, AppBlockCodec.valueHash(round.block));
    }

    private void broadcastCertifiedVote(CertifiedConsensusCodec.Phase phase, PendingRound round) {
        AppBlock block = round.block;
        byte[] digest = certifiedVoteDigest(phase, round);
        byte[] body = CertifiedConsensusCodec.encodeVote(new CertifiedConsensusCodec.Vote(
                phase, block.height(), round.view, block.consensusContextDigest(),
                round.blockHash, AppBlockCodec.valueHash(block),
                signer.sign(digest)));
        broadcast.apply(phase == CertifiedConsensusCodec.Phase.PREPARE
                ? ConsensusCodec.TOPIC_PREPARE : ConsensusCodec.TOPIC_COMMIT, body);
    }

    private void handleCertNotice(AppMessage envelope) {
        ConsensusCodec.CertNotice notice = ConsensusCodec.decodeCertNotice(envelope.getBody());
        if (notice.height() <= ledger.tipHeight()) {
            return; // already committed
        }
        if (notice.height() == ledger.tipHeight() + 2 && prepareBuffer.holds(notice.height(), notice.blockHash())) {
            heldCertNotice = envelope; // verified when it is handled again, after the parent commits
            return;
        }
        if (pendingRound == null || notice.height() != pendingRound.block.height()
                || !Arrays.equals(notice.blockHash(), pendingRound.blockHash)) {
            if (adoptRecordedBlockCertificate(notice)) {
                return;
            }
            if (notice.height() == ledger.tipHeight() + 1 && pendingRound == null
                    && prepareBuffer.holds(notice.height(), notice.blockHash())) {
                // D6b: a held block whose round is about to open (its released proposal is queued); handled again
                // once that round opens, after its buffered prepares.
                heldCertNotice = envelope;
                return;
            }
            log.warn("Cert notice for height {} but no matching pending round (catch-up arrives in M4)",
                    notice.height());
            return;
        }
        FinalityCert cert = AppBlockCodec.deserializeCertCanonical(notice.certBytes());
        if (!verifyCert(cert, pendingRound.block)) {
            log.warn("Cert verification FAILED for height {} — rejecting", notice.height());
            return;
        }
        commitRound(cert);
    }

    /**
     * ADR-069 D6a rule 5: this leader signed nothing for its recorded block, but the other members finalized it. The
     * leader holds its bytes, so the certificate in the notice completes the certified block, which then goes through
     * the catch-up path: every check, a serial execution (I7), the certificate, and the commit.
     *
     * @return true when the notice named the recorded block at the next height and was handled here
     */
    private boolean adoptRecordedBlockCertificate(ConsensusCodec.CertNotice notice) {
        if (notice.height() != ledger.tipHeight() + 1 || !publicationRecordNames(notice.height(), notice.blockHash())
                || pendingRound != null && pendingRound.block.height() == notice.height()) {
            return false;
        }
        AppBlock recorded = AppBlockCodec.deserializeCanonical(
                PublicationRecord.read(ledger, notice.height()).orElseThrow().block(), proposalMaxBytes);
        AppBlock certified = recorded.withCert(AppBlockCodec.deserializeCertCanonical(notice.certBytes()));
        if (AppBlockCodec.serialize(certified).length > config.blockMaxBytes()) {
            return false;
        }
        log.info("Adopting the certificate of this leader's recorded block at height {} (D6a rule 5)",
                notice.height());
        if (!applyCertifiedBlock(certified)) {
            log.warn("The certificate of the recorded block at height {} was not adopted", notice.height());
        }
        return true;
    }

    /**
     * Verifies threshold, member uniqueness and every signature at the certificate's certifying view (ADR-068 D6:
     * the header view for scheme 0, the certificate's view for scheme 1). Never trust-by-mode.
     */
    private boolean verifyCert(FinalityCert cert, AppBlock block) {
        if (cert == null || !cert.supportedScheme() || !cert.canonicalFor(block.view())
                || cert.signatures().isEmpty()
                || cert.signatures().size() > AppChainConfig.MAX_MEMBERS) {
            return false;
        }
        byte[] commitDigest = ConsensusDigests.commit(block, cert.certifyingView(block.view()));
        Set<String> seen = new HashSet<>();
        int valid = 0;
        for (FinalityCert.Signature signature : cert.signatures()) {
            if (signature == null || signature.signer() == null
                    || signature.signer().length != 32
                    || signature.signature() == null
                    || signature.signature().length
                    != AppChainConfig.ED25519_SIGNATURE_BYTES) {
                return false;
            }
            String signerHex = HexUtil.encodeHexString(signature.signer()).toLowerCase(Locale.ROOT);
            if (!group.containsAt(signerHex, block.height()) || !seen.add(signerHex)) {
                return false;
            }
            if (!AppMessageSigner.verify(signature.signature(), commitDigest, signature.signer())) {
                return false;
            }
            valid++;
        }
        return valid >= group.thresholdAt(block.height());
    }

    private void commitRound(FinalityCert cert) {
        PendingRound round = pendingRound;
        AppBlock finalBlock = round.block.withCert(cert);
        if (AppBlockCodec.serialize(finalBlock).length > maxBlockBytes) {
            throw new IllegalStateException("Finalized app block exceeds block.max-bytes after cert");
        }
        pendingRound = null;
        try (AppliedBlock applied = round.applied) {
            ledger.stageFx(applied.batch, finalBlock.height(), applied.systemInputs.effects());
            ledger.stageObservations(applied.batch, finalBlock.height(), applied.systemInputs.observations());
            ledger.stageOutcomes(applied.batch, finalBlock.height(), applied.systemInputs.outcomes());
            blockCommitHook.accept(finalBlock, applied.batch);
            ledger.commitBlock(finalBlock, round.blockHash, applied.stateCommit, applied.batch,
                    governanceWrites(finalBlock));
        } catch (RuntimeException | Error failure) {
            // ADR-069 D7: the parent round is already closed; then the lane, then the child (D3a).
            try {
                discardSpeculation("commit-failed", null);
                discardPreExecutions(entry -> Arrays.equals(entry.parentHash, round.blockHash));
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            reconcileAfterFailedCommit(failure);
            throw failure;
        }
        if (round.proposedHere && round.sentNanos != 0) {
            fastCommitGate.recordCommit(System.nanoTime() - round.sentNanos); // D2 fast-commit
        }
        // Only once the block is durable, as on the catch-up path: a failed write leaves this member in its view
        // with its timeout votes, so it can still time out toward a view a peer answers with the finality evidence.
        finishHeight(finalBlock, round.blockHash);
    }

    /**
     * Finish {@code block}'s height once it is the durable tip: start the next height in view 0, with no
     * justification, timeout votes or deferred proposals and without the block's messages in the pool, then tell
     * the finalized listener, release the proposals held for the new next height and schedule the propose-on-commit
     * task. {@link #viewHeight} passes each height once, so the listener sees each block once.
     */
    private void finishHeight(AppBlock block, byte[] blockHash) {
        // Before the next height opens, and so before any vote there: a store written by an earlier build (or
        // resynced by one) may hold a timeout toward a higher view at that height without the mark. If the repair
        // fails, viewHeight has not moved, so reconcileWithDurableTip finishes this height again first.
        restoreTimeoutHighWater(block.height() + 1);
        deferredProposals.clear(); // height advances — held l1-ref deferrals are moot
        currentView = 0;
        currentJustification = new byte[0];
        heightStartedAt = System.currentTimeMillis();
        timeoutVotes.clear();
        pool.removeFinalized(block.messages());
        viewHeight = block.height() + 1;
        finishCompactHeight(block.height());
        BiConsumer<AppBlock, byte[]> callback = onBlockFinalized;
        if (callback != null) {
            try {
                callback.accept(block, blockHash);
            } catch (Throwable e) {
                log.warn("onBlockFinalized callback failed (errorType={})",
                        callbackFailureType(e));
                rethrowIfJvmFatal(e);
            }
        }
        // Held proposals for the new next height go back to the event loop, and the next leader may propose at
        // once (#155), after a live commit, a certified catch-up block and a reconciled height alike. A multi-block
        // catch-up batch queues one task per height; each runs only if its height is still tip + 1, so only the
        // last one can propose.
        speculationMetrics.heldMiss(releasedHeldProposals.size()); // released at the last commit, never voted
        releasedHeldProposals.clear();
        // D6b: the prepares for the committed block's held child survive this height change; nothing else does.
        prepareBuffer.committed(block.height(), blockHash);
        // D6c: only pre-executions of the committed block's child stay; they wait for that child's proposal.
        discardPreExecutions(entry -> entry.height != block.height() + 1
                || !Arrays.equals(entry.parentHash, blockHash));
        releaseNextHeightProposals();
        cleanPublicationRecords(block, blockHash);
        HeldSpeculation held = heldSpeculation;
        if (held != null && (held.height != block.height() + 1 || !Arrays.equals(held.parentHash, blockHash))) {
            // ADR-069 D7: another block committed at the parent's height (a fresh N' after a view change).
            discardSpeculationQuietly("parent");
        }
        scheduleProposalAfterCommit(block, blockHash);
        AppMessage certNotice = heldCertNotice;
        heldCertNotice = null;
        if (certNotice != null) {
            // After the held proposal and the propose-on-commit task: the round it certifies opens first.
            ConsensusCodec.CertNotice notice = ConsensusCodec.decodeCertNotice(certNotice.getBody());
            if (notice.height() == block.height() + 1 && prepareBuffer.holds(notice.height(), notice.blockHash())) {
                try {
                    executor.execute(() -> doHandleConsensusMessage(certNotice));
                } catch (RejectedExecutionException closing) {
                    // The engine is stopping.
                }
            }
        }
    }

    /** ADR-070: the committed height's rebuild, need-full keys and compact vote lock's full bytes are done with. */
    private void finishCompactHeight(long height) {
        CompactRound round = compactRound;
        if (round != null && round.height <= height) {
            endCompactRound(round);
        }
        needFullSent.removeIf(key -> Long.parseLong(key.substring(0, key.indexOf(':'))) <= height);
        needFullAnswered.removeIf(key -> Long.parseLong(key.substring(0, key.indexOf(':'))) <= height);
        try {
            if (ledger.metaBytes(AppLedgerStore.lockedValueKey(height)) != null) {
                ledger.metaDelete(AppLedgerStore.lockedValueKey(height)); // local cleanup a crash may lose harmlessly
            }
        } catch (RuntimeException failure) {
            log.warn("Locked-value cleanup after height {} failed (errorType={})", height,
                    callbackFailureType(failure));
        }
    }

    /**
     * Self-heal: finish every durable height the view state still belongs to. A commit can fail after its durable
     * write (in its verification, say) and the check after it can fail too; left in the old height's view, this
     * member would answer peers for a height it has finished and never join the next, and a redelivered block is
     * skipped as already held. Runs before each tick, consensus message and catch-up block, and right after a
     * failed commit.
     */
    private void reconcileWithDurableTip() {
        long tip = ledger.tipHeight();
        // No hash comparison is needed: commitBlockWrites is the only writer of the tip, so a height at or below it
        // is durable, and its stored block is the one finalized there.
        if (viewHeight > tip) {
            return;
        }
        if (pendingRound != null && pendingRound.block.height() <= tip) {
            discardRound("reconcile");
        }
        while (viewHeight <= tip) {
            long height = viewHeight;
            AppBlock block = ledger.block(height).orElseThrow(() ->
                    new IllegalStateException("Finalized app block is unavailable at height " + height));
            log.warn("Finishing height {}: its block is durable although its commit reported a failure", height);
            finishHeight(block, AppBlockCodec.blockHash(block));
        }
    }

    /** Reconcile right after a failed commit; the caller rethrows {@code failure}, which keeps any new failure. */
    private void reconcileAfterFailedCommit(Throwable failure) {
        try {
            reconcileWithDurableTip();
        } catch (RuntimeException unreadable) {
            failure.addSuppressed(unreadable);
        }
    }

    private void discardRound() {
        discardRound("round-discarded");
    }

    /**
     * Discards the open round and, with it, any held speculation (ADR-069 D7), in D3a's order: the round first (its
     * stamp is released), then the lane's work, then the child.
     */
    private void discardRound(String reason) {
        PendingRound round = pendingRound;
        // Relinquish ownership before cleanup so a failing native close cannot
        // make a later error path close the same WriteBatch twice.
        pendingRound = null;
        discardSpeculation(reason, round);
        if (round != null) {
            // D7: a member's pre-executions of the round's child go too, after the round (D3a rule 2).
            discardPreExecutions(entry -> Arrays.equals(entry.parentHash, round.blockHash));
        }
    }

    /** Transfer the staged batch to {@link #pendingRound} or close it on publication failure. */
    private PendingRound publishPendingRound(AppBlock block, byte[] blockHash, AppliedBlock applied, long view) {
        try {
            PendingRound round = new PendingRound(block, blockHash, applied, view);
            pendingRound = round;
            compactRoundOpened(block.height(), blockHash);
            return round;
        } catch (Throwable failure) {
            throw closeAppliedAfterFailure(applied, failure);
        }
    }

    /** Preserve the primary failure while guaranteeing native batch release. */
    private static RuntimeException closeAppliedAfterFailure(
            AppliedBlock applied,
            Throwable primary
    ) {
        Throwable outcome = primary;
        try {
            applied.close();
        } catch (Throwable cleanupFailure) {
            outcome = mergeCleanupFailure(outcome, cleanupFailure);
        }
        if (outcome instanceof Error error) {
            throw error;
        }
        if (outcome instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException("Failed to release staged app-chain block", outcome);
    }

    /** Close an already-published round after a failed event-loop operation. */
    private Throwable discardRoundAfterFailure(Throwable primary) {
        try {
            discardRound("failure");
            return primary;
        } catch (Throwable cleanupFailure) {
            return mergeCleanupFailure(primary, cleanupFailure);
        }
    }

    // ------------------------------------------------------------------
    // Deterministic apply (shared by proposer and followers)
    // ------------------------------------------------------------------

    /**
     * Runs the state machine over a side-effect-free backend candidate and
     * returns a frozen prepared commit plus the block's post-state root.
     * Nothing enters the shared WriteBatch until finality; discarding the
     * prepared commit leaves the database unchanged.
     */
    private AppliedBlock applyBlock(AppBlock block) {
        return applyBlock(block, AppBlockExecutionContext.fromValidatedBlock(block));
    }

    /**
     * Executes {@code block} on the engine thread, on a candidate of the committed state. ADR-069 I6: a held
     * speculation is discarded first, which waits for the lane, so two executions never overlap.
     */
    private AppliedBlock applyBlock(AppBlock block, AppBlockExecutionContext executionContext) {
        if (heldSpeculation != null) {
            discardSpeculation("engine-execution", null);
        }
        discardPreExecutions(entry -> true); // I6: the lane is idle before the engine thread executes
        CandidateState candidate;
        try {
            long committedHeight = ledger.tipHeight();
            byte[] committedRoot = ledger.stateRoot();
            byte[] baseRoot = committedRoot != null ? committedRoot : new byte[32];
            candidate = stateBackend.beginCandidate(
                    committedHeight, baseRoot, block.height());
        } catch (Throwable failure) {
            if (failure instanceof Error error) {
                throw error;
            }
            throw new RuntimeException("Failed to apply app block " + block.height(), failure);
        }
        return applyOn(block, executionContext, candidate);
    }

    /**
     * Runs the state machine over {@code candidate} and returns its frozen prepared commit and the block's post-state
     * root. Owns {@code candidate}: it is prepared into the result or discarded on failure. Runs on the engine thread,
     * or on the lane for a speculative execution on a chained candidate (ADR-069 D3, D8).
     */
    private AppliedBlock applyOn(AppBlock block, AppBlockExecutionContext executionContext,
                                 CandidateState candidate) {
        WriteBatch batch = null;
        StagedStateCommit stateCommit = null;
        try {
            batch = Objects.requireNonNull(writeBatchFactory.get(), "writeBatchFactory returned null");
            stateCommitmentGuard.apply(block.height(), candidate);
            SystemInputKernel.Result[] systemInputs = new SystemInputKernel.Result[1];
            AuthenticatedSnapshotRuntime.BlockSession snapshotSession = authenticatedSnapshots.isPresent()
                    ? authenticatedSnapshots.orElseThrow().beginBlock(candidate) : null;
            AppStateWriter machineState = snapshotSession != null ? snapshotSession.writer() : candidate;
            systemInputs[0] = systemInputKernel.apply(
                    stateMachine, executionContext, machineState, fxReader, observationReader);
            if (snapshotSession != null) {
                snapshotSession.execute(batch, block.height());
            }
            frameworkStateHook.accept(block, candidate);
            var prepared = candidate.prepare();
            if (!(prepared instanceof StagedStateCommit staged)) {
                prepared.close();
                throw new IllegalStateException(
                        "authenticated-state backend cannot join the ledger WriteBatch");
            }
            stateCommit = staged;
            byte[] effectiveRoot = stateCommit.stateRoot();
            AppBlock applied = new AppBlock(block.version(), block.chainId(), block.height(),
                    block.consensusContextDigest(), block.view(), block.prevHash(),
                    block.l1Slot(), block.l1BlockHash(), block.timestamp(),
                    block.messagesRoot(), effectiveRoot, block.messages(), block.proposer(),
                    block.justification(), block.cert());
            return new AppliedBlock(applied, stateCommit, batch, systemInputs[0]);
        } catch (Throwable failure) {
            Throwable outcome = failure;
            if (stateCommit != null) {
                try {
                    stateCommit.close();
                } catch (Throwable cleanupFailure) {
                    outcome = mergeCleanupFailure(outcome, cleanupFailure);
                }
            } else {
                try {
                    candidate.discard();
                } catch (Throwable cleanupFailure) {
                    outcome = mergeCleanupFailure(outcome, cleanupFailure);
                }
            }
            try {
                if (batch != null) {
                    batch.close();
                }
            } catch (Throwable cleanupFailure) {
                outcome = mergeCleanupFailure(outcome, cleanupFailure);
            }
            if (outcome instanceof Error error) {
                throw error;
            }
            throw new RuntimeException("Failed to apply app block " + block.height(), outcome);
        }
    }


    /** The sender is not a member at {@code height} but is in an epoch scheduled after it. */
    private boolean awaitsMembership(AppMessage message, long height) {
        if (message == null || message.getSender() == null || message.getSender().length != 32) {
            return false;
        }
        String senderHex = HexUtil.encodeHexString(message.getSender());
        return !group.containsAt(senderHex, height) && group.containsFrom(senderHex, height);
    }

    /** Below this many envelopes the signatures are checked on the engine thread. */
    private static final int PARALLEL_SIGNATURE_THRESHOLD = 64;

    /**
     * The envelopes (by identity) whose Ed25519 signature verifies. A block's signatures are independent and the
     * check has no side effects, so they are verified in parallel ahead of the ordered per-message rules, which
     * still decide in order; the block outcome is the same as checking one by one.
     */
    static Set<AppMessage> signedEnvelopes(List<AppMessage> messages) {
        Set<AppMessage> signed = Collections.newSetFromMap(new IdentityHashMap<>(messages.size() * 2));
        boolean[] valid = new boolean[messages.size()];
        IntStream range = IntStream.range(0, messages.size());
        (messages.size() >= PARALLEL_SIGNATURE_THRESHOLD ? range.parallel() : range).forEach(i -> {
            AppMessage message = messages.get(i);
            valid[i] = message != null && message.getAuthProof() != null && message.getSender() != null
                    && message.getSender().length == 32
                    && AppMessageSigner.verify(message.getAuthProof(), message.signedBodyBytes(),
                    message.getSender());
        });
        for (int i = 0; i < valid.length; i++) {
            if (valid[i]) {
                signed.add(messages.get(i));
            }
        }
        return signed;
    }

    private boolean verifyMemberSignature(AppMessage message, long height, boolean signatureVerified) {
        if (message == null || !config.chainId().equals(message.getChainId())
                || message.getSender() == null || message.getSender().length != 32) {
            return false;
        }
        String senderHex = HexUtil.encodeHexString(message.getSender()).toLowerCase(Locale.ROOT);
        return group.containsAt(senderHex, height)
                && message.getAuthProof() != null
                && signatureVerified;
    }

    private boolean validBlockProfile(AppBlock block, String source, boolean proposal) {
        if (block == null || block.version() != AppBlock.BLOCK_VERSION) {
            log.warn("{} has unsupported app-block version — rejecting", source);
            return false;
        }
        if (!config.chainId().equals(block.chainId())) {
            log.warn("{} chain identity does not match local app chain '{}' — rejecting",
                    source, config.chainId());
            return false;
        }
        if (block.height() < 1 || block.l1Slot() < 0 || block.timestamp() < 0
                || block.prevHash() == null || block.prevHash().length != 32
                || block.consensusContextDigest() == null
                || block.consensusContextDigest().length != 32
                || block.view() < 0
                || block.l1BlockHash() == null
                || block.l1Slot() == 0 && block.l1BlockHash().length != 0
                || block.l1Slot() > 0 && block.l1BlockHash().length != 32
                || block.messagesRoot() == null || block.messagesRoot().length != 32
                || block.stateRoot() == null || block.stateRoot().length != 32
                || block.proposer() == null || block.proposer().length != 32
                || block.justification() == null
                || block.justification().length > CertifiedConsensusCodec.MAX_NEW_VIEW_BYTES
                || block.messages() == null
                || block.messages().size() > config.maxBlockMessages()
                || block.messages().size() > AppChainConfig.MAX_BLOCK_MESSAGES
                || block.cert() == null
                || proposal && (block.cert().scheme() != FinalityCert.SCHEME_ED25519
                || !block.cert().signatures().isEmpty())) {
            log.warn("{} is outside the app-block v3 structural profile — rejecting", source);
            return false;
        }
        Set<String> messageIds = new HashSet<>();
        for (AppMessage message : block.messages()) {
            if (message == null || message.getMessageId() == null
                    || message.getMessageId().length != 32
                    || !messageIds.add(HexUtil.encodeHexString(message.getMessageId()))) {
                log.warn("{} has duplicate or malformed message identities — rejecting", source);
                return false;
            }
            if (ledger.messageHeight(message.getMessageId()).isPresent()) {
                log.warn("{} replays an already-finalized message identity — rejecting", source);
                return false;
            }
        }
        return true;
    }

    private boolean validFinalizedMessageProfile(AppMessage message) {
        if (message == null || message.getVersion() != AppMessage.ENVELOPE_VERSION
                || message.getMessageId() == null || message.getMessageId().length != 32
                || !config.chainId().equals(message.getChainId())
                || message.getTopic() == null || message.getTopic().indexOf('\0') >= 0
                || !StandardCharsets.UTF_8.newEncoder().canEncode(message.getTopic())
                || message.getTopic().getBytes(StandardCharsets.UTF_8).length
                > AppChainConfig.MAX_TOPIC_BYTES
                || AppChainSystemTopics.isUnknownObservationTopic(message.getTopic())
                || AppChainSystemTopics.isDiffusionOnly(message.getTopic())
                || message.getSender() == null || message.getSender().length != 32
                || message.getSenderSeq() < 0 || message.getExpiresAt() < 0
                || message.getBody() == null
                || message.getBody().length > config.maxMessageBytes()
                || message.getBody().length > AppChainConfig.MAX_MESSAGE_BYTES
                || message.getAuthScheme() != FinalityCert.SCHEME_ED25519
                || message.getAuthProof() == null
                || message.getAuthProof().length
                != AppChainConfig.ED25519_SIGNATURE_BYTES) {
            return false;
        }
        return true;
    }

    private boolean authorizedResultMessage(AppMessage message) {
        return !FxResultBody.TOPIC
                .equals(message.getTopic())
                || effectsSettings.resultSignerAllowed(message.getSender());
    }

    /**
     * Catch-up variant of the L1 ref check: certified blocks are already final,
     * so only monotonicity (always) and local hash consistency (when the slot
     * is within our observed window) are enforced. A ref ahead of the local L1
     * view stops the batch — the next catch-up tick retries after L1 advances.
     */
    private boolean verifyCatchUpL1Ref(AppBlock block, AppBlock parent) {
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) return false;
        if (config.l1StabilityDepth() <= 0 || block.l1Slot() <= 0) {
            return true; // refs unused, or a block from a pre-l1-ref era
        }
        long prevSlot = parent != null ? parent.l1Slot() : 0L;
        if (block.l1Slot() < prevSlot) {
            log.warn("Catch-up block L1 ref moves backwards ({} < {}) at height {} — rejecting",
                    block.l1Slot(), prevSlot, block.height());
            return false;
        }
        L1RefValidator validator = l1RefValidator;
        if (validator == null) {
            return true;
        }
        L1RefVerdict verdict = validator.check(block.l1Slot(), block.l1BlockHash());
        if (verdict == L1RefVerdict.MISMATCH) {
            log.warn("Catch-up block L1 ref (slot {}) does not match our own L1 view at height {} — rejecting",
                    block.l1Slot(), block.height());
            return false;
        }
        if (verdict == L1RefVerdict.AHEAD) {
            log.info("Catch-up block L1 ref (slot {}) ahead of local L1 view — pausing catch-up at height {}",
                    block.l1Slot(), block.height());
            return false;
        }
        return true;
    }

    /**
     * Follower-side verification of proposed {@code ~l1/*} observation
     * messages (008.4 I3.2), consensus-critical and fail-closed: each
     * observation must match this node's OWN recomputation from its L1
     * stream. MISMATCH rejects the proposal; an observation ahead of the
     * local L1 view defers it (same machinery as l1-refs); observations
     * older than the local window are accepted (the certified chain
     * vouches). Without a validator (no observers configured) any {@code
     * ~l1/*} message is rejected — a chain that doesn't observe cannot
     * verify, so it must not finalize observations.
     *
     * @return true to continue proposal processing; false = rejected or deferred
     */
    private boolean verifyProposalObservations(
            AppMessage envelope,
            AppBlockExecutionContext executionContext
    ) {
        AppBlock block = executionContext.block();
        ObservationValidator validator = observationValidator;
        List<SequencedL1Observation> observations = executionContext.l1Observations();
        for (int index = 0; index < observations.size(); index++) {
            if (observations.get(index).originalMessageIndex() != index) {
                log.warn("Proposal at height {} does not place all L1 observations in the "
                        + "mandatory leading prefix — rejecting", block.height());
                return false;
            }
        }
        ObservationPrefixValidator prefixValidator = observationPrefixValidator;
        if (prefixValidator != null) {
            L1RefVerdict prefixVerdict = prefixValidator.check(executionContext, false);
            if (prefixVerdict != L1RefVerdict.OK) {
                log.warn("Proposal at height {} has an incomplete or unverifiable mandatory "
                                + "L1 observation prefix ({}) — not voting",
                        block.height(), prefixVerdict);
                return false;
            }
        }
        Set<String> observationIdentities = new HashSet<>();
        for (SequencedL1Observation sequenced : observations) {
            AppMessage message = block.messages().get(sequenced.originalMessageIndex());
            if (validator == null) {
                log.warn("Proposal at height {} contains observation {} but this node has no "
                        + "observers configured — rejecting (configure the same observers on "
                        + "every member)", block.height(), message.getMessageIdHex());
                return false;
            }
            // ADR 008.4 §3.1 REQUIRED: observation slot <= the block's stable
            // l1-ref slot — a fact may only finalize once it is stability-deep
            // (the app chain never rolls back). Fail-closed on undecodable.
            var observation = sequenced.observation();
            String observationIdentity = HexUtil.encodeHexString(
                    com.bloxbean.cardano.client.crypto.Blake2bUtil.blake2bHash256(
                            observation.encode()));
            if (!observationIdentities.add(observationIdentity)) {
                log.warn("Proposal at height {} repeats the same L1 observation — rejecting",
                        block.height());
                return false;
            }
            if (observation.slot() > block.l1Slot()) {
                log.warn("Proposal observation {} at height {} is undecodable or not yet "
                        + "stability-deep (obs slot {} > block l1-ref {}) — rejecting",
                        message.getMessageIdHex(), block.height(),
                        observation != null ? observation.slot() : -1, block.l1Slot());
                deferredProposals.remove(envelope.getMessageIdHex());
                return false;
            }
            L1RefVerdict verdict = validator.check(sequenced, false);
            switch (verdict) {
                case OK -> { /* independently verified */ }
                case UNKNOWN -> {
                    log.warn("Proposal observation {} is outside the independently verified "
                                    + "live window at height {} — not voting",
                            message.getMessageIdHex(), block.height());
                    return false;
                }
                case MISMATCH -> {
                    log.warn("Proposal observation {} does not match our own L1 recomputation at "
                            + "height {} — rejecting (fail-closed)",
                            message.getMessageIdHex(), block.height());
                    deferredProposals.remove(envelope.getMessageIdHex());
                    return false;
                }
                case AHEAD -> {
                    return deferAheadOfL1(envelope, block, "observation");
                }
            }
        }
        return true;
    }

    /**
     * ADR-068 D3 exact-value L1 rules for a re-proposed prepared value, shared by its leader and followers. The bytes
     * are QC-certified, so forward skew and expiry do not apply and prefix completeness is not re-run; the L1
     * reference and every included observation are checked against local evidence in certified-history mode, where a
     * fact outside the local window (or a missing historical job) is UNKNOWN and accepted. AHEAD means the local L1
     * view must advance; MISMATCH means local evidence contradicts the bytes.
     *
     * @return OK (UNKNOWN included), AHEAD or MISMATCH
     */
    private L1RefVerdict recoveredValueL1Verdict(AppBlock block, AppBlock parent,
                                                 AppBlockExecutionContext executionContext) {
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) {
            return L1RefVerdict.MISMATCH;
        }
        if (config.l1StabilityDepth() > 0) {
            long prevSlot = parent != null ? parent.l1Slot() : 0L;
            if (block.l1Slot() <= 0 || block.l1Slot() < prevSlot) {
                return L1RefVerdict.MISMATCH;
            }
            L1RefValidator referenceValidator = l1RefValidator;
            L1RefVerdict reference = referenceValidator != null
                    ? referenceValidator.check(block.l1Slot(), block.l1BlockHash()) : L1RefVerdict.UNKNOWN;
            if (reference == L1RefVerdict.MISMATCH || reference == L1RefVerdict.AHEAD) {
                return reference;
            }
        }
        List<SequencedL1Observation> observations = executionContext.l1Observations();
        for (int index = 0; index < observations.size(); index++) {
            if (observations.get(index).originalMessageIndex() != index) {
                return L1RefVerdict.MISMATCH;
            }
        }
        ObservationPrefixValidator prefixValidator = observationPrefixValidator;
        if (prefixValidator != null) {
            L1RefVerdict prefix = prefixValidator.check(executionContext, true);
            if (prefix == L1RefVerdict.MISMATCH || prefix == L1RefVerdict.AHEAD) {
                return prefix;
            }
        }
        ObservationValidator validator = observationValidator;
        Set<String> identities = new HashSet<>();
        for (SequencedL1Observation sequenced : observations) {
            var observation = sequenced.observation();
            if (validator == null || observation.slot() > block.l1Slot()
                    || !identities.add(HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(observation.encode())))) {
                return L1RefVerdict.MISMATCH;
            }
            // Certified-history mode: a missing historical job is UNKNOWN; only contradicting evidence is MISMATCH.
            L1RefVerdict verdict = validator.check(sequenced, true);
            if (verdict == L1RefVerdict.MISMATCH || verdict == L1RefVerdict.AHEAD) {
                return verdict;
            }
        }
        return L1RefVerdict.OK;
    }

    /** Bounded retry of a proposal whose L1 evidence is ahead of the local L1 view; always returns false. */
    private boolean deferAheadOfL1(AppMessage envelope, AppBlock block, String what) {
        long waitMs = Math.max(config.blockIntervalMs() * 2, 5_000);
        long firstDeferred = deferredProposals.computeIfAbsent(
                envelope.getMessageIdHex(), id -> System.currentTimeMillis());
        if (System.currentTimeMillis() - firstDeferred < waitMs) {
            proposalDeferrals++; // a live deferral; an exhausted one is terminal
            log.debug("Proposal {} ahead of local L1 view — deferring height {}", what, block.height());
            executor.schedule(() -> doHandleConsensusMessage(envelope), 500, TimeUnit.MILLISECONDS);
        } else {
            log.warn("Proposal {} still ahead of local L1 view after {} ms — "
                    + "giving up at height {} (proposer will re-propose)", what, waitMs, block.height());
            deferredProposals.remove(envelope.getMessageIdHex());
        }
        return false;
    }

    /**
     * Catch-up variant of the observation check: MISMATCH still rejects
     * (fail-closed); AHEAD pauses the batch until the local L1 advances;
     * UNKNOWN (older than the window — the common case during catch-up)
     * accepts on the certificate.
     */
    private boolean verifyCatchUpObservations(AppBlockExecutionContext executionContext) {
        AppBlock block = executionContext.block();
        ObservationValidator validator = observationValidator;
        for (SequencedL1Observation sequenced : executionContext.l1Observations()) {
            AppMessage message = block.messages().get(sequenced.originalMessageIndex());
            if (validator == null) {
                log.warn("Catch-up block at height {} contains observation {} but this node has no "
                        + "observers configured — rejecting", block.height(), message.getMessageIdHex());
                return false;
            }
            var observation = sequenced.observation();
            if (observation.slot() > block.l1Slot()) {
                log.warn("Catch-up observation {} at height {} is undecodable or exceeds the block "
                        + "l1-ref — rejecting", message.getMessageIdHex(), block.height());
                return false;
            }
            L1RefVerdict verdict = validator.check(sequenced, true);
            if (verdict == L1RefVerdict.MISMATCH) {
                log.warn("Catch-up observation {} does not match our own L1 recomputation at height {} "
                        + "— rejecting", message.getMessageIdHex(), block.height());
                return false;
            }
            if (verdict == L1RefVerdict.AHEAD) {
                log.info("Catch-up observation ahead of local L1 view — pausing catch-up at height {}",
                        block.height());
                return false;
            }
        }
        return true;
    }

    private AppBlockExecutionContext executionContext(AppBlock block, String source) {
        try {
            return AppBlockExecutionContext.fromValidatedBlock(block);
        } catch (IllegalArgumentException failure) {
            log.warn("{} at height {} contains an invalid L1 observation — rejecting: {}",
                    source, block.height(), failure.getMessage());
            return null;
        }
    }

    /**
     * Follower-side L1 reference verification (ADR 008.1 I1.3), active when
     * {@code l1.stability-depth > 0}: the proposed {@code (l1Slot, l1BlockHash)}
     * must be monotonic vs the previous block and present in this node's OWN
     * stable L1 window. A ref ahead of the local view defers the proposal
     * (bounded retry — the proposer may be slightly ahead); a hash mismatch or
     * an in-window absent slot is a fabricated/rolled-back ref and is rejected.
     *
     * @return true to continue proposal processing; false = rejected or deferred
     */
    private boolean verifyProposalL1Ref(AppMessage envelope, AppBlock block, AppBlock parent) {
        if (!AppLedgerOperatingProfile.from(config.pluginSettings()).accepts(block)) return false;
        if (config.l1StabilityDepth() <= 0) {
            return true; // chain runs without L1 refs
        }
        if (block.l1Slot() <= 0) {
            log.warn("Proposal at height {} carries no L1 ref while l1.stability-depth={} — rejecting",
                    block.height(), config.l1StabilityDepth());
            return false;
        }
        long prevSlot = parent != null ? parent.l1Slot() : 0L;
        if (block.l1Slot() < prevSlot) {
            log.warn("Proposal L1 ref moves backwards ({} < {}) at height {} — rejecting",
                    block.l1Slot(), prevSlot, block.height());
            return false;
        }
        L1RefValidator validator = l1RefValidator;
        L1RefVerdict verdict = validator != null
                ? validator.check(block.l1Slot(), block.l1BlockHash())
                : L1RefVerdict.UNKNOWN;
        switch (verdict) {
            case OK -> deferredProposals.remove(envelope.getMessageIdHex());
            case MISMATCH -> {
                log.warn("Proposal L1 ref (slot {}) does not match our own L1 view at height {} — "
                        + "rejecting (fabricated or rolled-back reference)", block.l1Slot(), block.height());
                deferredProposals.remove(envelope.getMessageIdHex());
                return false;
            }
            case AHEAD -> {
                long waitMs = Math.max(config.blockIntervalMs() * 2, 5_000);
                long firstDeferred = deferredProposals.computeIfAbsent(
                        envelope.getMessageIdHex(), id -> System.currentTimeMillis());
                if (System.currentTimeMillis() - firstDeferred < waitMs) {
                    proposalDeferrals++; // a live deferral; an exhausted one is terminal
                    log.debug("Proposal L1 ref (slot {}) ahead of local L1 view — deferring height {}",
                            block.l1Slot(), block.height());
                    executor.schedule(() -> doHandleConsensusMessage(envelope), 500, TimeUnit.MILLISECONDS);
                } else {
                    log.warn("Proposal L1 ref (slot {}) still ahead of local L1 view after {} ms — "
                            + "giving up at height {} (proposer will re-propose)",
                            block.l1Slot(), waitMs, block.height());
                    deferredProposals.remove(envelope.getMessageIdHex());
                }
                return false;
            }
            case UNKNOWN -> {
                // ADR-068 D3: a fresh value at any view gets the view-0 rule; only a re-proposal of exact
                // QC-certified bytes is exempt (recoveredValueL1Verdict).
                log.warn("Proposal L1 ref (slot {}) is outside our independently verified "
                        + "live window — not voting", block.l1Slot());
                return false;
            }
        }
        return true;
    }

    /**
     * Consensus-visible sender-seq rule (ADR 008.1 I1.2, behind
     * {@code message.enforce-sender-seq}): within a block, each sender's seqs
     * must be strictly increasing and stay above the sender's finalized floor
     * as of the parent block. Deterministic — every honest member re-derives
     * the same floors from its own ledger.
     */
    boolean verifySenderSeqs(AppBlock block, String context) {
        if (!config.enforceSenderSeq()) {
            return true;
        }
        Map<String, Long> senderFloor = new HashMap<>();
        for (AppMessage message : block.messages()) {
            // The mandatory ~l1/* prefix is framework-owned and derives its
            // identity from the canonical observation bytes. It never enters
            // the user message pool or advances a member's replay floor.
            if (message.getTopic() != null
                    && message.getTopic().startsWith(L1Observation.TOPIC_PREFIX)) {
                continue;
            }
            if (message.getSenderSeq() <= 0) {
                log.warn("{} contains message {} without a sender-seq — rejecting (enforcement on)",
                        context, message.getMessageIdHex());
                return false;
            }
            String senderHex = AppLedgerStore.senderSeqDomain(message);
            long floor = senderFloor.computeIfAbsent(senderHex,
                    h -> ledger.senderSeq(message));
            if (message.getSenderSeq() <= floor) {
                log.warn("{} contains stale/duplicate sender-seq {} from {} (floor {}) — rejecting",
                        context, message.getSenderSeq(), senderHex, floor);
                return false;
            }
            senderFloor.put(senderHex, message.getSenderSeq());
        }
        return true;
    }

    @Override
    public void close() {
        // shutdownNow only closes admission/interrupts the loop; it never
        // waits for interrupt-resistant plugin code. Concurrent callers are
        // serialized so every returning caller has observed the one shutdown
        // request, while the call itself remains bounded.
        ShutdownRequest shutdownRequest;
        synchronized (closeLock) {
            if (closeStarted) {
                return;
            }
            closeStarted = true;
            stopLane();
            shutdownRequest = requestExecutorShutdown(executor);
            if (!shutdownRequest.accepted()) {
                // No shutdown request reached the executor. Permit a later
                // owner to retry instead of publishing a false closed state.
                closeStarted = false;
            }
        }
        if (shutdownRequest.failure() != null) {
            log.warn("App-chain engine '{}' shutdown request failed (errorType={})",
                    config.chainId(), callbackFailureType(shutdownRequest.failure()));
            throw propagateLifecycleFailure(
                    shutdownRequest.failure(), "App-chain engine shutdown failed");
        }
    }

    /**
     * ADR-069 D3a rule 4: the lane stops before the engine executor. Its queued work is dropped (the task is finished
     * as discarded, so nobody waits for it) and a running execution is interrupted; the held speculation is closed
     * when the engine's final round is discarded, after that execution ends.
     */
    private void stopLane() {
        if (lane == null) {
            return;
        }
        try {
            lane.shutdownNow();
        } catch (RuntimeException failure) {
            log.warn("App-chain engine '{}' lane shutdown failed (errorType={})", config.chainId(),
                    callbackFailureType(failure));
        }
        for (SpeculativeTask<AppliedBlock> task : List.copyOf(laneTasks)) {
            task.abandonIfNotStarted();
        }
    }

    /**
     * Request event-loop shutdown without losing ownership when the preferred
     * interrupting path fails. A successful graceful fallback still fences
     * admission and lets {@link #closeCompletion()} reflect real termination.
     */
    static ShutdownRequest requestExecutorShutdown(ScheduledExecutorService executor) {
        Objects.requireNonNull(executor, "executor");
        try {
            executor.shutdownNow();
            return new ShutdownRequest(true, null);
        } catch (Throwable forceFailure) {
            try {
                executor.shutdown();
                return new ShutdownRequest(true, forceFailure);
            } catch (Throwable gracefulFailure) {
                return new ShutdownRequest(false,
                        LifecycleFailures.merge(forceFailure, gracefulFailure));
            }
        }
    }

    record ShutdownRequest(boolean accepted, Throwable failure) {
    }

    private static RuntimeException propagateLifecycleFailure(
            Throwable failure,
            String message
    ) {
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException runtime) {
            return runtime;
        }
        return new IllegalStateException(message, failure);
    }

    /**
     * Completes after every admitted engine task has ended and the final
     * in-flight round has been discarded. It may remain pending after bounded
     * {@link #close()} returns when a plugin callback ignores interruption.
     */
    CompletionStage<Void> closeCompletion() {
        return closeCompletion.minimalCompletionStage();
    }

    private void finishCloseAfterExecutorTermination() {
        Throwable failure = null;
        try {
            // ScheduledThreadPoolExecutor invokes terminated() only after no
            // worker can still touch pendingRound, so cleanup cannot overlap
            // state-machine/sequencer/broadcast callbacks on the event loop. ADR-069 D3a rule 4: the lane was stopped
            // first; the held speculation is closed after the round, once the lane's running execution ends.
            discardRound("shutdown");
            discardPreExecutions(entry -> true);
        } catch (Throwable cleanupFailure) {
            failure = cleanupFailure;
            log.error("App-chain engine '{}' cleanup failed (errorType={})",
                    config.chainId(), callbackFailureType(cleanupFailure));
        }

        if (failure == null) {
            closeCompletion.complete(null);
            return;
        }

        closeCompletion.completeExceptionally(failure);
        // Preserve process-fatal semantics after publishing the terminal
        // signal. Ordinary cleanup failures are reported through the stage.
        if (failure instanceof VirtualMachineError virtualMachineError) {
            throw virtualMachineError;
        }
        if (failure instanceof ThreadDeath threadDeath) {
            throw threadDeath;
        }
    }

    private static String callbackFailureType(Throwable failure) {
        Throwable diagnostic = failure;
        for (int depth = 0; depth < 16; depth++) {
            Throwable cause = diagnostic.getCause();
            if (cause == null || cause == diagnostic) {
                break;
            }
            diagnostic = cause;
        }
        String type = diagnostic.getClass().getName();
        return type.length() <= MAX_CALLBACK_FAILURE_TYPE_CHARS
                ? type : type.substring(0, MAX_CALLBACK_FAILURE_TYPE_CHARS);
    }

    /**
     * Merge a cleanup failure without allowing a containable {@link Error}
     * (for example an assertion or linkage failure from plugin code) to mask
     * an actual JVM termination signal raised while releasing native state.
     */
    private static Throwable mergeCleanupFailure(Throwable current, Throwable next) {
        return LifecycleFailures.merge(current, next);
    }

    /** Extract the failure retained by ScheduledThreadPoolExecutor's Future wrapper. */
    static Throwable completedTaskFailure(Runnable task, Throwable directFailure) {
        if (directFailure != null) {
            return directFailure;
        }
        if (!(task instanceof Future<?> future) || !future.isDone()) {
            return null;
        }
        try {
            future.get();
            return null;
        } catch (CancellationException ignored) {
            return null;
        } catch (ExecutionException failure) {
            return failure.getCause();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Preserve actual JVM termination signals after publishing a class-only diagnostic. */
    @SuppressWarnings("removal")
    private static void rethrowIfJvmFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError fatal) {
            throw fatal;
        }
        if (failure instanceof ThreadDeath fatal) {
            throw fatal;
        }
    }

    // ------------------------------------------------------------------
    // Helper types
    // ------------------------------------------------------------------

    private static final class PendingRound {
        final AppBlock block;
        final byte[] blockHash;
        final AppliedBlock applied;
        /**
         * The view this round votes in (ADR-068 D4). It equals the header view for a fresh value and is a later view
         * for a recovered value, whose block keeps its origin view. Every vote, QC, lock and record uses it.
         */
        final long view;
        final Map<String, byte[]> prepares = new LinkedHashMap<>();
        final Map<String, byte[]> commits = new LinkedHashMap<>();
        CertifiedConsensusCodec.QuorumCertificate preparedQc;
        final long startedAt = System.currentTimeMillis();
        /**
         * When this node sent the proposal or re-proposal (or relayed its recorded envelope), or 0: the D2 fast-commit
         * round-trip starts here, after the record, vote-lock and envelope writes that precede the send.
         */
        long sentNanos;
        /** This node proposed or re-proposed the round's block in the round view (ADR-069 D2 item 2). */
        boolean proposedHere;
        /** ADR-070 D8: this node sent the round's block as a compact proposal, so a need-full may be answered. */
        boolean sentCompact;
        /** The block's state root came from a speculative execution on the lane (ADR-069 D9). */
        boolean speculative;

        PendingRound(AppBlock block, byte[] blockHash, AppliedBlock applied, long view) {
            if (view < block.view()) {
                throw new IllegalArgumentException("A round cannot vote before its block's origin view");
            }
            this.block = block;
            this.blockHash = blockHash;
            this.applied = applied;
            this.view = view;
        }
    }

    private static final class AppliedBlock implements AutoCloseable {
        final AppBlock block;
        final StagedStateCommit stateCommit;
        final WriteBatch batch;
        final SystemInputKernel.Result systemInputs;
        private boolean closed;

        AppliedBlock(AppBlock block, StagedStateCommit stateCommit,
                     WriteBatch batch, SystemInputKernel.Result systemInputs) {
            this.block = block;
            this.stateCommit = stateCommit;
            this.batch = batch;
            this.systemInputs = systemInputs;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                Throwable failure = null;
                try {
                    stateCommit.close();
                } catch (Throwable closeFailure) {
                    failure = closeFailure;
                }
                try {
                    batch.close();
                } catch (Throwable closeFailure) {
                    failure = mergeCleanupFailure(failure, closeFailure);
                }
                if (failure instanceof Error error) {
                    throw error;
                }
                if (failure instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (failure != null) {
                    throw new IllegalStateException("Failed to close applied app block", failure);
                }
            }
        }
    }

    /** Reader over the committed ledger state, handed to the state machine at init. */
    private final class CommittedStateReader implements AppStateReader {
        @Override
        public Optional<byte[]> get(byte[] key) {
            return ledger.stateGet(key);
        }

        @Override
        public byte[] stateRoot() {
            byte[] root = ledger.stateRoot();
            return root != null ? root : new byte[32];
        }

        @Override
        public long committedHeight() {
            return ledger.tipHeight();
        }
    }
}
