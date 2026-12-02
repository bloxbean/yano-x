package org.yanoproject.x.framework.publication;

import com.bloxbean.cardano.vds.core.api.NodeStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Rebuilds an anchored root's state from L1 plus published data, with no operator node (ADR-059 D8g §7, design
 * §3.4, "option A"). The caller supplies L1 ({@link AnchorThread}) and the stores ({@link PublishedObjects}).
 *
 * <ol>
 *   <li>Walk back from the target anchor along the thread: each non-heartbeat advance's label-7015 pointer names
 *       its change set's hash, size, CIDs and base root; repeat from the advance that produced the base root. Note
 *       every checkpoint attestation on the way.</li>
 *   <li>Stop at the first root with an attested checkpoint whose manifest and parts verify, or else at the
 *       bootstrap's empty trie.</li>
 *   <li>Check every object's <b>bytes</b> against L1: change sets against their pointer's hash, the manifest
 *       against its attestation, parts against the manifest. These checks prove what is disclosed, because a
 *       redacted entry has the same root as its full form.</li>
 *   <li>Check structure: identity, canonical disclosure, ordering, contiguous parts, no no-ops, full entries that
 *       match the rules.</li>
 *   <li>Then, separately, load the checkpoint (or the empty trie) into a {@link PrehashedTrie}, apply the change
 *       sets oldest first checking each base and resulting root, and compare the final root with the target.</li>
 * </ol>
 * The rebuilt trie then serves any inclusion or absence proof, byte-identical to a node's.
 */
public final class RebuildClient {

    /** One anchor output on the thread. A heartbeat repeats its predecessor's root and carries no pointer. */
    public record AnchorStep(long height, byte[] stateRoot, Optional<PublicationPointerV1> pointer) {
        public AnchorStep {
            if (stateRoot == null || stateRoot.length != 32 || height < 0) {
                throw new IllegalArgumentException("invalid anchor step");
            }
            stateRoot = stateRoot.clone();
            Objects.requireNonNull(pointer, "pointer");
        }

        @Override public byte[] stateRoot() { return stateRoot.clone(); }
    }

    /** L1, as the caller reads it: the anchor thread from the target back to the bootstrap, newest first. */
    @FunctionalInterface
    public interface AnchorThread {
        Iterator<AnchorStep> walkBack();
    }

    /** The stores, as the caller reaches them. Both methods return empty when the object is not there. */
    public interface PublishedObjects {
        /** Opens an object by its deterministic key ({@link PublicationKeys}). */
        Optional<InputStream> open(String key) throws IOException;

        /** Opens an object by CID, for example through an IPFS gateway. */
        default Optional<InputStream> openByCid(byte[] cid) throws IOException {
            return Optional.empty();
        }
    }

    /**
     * The rebuilt state.
     *
     * @param trie             the trie at the target root, ready to serve proofs
     * @param root             the target root
     * @param checkpointRoot   the attested checkpoint replay started from, empty when it started from the empty
     *                         trie
     * @param changeSetsApplied how many change sets were applied
     */
    public record Rebuilt(PrehashedTrie trie, byte[] root, Optional<byte[]> checkpointRoot, int changeSetsApplied) {
    }

    private final PublicationIdentity identity;
    private final PublishedObjects objects;
    private final Path scratch;

    /**
     * @param identity the chain identity the target anchor datum carries
     * @param objects  the stores
     * @param scratch  a directory for downloaded objects, which are verified before they are parsed
     */
    public RebuildClient(PublicationIdentity identity, PublishedObjects objects, Path scratch) {
        this.identity = Objects.requireNonNull(identity, "identity");
        this.objects = Objects.requireNonNull(objects, "objects");
        this.scratch = Objects.requireNonNull(scratch, "scratch");
    }

