#!/usr/bin/env python3
"""Script anchor: the next round after a round that ended without a submission.

Each mutation removes or weakens one rule of the retry and must fail ScriptAnchorProfileTest. The shared runner
(mutation_runner.py) first runs the test selection unmutated, then applies each edit, runs the tests and restores the
file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is killed. Run from the
repository root:

    python3 -I qa/anchor/anchor-retry-mutations.py -PyanoVersion=... [other Gradle flags]

The edit must match exactly once, so a refactoring that moves a rule makes the script fail loudly.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

SERVICE = "framework/cardano/src/main/java/org/yanoproject/x/framework/cardano/ScriptAnchorService.java"
PROFILE = ":framework:cardano:integrationTest --tests *ScriptAnchorProfileTest"

MUTATIONS = [
    ("R1", "a failed submit arms no retry", SERVICE,
     "            pendingCosign = null;\n            armRoundRetry();\n            recordFailure(\"assemble/submit\"",
     "            pendingCosign = null;\n            recordFailure(\"assemble/submit\"",
     PROFILE),
    ("R1", "a co-sign round that times out arms no retry", SERVICE,
     "        pendingCosign = null;\n        armRoundRetry(); // cleared if the subset round below submits\n",
     "        pendingCosign = null;\n",
     PROFILE),
    ("R2", "the retry ignores the backoff", SERVICE,
     "boolean dueByRetry = retryAt != 0 && roundClock.getAsLong() >= retryAt;",
     "boolean dueByRetry = retryAt != 0;",
     PROFILE),
    ("R2", "the failure path makes the first-advance rule due again (no backoff)", SERVICE,
     "        retryNotBeforeMs = roundClock.getAsLong() + ROUND_RETRY_BACKOFF_MS;\n",
     "        retryNotBeforeMs = roundClock.getAsLong() + ROUND_RETRY_BACKOFF_MS;\n        lastAnchorAttemptAt = 0L;\n",
     PROFILE),
    ("R3", "a failed round holds back the v2 time trigger", SERVICE,
     "dueByTime = !dueByCount && (lastAnchorAttemptAt == 0 || anchorAgeDue());",
     "dueByTime = !dueByCount && (lastAnchorAttemptAt == 0 || (anchorAgeDue() && retryNotBeforeMs == 0));",
     PROFILE),
    ("R4", "a submission does not clear the retry", SERVICE,
     "            retryNotBeforeMs = 0L;\n",
     "",
     PROFILE),
]


if __name__ == "__main__":
    run(MUTATIONS)
