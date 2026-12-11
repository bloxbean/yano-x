#!/usr/bin/env python3
"""ADR-071 M2: each rule of the finalized-message index removal (D4) must fail its tests when removed.

For every mutation: apply one source edit, run the named tests, record whether they failed, restore the file. A
mutation whose tests still pass is reported as SURVIVED. Run from the repository root:

    python3 -I qa/adr071/m2-invariant-mutations.py -PyanoVersion=... [other Gradle flags] > m2-invariant-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly. Each mutation
puts back, in the smallest form, a write the ordered log made before D4 (a key per message, or a tip key per
block), or the seal's refusal of the removed settings. The recorded run is m2-invariant-mutations.log.
"""
import pathlib
import subprocess
import sys

CORE = "framework/core/src/main/java/org/yanoproject/x/framework/runtime/appchain/"
ORDERED_LOG = CORE + "OrderedLogStateMachine.java"
KERNEL = "framework/api/src/main/java/org/yanoproject/x/framework/api/appchain/transition/OrderedLogKernel.java"
SEAL = "tooling/devtools/src/main/java/org/yanoproject/x/devtools/AppChainSealResolver.java"
NOTHING = "        // Nothing to write: the per-block entry is the ordered log's whole authenticated state.\n"
BOUNDED = ":framework:core:test --tests *OrderedLogBoundedStateTest"
CLUSTER = ":framework:cardano:integrationTest --tests *OrderedLogEntryClusterIntegrationTest"

MUTATIONS = [
    ("I4", "the ordered log writes a key per message", ORDERED_LOG, NOTHING,
     "        context.messages().forEach(message -> writer.put(message.getMessageId(), new byte[] {1}));\n",
     BOUNDED),
    ("I4", "the ordered log writes a key per message (cluster, MPF counters)", ORDERED_LOG, NOTHING,
     "        context.messages().forEach(message -> writer.put(message.getMessageId(), new byte[] {1}));\n",
     CLUSTER),
    ("T10", "the ordered log writes the removed index's record per message", ORDERED_LOG, NOTHING,
     "        context.messages().forEach(message -> {\n"
     "            try {\n"
     "                var digest = java.security.MessageDigest.getInstance(\"SHA-256\");\n"
     "                digest.update(\"~yano/finalized-message/v1/\".getBytes());\n"
     "                writer.put(digest.digest(message.getMessageId()), new byte[] {1});\n"
     "            } catch (java.security.NoSuchAlgorithmException impossible) {\n"
     "                throw new IllegalStateException(impossible);\n"
     "            }\n"
     "        });\n",
     CLUSTER),
    ("T10", "the ordered log writes a tip key per block", ORDERED_LOG, NOTHING,
     "        writer.put(\"ordered-log/tip\".getBytes(), Long.toString(context.block().height()).getBytes());\n",
     BOUNDED),
    ("I4", "the ordered-log kernel writes a key per message", KERNEL,
     "TransitionDecision.approve(new TransitionPlan(List.of(), List.of(),",
     "TransitionDecision.approve(new TransitionPlan(List.of(StateMutation.put(context.messageId(), new byte[] {1})),"
     " List.of(),",
     ":framework:api:test --tests *TransitionKernelTest"),
    ("D4", "seal accepts the removed index settings", SEAL,
     "\"machines.asset-payments.receipts.retention\", \"machines.finalized-message-index.\");",
     "\"machines.asset-payments.receipts.retention\");",
     ":tooling:appchain-cli:test --tests *NodeLocalSettingsTest"),
]


def main():
    flags = sys.argv[1:]
    results = []
    for invariant, name, path, old, new, tests in MUTATIONS:
        file = pathlib.Path(path)
        source = file.read_text()
        if source.count(old) != 1:
            raise SystemExit(f"{invariant} {name}: the rule matches {source.count(old)} times in {path}")
        file.write_text(source.replace(old, new))
        try:
            command = ["./gradlew", *tests.split(), *flags, "--offline", "-q"]
            run = subprocess.run(command, capture_output=True, text=True)
            failed = run.returncode != 0
            output = run.stdout + run.stderr
            compiled = "Compilation failed" not in output and "error:" not in output
        finally:
            file.write_text(source)
        verdict = "KILLED" if failed and compiled else "COMPILE-ERROR" if failed else "SURVIVED"
        results.append((invariant, name, verdict, tests))
        print(f"{invariant:4} {verdict:13} {name}  [{tests}]", flush=True)
    survived = [r for r in results if r[2] != "KILLED"]
    print(f"\n{len(results) - len(survived)} of {len(results)} mutations killed by their tests")


if __name__ == "__main__":
    main()
