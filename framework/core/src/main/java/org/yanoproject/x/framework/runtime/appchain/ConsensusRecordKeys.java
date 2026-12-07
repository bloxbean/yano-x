package org.yanoproject.x.framework.runtime.appchain;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Metadata keys of the per-height consensus records a member keeps in {@code app_meta} while a height is open
 * (ADR 008.2, ADR-036): the prepare-vote lock and its view, the locked proposal envelope, the highest prepared
 * certificate and its prepared value, and this member's own commit votes and timeouts.
 *
 * <p>Every reader of these records asks about the open height (committed tip + 1) only: the vote-lock check and
 * partial-round re-gossip, prepared-value recovery under a new view, finality adoption, and the timeout evidence.
 * Once a height is committed the member never votes, re-gossips or recovers at it again, and nothing serves these
 * records to peers or clients (catch-up and finality responses read the committed block). A committed height's
 * records are therefore removed by {@link AppLedgerStore} in the same atomic batch that commits the height
 * {@link #RETAINED_HEIGHTS} later.</p>
 *
 * <p>Keys are UTF-8 text with a decimal height, so lexical order is not numeric order. Each family is addressed
 * by its exact key, or, for the families with a view/signer suffix, by the prefix {@code <family><height>_}, which
 * no other height shares.</p>
 */
final class ConsensusRecordKeys {

    /**
     * Committed heights whose records are kept after a commit: committing height {@code h} removes the records of
     * height {@code h - RETAINED_HEIGHTS}, so the two newest committed heights and the open height keep theirs.
     */
    static final long RETAINED_HEIGHTS = 2;

    static final String VOTE_LOCK = "vote_lock_";
    static final String VOTE_LOCK_VIEW = "vote_lock_view_";
    static final String VOTE_LOCK_ENVELOPE = "vote_lock_env_";
    static final String HIGHEST_PREPARED = "consensus_highest_prepared_";
    static final String PREPARED_VALUE = "consensus_prepared_value_";
    static final String COMMIT_VOTE = "consensus_commit_vote_";
    static final String TIMEOUT = "consensus_timeout_";

    /**
     * Families the background sweep scans to find heights that still hold records. They hold small values only;
     * the large ones (the locked envelope and the prepared value) are always written after a small record of the
     * same height (the vote lock and the prepared certificate) and are removed by exact key with it.
     */
    static final List<Family> SWEEP_FAMILIES = List.of(
            // "vote_lock_<digits>" only: ':' follows '9', so the range stops before "vote_lock_env_"/"_view_".
            new Family(VOTE_LOCK, utf8(VOTE_LOCK + "0"), utf8(VOTE_LOCK + ":"), false),
            new Family(VOTE_LOCK_VIEW, utf8(VOTE_LOCK_VIEW), upperBound(VOTE_LOCK_VIEW), false),
            new Family(HIGHEST_PREPARED, utf8(HIGHEST_PREPARED), upperBound(HIGHEST_PREPARED), false),
            new Family(COMMIT_VOTE, utf8(COMMIT_VOTE), upperBound(COMMIT_VOTE), true),
            new Family(TIMEOUT, utf8(TIMEOUT), upperBound(TIMEOUT), true));

    private ConsensusRecordKeys() {
    }

    static byte[] voteLock(long height) {
        return utf8(VOTE_LOCK + height);
    }

    static byte[] voteLockView(long height) {
        return utf8(VOTE_LOCK_VIEW + height);
    }

    static byte[] voteLockEnvelope(long height) {
        return utf8(VOTE_LOCK_ENVELOPE + height);
    }

    static String highestPrepared(long height) {
        return HIGHEST_PREPARED + height;
    }

    static String preparedValue(long height) {
        return PREPARED_VALUE + height;
    }

    static String commitVote(long height, long view) {
        return COMMIT_VOTE + height + "_" + view;
    }

    static String timeout(long height, long targetView, String signerHex) {
        return TIMEOUT + height + "_" + targetView + "_" + signerHex;
    }

    /** Every exact (suffix-free) record key of one height. */
    static List<byte[]> exactKeys(long height) {
        return List.of(voteLock(height), voteLockView(height), voteLockEnvelope(height),
                utf8(highestPrepared(height)), utf8(preparedValue(height)));
    }

    /** Prefixes that hold exactly one height's suffixed records (commit votes per view, timeouts per view). */
    static List<byte[]> suffixedPrefixes(long height) {
        return List.of(utf8(COMMIT_VOTE + height + "_"), utf8(TIMEOUT + height + "_"));
    }

    /**
     * The height a key of {@code family} names, or -1 when the key is not in the form this class writes (such a
     * key is left alone).
     */
    static long height(Family family, byte[] key) {
        byte[] prefix = family.prefixBytes();
        if (key.length <= prefix.length) {
            return -1;
        }
        for (int index = 0; index < prefix.length; index++) {
            if (key[index] != prefix[index]) {
                return -1;
            }
        }
        long height = 0;
        int index = prefix.length;
        int digits = 0;
        while (index < key.length && key[index] >= '0' && key[index] <= '9') {
            if (++digits > 18 || digits == 2 && height == 0) {
                return -1; // out of range, or a leading zero this class never writes
            }
            height = height * 10 + (key[index] - '0');
            index++;
        }
        if (digits == 0 || height == 0) {
            return -1;
        }
        boolean suffixed = index < key.length && key[index] == '_';
        if (family.suffixed() ? !suffixed : index != key.length) {
            return -1;
        }
        return height;
    }

    /** One record family as the sweep scans it: keys in {@code [lower, upper)}. */
    record Family(String prefix, byte[] lower, byte[] upper, boolean suffixed) {
        byte[] prefixBytes() {
            return utf8(prefix);
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    /** The prefix with its last byte incremented: the exclusive end of the prefix's key range (ASCII prefixes). */
    static byte[] upperBound(String prefix) {
        byte[] upper = utf8(prefix);
        upper[upper.length - 1]++;
        return upper;
    }

    static byte[] upperBound(byte[] prefix) {
        byte[] upper = prefix.clone();
        upper[upper.length - 1]++;
        return upper;
    }
}
