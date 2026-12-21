# Execution-backed state machines

[ADR-058](../../adr/058-execution-runtime-spi-and-execution-backed-state-machines.md) lets an app
chain run its state machine as a guest program (JavaScript, WebAssembly, ...) on a pluggable
execution runtime, instead of Java code compiled into a plugin. The program and the runtime's
engine fingerprint are pinned in the chain's genesis settings.

| Part | Where | For whom |
|---|---|---|
| Runtime SPI | `org.yanoproject.x.framework.api.execution` in `yano-x-appchain-api` | engine authors: [runtime-spi.md](runtime-spi.md) |
| Guest ABI v1 | `yano-x-execution-abi` (`state-machines/execution-abi`) | program and SDK authors: [guest-abi-v1.md](guest-abi-v1.md) |
| Runtime TCK | `yano-x-execution-tck` (`sdk/execution-tck`) | engine authors: [tck.md](tck.md) |
| Execution state machine | `yano-x-execution` (`state-machines/execution`), bundle `org.yanoproject.x.execution`, id `execution` | chain operators |

Runtimes are plugin bundles that contribute the `execution-runtime` kind (trust tier CONSENSUS). The
GraalJS (JavaScript) and Chicory (WebAssembly) runtimes, the guest SDKs and the examples are
developed in [`bloxbean/yano-x-executors`](https://github.com/bloxbean/yano-x-executors).

## Running a chain on a runtime

1. Install the runtime's bundle in `yano.plugins.directory`. The execution state machine bundle
   (`org.yanoproject.x.execution`) ships in the distribution's default `plugins/`; it does nothing
   until a chain selects it. Add both bundle ids to `yano.plugins.allow-list`. The host
   refuses runtimes from bundles that are not explicitly allow-listed, because a runtime decides
   state roots. A non-empty allow-list loads only the bundles it lists, so it must also name every
   other plugin bundle the node uses.
2. Select `state-machine = execution` for the chain and set, in its genesis settings:
   - `machines.execution.descriptor-cbor-hex`: the execution descriptor (runtime id, engine
     fingerprint, program digest, ABI version, budgets, receipts; ADR-058 D6);
   - `machines.execution.program-hex` or `machines.execution.program-path`: the program bytes.
3. Optional node-local settings: `machines.execution.runtime-options.*` (performance only) and
   `machines.execution.allow-degraded` (accept a runtime that reports `DEGRADED`, such as GraalJS
   without the Graal compiler).

The state machine refuses to start if the installed runtime's fingerprint or the program's digest
differs from the descriptor. Execution-backed machines run on standalone chains only; composites
require a transition kernel, which they do not offer.

## Trust model

The program is trusted like a Java state machine plugin: the chain's members choose it, pin it in
genesis by digest, and should review it the same way. Message senders, REST callers and the
messages they send are not trusted. A program must bound its own work per message, as a Java
state machine does: check input sizes and never loop over something a sender controls.

The sandbox and the budgets still apply to a trusted program:

- The sandbox keeps the program deterministic: it sees only its inputs and the host functions,
  with no real clock, randomness, network or file access.
- The per-invocation budgets (compute and host fuel, set separately for transitions, `validate`
  and `query`) are a fuse. A program bug that would loop forever ends one message as out of
  compute, identically on every node, instead of halting the chain, and a costly `validate` or
  `query` ends at its own budget. The budgets count work, not time: an invocation holds its caller
  until it finishes or runs out. There is no per-block budget, so a block's worst case is its
  transitions (at most `block.max-messages` messages plus the effect results the `effects.*`
  settings allow) times the transition budget; members choose these in genesis.

GraalJS cannot bound a guest's heap deterministically (ADR-058 R1): a program that allocates
without limit stops the node instead of diverging. Chicory's memory limit is exact. Choose
Chicory where that matters.

## State

Guest keys never start with `~`. When the descriptor enables receipts (the default), a discarded
transition writes a receipt at `~exec/r/<message id>` or `~exec/fx/<effect id hash>`
(`ExecutionKeys`); `~exec/` is reserved for them.
