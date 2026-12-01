package org.yanoproject.x.exitapp;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.yanoproject.x.assets.contracts.Hash32;

import java.util.Arrays;

/**
 * Cuts one transaction's body out of a block's CBOR as the exact bytes the block carries, by walking the CBOR with
 * byte offsets (nothing is decoded into values and re-encoded, so a non-canonical encoding survives). A post-Byron
 * block is {@code [header, tx_bodies, witness_sets, aux_map, invalid_txs?]}, optionally inside the era wrapper
 * {@code [era, block]} that block-fetch delivers, itself optionally a tag-24 byte string. The body whose blake2b-256 is
 * the transaction id is the one taken; the page authenticates it the same way, so the block's source does not matter.
 *
 * <p>Only the header and {@code tx_bodies} are walked. Witness sets, auxiliary data and anything after them are never
 * read, so a transaction in the same block whose metadata or witnesses nest deeply (or that this walker would refuse
 * for any other reason) does not stop the other bodies being served. Trailing bytes are not checked either: the id is
 * the hash of the body's bytes, which is all the page relies on.
 */
final class SourceTx {
    /** Nesting deeper than this is refused (no real transaction body comes near it). */
    static final int MAX_DEPTH = 256;

    private SourceTx() {
    }

    /** A block that cannot be read, or that does not hold the transaction. */
    static final class NotFound extends RuntimeException {
        NotFound(String message) {
            super(message);
        }
    }

    /**
     * The exact bytes of the body of transaction {@code txId} in {@code block}.
     *
     * @throws NotFound when the block is not a post-Byron block or no body in it hashes to {@code txId}
     */
    static byte[] body(byte[] block, Hash32 txId) {
        try {
            int[] span = blockSpan(block, 0, block.length);
            Head head = head(block, span[0]);
            if (head.major != 4) throw new NotFound("the block is not a CBOR array");
            if (!head.indefinite && head.value < 4) throw new NotFound("the block is not a post-Byron block");
            int header = head.next;
            int txBodies = end(block, header, 0);
            if (txBodies >= span[1]) throw new NotFound("the block has no transaction bodies");
            int[] bodies = arrayItems(block, txBodies, span[1], Integer.MAX_VALUE);
            for (int start : bodies) {
                int end = end(block, start, 0);
                byte[] body = Arrays.copyOfRange(block, start, end);
                if (Arrays.equals(Blake2bUtil.blake2bHash256(body), txId.bytes())) return body;
            }
        } catch (IndexOutOfBoundsException | IllegalArgumentException malformed) {
            throw new NotFound("the block's CBOR is malformed: " + malformed.getMessage());
        }
        throw new NotFound("no transaction body in the block hashes to " + txId.hex());
    }

    /**
     * A transaction-shaped array whose element 0 is {@code body} unchanged: {@code [body, {}, true, null]}. The page
     * reads only element 0 (it hashes those bytes and reads the outputs from body key 1).
     */
    static byte[] transaction(byte[] body) {
        byte[] tx = new byte[body.length + 4];
        tx[0] = (byte) 0x84;
        System.arraycopy(body, 0, tx, 1, body.length);
        tx[body.length + 1] = (byte) 0xa0;
        tx[body.length + 2] = (byte) 0xf5;
        tx[body.length + 3] = (byte) 0xf6;
        return tx;
    }

    /**
     * The block array's start and the bound for reading it, unwrapping a tag-24 byte string and {@code [era, block]}
     * by their heads only: no item is walked whole, so nothing past the block's header and bodies is read. The bound
     * is not checked against the block's own end.
     */
    private static int[] blockSpan(byte[] b, int start, int end) {
        if (start >= end) throw new NotFound("the block is empty");
        int major = (b[start] & 0xff) >>> 5;
        if (major == 6) {
            Head tag = head(b, start);
            if (tag.value != 24) throw new NotFound("the block carries tag " + tag.value);
            Head bytes = head(b, tag.next);
            if (bytes.major != 2 || bytes.indefinite) throw new NotFound("tag 24 does not wrap a byte string");
            int innerEnd = checked(b, bytes.next, bytes.value);
            if (innerEnd > end) throw new NotFound("tag 24 runs past the block");
            return blockSpan(b, bytes.next, innerEnd);
        }
        if (major != 4) throw new NotFound("the block is not a CBOR array");
        Head array = head(b, start);
        if (!array.indefinite && array.value == 2 && array.next < end && (b[array.next] & 0xff) >>> 5 == 0) {
            Head era = head(b, array.next);
            if (era.value < 2) throw new NotFound("a Byron block holds no post-Byron transaction body");
            return blockSpan(b, era.next, end);
        }
        return new int[] {start, end};
    }

