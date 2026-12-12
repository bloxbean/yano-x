# ADR-073 evidence

Evidence for ADR-073 (sticky view for the fixed leader-selection mode), kept with the code it measures.

| File | What |
|---|---|
| `m0-baseline.md` | M0: blocks per minute with the fixed proposer F healthy and down, on the rule before ADR-073 |
| `m1-outage.md` | M1 T3: the same measurement on the sticky view over more than 3K heights with F down |
| `mutations.md` | M1: every invariant's mutant and the tests that fail on it |
| `mutants/` | The mutant definitions and the runner that produced `mutations.md` |

Tests (all in `framework/core/src/test/java/.../runtime/appchain/`):

| ADR test | Class |
|---|---|
| T1 rule table | `FixedLeaderRuleTest` |
| T3 long outage, throughput | `FixedLeaderOutageTest` (tag `adr073-outage`, `./gradlew :framework:core:adr073OutageTest`) |
| T4 hand-back, T12 idle, T13 idle hand-back with a peer timeout | `StickyViewHandBackTest` |
| T5 cascades, T7 ADR-068 recovered values | `StickyViewCascadeTest` |
| T6 restart, catch-up, snapshot, resync; I9 | `StickyViewRestoreTest` |
| T8 compact proposals, need-full, #155 hold, propose-on-commit; T10 adversarial | `StickyViewProposalTest` |
| T9 governance, D6 latency case | `StickyViewGovernanceTest` |
| T11 history (D5) | `StickyViewHistoryTest` |
| T11 profile binding (D9), tip-0 records | `StickyViewProfileTest`, `ConsensusProfileGuardTest`, `AppChainConsensusProfileCommitmentTest` |
| D9 atomic lock record | `AppChainEngineConsensusHardeningTest.failedLockedEnvelopeWriteLeavesNeitherTheLockNorTheEnvelope` |
| D9 fixed proposer is a member | `AppChainConfigParserTest.theFixedProposerMustBeAMemberWhereverItIsConfigured` (`framework/config`) |
| D9 geneses commit the sequencer | `GovernedGenesisSequencerRuntimeTest` (`state-machines/stdlib`, starts through `AppChainSubsystem`), `TrustRegistryGenesisTest`, `ShowcaseAuthenticatedMapConfigTest`, `DeploymentRendererTest.passesTheSelectedSequencerToTheGenesisGenerator` |

Mutants: `YANO_VERSION=... YANO_JVM_DIST=... USE_MAVEN_LOCAL=true GRADLE_FLAGS=--offline
python3 qa/adr073/mutants/run.py <clean worktree> [M1,M2,...]`, then `python3 qa/adr073/mutants/report.py <commit>
qa/adr073/mutations.md` (the runner keeps its results next to itself in `results.json`).

The cluster scenarios lower the hand-back interval to 8 through a package-private test seam
(`AppChainEngine.setHandBackIntervalForTesting`); T1 and T3 use the protocol constant 1024.