    /**
     * Rebuilds the state at the thread's newest anchor.
     *
     * @param thread       the anchor thread
     * @param expectedRoot the root the result must equal: the anchor datum's {@code stateRoot}, or in exit mode the
     *                     {@code frozenRoot}
     * @param store        the node store the trie is built in (memory, or a temporary database for large states)
     */
    public Rebuilt rebuild(AnchorThread thread, byte[] expectedRoot, NodeStore store) {
        Objects.requireNonNull(thread, "thread");
        Objects.requireNonNull(store, "store");
        Iterator<AnchorStep> steps = thread.walkBack();
        if (!steps.hasNext()) {
            throw new PublicationException("the anchor thread is empty");
        }
        AnchorStep target = steps.next();
        if (!Arrays.equals(target.stateRoot(), expectedRoot)) {
            throw new PublicationException("the newest anchor's root differs from the expected root");
        }
        Deque<PlannedChangeSet> plan = new ArrayDeque<>();
        Map<String, PublicationPointerV1.Attestation> attestations = new LinkedHashMap<>();
        byte[] wanted = target.stateRoot();
        AnchorStep current = target;
        Optional<CheckpointLoad> checkpoint = Optional.empty();
        while (!isZero(wanted)) {
            PublicationPointerV1.Attestation attestation = attestations.get(hex(wanted));
            if (attestation != null) {
                checkpoint = tryCheckpoint(wanted, attestation);
                if (checkpoint.isPresent()) {
                    break;
                }
            }
            // Skip heartbeats down to the advance that produced `wanted`.
            while (current.pointer().isEmpty() && Arrays.equals(current.stateRoot(), wanted)) {
                current = next(steps, wanted);
            }
            if (current.pointer().isEmpty() || !Arrays.equals(current.stateRoot(), wanted)) {
                throw new PublicationException("no published advance produced root " + hex(wanted));
            }
            PublicationPointerV1 pointer = current.pointer().get();
            pointer.attestation().ifPresent(value -> attestations.putIfAbsent(hex(value.root()), value));
            plan.push(new PlannedChangeSet(pointer.baseRoot(), wanted, pointer));
            wanted = pointer.baseRoot();
            if (isZero(wanted)) {
                break;
            }
            // The next older anchor output is the one the advance spent: it holds the base root.
            current = next(steps, wanted);
            if (!Arrays.equals(current.stateRoot(), wanted)) {
                throw new PublicationException("the anchor an advance spends does not hold its base root");
            }
        }

        PrehashedTrie trie = new PrehashedTrie(store);
        Optional<byte[]> checkpointRoot = Optional.empty();
        if (checkpoint.isPresent()) {
            checkpoint.get().loadInto(trie);
            checkpointRoot = Optional.of(checkpoint.get().manifest.stateRoot());
            if (!Arrays.equals(trie.rootHash(), checkpointRoot.get())) {
                throw new PublicationException("the checkpoint does not rebuild its root");
            }
        }
        int applied = 0;
        while (!plan.isEmpty()) {
            PlannedChangeSet next = plan.pop();
            applyChangeSet(trie, next);
            applied++;
        }
        if (!Arrays.equals(trie.rootHash(), expectedRoot)) {
            throw new PublicationException("the rebuilt root differs from the expected root");
        }
        return new Rebuilt(trie, expectedRoot.clone(), checkpointRoot, applied);
    }

    private static AnchorStep next(Iterator<AnchorStep> steps, byte[] wanted) {
        if (!steps.hasNext()) {
            throw new PublicationException("the anchor thread ends before root " + hex(wanted));
        }
        return steps.next();
    }

