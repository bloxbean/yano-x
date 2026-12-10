package org.yanoproject.x.framework.runtime.appchain;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * ADR-069 D10: the node-local {@code block.speculation} setting, read at start. It is not part of the consensus
 * profile, the genesis, the capability manifest or any digest: a node signs exactly what it would sign with
 * {@code off}, whatever its value.
 */
enum BlockSpeculation {
    /** Today's engine (the default through M4, Q3). */
    OFF("off"),
    /**
     * Speculates as {@code leader} does, and also executes the same block serially at publication. It always
     * publishes the serial result, compares the two, counts a divergence and trips to {@code off} on one (M2).
     */
    SHADOW("shadow"),
    /**
     * The leader builds the next block while the open one is voted, and publishes that result at the open block's
     * commit when it is exact (M2).
     */
    LEADER("leader"),
    /** {@code leader}, plus early announcement, member pre-execution and the vote buffer (M3). */
    FULL("full");

    static final String SETTING = "block.speculation";

    /** The values this build runs (M2). {@code full} is recognised and refused until M3 ships. */
    static final Set<BlockSpeculation> AVAILABLE = EnumSet.of(OFF, SHADOW, LEADER);

    private final String value;

    BlockSpeculation(String value) {
        this.value = value;
    }

    String value() {
        return value;
    }

    /** True for the values that build speculatively on the lane ({@code shadow}, {@code leader}, {@code full}). */
    boolean speculates() {
        return this != OFF;
    }

    /**
     * The value configured in {@code settings} ({@code off} when unset), after D10's start-time refusals.
     *
     * @param proposeOnCommit   {@code block.propose-on-commit}: any value other than {@code off} requires it
     * @param maxBackwardSkewMs the consensus profile's {@code block-time.max-backward-skew-ms}: {@code full} refuses a
     *                          chain whose bound is above 0 (Q2)
     * @throws IllegalArgumentException when the node must refuse to start
     */
    static BlockSpeculation fromSettings(Map<String, String> settings, boolean proposeOnCommit,
                                         long maxBackwardSkewMs) {
        String raw = settings.get(SETTING);
        BlockSpeculation mode = raw == null || raw.isBlank() ? OFF : parse(raw);
        if (mode != OFF && !proposeOnCommit) {
            throw new IllegalArgumentException(SETTING + "=" + mode.value + " requires block.propose-on-commit");
        }
        if (mode == FULL && maxBackwardSkewMs > 0) {
            throw new IllegalArgumentException(SETTING + "=full refuses a chain whose consensus profile sets "
                    + "block-time.max-backward-skew-ms above 0");
        }
        if (!AVAILABLE.contains(mode)) {
            throw new IllegalArgumentException(SETTING + "=" + mode.value
                    + " is not available in this build; only off, shadow and leader are");
        }
        return mode;
    }

    private static BlockSpeculation parse(String raw) {
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (BlockSpeculation mode : values()) {
            if (mode.value.equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException(SETTING + " must be one of off, shadow, leader or full");
    }
}
