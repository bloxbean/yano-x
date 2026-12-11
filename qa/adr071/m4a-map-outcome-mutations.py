#!/usr/bin/env python3
"""ADR-071 M4a: each authenticated-map rule must be caught by a test when it is removed.

Rules: the receipt cap (D2, T23), direct authorizations in the replay window with a span cap (D6), receipts and consumptions as
outcome records (D2, T10), and the statement digest covering deadlineHeight (T26).

The shared runner (mutation_runner.py) first runs every test selection unmutated, then applies each edit, runs its
tests and restores the file. Only a failing-test result counts as KILLED; it exits nonzero unless every mutation is
killed. Run from the repository root:

    python3 -I qa/adr071/m4a-map-outcome-mutations.py -PyanoVersion=... [other Gradle flags] > m4a-map-outcome-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly.
The recorded run is m4a-map-outcome-mutations.log.
"""
import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
from mutation_runner import run  # noqa: E402

STDLIB = "state-machines/stdlib/src/main/java/org/yanoproject/x/stdlib/"
MACHINE = STDLIB + "AuthenticatedMapStateMachine.java"
AUTHORIZER = STDLIB + "AuthenticatedMapDirectAuthorizer.java"
CONTRACTS = "state-machines/stdlib-contracts/src/main/java/org/yanoproject/x/stdlib/contracts/"
AUTHORIZATION = CONTRACTS + "AuthenticatedMapAuthorizationContract.java"
BUNDLE = "sdk/client/src/main/java/org/yanoproject/x/client/AuthenticatedMapProofBundle.java"
CLIENT = "sdk/client/src/main/java/org/yanoproject/x/client/StdlibAppChainClient.java"

MAP = ":state-machines:stdlib:test --tests *AuthenticatedMapStateMachineTest"
COMPOSITE = ":state-machines:stdlib:test --tests *AuthenticatedMapCompositeAssemblyTest"
DIGEST = ":state-machines:stdlib-contracts:test --tests *ReplayWindowStatementIdTest"
SDK_BUNDLE = ":sdk:client:test --tests *AuthenticatedMapProofBundleTest"
SDK_CLIENT = ":sdk:client:test --tests *StdlibAppChainClientTest"

MUTATIONS = [
    # D2, T23: the receipt cap
    ("T23", "admission ignores the receipt cap", MACHINE,
     "                ? AdmissionResult.reject(\"RECEIPT_CAPACITY_EXCEEDED\") : AdmissionResult.accept();",
     "                ? AdmissionResult.accept() : AdmissionResult.accept();", MAP),
    ("T23", "apply ignores the receipt cap (a receipt over one outcome body)", MACHINE,
     "        if (AuthenticatedMapContract.encodeReceipt(receipt).length > AuthenticatedMapContract.MAX_RECEIPT_BYTES) {",
     "        if (false) {", MAP),
    ("T23", "the cap check writes the batch before rejecting it", MACHINE,
     "            return mapDecision(List.of(), List.of(), List.of(), Receipt.rejected(messageId, height,\n"
     "                    batchCommitment, AuthenticatedMapContract.ERROR_RECEIPT_CAPACITY_EXCEEDED));",
     "            return mapDecision(mutations, List.of(), List.of(), Receipt.rejected(messageId, height,\n"
     "                    batchCommitment, AuthenticatedMapContract.ERROR_RECEIPT_CAPACITY_EXCEEDED));", MAP),
    # D6: direct authorizations in the replay window
    ("D6", "the direct window has no span cap", CONTRACTS + "AuthenticatedMapContract.java",
     "                ReplayWindow.ExpiryDomain.HEIGHT, RoleWorkflowLimits.MAX_AUTHORIZATION_LIFETIME_BLOCKS);",
     "                ReplayWindow.ExpiryDomain.HEIGHT, Long.MAX_VALUE);", DIGEST),
    ("D6", "a direct statement is never inserted in the window", MACHINE,
     "                ReplayWindow.Admission admission = work.insert(use.statementDigest(), use.deadlineHeight());",
     "                ReplayWindow.Admission admission = ReplayWindow.Admission.ADMITTED;", COMPOSITE),
    ("D6", "the window's markers are left out of the plan", MACHINE,
     "        List<StateMutation> consumptionWrites = new ArrayList<>(facts.window().markers());",
     "        List<StateMutation> consumptionWrites = new ArrayList<>();", COMPOSITE),
    ("D6", "the window's bucket, meta and sweep are left out of the plan", MACHINE,
     "        mutations.addAll(facts.window().upkeep());\n", "", COMPOSITE),
    ("D6", "the window is never closed (no bucket, no sweep)", MACHINE,
     "            work.close();\n", "", COMPOSITE),
    # D2, T10: receipts and consumptions are outcome records
    ("T10", "an applied or plan-rejected receipt is not an outcome record", MACHINE,
     "        outcomes.add(new TransitionPlan.Outcome(AuthenticatedMapContract.receiptOutcomeKey(receipt.messageId()),\n"
     "                AuthenticatedMapContract.encodeReceipt(receipt)));\n", "", MAP + " " + COMPOSITE),
    ("T10", "a receipt rejected before planning is not an outcome record", MACHINE,
     "        outcomes.emit(AuthenticatedMapContract.receiptOutcomeKey(receipt.messageId()),\n"
     "                AuthenticatedMapContract.encodeReceipt(receipt));\n", "", MAP + " " + COMPOSITE),
    ("T10", "a direct consumption is not an outcome record", MACHINE,
     "                outcomes.add(new TransitionPlan.Outcome(\n"
     "                        AuthenticatedMapContract.directConsumptionOutcomeKey(use.statementDigest()),\n"
     "                        use.consumption()));\n", "", COMPOSITE),
    ("T10", "the proof bundle skips its outcome proofs", BUNDLE,
     "            return outcomesVerify(trustedRoot.profile()) && verifySemanticBinding();",
     "            return verifySemanticBinding();", SDK_BUNDLE),
    ("T10", "the client accepts an outcome proof that fails verification", CLIENT,
     "        if (!verified.valid()) {", "        if (false) {", SDK_CLIENT),
    # T26: the window id is the statement digest, which covers deadlineHeight
    ("T26", "the statement digest omits deadlineHeight", AUTHORIZATION,
     "            value.add(new UnsignedInteger(deadlineHeight));\n", "", DIGEST),
    ("T26", "the window id is the caller's authorization id, not the statement digest", AUTHORIZER,
     "                directUses.add(new DirectUse(actor.statementDigest(), actor.deadlineHeight(), receipt.encode()));",
     "                directUses.add(new DirectUse(actor.authorizationId(), actor.deadlineHeight(), receipt.encode()));",
     COMPOSITE),
]


if __name__ == "__main__":
    run(MUTATIONS)
