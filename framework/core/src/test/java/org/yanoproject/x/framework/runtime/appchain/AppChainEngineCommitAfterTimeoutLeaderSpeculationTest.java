package org.yanoproject.x.framework.runtime.appchain;

import java.util.Map;

/**
 * ADR-069 T5: the #144 cases (an empty timeout, then a late prepared certificate; the gate across a restart; the
 * certified view change) produce no commit in a timed-out view while the leader speculates. Every member runs
 * {@code block.speculation=leader}; only the leader ever builds a child, and none of these rounds commits it early.
 */
class AppChainEngineCommitAfterTimeoutLeaderSpeculationTest extends AppChainEngineCommitAfterTimeoutTest {
    @Override
    Map<String, String> pluginSettings(int member) {
        return Map.of("block.speculation", "leader", AppChainEngine.MIN_INTERVAL_SETTING, "0");
    }
}
