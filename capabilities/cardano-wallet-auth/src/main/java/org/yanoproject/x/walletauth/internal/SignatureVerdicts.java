package org.yanoproject.x.walletauth.internal;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * A bounded, node-local memory of the verdicts {@link WalletEd25519}'s pinned rule returned, so that a signature the
 * node already verified (at submission, in the proposer's admission, ahead of a block's ordered rules) is not verified
 * again. A verdict is a pure function of the three byte strings, so answering from here never changes an outcome.
 *
 * <p>Only a {@code true} or {@code false} the verifier returned is kept; an exception is no verdict, propagates, and
 * leaves nothing behind. Each verdict is kept under a SHA-256 digest of the signature, message and public key, each
 * length-prefixed, after a random salt drawn once per instance: a caller cannot choose bytes whose digest matches
 * another check's. The memory is least-recently-used per shard, at most {@code capacity} verdicts in all. It is not
 * consensus state: what it holds, and its salt, differ between nodes and restarts, and change only how often the rule
 * is computed.</p>
 */
final class SignatureVerdicts {
    private static final int MAX_SHARDS = 16;
    private static final int SALT_BYTES = 32;

    private final Shard[] shards;
    private final MessageDigest salted;
    private final LongAdder computed = new LongAdder();

    /** At most {@code capacity} verdicts, in up to 16 shards of equal size. */
    SignatureVerdicts(int capacity) {
        this(capacity, Math.min(MAX_SHARDS, Integer.highestOneBit(Math.max(1, capacity))));
    }

    /** At most {@code capacity} verdicts in {@code shards} shards (a power of two) of equal size. */
    SignatureVerdicts(int capacity, int shards) {
        if (shards < 1 || Integer.bitCount(shards) != 1 || capacity < shards) {
            throw new IllegalArgumentException("invalid verdict memory bounds: capacity " + capacity + ", shards "
                    + shards);
        }
        this.shards = new Shard[shards];
        for (int i = 0; i < shards; i++) this.shards[i] = new Shard(capacity / shards);
        byte[] salt = new byte[SALT_BYTES];
        new SecureRandom().nextBytes(salt);
        salted = sha256();
        salted.update(salt);
    }

    /**
     * The verdict on these exact bytes: the one kept, or else {@code verifier}'s, which is then kept. What
     * {@code verifier} throws propagates and nothing is kept. The caller must not change the arrays during the call.
     */
    boolean verify(byte[] signature, byte[] message, byte[] publicKey, WalletEd25519.Verifier verifier) {
        Key key = key(signature, message, publicKey);
        Shard shard = shards[key.shard(shards.length)];
        Boolean known = shard.get(key);
        if (known != null) return known;
        boolean verdict = verifier.verify(signature, message, publicKey);
        computed.increment();
        shard.put(key, verdict);
        return verdict;
    }

    /** How many verdicts the verifier has computed for this memory (each one kept, until forgotten). */
    long computed() {
        return computed.sum();
    }

    /** The verdicts kept now, over all shards. */
    int size() {
        int size = 0;
        for (Shard shard : shards) size += shard.size();
        return size;
    }

    /** The most verdicts kept at once. */
    int capacity() {
        return shards.length * shards[0].capacity;
    }

    private Key key(byte[] signature, byte[] message, byte[] publicKey) {
        MessageDigest digest;
        try {
            digest = (MessageDigest) salted.clone();
        } catch (CloneNotSupportedException notCloneable) {
            throw new IllegalStateException("SHA-256 digest cannot be copied", notCloneable);
        }
        ByteBuffer length = ByteBuffer.allocate(Integer.BYTES);
        for (byte[] part : new byte[][] {signature, message, publicKey}) {
            digest.update(length.putInt(0, part.length).array());
            digest.update(part);
        }
        return new Key(digest.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is unavailable", missing);
        }
    }

    /** A 32-byte salted digest; its leading bytes, uniformly distributed, are its hash. */
    private record Key(byte[] digest) {
        int shard(int shards) {
            return (digest[digest.length - 1] & 0xFF) & (shards - 1);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key key && Arrays.equals(digest, key.digest);
        }

        @Override
        public int hashCode() {
            return ByteBuffer.wrap(digest).getInt();
        }
    }

    /** One shard: a least-recently-used map under its own lock. */
    private static final class Shard {
        final int capacity;
        private final LinkedHashMap<Key, Boolean> verdicts;

        Shard(int capacity) {
            this.capacity = capacity;
            this.verdicts = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Key, Boolean> eldest) {
                    return size() > Shard.this.capacity;
                }
            };
        }

        synchronized Boolean get(Key key) {
            return verdicts.get(key);
        }

        synchronized void put(Key key, boolean verdict) {
            verdicts.put(key, verdict);
        }

        synchronized int size() {
            return verdicts.size();
        }
    }
}
