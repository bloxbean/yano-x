package org.yanoproject.x.assets.cardano.gateway;

import org.yanoproject.api.utxo.UtxoReadView;
import org.yanoproject.api.utxo.UtxoState;
import org.yanoproject.api.utxo.model.Outpoint;
import org.yanoproject.api.utxo.model.Utxo;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;

/**
 * A test store's consistent address listing over its pages: a page read that throws makes {@code next()} throw, as
 * the host's listing reports a failure instead of ending early.
 */
final class PagedReadView implements UtxoReadView {
    private final UtxoState state;
    private final String address;
    private int page = 1;
    private Iterator<Utxo> current = Collections.emptyIterator();
    private boolean last;

    PagedReadView(UtxoState state, String address) {
        this.state = state;
        this.address = address;
    }

    @Override
    public Optional<Utxo> next() {
        while (!current.hasNext()) {
            if (last) return Optional.empty();
            List<Utxo> got = state.getUtxosByAddress(address, page++, MAX_PAGE_SIZE);
            last = got.size() < MAX_PAGE_SIZE;
            current = got.iterator();
        }
        return Optional.of(current.next());
    }

    @Override
    public Optional<Utxo> getUtxo(Outpoint outpoint) {
        return state.getUtxo(outpoint);
    }

    @Override
    public void checkCurrent() {
    }

    @Override
    public void close() {
    }
}