    private void applyChangeSet(PrehashedTrie trie, PlannedChangeSet planned) {
        if (!Arrays.equals(trie.rootHash(), planned.baseRoot)) {
            throw new PublicationException("a change set's base differs from the current root");
        }
        Path file = fetch(PublicationKeys.changeSet(identity, planned.baseRoot, planned.stateRoot),
                planned.pointer.cids(), planned.pointer.size(), planned.pointer.contentHash());
        try (InputStream in = Files.newInputStream(file)) {
            ChangeSets.Reader reader = ChangeSets.read(in, planned.pointer.size());
            ChangeSetHeader header = reader.header();
            if (!header.identity().equals(identity) || !Arrays.equals(header.baseRoot(), planned.baseRoot)
                    || !Arrays.equals(header.stateRoot(), planned.stateRoot)) {
                throw new PublicationException("a change set's header differs from L1");
            }
            reader.forEachRemaining(trie::apply);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (IllegalArgumentException malformed) {
            throw new PublicationException("a change set is malformed: " + malformed.getMessage(), malformed);
        } finally {
            delete(file);
        }
        if (!Arrays.equals(trie.rootHash(), planned.stateRoot)) {
            throw new PublicationException("a change set does not produce its root");
        }
    }

    private Optional<CheckpointLoad> tryCheckpoint(byte[] root, PublicationPointerV1.Attestation attestation) {
        Path manifestFile = null;
        try {
            manifestFile = fetch(PublicationKeys.manifest(identity, root), List.of(attestation.manifestCid()),
                    attestation.manifestSize(), attestation.manifestHash());
            CheckpointManifest manifest = CheckpointManifest.decode(Files.readAllBytes(manifestFile));
            if (!manifest.identity().equals(identity) || !Arrays.equals(manifest.stateRoot(), root)) {
                return Optional.empty();
            }
            return Optional.of(new CheckpointLoad(manifest));
        } catch (PublicationException | IllegalArgumentException | IOException unusable) {
            return Optional.empty();
        } finally {
            if (manifestFile != null) {
                delete(manifestFile);
            }
        }
    }

    private final class CheckpointLoad {
        private final CheckpointManifest manifest;

        private CheckpointLoad(CheckpointManifest manifest) {
            this.manifest = manifest;
        }

        void loadInto(PrehashedTrie trie) {
            List<CheckpointManifest.PartRef> parts = manifest.parts();
            for (int index = 0; index < parts.size(); index++) {
                CheckpointManifest.PartRef ref = parts.get(index);
                Path file = fetch(PublicationKeys.part(identity, manifest.stateRoot(), index), List.of(ref.cid()),
                        ref.size(), ref.contentHash());
                try (InputStream in = Files.newInputStream(file)) {
                    Checkpoints.PartReader reader = Checkpoints.readPart(in, ref.size(), manifest, index);
                    reader.forEachRemaining(trie::load);
                    if (!reader.canonicalCut(index == parts.size() - 1)) {
                        throw new PublicationException("checkpoint part " + index + " is not cut canonically");
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } catch (IllegalArgumentException malformed) {
                    throw new PublicationException("checkpoint part " + index + " is malformed: "
                            + malformed.getMessage(), malformed);
                } finally {
                    delete(file);
                }
            }
        }
    }

    /** Downloads an object by key, else by CID, and returns the file once its hash and size match. */
    private Path fetch(String key, List<byte[]> cids, long size, byte[] contentHash) {
        List<String> failures = new ArrayList<>();
        List<Source> sources = new ArrayList<>();
        sources.add(() -> objects.open(key));
        for (byte[] cid : cids) {
            sources.add(() -> objects.openByCid(cid));
        }
        for (Source source : sources) {
            Path file = null;
            try {
                Optional<InputStream> opened = source.open();
                if (opened.isEmpty()) {
                    continue;
                }
                file = Files.createTempFile(scratch, "object-", ".ysnap");
                ObjectDigest digest;
                try (InputStream in = opened.get(); OutputStream out = Files.newOutputStream(file)) {
                    ObjectDigest.Digester digester = new ObjectDigest.Digester(out);
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        if (digester.size() + read > size) {
                            throw new PublicationException("object is larger than L1 states");
                        }
                        digester.write(buffer, 0, read);
                    }
                    digest = digester.digest();
                }
                if (digest.size() == size && Arrays.equals(digest.contentHash(), contentHash)) {
                    return file;
                }
                failures.add("bytes differ from L1");
            } catch (IOException | PublicationException failure) {
                failures.add(failure.getMessage());
            }
            if (file != null) {
                delete(file);
            }
        }
        throw new PublicationException("no source served the bytes L1 names for " + key
                + (failures.isEmpty() ? "" : ": " + failures));
    }

    @FunctionalInterface
    private interface Source {
        Optional<InputStream> open() throws IOException;
    }

    private record PlannedChangeSet(byte[] baseRoot, byte[] stateRoot, PublicationPointerV1 pointer) {
    }

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // a scratch file; the caller owns the directory
        }
    }

    private static boolean isZero(byte[] root) {
        for (byte value : root) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }
}
