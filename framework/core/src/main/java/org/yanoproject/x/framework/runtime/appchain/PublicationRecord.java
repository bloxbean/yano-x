package org.yanoproject.x.framework.runtime.appchain;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Optional;

/**
 * ADR-069 D6a: the leader's durable publication record for {@code (height, view 0)}, written before it signs or
 * relays a block it built speculatively. While a record for {@code (tip + 1, 0)} names the committed tip as its
 * parent, the recorded bytes are the only fresh proposal this leader may make at that height and view, across ticks,
 * catch-up, restarts and changes to {@code block.speculation}. It holds the canonical certificate-free block bytes,
 * their parent hash and, once relayed, the proposal envelope; it holds no vote (I8).
 *
 * <p>Encoding (version 1): {@code u8 version, i64 height, i32 len, prevHash, i32 len, block, i32 len, envelope}; an
 * absent envelope has length 0.</p>
 *
 * @param height   the block's height
 * @param prevHash the hash of its parent, which must be the committed tip for the record to bind
 * @param block    the canonical block bytes, certificate empty
 * @param envelope the relayed proposal envelope ({@link ConsensusCodec#encodeEnvelope}), or empty before the relay
 */
record PublicationRecord(long height, byte[] prevHash, byte[] block, byte[] envelope) {
    static final String KEY_PREFIX = "speculation_publication_";
    private static final int VERSION = 1;
    /** Bounds a decoded field (a block is at most 16 MiB in v1). */
    private static final int MAX_FIELD_BYTES = 32 * 1024 * 1024;

    PublicationRecord {
        if (height < 1 || prevHash == null || prevHash.length != 32 || block == null || block.length == 0) {
            throw new IllegalArgumentException("invalid publication record");
        }
        prevHash = prevHash.clone();
        block = block.clone();
        envelope = envelope == null ? new byte[0] : envelope.clone();
    }

    static String key(long height) {
        return KEY_PREFIX + height;
    }

    Optional<byte[]> storedEnvelope() {
        return envelope.length == 0 ? Optional.empty() : Optional.of(envelope.clone());
    }

    PublicationRecord withEnvelope(byte[] relayed) {
        return new PublicationRecord(height, prevHash, block, relayed);
    }

    boolean sameBlock(byte[] canonicalBlock) {
        return Arrays.equals(block, canonicalBlock);
    }

    byte[] encode() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(block.length + envelope.length + 64);
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(VERSION);
            out.writeLong(height);
            writeField(out, prevHash);
            writeField(out, block);
            writeField(out, envelope);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return bytes.toByteArray();
    }

    static PublicationRecord decode(byte[] encoded) {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(encoded))) {
            int version = in.readUnsignedByte();
            if (version != VERSION) {
                throw new IllegalArgumentException("unknown publication record version " + version);
            }
            long height = in.readLong();
            byte[] prevHash = readField(in);
            byte[] block = readField(in);
            byte[] envelope = readField(in);
            if (in.available() != 0) {
                throw new IllegalArgumentException("trailing bytes after a publication record");
            }
            return new PublicationRecord(height, prevHash, block, envelope);
        } catch (IOException truncated) {
            throw new IllegalArgumentException("truncated publication record", truncated);
        }
    }

    /** The record at {@code height} in {@code ledger}, if any. An undecodable record is reported, never skipped. */
    static Optional<PublicationRecord> read(AppLedgerStore ledger, long height) {
        byte[] stored = ledger.metaBytes(key(height));
        return stored == null ? Optional.empty() : Optional.of(decode(stored));
    }

    /** Durable before the caller signs or relays anything (D6a rule 1). */
    void writeSync(AppLedgerStore ledger) {
        ledger.metaPutBytesSync(key(height), encode());
    }

    private static void writeField(DataOutputStream out, byte[] field) throws IOException {
        out.writeInt(field.length);
        out.write(field);
    }

    private static byte[] readField(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > MAX_FIELD_BYTES) {
            throw new IllegalArgumentException("publication record field out of bounds");
        }
        byte[] field = in.readNBytes(length);
        if (field.length != length) {
            throw new IllegalArgumentException("truncated publication record");
        }
        return field;
    }
}
