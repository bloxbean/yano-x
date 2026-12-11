package org.yanoproject.x.framework.runtime.appchain;

import java.util.Arrays;

/**
 * Early drop of echoed proposals at intake (run-7 diagnosis, Fable). A {@code ~consensus/propose} or
 * {@code ~consensus/repropose} that the engine would discard anyway is recognised from the block header alone, before
 * any per-message validation, against a snapshot the engine publishes after each of its tasks:
 *
 * <ul>
 *   <li>a block at or below the committed tip ({@link Verdict#FINALIZED}), for both topics;</li>
 *   <li>the exact round the engine is tracking ({@link Verdict#PENDING_ECHO}): the same height, the same round view
 *   (the re-proposal's target view) and the same block bytes as the pending round's block. A re-proposal at a higher
 *   view does not match and passes.</li>
 * </ul>
 *
 * <p>With no round pending nothing but a finalized height is dropped, so an echo of a recorded block (ADR-069 D6a
 * recovery) and a held next-height proposal still reach the engine. Anything that cannot be read cheaply, and a stale
 * snapshot, falls through to full validation ({@link Verdict#PASS}). Relay is not affected.</p>
 */
final class ProposalEcho {

    enum Verdict {
        PASS,
        FINALIZED,
        PENDING_ECHO
    }

    /**
     * What the engine published after its last task: the committed tip, and the pending round's height, round view
     * and canonical block bytes ({@code null} when no round is pending).
     */
    record Snapshot(long tip, long pendingHeight, long pendingView, byte[] pendingBlockBytes) {
        static final Snapshot NONE = new Snapshot(-1, -1, -1, null);
    }

    private ProposalEcho() {
    }

    static Verdict judge(String topic, byte[] body, Snapshot snapshot) {
        if (snapshot == null || snapshot.tip() < 0 || body == null || body.length == 0) {
            return Verdict.PASS;
        }
        try {
            Cursor cursor = new Cursor(body);
            long roundView;
            int blockOffset;
            if (ConsensusCodec.TOPIC_PROPOSE.equals(topic)) {
                blockOffset = 0;
                roundView = -1; // the block's own view, read below
            } else if (ConsensusCodec.TOPIC_REPROPOSE.equals(topic)) {
                if (cursor.arrayLength() != 3) {
                    return Verdict.PASS;
                }
                roundView = cursor.unsigned();
                cursor.skipBytes();
                blockOffset = cursor.position;
            } else {
                return Verdict.PASS;
            }
            cursor.position = blockOffset;
            if (cursor.arrayLength() != 15) {
                return Verdict.PASS;
            }
            cursor.unsigned(); // version
            cursor.skipText(); // chain id
            long height = cursor.unsigned();
            cursor.skipBytes(); // consensus context digest
            long blockView = cursor.unsigned();
            if (roundView < 0) {
                roundView = blockView;
            }
            if (height <= snapshot.tip()) {
                return Verdict.FINALIZED;
            }
            byte[] pending = snapshot.pendingBlockBytes();
            if (pending != null && height == snapshot.pendingHeight() && roundView == snapshot.pendingView()
                    && body.length - blockOffset == pending.length
                    && Arrays.equals(body, blockOffset, body.length, pending, 0, pending.length)) {
                return Verdict.PENDING_ECHO;
            }
            return Verdict.PASS;
        } catch (RuntimeException unreadable) {
            return Verdict.PASS;
        }
    }

    /** A minimal reader of definite-length CBOR heads (unsigned, byte and text strings, arrays). */
    private static final class Cursor {
        private final byte[] bytes;
        private int position;

        private Cursor(byte[] bytes) {
            this.bytes = bytes;
        }

        long arrayLength() {
            return head(4);
        }

        long unsigned() {
            return head(0);
        }

        void skipBytes() {
            skip(head(2));
        }

        void skipText() {
            skip(head(3));
        }

        private void skip(long length) {
            if (length < 0 || length > bytes.length - position) {
                throw new IllegalArgumentException("truncated");
            }
            position += (int) length;
        }

        private long head(int expectedMajor) {
            int initial = bytes[position++] & 0xFF;
            if (initial >>> 5 != expectedMajor) {
                throw new IllegalArgumentException("unexpected major type");
            }
            int info = initial & 0x1F;
            if (info < 24) {
                return info;
            }
            int width = switch (info) {
                case 24 -> 1;
                case 25 -> 2;
                case 26 -> 4;
                case 27 -> 8;
                default -> throw new IllegalArgumentException("indefinite or reserved length");
            };
            if (width > bytes.length - position) {
                throw new IllegalArgumentException("truncated");
            }
            long value = 0;
            for (int i = 0; i < width; i++) {
                value = value << 8 | (bytes[position++] & 0xFF);
            }
            if (value < 0) {
                throw new IllegalArgumentException("out of range");
            }
            return value;
        }
    }
}
