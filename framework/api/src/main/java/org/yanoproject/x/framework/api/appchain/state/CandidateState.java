package org.yanoproject.x.framework.api.appchain.state;

import org.yanoproject.x.framework.api.appchain.AppStateWriter;

import java.util.Collection;

/** Side-effect-free candidate state with read-your-writes semantics. */
public interface CandidateState extends AppStateWriter, AutoCloseable {
    long baseHeight();

    byte[] baseRoot();

    long targetHeight();

    /**
     * Advisory (ADR-067 D6, M1): reads the values these keys have at the block's base into a block-scoped read cache,
     * in the background, so later {@link #get} calls find them. It never changes what a read returns: a key the block
     * has written or deleted is answered from the block's own writes. It need not wait for the reads, and never fails
     * the block; a backend that cannot read ahead ignores it. The keys are copied before it returns. Like
     * {@link #get}, {@link #put} and {@link #stateRoot}, it is called on the thread that applies the block.
     */
    default void prefetch(Collection<byte[]> keys) {
    }

    PreparedStateCommit prepare();

    void discard();

    boolean closed();

    @Override
    default long committedHeight() {
        return baseHeight();
    }

    @Override
    default void close() {
        discard();
    }
}
