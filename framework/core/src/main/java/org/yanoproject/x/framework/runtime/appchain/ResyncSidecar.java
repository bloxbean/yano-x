package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * ADR-068 §8 resync sidecar, version 1: the stranded member's own signer-specific records, carried across a resync
 * from a healthy member's snapshot. It sits beside the store directory, outside the snapshot manifest's file set,
 * like the cutover marker.
 *
 * <ul>
 *   <li>Its own {@code consensus_timeout_*} records above the snapshot's tip (D10: a member that timed out a view
 *       never commits in it) and its {@code vote_lock_*} records above the tip (never two prepares in one
 *       view).</li>
 *   <li>Its observation journal, bound to its own reporter key (it never signs two reports for one round).</li>
 *   <li>Its webhook and stream sink cursors, so its own consumers miss no block.</li>
 * </ul>
 *
 * <p>On the first start of a restored store, after the manifest is verified and bound, {@link #apply} removes the
 * donor's counterparts (its consensus and vote-lock records above the tip, its observation journal, its sink
 * cursors: the donor's promises and progress, not this member's) and writes this member's own, in one synchronous
 * batch, before the verified marker is written.</p>
 */
final class ResyncSidecar {
    static final String FORMAT = "yano-x.app-chain.resync-sidecar";
    static final int VERSION = 1;
    static final String SUFFIX = ".resync-sidecar.json";
    private static final String TIMEOUT = "consensus_timeout_";
    private static final String VOTE_LOCK = "vote_lock_";
    private static final String SINK_CURSOR = "sink_cursor_";
    private static final List<String> HEIGHTED_CONSENSUS = List.of("consensus_highest_prepared_",
            "consensus_prepared_value_", "consensus_commit_vote_", TIMEOUT);
    private static final List<String> VIEW_STATE = List.of("consensus_current_height", "consensus_current_view",
            "consensus_current_justification");
    /** Vote-locked envelopes carry a proposal; the hex of the largest is far above Jackson's default limit. */
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder()
                    .maxStringLength(2 * ConsensusCodec.MAX_PERSISTED_PROPOSAL_BYTES + 1_048_576).build())
            .build());

    final String chainId;
    final String member;
    /** The snapshot height these records were exported above. */
    final long aboveHeight;
    /**
     * The first height at which the stranded store's block differs from the snapshot's, or 0 when its blocks are a
     * prefix of the snapshot's. Its sinks delivered a block there that the group never finalized.
     */
    final long forkHeight;
    /** Own consensus timeout and vote-lock records above {@link #aboveHeight}. */
    final Map<String, byte[]> meta;
    /** Own observation journal, key to value. */
    final Map<String, byte[]> observations;
    /** Own sink cursors (the last height each sink delivered). */
    final Map<String, Long> sinkCursors;

    ResyncSidecar(String chainId, String member, long aboveHeight, Map<String, byte[]> meta,
                  Map<String, byte[]> observations, Map<String, Long> sinkCursors) {
        this(chainId, member, aboveHeight, 0, meta, observations, sinkCursors);
    }

    ResyncSidecar(String chainId, String member, long aboveHeight, long forkHeight, Map<String, byte[]> meta,
                  Map<String, byte[]> observations, Map<String, Long> sinkCursors) {
        this.chainId = Objects.requireNonNull(chainId, "chainId");
        this.member = Objects.requireNonNull(member, "member").toLowerCase(Locale.ROOT);
        if (chainId.isBlank() || !this.member.matches("[0-9a-f]{64}") || aboveHeight < 0 || forkHeight < 0
                || forkHeight > aboveHeight + 1) {
            throw new IllegalArgumentException("Invalid resync sidecar");
        }
        this.aboveHeight = aboveHeight;
        this.forkHeight = forkHeight;
        this.meta = Map.copyOf(meta);
        this.observations = Map.copyOf(observations);
        this.sinkCursors = Map.copyOf(sinkCursors);
        for (String key : this.meta.keySet()) {
            long height = recordHeight(key);
            if (height <= aboveHeight || !(key.startsWith(VOTE_LOCK) || key.startsWith(TIMEOUT)
                    && key.endsWith("_" + this.member))) {
                throw new IllegalArgumentException("Invalid resync sidecar record " + key);
            }
        }
        for (String key : this.sinkCursors.keySet()) {
            if (!key.startsWith(SINK_CURSOR)) {
                throw new IllegalArgumentException("Invalid resync sidecar sink cursor " + key);
            }
        }
    }

    static Path pathFor(Path storeDir) {
        Path normalized = storeDir.toAbsolutePath().normalize();
        return normalized.resolveSibling(normalized.getFileName() + SUFFIX);
    }

    // ------------------------------------------------------------------ export (offline, stopped store)

    /**
     * The stranded member's own records from its stopped store: its timeouts (keys end with its key) and vote locks
     * above {@code aboveHeight}, its whole observation journal, its sink cursors.
     */
    static ResyncSidecar export(AppChainCutover.StoreReader store, String chainId, String member,
                                long aboveHeight) {
        return export(store, chainId, member, aboveHeight, 0);
    }

    /** As {@link #export(AppChainCutover.StoreReader, String, String, long)}, with the fork height. */
    static ResyncSidecar export(AppChainCutover.StoreReader store, String chainId, String member,
                                long aboveHeight, long forkHeight) {
        String own = member.toLowerCase(Locale.ROOT);
        Map<String, byte[]> meta = new TreeMap<>();
        store.forEachMeta(TIMEOUT, (key, value) -> {
            if (key.endsWith("_" + own) && recordHeight(key) > aboveHeight) {
                meta.put(key, value.get());
            }
        });
        store.forEachMeta(VOTE_LOCK, (key, value) -> {
            if (recordHeight(key) > aboveHeight) {
                meta.put(key, value.get());
            }
        });
        Map<String, Long> cursors = new TreeMap<>();
        store.forEachMeta(SINK_CURSOR, (key, value) -> cursors.put(key, ByteBuffer.wrap(value.get()).getLong()));
        Map<String, byte[]> observations = new TreeMap<>();
        store.forEachObservation((key, value) -> observations.put(HexUtil.encodeHexString(key), value));
        return new ResyncSidecar(chainId, own, aboveHeight, forkHeight, meta, observations, cursors);
    }

    // ------------------------------------------------------------------ first start

    /**
     * Discard the donor's records and import this member's own, as one synchronous batch. Nothing is written when
     * a sidecar record conflicts with a record the store keeps (same key, other value): the start aborts.
     *
     * @param sidecar this member's sidecar, or null when it brings none (a member with no stranded state)
     */
    static void apply(AppLedgerStore ledger, long tip, ResyncSidecar sidecar) {
        List<String> metaDeletes = new ArrayList<>();
        for (String prefix : HEIGHTED_CONSENSUS) {
            for (String key : ledger.metaKeys(prefix)) {
                if (recordHeight(key) > tip) {
                    metaDeletes.add(key);
                }
            }
        }
        for (String key : VIEW_STATE) {
            if (ledger.metaBytes(key) != null) {
                metaDeletes.add(key); // the donor's view at its open height
            }
        }
        for (String key : ledger.metaKeys(VOTE_LOCK)) {
            if (recordHeight(key) > tip) {
                metaDeletes.add(key);
            }
        }
        metaDeletes.addAll(ledger.metaKeys(SINK_CURSOR));
        List<byte[]> observationDeletes = new ArrayList<>();
        for (AppLedgerStore.ObservationRuntimeEntry entry : ledger.observationRuntimeScan(new byte[0],
                Integer.MAX_VALUE)) {
            observationDeletes.add(entry.key());
        }

        Map<String, byte[]> metaPuts = new LinkedHashMap<>();
        List<AppLedgerStore.ObservationRuntimeEntry> observationPuts = new ArrayList<>();
        if (sidecar != null) {
            for (Map.Entry<String, byte[]> entry : sidecar.meta.entrySet()) {
                byte[] kept = metaDeletes.contains(entry.getKey()) ? null : ledger.metaBytes(entry.getKey());
                if (kept != null && !Arrays.equals(kept, entry.getValue())) {
                    throw new IllegalStateException("The resync sidecar record " + entry.getKey()
                            + " conflicts with a record the restored store holds; the start is aborted. Re-copy "
                            + "the snapshot and check the sidecar belongs to this member and snapshot");
                }
                metaPuts.put(entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, Long> cursor : sidecar.sinkCursors.entrySet()) {
                // Never past the snapshot's tip, nor past the last height before the fork: the group's blocks are
                // delivered again from there (the sink delivered a block at the fork height the group never had).
                long resume = Math.min(cursor.getValue(), tip);
                if (sidecar.forkHeight > 0) {
                    resume = Math.min(resume, sidecar.forkHeight - 1);
                }
                metaPuts.put(cursor.getKey(), ByteBuffer.allocate(Long.BYTES).putLong(resume).array());
            }
            sidecar.observations.forEach((key, value) -> observationPuts.add(
                    new AppLedgerStore.ObservationRuntimeEntry(HexUtil.decodeHexString(key), value)));
        }
        ledger.resyncReplace(metaDeletes, metaPuts, observationDeletes, observationPuts);
    }

    /**
     * Height of a per-height consensus or vote-lock record key, or -1. {@code consensus_<kind>_<h>[_...]};
     * {@code vote_lock_<h>}, {@code vote_lock_view_<h>}, {@code vote_lock_env_<h>}.
     */
    static long recordHeight(String key) {
        String rest = null;
        for (String prefix : HEIGHTED_CONSENSUS) {
            if (key.startsWith(prefix)) {
                rest = key.substring(prefix.length());
            }
        }
        if (rest == null && key.startsWith(VOTE_LOCK)) {
            rest = key.substring(VOTE_LOCK.length());
            if (rest.startsWith("view_")) {
                rest = rest.substring("view_".length());
            } else if (rest.startsWith("env_")) {
                rest = rest.substring("env_".length());
            }
        }
        if (rest == null) {
            return -1;
        }
        int end = rest.indexOf('_');
        try {
            return Long.parseLong(end < 0 ? rest : rest.substring(0, end));
        } catch (NumberFormatException notAHeight) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ file

    byte[] toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("format", FORMAT);
        root.put("version", VERSION);
        root.put("chainId", chainId);
        root.put("member", member);
        root.put("aboveHeight", aboveHeight);
        root.put("forkHeight", forkHeight);
        ObjectNode metaNode = root.putObject("meta");
        new TreeMap<>(meta).forEach((key, value) -> metaNode.put(key, HexUtil.encodeHexString(value)));
        ObjectNode observationNode = root.putObject("observations");
        new TreeMap<>(observations).forEach((key, value) -> observationNode.put(key, HexUtil.encodeHexString(value)));
        ObjectNode cursorNode = root.putObject("sinkCursors");
        new TreeMap<>(sinkCursors).forEach(cursorNode::put);
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static ResyncSidecar fromJson(byte[] bytes) {
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (IOException malformed) {
            throw new IllegalArgumentException("Invalid resync sidecar: not JSON");
        }
        if (root == null || !FORMAT.equals(root.path("format").asText())
                || !root.path("version").isIntegralNumber() || root.path("version").asInt() != VERSION
                || !root.path("aboveHeight").isIntegralNumber()) {
            throw new IllegalArgumentException("Invalid resync sidecar: not a version-" + VERSION + " sidecar");
        }
        Map<String, byte[]> meta = new TreeMap<>();
        root.path("meta").fields().forEachRemaining(field -> meta.put(field.getKey(), hex(field.getValue())));
        Map<String, byte[]> observations = new TreeMap<>();
        root.path("observations").fields().forEachRemaining(field -> {
            hex(new com.fasterxml.jackson.databind.node.TextNode(field.getKey()));
            observations.put(field.getKey(), hex(field.getValue()));
        });
        Map<String, Long> cursors = new TreeMap<>();
        root.path("sinkCursors").fields().forEachRemaining(field -> {
            if (!field.getValue().isIntegralNumber()) {
                throw new IllegalArgumentException("Invalid resync sidecar sink cursor " + field.getKey());
            }
            cursors.put(field.getKey(), field.getValue().asLong());
        });
        if (!root.path("forkHeight").isIntegralNumber()) {
            throw new IllegalArgumentException("Invalid resync sidecar: no fork height");
        }
        return new ResyncSidecar(root.path("chainId").asText(), root.path("member").asText(),
                root.path("aboveHeight").asLong(), root.path("forkHeight").asLong(), meta, observations, cursors);
    }

    private static byte[] hex(JsonNode node) {
        String text = node.asText();
        if (!node.isTextual() || !text.matches("([0-9a-f]{2})*")) {
            throw new IllegalArgumentException("Invalid resync sidecar: not lower-case hex");
        }
        return HexUtil.decodeHexString(text);
    }

    /** The sidecar beside {@code storeDir}, or null. */
    static ResyncSidecar read(Path storeDir) {
        Path path = pathFor(storeDir);
        if (!Files.exists(path)) {
            return null;
        }
        try {
            return fromJson(Files.readAllBytes(path));
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot read the resync sidecar " + path, failure);
        }
    }

    /** Write beside {@code storeDir}: a temporary file forced to disk, renamed, then the directory forced. */
    void write(Path storeDir) {
        Path path = pathFor(storeDir);
        try {
            Files.createDirectories(path.getParent());
            if (Files.exists(path)) {
                throw new IllegalStateException("A resync sidecar already exists at " + path);
            }
            Path temporary = Files.createTempFile(path.getParent(), path.getFileName().toString(), ".tmp");
            try {
                try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING)) {
                    ByteBuffer bytes = ByteBuffer.wrap(toJson());
                    while (bytes.hasRemaining()) {
                        out.write(bytes);
                    }
                    out.force(true);
                }
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, path);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            FileChannel directory;
            try {
                directory = FileChannel.open(path.getParent(), StandardOpenOption.READ);
            } catch (IOException | UnsupportedOperationException cannotOpen) {
                return; // a platform that cannot open a directory as a channel
            }
            try (directory) {
                directory.force(true);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot write the resync sidecar " + path, failure);
        }
    }
}
