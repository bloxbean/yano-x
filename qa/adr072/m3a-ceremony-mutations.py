#!/usr/bin/env python3
"""ADR-072 M3a: each rule of the gateway ceremony's L1 steps must be caught by a test when it is removed.

Rules: a step persists its signed transaction before broadcasting it, and a retry broadcasts the persisted bytes
instead of building again (D9, I75); a step waits for the stability depth; a transaction is expired only when the
block at the stability depth below the tip has a slot at or past its TTL and the transaction is not in the chain up to
that block, so sparse blocks do not shorten it (D9, T7); coin selection never sees a reserved seed (I74); gateway verify
names a self-consistent shard mint for another vault, a thread for another validator and a seed spent by another
transaction (T6, T8); the reference-script outpoints are optional, all or none, and the owner and an exit relayer refuse
to start without them (D5); seal writes the executor's non-secret pins as node settings, and join and node start compare
them (A1); new writes the gateway plan from --gateway and leaves seed-tx to gateway prepare (D5 step 1); anchor takes
a pinned identity's thread as existing only once a member anchored (D5 step 7); a seed spent by another transaction
refuses the step with the new-ceremony remedy, and a transaction that cannot be built is refused before anything is
persisted (D9, T8); DevKit's slot clock follows its Shelley genesis (D7).

The shared runner (qa/adr071/mutation_runner.py) first runs every test selection unmutated, then applies each edit,
runs its tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every
mutation is killed. Run from the repository root:

    python3 -I qa/adr072/m3a-ceremony-mutations.py -PyanoVersion=... [other Gradle flags] > m3a-ceremony-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m3a-ceremony-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent / "adr071"))
from mutation_runner import run  # noqa: E402

GATEWAY = "tooling/appchain-gateway/src/main/java/org/yanoproject/x/appchain/gateway/"
RUNNER = GATEWAY + "StepRunner.java"
TXB = GATEWAY + "TxBuilder.java"
VERIFY = GATEWAY + "Verification.java"
SETTINGS = ("capabilities/asset-gateway-cardano/src/main/java/org/yanoproject/x/assets/cardano/gateway/"
            "AssetSettlementSettings.java")
GENERIC = ("framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/genesis/"
           "GenesisDerivations.java")
RESOLVER = "tooling/devtools/src/main/java/org/yanoproject/x/devtools/AppChainProjectResolver.java"
JOIN = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/JoinCommand.java"
NEW = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/NewCommand.java"
ANCHOR = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/AnchorCommand.java"
DEVKIT = "tooling/appchain-cli/src/main/java/org/yanoproject/x/appchain/cli/DevKit.java"
DEPLOYMENT = GATEWAY + "Deployment.java"

STEPS = ":tooling:appchain-gateway:test --tests *StepRunnerTest"
VERIFY_TEST = ":tooling:appchain-gateway:test --tests *VerificationTest"
EXECUTOR = ":capabilities:asset-gateway-cardano:test --tests *AssetSettlementExecutorTest"
SEAL_IT = ":tooling:devtools:integrationTest --tests *GatewayPlanSealIT"
CLI = ":tooling:appchain-cli:test --tests *GatewayPlanCeremonyTest"
DEVKIT_TEST = ":tooling:appchain-cli:test --tests *DevKitTest"

MUTATIONS = [
    # D9, I75: signed bytes before broadcast, and the same bytes on a retry.
    ("D9", "a step broadcasts before persisting its signed transaction", RUNNER,
     "                        PERSISTED, replaced);\n                journal.put(entry);\n",
     "                        PERSISTED, replaced);\n", STEPS),
    ("I75", "a retry builds a new transaction instead of rebroadcasting the persisted one", RUNNER,
     "        Journal.Entry entry = recorded.filter(e -> e.cbor() != null).orElse(null);",
     "        Journal.Entry entry = null;", STEPS),
    ("D9", "a step returns before the stability depth", RUNNER,
     "            if (tx.isPresent() && l1.tip().height() - tx.get().blockHeight() >= depth) {",
     "            if (tx.isPresent()) {", STEPS),
    # D9, T7: expiry counts blocks and compares slots.
    ("D9", "expiry compares the tip's slot with the TTL (sparse blocks shorten it)", RUNNER,
     "        if (l1.blockSlot(height) < entry.ttl()) return false;",
     "        if (tip.slot() < entry.ttl()) return false;", STEPS),
    ("D9", "a transaction in the chain up to the block at depth counts as expired", RUNNER,
     "        return tx.isEmpty() || tx.get().blockHeight() > height;", "        return true;", STEPS),
    # I74: seeds are reserved.
    ("I74", "coin selection sees the reserved seeds", TXB,
     "                    .filter(utxo -> !reserved.contains(utxo.getTxHash() + \"#\" + utxo.getOutputIndex())).toList();",
     "                    .toList();", VERIFY_TEST),
    # T6, T8: verify names what does not match the sealed deployment.
    ("T6", "verify does not name a shard mint for another vault", VERIFY,
     "        if (!foreign.isEmpty()) {", "        if (false) {", VERIFY_TEST),
    ("T6", "verify accepts a thread token named for another validator", VERIFY,
     "                if (!token.equals(unit)) {", "                if (false) {", VERIFY_TEST),
    ("T8", "verify accepts a thread mint that does not spend its seed", VERIFY,
     "        check(tx.get().inputs().contains(d.exitSeed()), ", "        check(true, ", VERIFY_TEST),
    ("T8", "deploy does not name the new ceremony for a seed spent by another transaction", DEPLOYMENT,
     "        if (present) return Optional.empty();", "        if (true) return Optional.empty();", VERIFY_TEST),
    ("D9", "a transaction that cannot be built escapes the step's refusal", RUNNER,
     "                    throw new StepRefused(step.name() + \": the transaction could not be built: \"",
     "                    throw new IllegalStateException(step.name() + \": the transaction could not be built: \"",
     STEPS),
    # D5 step 7: anchor with the pinned identity.
    ("D5", "anchor takes a pinned identity's thread policy as an existing thread", ANCHOR,
     "        return anchor.path(\"observedAnchorCount\").asLong(0) > 0", "        return true || anchor.path("
     "\"observedAnchorCount\").asLong(0) > 0", DEVKIT_TEST),
    # D7: DevKit's slot clock, sealed for the anchor profile and used by the node's executor.
    ("D7", "DevKit's slot clock ignores the genesis slot length", DEVKIT,
     "            long length = Math.round(genesis.path(\"slotLength\").asDouble(1.0) * 1000);",
     "            long length = 1000;", DEVKIT_TEST),
    # D5: optional reference outpoints, all or none, needed by the builders.
    ("D5", "the owner starts without the reference-script outpoints", SETTINGS,
     "        if ((owner || relayer) && !referenced) {", "        if (false) {", EXECUTOR),
    ("D5", "a node accepts the reference outpoints of some vaults only", SETTINGS,
     "        if (referencedVaults != 0 && referencedVaults != allVaults) {", "        if (false) {", EXECUTOR),
    # A1 (r5): executor pins.
    ("A1", "seal does not write the executor pins", RESOLVER,
     "            expansion.nodeLocal().forEach((key, value) -> nodeTemplate.put(prefix + key, value));\n", "",
     SEAL_IT),
    ("A1", "node start does not compare the executor pins", GENERIC,
     "            if (!local.isEmpty()) {", "            if (false) {", SEAL_IT),
    ("A1", "join does not compare the sealed executor pins", JOIN,
     "        List<String> differences = expansion.nodeLocalDifferences(chain.nodeSettings());",
     "        List<String> differences = List.of();", CLI),
    # D5 step 1.
    ("D5", "new accepts a hand-written seed-tx", NEW,
     "            if (\"seed-tx\".equals(field)) {", "            if (false) {", CLI),
]

run(MUTATIONS)