    /** The start offsets of the items of the array at {@code start}, at most {@code limit} of them. */
    private static int[] arrayItems(byte[] b, int start, int end, int limit) {
        Head array = head(b, start);
        if (array.major != 4) throw new NotFound("expected a CBOR array at offset " + start);
        int[] items = new int[16];
        int count = 0;
        int at = array.next;
        while (array.indefinite ? (b[at] & 0xff) != 0xff : count < array.value) {
            if (count == limit) throw new NotFound("an array at offset " + start + " has too many items");
            if (count == items.length) items = Arrays.copyOf(items, count * 2);
            items[count++] = at;
            at = end(b, at, 0);
            if (at > end) throw new NotFound("an array item runs past its container");
        }
        return Arrays.copyOf(items, count);
    }

    /** The offset just after the CBOR item at {@code start}. */
    static int end(byte[] b, int start, int depth) {
        if (depth > MAX_DEPTH) throw new IllegalArgumentException("nested deeper than " + MAX_DEPTH);
        Head h = head(b, start);
        int at = h.next;
        switch (h.major) {
            case 0, 1, 7 -> {
                if (h.indefinite) throw new IllegalArgumentException("a stray break at offset " + start);
                return at;
            }
            case 2, 3 -> {
                if (!h.indefinite) return checked(b, at, h.value);
                while ((b[at] & 0xff) != 0xff) {
                    Head chunk = head(b, at);
                    if (chunk.major != h.major || chunk.indefinite) {
                        throw new IllegalArgumentException("a bad string chunk at offset " + at);
                    }
                    at = checked(b, chunk.next, chunk.value);
                }
                return at + 1;
            }
            case 4, 5 -> {
                int per = h.major == 5 ? 2 : 1;
                if (h.indefinite) {
                    while ((b[at] & 0xff) != 0xff) {
                        for (int i = 0; i < per; i++) at = end(b, at, depth + 1);
                    }
                    return at + 1;
                }
                for (long i = 0; i < h.value; i++) {
                    for (int j = 0; j < per; j++) at = end(b, at, depth + 1);
                }
                return at;
            }
            case 6 -> {
                return end(b, at, depth + 1);
            }
            default -> throw new IllegalArgumentException("major type " + h.major);
        }
    }

    private static int checked(byte[] b, int at, long length) {
        if (length > b.length - at) throw new IllegalArgumentException("a string runs past the end");
        return at + (int) length;
    }

    /** An item's head: major type, argument (a length or a value) and the offset after the head. */
    private record Head(int major, long value, boolean indefinite, int next) {
    }

    private static Head head(byte[] b, int at) {
        int initial = b[at] & 0xff;
        int major = initial >>> 5;
        int info = initial & 0x1f;
        if (info < 24) return new Head(major, info, false, at + 1);
        if (info == 31) {
            if (major == 0 || major == 1 || major == 6) {
                throw new IllegalArgumentException("indefinite length on major type " + major);
            }
            return new Head(major, 0, true, at + 1);
        }
        if (info > 27) throw new IllegalArgumentException("reserved additional info " + info + " at offset " + at);
        int size = 1 << (info - 24);
        if (at + 1 + size > b.length) throw new IllegalArgumentException("a head runs past the end");
        long value = 0;
        for (int i = 1; i <= size; i++) value = (value << 8) | (b[at + i] & 0xff);
        if (value < 0 && major != 7) throw new IllegalArgumentException("an argument out of range at offset " + at);
        return new Head(major, value, false, at + 1 + size);
    }
}
