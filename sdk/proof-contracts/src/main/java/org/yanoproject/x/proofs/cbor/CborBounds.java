package org.yanoproject.x.proofs.cbor;

import java.util.Arrays;

/**
 * A bounded walk over the item headers of encoded CBOR (RFC 8949), run before the bytes reach a decoder. It allocates
 * nothing per item and checks, for every item, that its declared length fits the input that remains:
 * <ul>
 *   <li>a byte or text string (or each chunk of an indefinite one) declares at most the bytes left;</li>
 *   <li>an array declares at most one item per byte left, a map at most one key and one value per two bytes left;</li>
 *   <li>an indefinite map holds whole key and value pairs, and a two-byte simple value is at least 32;</li>
 *   <li>nesting (arrays, maps, tags and indefinite strings) is at most {@code maxDepth} deep;</li>
 *   <li>at most {@code maxItems} data items in all; and the walk ends exactly at the end of the input.</li>
 * </ul>
 * So a decoder that sizes a buffer or a collection from a declared length never sizes it beyond the input. A
 * sequence of top-level items is accepted; callers that require exactly one still check that after decoding.
 *
 * <p>This class lives in the dependency-free proof contracts so that modules outside the framework (contracts,
 * clients, the exit app, the gateway's support library) and modules on it can share one check. Framework codecs with
 * frozen per-contract limits keep using {@code CborStructurePreflight}; contract helpers with their own strict subset
 * (for example {@code AssetCbor}, {@code RoleWorkflowCbor}, {@code BindingCbor}) keep their own scans.
 */
public final class CborBounds {
    /** Default nesting bound: generous for fixed-shape contract values, far below a decoder's recursion limit. */
    public static final int DEFAULT_MAX_DEPTH = 128;
    /** Default item bound. */
    public static final int DEFAULT_MAX_ITEMS = 1 << 20;

    private CborBounds() {
    }

    /** {@link #requireWithin(byte[], int, int)} with the default bounds. */
    public static void requireWithin(byte[] input) {
        requireWithin(input, DEFAULT_MAX_DEPTH, DEFAULT_MAX_ITEMS);
    }

    /**
     * Checks every declared length and the exact end of {@code input}, with nesting depth and item count bounded by
     * the input's own size (every item takes at least one byte). For general Cardano data, whose nesting a contract
     * does not fix: it refuses nothing a decoder would decode, only declared lengths the input cannot hold.
     */
    public static void requireWithinInputSize(byte[] input) {
        int size = input == null ? 1 : Math.max(1, input.length);
        requireWithin(input, size, size);
    }

    /**
     * Checks every declared length, the nesting depth and the item count of {@code input} before decoding.
     *
     * @throws IllegalArgumentException when a declared length exceeds the remaining input, nesting exceeds
     *                                  {@code maxDepth}, the items exceed {@code maxItems}, a header is truncated or
     *                                  reserved, or bytes follow the last complete item
     */
    public static void requireWithin(byte[] input, int maxDepth, int maxItems) {
        if (input == null) throw refused("no input");
        if (maxDepth < 1 || maxItems < 1) throw new IllegalArgumentException("CBOR bounds must be positive");
        new Walk(input, maxDepth, maxItems).run();
    }

    private static IllegalArgumentException refused(String reason) {
        return new IllegalArgumentException("CBOR input refused before decoding: " + reason);
    }

    private static final class Walk {
        private static final long INDEFINITE = -1;
        private static final int MAP = -2;
        private final byte[] input;
        private final int maxDepth;
        private final int maxItems;
        /** Per open frame: items still expected, or {@link #INDEFINITE} until a break. Grown as nesting is met. */
        private long[] remaining = new long[16];
        /** Per open frame: the major type of an indefinite string's chunks, {@link #MAP} for a map, or -1. */
        private int[] kind = new int[16];
        /** Per open indefinite frame: the items it holds so far, so an indefinite map holds whole pairs. */
        private long[] held = new long[16];
        private int depth;
        private int offset;
        private int items;

