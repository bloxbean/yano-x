#!/usr/bin/env python3
"""ADR-071 M4b: each new outcome-record rule must fail its tests when it is broken (D2, D5, D10; T10, T22, T23).

For every mutation: apply one source edit, run the named tests, record whether they failed, restore the file. A
mutation whose tests still pass is reported as SURVIVED. Run from the repository root:

    python3 -I qa/adr071/m4b-mutations.py -PyanoVersion=... [other Gradle flags] > qa/adr071/m4b-mutations.log

The edit must match exactly once, so a refactoring that moves the rule makes the script fail loudly. Each line of the
log names the mutation id, the file and line of the edit, the change, the verdict and the tests that ran.
"""
import pathlib
import subprocess
import sys

RECEIPT = "composition/contracts/src/main/java/org/yanoproject/x/composite/contracts/BindingReceiptV1.java"
WORKFLOW = "composition/runtime/src/main/java/org/yanoproject/x/composite/bindings/EventBindingWorkflow.java"
ROLES = "capabilities/role-workflow/src/main/java/org/yanoproject/x/roles"
APPROVALS = ROLES + "/GovernedRoleApprovalWorkflow.java"
REGISTRY = ROLES + "/DomainActorRegistryComponent.java"

BINDINGS = ":composition:runtime:test --tests *EventBindingWorkflowTest"
COMPACTION = ":composition:runtime:test --tests *BindingReceiptCompactionTest"
DRAIN = ":composition:runtime:test --tests *AfterCommitDrainTest"
ASSEMBLY = ":state-machines:stdlib:test --tests *AuthenticatedMapCompositeAssemblyTest"

MUTATIONS = [
    # T23: the receipt cap is the outcome body cap, and the condition bound keeps the worst failed step inside it
    ("M1", "receipt cap one byte above the outcome body cap", RECEIPT,
     "    public static final int MAX_BYTES = 16_384;", "    public static final int MAX_BYTES = 16_385;", BINDINGS),
    ("M2", "receipt cap left at 65,536", RECEIPT,
     "    public static final int MAX_BYTES = 16_384;", "    public static final int MAX_BYTES = 65_536;", BINDINGS),
    ("M3", "condition bound 119 (worst compacted failed step no longer fits)", RECEIPT,
     "    public static final int MAX_CONDITION_RECORDS = 100;",
     "    public static final int MAX_CONDITION_RECORDS = 119;", COMPACTION),
    # D2, T10: every final cascade emits its receipt as an outcome record
    ("M4", "binding receipt not emitted as an outcome record", WORKFLOW,
     "        execution.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(source.getMessageId(), "
     "encoded);\n", "", BINDINGS),
    ("M5", "binding receipt written to workflow state instead of emitted", WORKFLOW,
     "        execution.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(source.getMessageId(), "
     "encoded);", "        context.workflowState().put(source.getMessageId(), encoded);", BINDINGS),
    ("M6", "binding receipt emitted under the component source", WORKFLOW,
     "        execution.withOutcomeSource(BindingReceiptV1.OUTCOME_SOURCE).outcomes().emit(source.getMessageId(), "
     "encoded);", "        execution.withOutcomeSource(\"composite\").outcomes().emit(source.getMessageId(), encoded);",
     BINDINGS),
    # D2, T10: role command results are outcome records
    ("M7", "governed role approval result not emitted", APPROVALS,
     "        outcomes.emit(message.getMessageId(), new RoleCommandResultV1(",
     "        if (false) outcomes.emit(message.getMessageId(), new RoleCommandResultV1(", ASSEMBLY),
    ("M8", "actor registry governance result not emitted", REGISTRY,
     "                    outcomes.emit(message.getMessageId(), new RoleCommandResultV1(\n"
     "                            RoleCommandResultV1.KIND_REGISTRY_GOVERNANCE,",
     "                    if (false) outcomes.emit(message.getMessageId(), new RoleCommandResultV1(\n"
     "                            RoleCommandResultV1.KIND_REGISTRY_GOVERNANCE,",
     ASSEMBLY),
    # D5, D10, I13, T22: one drain per entry, in the transition that ran its cascade, with no claim key
    ("M9", "after-commit entry left in its queue after its cascade", WORKFLOW,
     "                AfterCommitEvents.remove(store, entry);\n", "", DRAIN),
    ("M10", "binding cascade claims its source id again", WORKFLOW,
     "        context.workflowState().put(WORK_KEY, ByteBuffer.allocate(4).putInt(work.derived).array());",
     "        context.claim(HexFormat.of().formatHex(source.getMessageId()), new byte[32]);\n"
     "        context.workflowState().put(WORK_KEY, ByteBuffer.allocate(4).putInt(work.derived).array());",
     DRAIN + " " + BINDINGS),
]


def main():
    flags = sys.argv[1:]
    results = []
    for mutation, name, path, old, new, tests in MUTATIONS:
        file = pathlib.Path(path)
        source = file.read_text()
        if source.count(old) != 1:
            raise SystemExit(f"{mutation} {name}: the rule matches {source.count(old)} times in {path}")
        line = source[:source.index(old)].count("\n") + 1
        file.write_text(source.replace(old, new))
        try:
            command = ["./gradlew", *tests.split(), *flags, "--offline", "-q"]
            run = subprocess.run(command, capture_output=True, text=True)
            failed = run.returncode != 0
            compiled = "Compilation failed" not in run.stderr and "error:" not in run.stderr
        finally:
            file.write_text(source)
        verdict = "KILLED" if failed and compiled else "COMPILE-ERROR" if failed else "SURVIVED"
        results.append((mutation, verdict))
        print(f"{mutation:4} {path.rsplit('/', 1)[1]}:{line}  {name}  {verdict}  [{tests}]", flush=True)
    survived = [r for r in results if r[1] != "KILLED"]
    print(f"\n{len(results) - len(survived)} of {len(results)} mutations killed by their tests")


if __name__ == "__main__":
    main()
