package org.yanoproject.x.framework.runtime.appchain;

import java.util.Map;

/**
 * ADR-069 M3 exit gate (T5 re-run): the #144 cases (an empty timeout, then a late prepared certificate; the gate across
 * a restart; the certified view change) produce no commit in a timed-out view with every member on
 * {@code block.speculation=full}. {@link SpeculationExitGateTest} runs the same rule with a cache hit, early
 * announcements and a restart on an opted-in machine.
 */
class AppChainEngineCommitAfterTimeoutFullSpeculationTest extends AppChainEngineCommitAfterTimeoutTest {
    @Override
    Map<String, String> pluginSettings(int member) {
        return Map.of("block.speculation", "full", AppChainEngine.MIN_INTERVAL_SETTING, "0");
    }
}