        Walk(byte[] input, int maxDepth, int maxItems) {
            this.input = input;
            this.maxDepth = maxDepth;
            this.maxItems = maxItems;
        }

        void run() {
            while (offset < input.length || depth > 0) {
                if (depth > 0 && remaining[depth] == 0) {
                    depth--;
                    continue;
                }
                if (offset >= input.length) throw refused("input ends inside an item");
                int initial = input[offset++] & 0xff;
                if (initial == 0xff) {
                    if (depth == 0 || remaining[depth] != INDEFINITE) throw refused("unexpected break");
                    if (kind[depth] == MAP && held[depth] % 2 != 0) throw refused("a map key has no value");
                    depth--;
                    continue;
                }
                if (depth > 0) {
                    if (remaining[depth] == INDEFINITE) held[depth]++;
                    else remaining[depth]--;
                }
                if (++items > maxItems) throw refused("more than " + maxItems + " items");
                int major = initial >>> 5;
                int info = initial & 0x1f;
                if (depth > 0 && kind[depth] >= 0 && (major != kind[depth] || info == 31)) {
                    throw refused("an indefinite string holds a chunk of another kind");
                }
                if (info == 31) {
                    if (major == 0 || major == 1 || major == 6) throw refused("indefinite length on a scalar");
                    if (major == 7) throw refused("unexpected break");
                    open(INDEFINITE, major == 2 || major == 3 ? major : major == 5 ? MAP : -1);
                    continue;
                }
                long argument = argument(info);
                switch (major) {
                    case 0, 1 -> { }
                    case 7 -> {
                        // RFC 8949 §3.3: a simple value below 32 has a one-byte form only.
                        if (info == 24 && argument < 32) throw refused("a two-byte simple value below 32");
                    }
                    case 2, 3 -> {
                        if (Long.compareUnsigned(argument, input.length - offset) > 0) {
                            throw refused("a string declares more bytes than remain");
                        }
                        offset += (int) argument;
                    }
                    case 4 -> {
                        if (Long.compareUnsigned(argument, input.length - offset) > 0) {
                            throw refused("an array declares more items than bytes remain");
                        }
                        if (argument > 0) open(argument, -1);
                        else requireDepth(depth + 1);
                    }
                    case 5 -> {
                        if (Long.compareUnsigned(argument, (input.length - offset) / 2) > 0) {
                            throw refused("a map declares more entries than bytes remain");
                        }
                        if (argument > 0) open(argument * 2, -1);
                        else requireDepth(depth + 1);
                    }
                    case 6 -> open(1, -1);
                    default -> throw refused("unknown major type");
                }
            }
        }

        private void open(long count, int frameKind) {
            requireDepth(depth + 1);
            depth++;
            if (depth == remaining.length) {
                int grown = (int) Math.min((long) remaining.length * 2, (long) maxDepth + 1);
                remaining = Arrays.copyOf(remaining, grown);
                kind = Arrays.copyOf(kind, grown);
                held = Arrays.copyOf(held, grown);
            }
            remaining[depth] = count;
            kind[depth] = frameKind;
            held[depth] = 0;
        }

        private void requireDepth(int next) {
            if (next > maxDepth) throw refused("nesting deeper than " + maxDepth);
        }

        /** The header's argument as an unsigned 64-bit value. */
        private long argument(int info) {
            if (info < 24) return info;
            int width = switch (info) {
                case 24 -> 1;
                case 25 -> 2;
                case 26 -> 4;
                case 27 -> 8;
                default -> throw refused("reserved header");
            };
            if (input.length - offset < width) throw refused("input ends inside a header");
            long value = 0;
            for (int i = 0; i < width; i++) value = value << 8 | (input[offset++] & 0xff);
            return value;
        }
    }
}
