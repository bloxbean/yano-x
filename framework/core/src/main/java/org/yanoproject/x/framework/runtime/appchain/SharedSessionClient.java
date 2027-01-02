package org.yanoproject.x.framework.runtime.appchain;

import com.bloxbean.cardano.yaci.core.common.TxBodyType;
import com.bloxbean.cardano.yaci.core.protocol.appmsg.n2n.AppMsgSubmissionConfig;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Tip;
import com.bloxbean.cardano.yaci.core.protocol.handshake.messages.AcceptVersion;
import com.bloxbean.cardano.yaci.core.protocol.txsubmission.TxSubmissionListener;
import com.bloxbean.cardano.yaci.helper.AppProtocolManager;
import com.bloxbean.cardano.yaci.helper.PeerClient;
import com.bloxbean.cardano.yaci.helper.listener.BlockChainDataListener;
import org.yanoproject.p2p.peer.PeerEndpoint;

import java.util.Optional;

/**
 * Keep the first L1 FindIntersect on a shared session under the host's control.
 *
 * Yaci 0.5.0-pre18 Session.attach calls disconnected() on every agent, even on the first socket.
 * N2NPeerFetcher then treats the handshake as a reconnect and sends FindIntersect before the host
 * calls startHeaderSync. An immediate RollBackward can hold the ChainSync agent while waiting for
 * the host's startup lock, which is held by the thread trying to reset that same agent.
 *
 * Protocol 103 sees the same attach reset before the handshake. Pause outbound ChainSync there,
 * let the host select its mode and reset to its own point, then release exactly that pause.
 * The host still owns the socket, supervisor, rollback callbacks and all subsequent flow control.
 */
final class SharedSessionClient extends PeerClient {
    private final PeerClient delegate;
    private volatile boolean connecting;
    private volatile boolean startupPause;

    SharedSessionClient(PeerEndpoint endpoint, Point startPoint, PeerClient delegate) {
        super(endpoint.host(), endpoint.port(), endpoint.protocolMagic(), startPoint);
        this.delegate = delegate;
    }

    @Override
    public void connect(BlockChainDataListener listener, TxSubmissionListener submissions) {
        startupPause = false;
        connecting = true;
        try {
            delegate.connect(listener, submissions);
        } finally {
            connecting = false;
        }
    }

    void onAgentDisconnect() {
        if (connecting && !delegate.isChainSyncPaused()) {
            delegate.pauseChainSync();
            startupPause = delegate.isChainSyncPaused();
        }
    }

    private void started() {
        if (startupPause) {
            startupPause = false;
            delegate.resumeChainSync();
        }
    }

    @Override
    public void startHeaderSync(Point from, boolean pipelined) {
        delegate.startHeaderSync(from, pipelined);
        started();
    }

    @Override
    public void startHeaderSync(Point from) {
        delegate.startHeaderSync(from);
        started();
    }

    @Override
    public void startSync(Point from, boolean pipelined) {
        delegate.startSync(from, pipelined);
        started();
    }

    @Override
    public void startSync(Point from) {
        delegate.startSync(from);
        started();
    }

    @Override
    public void pauseChainSync() {
        startupPause = false;
        delegate.pauseChainSync();
    }

    @Override
    public void resumeChainSync() {
        if (!startupPause) delegate.resumeChainSync();
    }

    // PeerClient is a concrete class. Never operate on the wrapper's inherited, unconnected state.
    @Override public void fetch(Point from, Point to) { delegate.fetch(from, to); }
    @Override public Optional<Tip> getLatestTip() { return delegate.getLatestTip(); }
    @Override public void sendKeepAliveMessage(int cookie) { delegate.sendKeepAliveMessage(cookie); }
    @Override public int getLastKeepAliveResponseCookie() { return delegate.getLastKeepAliveResponseCookie(); }
    @Override public long getLastKeepAliveResponseTime() { return delegate.getLastKeepAliveResponseTime(); }
    @Override public Optional<AcceptVersion> getProtocolVersion() { return delegate.getProtocolVersion(); }
    @Override public boolean isRunning() { return delegate.isRunning(); }
    @Override public void stop() { delegate.stop(); }
    @Override public void setTxMaxQueueSize(int size) { delegate.setTxMaxQueueSize(size); }
    @Override public void enableTxSubmission() { delegate.enableTxSubmission(); }
    @Override public void enableAppMsg() { delegate.enableAppMsg(); }
    @Override public void enableAppMsg(AppMsgSubmissionConfig config) { delegate.enableAppMsg(config); }
    @Override public void enableAppChainSync() { delegate.enableAppChainSync(); }
    @Override public AppProtocolManager getAppProtocolManager() { return delegate.getAppProtocolManager(); }
    @Override public void pauseBlockFetch() { delegate.pauseBlockFetch(); }
    @Override public void resumeBlockFetch() { delegate.resumeBlockFetch(); }
    @Override public boolean isChainSyncPaused() { return delegate.isChainSyncPaused(); }
    @Override public boolean isBlockFetchPaused() { return delegate.isBlockFetchPaused(); }

    @Override
    public void addTxSubmissionListener(TxSubmissionListener listener) {
        delegate.addTxSubmissionListener(listener);
    }

    @Override
    public void submitTxBytes(String hash, byte[] bytes, TxBodyType type) {
        delegate.submitTxBytes(hash, bytes, type);
    }
}
