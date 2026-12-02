package org.yanoproject.x.framework.cardano;

import org.yanoproject.x.framework.api.appchain.publication.AnchorPublicationSettings;
import org.yanoproject.x.framework.api.appchain.publication.StatePublicationStore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.yanoproject.x.framework.publication.UnixFsCid;

/** Test-only in-memory publication stores: shared by members like real targets, with outages and IPFS CIDs. */
final class PublicationTestStores {
    private PublicationTestStores() {
    }

    /** One store target's objects: every node's store of the same target sees the same map. */
    static final class Backing {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final AtomicBoolean down = new AtomicBoolean();
        /** An IPFS backing that reports this CID instead of the in-house one (a Kubo mismatch). */
        volatile String reportedCid;
        final boolean ipfs;

        Backing(boolean ipfs) {
            this.ipfs = ipfs;
        }
    }

    static StatePublicationStore store(Backing backing, boolean writable) {
        return new StatePublicationStore() {
            @Override
            public boolean canWrite() {
                return writable;
            }

            @Override
            public PutResult put(String key, Path file, byte[] contentHash, long size, byte[] cid) throws IOException {
                if (backing.down.get()) {
                    throw new IOException("store down");
                }
                byte[] bytes = Files.readAllBytes(file);
                String address = backing.ipfs ? HexFormat.of().formatHex(cid) : key;
                byte[] previous = backing.objects.putIfAbsent(address, bytes);
                if (previous != null && !Arrays.equals(previous, bytes)) {
                    throw new IOException("different bytes");
                }
                Optional<String> reported = backing.ipfs ? Optional.of(backing.reportedCid != null
                        ? backing.reportedCid : UnixFsCid.toText(cid))
                        : Optional.empty();
                return new PutResult(previous == null ? PutResult.Outcome.CREATED : PutResult.Outcome.ALREADY_PRESENT,
                        reported);
            }

            @Override
            public Optional<InputStream> open(String key, Optional<byte[]> cid, long maxBytes) throws IOException {
                if (backing.down.get()) {
                    throw new IOException("store down");
                }
                String address = backing.ipfs ? cid.map(HexFormat.of()::formatHex).orElse(null) : key;
                byte[] bytes = address == null ? null : backing.objects.get(address);
                return bytes == null ? Optional.empty() : Optional.of(new ByteArrayInputStream(bytes));
            }

            @Override
            public void close() {
            }
        };
    }

    static PublicationStores.Target target(String alias, Backing backing, boolean independent) {
        String type = backing.ipfs ? "ipfs" : "s3";
        return new PublicationStores.Target(new AnchorPublicationSettings.Store(alias, type, type + "/" + alias,
                independent), store(backing, true));
    }
}
