# ADR-058 — Execution runtime SPI and execution-backed state machines

- **Status:** Accepted (2026-11-22; proposed 2026-11-21). M0–M3 are done; M4 (promotion into
  yano-x) is implemented in #108, awaiting review. r10 added per-block budgets (D5a); r11 withdraws
  them: the program is trusted like a Java state machine plugin, and the per-invocation budgets
  stay as a fuse (§3, D5, Q8), decided by the maintainer.
- **Issue:** [#103](https://github.com/bloxbean/yano-x/issues/103) (ExecutionBackedStateMachine and
  GraalVM polyglot plugins).
- **Evidence:** the incubator repository
  [bloxbean/yano-x-executors](https://github.com/bloxbean/yano-x-executors) at commits `f578f94`
  (M1), `da9b093` and `ce0a7cf` (M2), `5ef2c58`, `3cb79d3` and `fc7d31f` (M3 and the
  two-node devnet), `48c9bbf` (CDDL check), `09969a6` and `c50988c` (Q1: one instance per
  block), `66f7c42` (R1 investigation), and `f6adab0` (r7 decisions)
  (private for now, to be made public). This ADR restates everything a reviewer needs; the
  incubator holds the code, the tests and the full specifications.
- **Related:** ADR app-layer/011 (plugin architecture and trust tiers), ADR app-layer/031
  (composable state machines), ADR app-layer/031.3 §13.1 (no second policy engine in consensus),
  ADR app-layer/013.1 (effect runtime), ADR app-layer/010.1 (height-gated activation), ADR-057
  (framework extraction, `org.yanoproject.x.framework.*`).
- **Risk:** high. The design adds a new path that decides state roots, and it runs programs that
  the node operator did not write.

## 1. Context

Today a Yano X state machine is a Java `AppStateMachine`, created by an `AppStateMachineProvider`
and packaged as a catalog plugin. ADR-011 treats in-process plugins as fully trusted Java code and
explicitly does not sandbox them. So a chain whose logic is written in another language, or whose
program should be replaceable without shipping a new trusted Java bundle, is not possible.

Issue #103 asks for an `ExecutionBackedStateMachine`: one generic state machine that delegates
program execution to a pluggable execution runtime, with GraalJS first. It sketches runtimes for
state machines, effects, observers and policies, and lists eight questions for a later ADR. This
is that ADR, for the state-machine part only.

The maintainers set three constraints for this work (2026-11-20):

1. The SPI must be **real and runtime-neutral**, so third parties can add runtimes. A wrapper around
   GraalJS does not meet that.
2. One implementation cannot show that an abstraction is neutral. A second runtime, Chicory
   (WebAssembly in pure Java), is built to validate the SPI against GraalJS.
3. The work is incubated outside yano-x. yano-x removed its experimental ZK modules for the same
   reason (commit `11e68ae0`), and GraalJS adds about 35 MB that must stay out of the Central
   footprint.

ADR-031.3 §13.1 rejected a CEL runtime or language-neutral engine for **policy** in consensus,
because a second engine doubles the determinism surface, and said WASM or another language "would
need its own ADR and budget model". That rejection stands: policy scripting is out of scope here.
This ADR proposes such an engine for **state transitions** only, with the budget model §13.1 asks
for.

### 1.1 What incubation has shown so far

Phase 0 (feasibility) and Phase 1 (specifications, SPI, TCK, adapter) are done. Both built only
against yano-x `main` at `00274933`, published to Maven Local, and needed **no yano-x change**.

Phase 0, on one Apple M4 Max machine (numbers are for comparing options, not performance claims):

| Spike | Result |
|---|---|
| GraalJS in a plugin bundle | A JS counter loaded through the production directory catalog passes `StateMachineConformance` (40 blocks, 3 runs including a restart) and gives the same state roots as a Java counter at all 40 heights, on Oracle GraalVM 25.0.2, on Liberica 25.0.2 (interpreter-only Truffle) and on Liberica with the Graal compiler added through JVMCI flags. The bundle is 35 MB, 15,783 entries; it needs `Multi-Release: true`. |
| GraalJS cost | 200-message block: 0.45 ms with a fresh context, 0.31 ms reusing one, 0.27 ms in plain Java (p50, optimizing runtime). Context creation is about 0.11 ms. Interpreter-only Truffle is about 70 times slower (31 ms). |
| GraalJS metering | A statement limit of 2,000,000 stopped an endless loop after exactly 390,241 host ticks, cold, after JIT warm-up, over five repeats and on all four JVM setups. |
| Chicory fuel | Fuel counted in Chicory 1.7.5's `ExecutionListener` is exact (2,900,018 for one workload, every run, on both JVMs and from an isolated class loader), and an endless loop stops at exactly the budget. Metering costs about 10% over the plain interpreter. The AOT compiler is about 25 times faster but bypasses the listener. 1,000 host calls cost only 12,016 guest instructions, so instruction fuel does not cover host work. |

Two consequences shaped the SPI. First, the engines meter in different units and differ in what
they can report, so the SPI describes a runtime's metering instead of pretending it is uniform.
Second, host work must be charged by the host, in units of its own.

Phase 1 produced the three contracts below, each executable: the guest ABI with a strict codec and
golden vectors, the runtime SPI, a TCK of 16 programs and 25 checks, and a draft adapter. The TCK
passes on a reference runtime whose guests are Java classes, and three deliberately broken
runtimes each fail exactly the check meant to catch them. The adapter passes
`StateMachineConformance` with the same roots as a plain Java machine.

M2 (GraalJS) and M3 (Chicory) are done (r3); Q1 is decided and implemented (r5):

| Result | Evidence |
|---|---|
| Both runtimes pass the TCK (now 26 checks) | GraalJS: WARN only `memory.bounded`, `load.unknown-import`. Chicory: every check PASS, no WARN |
| The SPI did not change for the second runtime | Chicory fits the SPI as M2 left it, budget per instance included |
| The same programs agree across runtimes | Rust escrow on Chicory equals JS escrow on GraalJS at all 60 heights (60 distinct roots); the JS and Rust counters equal a plain Java counter at every height; 3 replays with a restart each |
| The golden vectors are now checked independently | The JS and Rust SDK codecs each pass all 15 valid and 14 invalid vectors (the JS SDK checks the 9 CBOR-level ones; the other 5 are schema checks done by the host) |
| Real nodes on two JDKs agree | Two-node devnet from yano-x `main` (alice on Oracle GraalVM, bob on Liberica), one JS and one Rust escrow chain: every root agrees, escrow state is byte-identical across nodes and runtimes, and the chain still agrees after a member restart |
| One instance per block (Q1, r5) | Guest memory carries between committed transitions of a block and nowhere else: identical roots for JS, Rust and Java at 30 heights against values computed from the rule; in the devnet a 12-message block counts to 12 on both members and both runtimes, and the next block restarts |

## 2. Goals and non-goals

Goals:

1. A state machine can be written in a guest language and run by any runtime that passes the TCK,
   with the same state roots on every node.
2. One hostile or buggy message can neither stop the chain nor change the outcome of other
   messages.
3. Everything that can change a result is pinned in genesis. Nothing node-local can.
4. A runtime author implements a small SPI that knows nothing about Yano.

Non-goals:

- The OBSERVER and EFFECT profiles of #103 (scripted observers and effect handlers). The SPI
  reserves the names; neither is designed here.
- Policy scripting (ADR-031.3 §13.1).
- GraalPy, MoveVM and Plutus/UPLC. Each would be a further runtime behind the same SPI, if its
  semantics fit; none is evaluated here.
- Atomic participation in composite cascades (transition kernels, ADR-031.1). An execution-backed
  machine is a plain `AppStateMachine` in v1 (§12, Q7, decided in r7).
- Any yano-x change before promotion (milestone M4).
- Performance claims. Phase 0 numbers compare options on one machine.

## 3. Threat model and trust assumptions

| Party | Trust | What it can do |
|---|---|---|
| Message senders | Untrusted. | Submit any bytes to any topic the topic registry admits, as often as admission allows. |
| Program author | Trusted, like the author of a Java state machine plugin (r11; before r11, trusted for business logic only). The program is chosen by the chain's members, reviewed by them and pinned in genesis by digest. It must bound its own work per message against what senders control, as a Java state machine must. | By mistake: write a program that loops, recurses, allocates, floods host calls, catches exceptions, or reads every ambient source of nondeterminism the language offers. The sandbox (D3, D14) keeps it deterministic whatever it does; the per-invocation budgets (D5) end each such invocation. |
| Runtime implementation (GraalJS, Chicory adapters) | Trusted Java code, a catalog plugin under ADR-011. | Bugs here can break determinism; the TCK and the pinned fingerprint are the controls. |
| Engine (Truffle/GraalJS, Chicory) | Trusted, pinned by version in the engine fingerprint. | Its semantics, including statement counts, may change between versions. |
| Node operators | As in the consensus profile. Honest members agree on genesis. | Set node-local runtime options, JVM flags and stack sizes. These must never change a result. |

What must hold: all honest nodes compute the same state root for every block (safety); no message
content can stop block production (liveness): an invocation ends at its budget, so a block's
execution is bounded by its transitions (at most `block.max-messages` messages plus the effect
results the effect settings allow, D8) times the transition budget, and a program that bounds
its own work per message (above) keeps it far below that (r11; D5a withdrawn); a program cannot
read anything not in its inputs or reachable through host functions. The exception to liveness is
guest heap on a runtime without a deterministic memory limit: on GraalJS an allocation bug that a
sender can trigger is an engine failure; it can stop any GraalJS node whose heap it exhausts, and so
halt the chain, until the program is fixed (D7, R1).
There are no secrets in the guest: it holds no keys, and every
input is already known to every member.

Trust boundaries: guest ↔ runtime (the language sandbox), runtime ↔ host (`HostCalls`, byte
strings only, copied both ways), adapter ↔ framework (`AppStateWriter`, `AppEffectEmitter`).

Out of the model: a malicious majority of members, which consensus already covers; a trusted
runtime plugin that is malicious, which ADR-011 already treats as fully trusted code.

## 4. Pinned references

| Reference | Version | Used for |
|---|---|---|
| RFC 8949, CBOR | December 2020, §4.2.1 "Core Deterministic Encoding Requirements" | All structured data (D3). §4.2.1 requires shortest heads, no indefinite lengths, and map keys "sorted in the bytewise lexicographic order of their deterministic encodings". |
| RFC 7693, BLAKE2 | November 2015 | `blake2b_256` host function, program digest, engine fingerprint |
| FIPS 180-4, SHA-256 | August 2015 | `sha2_256` host function |
| RFC 2119 | March 1997 | MUST, MUST NOT, SHOULD in the ABI text |
| GraalVM / GraalJS (`org.graalvm.polyglot:polyglot`, `js-community`) | 25.0.2 | First runtime (M2) |
| Chicory | 1.7.5 | Second runtime (M3) |
| yano-x framework API | `main` at `00274933` (ADR-057 packages) | Adapter contract |
| Rust toolchain | 1.97.0, target `wasm32-unknown-unknown` (pinned in `rust-toolchain.toml`) | Rust SDK and the checked-in guest modules, which rebuild byte for byte (r3) |
| Incubator specifications | `bloxbean/yano-x-executors@f6adab0`: `docs/guest-abi-v1.md`, `spec/guest-abi-v1.cddl`, `spec/vectors/abi-v1.json`, `docs/runtime-spi.md`, `docs/tck.md`, `docs/phase-0-results.md` to `docs/phase-3-results.md` | Normative text for D2 to D11 |

## 5. Decisions

### D1. Three contracts, and a runtime that knows nothing about Yano

The design is split into three contracts with one owner each:

1. **Guest ABI** (D3). What a state-machine author writes against, in any language.
2. **Runtime SPI** (D2). What an engine author implements. A runtime loads a program, creates
   isolated instances, calls an exported entry point with input bytes under a compute budget, binds
   host functions from a table the host supplies, and classifies the outcome. It knows nothing
   about blocks, state, effects or Yano.
3. **`ExecutionBackedStateMachine`** (D4 to D10). The generic `AppStateMachineProvider` (provider id
   `execution`). It reads the genesis-pinned descriptor, resolves the runtime, implements the host
   functions and turns results into `AppStateWriter` writes, `AppEffectEmitter` effects and
   receipts.

So a runtime does not change when the ABI gains a host function, and the ABI does not change when
a runtime is added.

*Rejected:* one interface per language (`JsStateMachine`), which makes every runtime re-implement
Yano semantics; and a runtime that implements host functions itself, which makes host-function
behaviour and cost differ between runtimes.

### D2. The runtime SPI describes differences instead of hiding them

Package `org.yanoproject.x.executors.spi` during incubation, no dependencies, not even on Yano:

| Type | Role |
|---|---|
| `ExecutionRuntimeFactory` | `ServiceLoader` entry point: `runtimeId()`, `open(RuntimeOptions)` |
| `ExecutionRuntime` | `descriptor()`, `readiness(ExecutionProfile)`, `load(ProgramArtifact, InstanceConfig)`, `close()` |
| `RuntimeDescriptor` | runtime id, engine name and version, `MeteringModel`, `MemoryModel`, ABI versions, media types, fingerprint components |
| `MeteringModel` | compute unit name (for example `graaljs.statement`, `wasm.instruction`), exact exhaustion, whether usage can be reported |
| `MemoryModel` | `DETERMINISTIC_LIMIT` or `NOT_ENFORCED` |
| `Readiness` | `READY`, `DEGRADED` (for example interpreter-only Truffle) or `UNAVAILABLE`, with a reason |
| `ProgramArtifact`, `InstanceConfig` | media type, ABI version and bytes; required exports, host function table, memory limit |
| `LoadedProgram`, `ProgramInstance` | `exports()`, `instantiate(HostCalls, computeBudget)`; `invoke(export, input)` under the instance's budget, metered from zero each time, poisoned after any result other than `Completed` |
| `HostFunction`, `HostCalls`, `HostAbort` | host function shape (index, name, arity, return kind); the host side of the binding; the uncatchable abort a host function throws |
| `ExecutionResult` | sealed: `Completed(output)`, `Trapped(TrapCode)`, `OutOfCompute`, `HostAborted(HostAbort)` |
| `TrapCode` | `GUEST_ERROR`, `GUEST_FAULT`, `MEMORY_LIMIT`, `CALL_DEPTH`, `BAD_RETURN` |
| `ExecutionEngineException`, `ProgramRejectedException` | any non-deterministic failure; a load failure with a deterministic code (`malformed`, `unsupported-abi`, `unsupported-media-type`, `forbidden-feature`, `unknown-import`, `missing-export`, `too-large`) |
| `ExecutionProfile` | `CONSENSUS`; `OBSERVER` and `EFFECT` reserved |

The compute budget is fixed per instance, and every invocation of an instance gets all of it (r2).
GraalJS forced this: it sets a context's statement limit when the context is built and can only
reset the count, so a budget per `invoke` call would not be portable.

The runtime contract has seven rules: results are deterministic; metering is exact; everything
that can change a result is in the fingerprint; host aborts end the invocation even if the guest
caught them; instances are isolated; recursion is bounded deterministically; load-time validation
is deterministic. Invariants I1 to I7 and I11 restate them testably.

*Why these types:* GraalJS meters statements and cannot bound memory; Chicory meters instructions
and bounds memory exactly but its AOT compiler skips metering. `MeteringModel`, `MemoryModel` and
`Readiness` exist because the two engines differ in exactly these ways.

*Rejected:* a capability bit set ("supports metering: yes"), which hides the unit and whether
usage is observable; and a universal gas unit across runtimes, which neither engine can provide
(Phase 0).

### D3. Guest ABI v1: four entry points, seven host functions, strict canonical CBOR

**Entry points.** `apply_message` (required), and optionally `on_effect_result`, `validate` and
`query`. Each takes one byte string and returns one. A missing optional entry point means: no-op,
accept, and `unsupported`.

**Host functions,** namespace `yano`, append-only table (later ABI versions may add, never
renumber, rename or reshape):

| # | Name | Arguments | Returns | Cost on top of 100 + 1 per argument byte |
|---|---|---|---|---|
| 0 | `state_get` | key | value or absent | 1 per value byte returned |
| 1 | `state_put` | key, value | nothing | 400 + 2 per value byte |
| 2 | `state_delete` | key | nothing | 400 |
| 3 | `effect_emit` | `effect-intent` | nothing | 2000 |
| 4 | `blake2b_256` | data | 32 bytes | 200 + 32 |
| 5 | `sha2_256` | data | 32 bytes | 200 + 32 |
| 6 | `log` | level, UTF-8 message | nothing | 0 |

`state_get` sees committed state, plus earlier committed invocations of the block, plus the
invocation's own writes. Fuel is charged before a call takes effect. A call that breaks a limit
ends the invocation as an ABI violation with a fixed code:

| Limit | Value | Code |
|---|---|---|
| Key length | 1 to 1024 bytes | `invalid-key` |
| Key prefix | not `~` (0x7E) | `reserved-key` |
| Value length | at most 65,536 bytes | `value-too-large` |
| Distinct keys written per invocation | at most 4096 | `write-limit` |
| Writes and effects | only in `apply_message` and `on_effect_result` | `read-only` |
| Effect intent | canonical and valid; scope at most 256 bytes, payload at most 65,536 bytes, whatever the chain's `effects.max-payload-bytes` allows (r4) | `invalid-effect` |
| Effects enabled on the chain | `effects.enabled` | `effects-disabled` |
| Effects | at most 64 per invocation and within the chain's `effects.*` limits | `effect-limit` |
| Hash input | at most 1 MiB | `input-too-large` |
| Log | level 0 to 3, message at most 1024 bytes of UTF-8 | `invalid-log` |

Outputs: `transition-outcome` (`{0:0}` ok, or `{0:1, 1:code}` rejected), at most 4096 bytes;
`verdict` of the same shape; `query-outcome` (`{0:0, 1:payload}` with payload at most 1 MiB, or
`{0:1, 1:"unsupported" / "invalid-request"}`). Codes match `[a-z0-9][a-z0-9._-]{0,63}`.

**Encoding.** RFC 8949 §4.2.1 core deterministic CBOR, restricted to int64 integers, byte strings,
UTF-8 text, arrays, maps with integer or text keys, true, false and null. Maps are integer-keyed;
unknown keys are errors; an optional key is omitted at its default, and present-with-default is an
error. Decoders accept exactly the encoder's bytes, so every value has one encoding. The codec is
the project's own (about 400 lines, no dependency) so that its behaviour is under the project's
control; golden vectors (15 valid, 14 invalid with the expected reason) bind every SDK to it.

Inputs carry the block info (chain id, height, timestamp, L1 slot and hash, previous hash,
proposer), the message (id, topic, sender, sequence, expiry, body, original block index) or the
effect result, and the program config bytes from the descriptor.

**Language bindings.** JavaScript: one ECMAScript script evaluated in a fresh realm per instance;
global functions over `Uint8Array`; a frozen global `yano`; a `Promise` or any non-`Uint8Array`
return is a `bad-return` trap; `Math.random` throws; `Date`, `Intl`, `performance`,
`SharedArrayBuffer`, `Atomics`, `WeakRef` and `FinalizationRegistry` are absent; locale-sensitive
built-ins (`toLocaleLowerCase`, `toLocaleString`, `localeCompare`) use a pinned locale, `en-US`,
never the node's (r2); no I/O, host classes, threads or polyglot access. WebAssembly: exports `memory`, `yano_alloc(len) -> ptr` and
each entry point as `(ptr, len) -> i64` returning `(ptr << 32) | len`; imports only from `yano`,
with exactly the type the host table implies; empty byte strings cross as `(0, 0)` without
`yano_alloc`, a function that returns bytes returns `-1` for absent, and `yano_alloc` returning 0
is a `memory-limit` trap. A load-time gatekeeper allows only an allowlist of instructions (MVP
integer instructions, sign extension, multi-value, bulk memory copy and fill) and only `i32` and
`i64` values, so it rejects floats, SIMD, threads, atomics and shared memory, exception handling,
tail calls, GC and table instructions, multiple memories, a start function, and a memory declared
above the descriptor limit (r3). WASM `unreachable`, where a Rust panic ends, is `guest-error`;
every other interpreter trap is `guest-fault` (r3).

Ed25519 verification, L1 observations, transition kernels, privileged messages and events are not
in v1. Each needs only new entry points or host functions, never an SPI change.

*Rejected:* JSON (no canonical form, and number handling differs between engines); an existing
CBOR library (common decoders accept non-canonical input, so two SDKs could accept different byte
sets for the same value; a strict decoder of our own makes "accepted" mean the same in every
language); writes returned in the output instead of through host functions (no read-your-writes
inside an invocation, and the output size grows with the writes).

### D4. One invocation per message, one instance per block; failures are isolated

For each block the adapter calls `on_effect_result` for each committed effect result, in Yano's
delivery order, then `apply_message` for each message whose topic does not start with `~`, in
block order. Writes of a committed invocation are visible to later invocations in the block.

**Instance scope (r5, resolves Q1).** The block's transitions share one instance. The adapter
creates it at the block's first transition and creates a new one after every transition whose
outcome is not `transition-ok`. So guest memory carries only between committed transitions of one
block: never across blocks, and a discarded transition leaves nothing behind, not even in guest
memory. `validate` and `query` each run on a fresh instance. This is an ABI rule (guest ABI
section 2), the same for every runtime, so the descriptor gains no field; a different scope would
need a new ABI version. Guests whose allocator never frees must reset it between invocations; the
Rust SDK's bump heap starts again after every entry point, or a long block would exhaust memory for
its later messages (M3 test: without the reset, message 86 of 400 messages of 60 KB fails under a
16 MiB limit).

| Outcome | Writes and effects | Receipt kind, code |
|---|---|---|
| `transition-ok` | committed | none |
| `transition-rejected` | discarded | 1 rejected, the guest's code |
| Output not a canonical `transition-outcome` | discarded | 5 ABI violation, `bad-output` |
| Trapped | discarded | 2 trapped, the trap code: `guest-error` (an unhandled guest error: a JS `throw`, a WASM `unreachable`), `guest-fault` (a machine fault), `memory-limit`, `call-depth` or `bad-return` (r3: the TCK and the SPI disagreed on `unreachable`) |
| Compute exhausted | discarded | 3 out of compute, `compute` |
| Host fuel exhausted | discarded | 4 out of host fuel, `host-fuel` |
| Host function rejected a call | discarded | 5 ABI violation, the host's code |
| *(withdrawn in r11)* Not run: the block's budget is spent (D5a, descriptor version 2) | none; the guest is not invoked and the instance is untouched | 6 not run, `block-budget` |
| Non-deterministic engine failure | the block is not applied; the node stops | none |

Every outcome but the last is a deterministic function of program, input, budgets and state.

*Rejected:* one invocation per block, where any sender could make a whole block fail; a
long-lived instance per chain, where guest memory becomes hidden state that a restarting node
cannot rebuild; and a fresh instance per invocation (the r1 to r4 rule), which is the strictest
isolation but costs about 6 times as much on GraalJS: M2 measured 21.9 ms for a 200-message block
with an instance per invocation and 3.4 ms with one instance per block (Oracle GraalVM, p50). A
per-block instance is restart-safe because every block starts from a fresh instance and committed
state, and deterministic because the outcomes that replace it are.

### D5. Two budgets per invocation; usage is not consensus data

**Compute** is in the pinned runtime's own unit, and the runtime stops the guest at exactly the
budget. **Host fuel** is in ABI units (D3), identical for every runtime. Budgets are set separately
for transitions, `validate` and `query`.

How much compute a guest used is not portable: GraalJS can report only exhaustion, not statements
used. So receipts record the kind of failure, never the amount used, and no consensus data depends
on usage.

**The budgets are a fuse, not pricing (r11).** The program is trusted (§3), so the budgets do not
defend the chain against its author. They turn a program bug that would never end into one
deterministic failed message (or a failed `validate` or `query`) instead of a halted chain or a
held node thread, and they bound the cost of a bug a sender can trigger: a block costs at most its
transitions times the transition budget, where a block has at most `block.max-messages` messages
plus the effect results the effect settings allow (D8). Members choose these in genesis. The
intended tooling default for transition compute is 5,000,000 (r10). With Yano's default of 5,000
messages, a block of messages that all hit that budget takes about 6 minutes of compute at the M5 devnet's
rate of about 0.015 s per million compute units (an estimate); a chain that wants a smaller worst
case lowers either. The incubator's version 1 descriptor tooling still writes 50,000,000 (about an
hour for such a block); the 5,000,000 default exists only in its version 2 tooling, so it must be
moved to version 1 before descriptors are generated for real chains (r11). The budgets do not
bound guest heap: on a runtime without a deterministic memory limit (GraalJS) an allocation bug
stops the node instead (D7, R1).

*Rejected:* wall-clock timeouts on the consensus path (non-deterministic); a single budget with the
runtime converting host work into its own units (neither engine can add work to its own meter
portably; Phase 0 showed 1,000 host calls cost only 12,016 WASM instructions).

### D5a. Per-block budgets (added in r10, withdrawn in r11)

**Withdrawn in r11 by the maintainer (Q8).** The program is now trusted like a Java state machine
plugin (§3), so a block is bounded the way a Java machine's block is: by the program's own per-message
bounds, with the per-invocation budgets as a fuse (D5). Per-block budgets were never part of a
yano-x release. Their price was high for that model: charging whole budgets capped every block at
about 100 transitions however cheap they were, and they added a descriptor version, a receipt kind
and a prefix rule. Descriptor version 2, key 10, receipt kind 6 and I20 are withdrawn with them; the
lower default transition compute (5,000,000) stays the intended default and moves to the version 1
tooling (D5). The r10 text below is kept as the
record.

D5 bounds each invocation, but until r10 nothing bounded a block. A block holds up to Yano's
`maxBlockMessages` (5,000 by default) messages, and each may run to its whole budget. The M5
hostile devnet measured about 0.7 s per message that spins to the then-default budget of 50,000,000
compute units, on either runtime. So one block of such messages would take about an hour on every
member. Any sender the topic registry admits can send them, and `validate` does not help, because
the program decides what it admits.

**Rule.** Descriptor version 2 adds block budgets: block compute and block host fuel (D6, key 10).
The adapter charges every transition of a block its whole transition budgets, compute and host
fuel, before it runs. It charges effect results first, then messages, in block order (D4).

- A message whose charge would take the block's total over either block budget is not run. It gets
  receipt kind 6, `block-budget`, and leaves no writes and no effects. The guest is not invoked and
  the block's instance is untouched. Every later message of the block gets the same receipt, so the
  messages that run are always a prefix of the block's messages. A sender may submit the message
  again.
- Effect results always run, and they are charged. Refusing one would lose a result the chain has
  already committed to. Their number per block is bounded by the effect settings (D8).
- Each block budget must be at least the matching transition budget, or no message could run. The
  decoder rejects a descriptor that breaks this.
- A version 1 descriptor (no key 10) still decodes and has no block bound. The adapter warns at
  start-up and reports `blockBudget: none` in its status. The tooling writes version 2.

**Charging budgets, not usage.** Usage is not portable (D5), so it cannot decide which messages run.
The price is that a block runs at most `min(block compute / transition compute, block host fuel /
transition host fuel)` transitions, however cheap they are. The tooling's defaults therefore change
together:

| Budget | Before r10 | r10 default |
|---|---|---|
| Transition compute | 50,000,000 | 5,000,000 (what the conformance examples have always run under) |
| Transition host fuel | 1,000,000 | 1,000,000 |
| Block compute | none | 500,000,000 |
| Block host fuel | none | 100,000,000 |

So a block runs at most 100 transitions. At the measured rate of about 0.015 s per million compute
units, a block of messages that all spin to their budget then takes about 7 s (an estimate from the
M5 devnet; measured with the new defaults in §10: about 8 s). Chains that need more throughput raise both
budgets, and the worst case grows with the block compute budget.

*Rejected:* charging usage (not portable; GraalJS reports only exhaustion, D5). Carrying messages
that did not run over to the next block: Yano makes blocks only when messages arrive, so a carried
queue might never drain, and the queue would be state the guest cannot see. A wall-clock block
deadline (not deterministic). Lower per-message budgets alone: the worst case still grows with
`maxBlockMessages`. Proposer-side packing, so an honest proposer never puts more messages in a block
than its budget runs, is a later improvement: senders would then not lose messages to
`block-budget`. It needs a framework hook, and it cannot replace this rule, because the rule bounds
execution whatever the proposer includes.

### D6. Everything consensus-relevant is pinned in genesis

The execution descriptor is canonical CBOR in the chain settings
(`machines.execution.descriptor-cbor-hex`):

| Key | Field |
|---|---|
| 0 | descriptor version (1; version 2 of r10 is withdrawn in r11) |
| 1 | runtime id (`graaljs`, `chicory`) |
| 2 | engine fingerprint: blake2b-256 of the canonical CBOR map of the runtime's fingerprint components |
| 3 | program media type (`text/javascript`, `application/wasm`) |
| 4 | program digest: blake2b-256 of the program bytes |
| 5 | ABI version |
| 6 | budgets: compute and host fuel for transitions, `validate` and `query` |
| 7 | guest memory limit in bytes, for runtimes that enforce one |
| 8 | program config bytes, passed to every entry point |
| 9 | whether receipts are written |
| 10 | *(withdrawn in r11)* block budgets: block compute and block host fuel (version 2 only; D5a) |

Fingerprint components must include the runtime id, engine version, metering unit, and every
option or internal limit that can change a result (for example a call-depth limit). The engine
version must come from the engine's own jars, and the runtime must refuse to open with any version
but the one it was verified against. An engine's version API is not enough: on a stock JDK GraalJS's
`Engine.getVersion()` returns `Development Build` for every release, and only Oracle GraalVM
reports `25.0.2`. So until r3 the GraalJS fingerprint pinned nothing on stock JDKs and differed
between JDKs (found in M3). At startup the
adapter recomputes the fingerprint from the installed runtime, hashes the program (from
`program-path` or `program-hex`) and refuses to start if either differs from the descriptor, or if
the runtime reports `UNAVAILABLE` (or `DEGRADED` without the node-local `allow-degraded`).

`RuntimeOptions` (`machines.execution.runtime-options.*`) are node-local and may tune performance
only, never semantics.

*Consequence:* upgrading the engine (for example GraalJS 25.0.2 to a later release) changes the
fingerprint, so it is a chain upgrade. A height-gated schedule for descriptors is needed before
graduation (Q5, decided in r7: it is an M5 gate).

*Rejected:* pinning only a runtime name and version string (misses semantic options and internal
limits); a program referenced by URL (fetch is not deterministic; the digest is what matters).

### D7. Engine failures stop the node; they never become results

JVM stack overflow, heap exhaustion and engine bugs depend on the node, not on the inputs. A
runtime throws `ExecutionEngineException` for them, and the adapter lets it fail the block, which
stops the chain role under the CONSENSUS trust tier of ADR-011. Turning such a failure into a
discarded transition would let nodes with different stack sizes or heaps compute different roots.

Because of this rule, a runtime must bound recursion itself (I11): otherwise one deeply recursive
message stops every node. The TCK runs the same recursion on 512 KiB, 4 MiB and 64 MiB thread
stacks and requires the same deterministic result on all three.

### D8. Effects go through the host, under mirrored limits

`effect_emit` records an intent. The adapter emits it through `AppEffectEmitter` only if the
invocation commits, and sets the effect's source message id itself (the current message in
`apply_message`, none in `on_effect_result`); the guest cannot set it. An intent without a
finality gate gets the chain's default gate.

`FxKernel` throws `EffectLimitExceededException` at `emit`, possibly after earlier effects of the
same call are already in. So the host session checks the chain's `effects.*` settings first
(`effects.max-per-block` 256, `effects.max-payload-bytes` 16384, `effects.max-expiry-blocks`
100000 and `effects.result-window-blocks` 100000 by default) and turns a violation into a discarded transition. An `emit` failure after that check
means host and framework disagree, and the block fails as a whole (D7).

### D9. Receipts under `~exec/`; guests may not write any `~` key

When the descriptor enables receipts, a discarded transition writes
`receipt = {0: 1, 1: height, 2: kind 1..5, 3: code}` (kind 6, `block-budget`, was added in r10 and
withdrawn in r11 with D5a) at `~exec/r/<message id>` (for
`apply_message`) or `~exec/fx/<blake2b-256 effect id hash>` (for `on_effect_result`). Guests are
forbidden every key that starts with `~`. Today only `~fx/` is reserved in the trie
(`FxKeys.RESERVED_PREFIX`); `~exec/` is reserved next to it at promotion, in M4 (Q3, decided in
r7). In M4 the reservation is an API declaration (`ExecutionKeys` in `framework/api`), not a
writer-level block like `~fx/`: the execution state machine is the chain's application machine and
the only writer of receipts, so a writer block would refuse its own receipts (r9). Receipts are on by default (the descriptor tooling sets them) and are not pruned in v1 (Q2,
decided in r7); pruning needs a deterministic rule and belongs with snapshot work.

*Rejected:* no receipts at all (a sender cannot learn why a message had no effect without trusting
one node's logs); receipts with compute used (not portable, D5).

### D10. Admission and query are read-only and fail closed

`validateForBlock` calls `validate` in read-only mode against committed state. Anything other than
a canonical accept, including traps and exhaustion, rejects with `AdmissionResult.reject`, using
the guest's code or `execution-<outcome>`. Admission is advisory: the transition still runs in the
block. `query` maps the guest's error to `AppQueryException` `UNSUPPORTED` or `INVALID_REQUEST`.
Neither may write or emit (`read-only` violation).

### D11. The TCK is the conformance gate for a runtime

A runtime is conformant when it passes the TCK and Yano's `StateMachineConformance` through the
adapter. The TCK drives the runtime with the same host session class the adapter uses in a node.
The runtime author writes 16 programs in the guest language with normative behaviour (counter,
effects, echo, reject, trap after write, spin, host flood, catch host abort, oversize value,
reserved key, write in validate, deep recursion, missing export, unknown import, static state,
environment probe), plus a 17th, a memory hog, when the runtime claims `DETERMINISTIC_LIMIT` (r3). The 26 checks cover descriptor validity and stability, readiness, load
validation, byte transparency, exact outputs, exact exhaustion of both budgets (host fuel aborts on
exactly call `floor(100000 / 101) + 1` for a 100,000 budget), a meter that restarts for every
invocation of an instance, uncatchable aborts, ABI violations, recursion on three stack sizes,
memory bounds (for a `DETERMINISTIC_LIMIT` runtime, memory must stop growing at exactly the limit
in every instance, r3), instance isolation, environment stability across instances, time, runtime opens and
JVM default locale and time zone (the second open runs under `tr-TR` and `Asia/Kolkata`), a
120-message determinism corpus and eight concurrent threads.

A result is PASS, WARN or FAIL. WARN marks a known, documented gap: `memory.bounded` for runtimes
with `NOT_ENFORCED` memory, and `load.unknown-import` for dynamic languages that cannot declare
imports (an unknown host function then traps as a guest error when called).

The TCK also tests itself: a guest that leaks `System.nanoTime`, a runtime without a depth limit,
a non-canonical output, a meter that does not restart, and (r3) a Chicory runtime that gives guests
twice the configured memory each fail exactly the intended check.

### D12. Two runtimes before promotion

GraalJS is the first runtime (M2) and Chicory the second (M3). M3 must not change the SPI without
re-running the GraalJS TCK, and the same example programs written in JavaScript and Rust must give
identical roots for the same message log. The SPI is promoted only after both pass (M4). Both
passed in M3 without an SPI change; the two TCK changes M3 made were re-run on GraalJS (r3).

*Rejected:* promote after GraalJS alone (the abstraction would encode GraalJS's shape; Phase 0
already found three places where the engines differ).

### D13. Incubate outside yano-x; promote by contribution kind

During incubation the modules (`execution-spi`, `guest-abi`, `tck`, `adapter`, the runtimes, guest
SDKs and examples) live in `bloxbean/yano-x-executors` and build only against published yano-x
artifacts, like an outside developer. If the design needs a host change, it shows up as a specific
yano-x PR.

At promotion (M4):

- The SPI and the ABI contracts move into yano-x, the SPI under `framework/api`.
- A new `execution-runtime` contribution kind, trust tier CONSENSUS, is declared in
  `framework/api`'s `META-INF/yano/contribution-kinds/org.yanoproject.x.framework.api.json` and
  bound in `framework/host-adapter` (`AppLedgerKindBindings`). This is a yano-x change, not a Yano
  core change.
- The adapter resolves runtimes through a bridge like `AuthenticatedMapValidatorResolver`, with
  the engine fingerprint as the pinned digest, instead of `ServiceLoader` in its own class loader.
- The adapter moves to `state-machines/`, the guest SDKs to `sdk/`, the TCK next to
  `StateMachineConformance`.
- The incubator keeps only the runtimes, guest SDKs and examples.

*As implemented in M4 (#108, r9):*

- The SPI is `org.yanoproject.x.framework.api.execution` in `framework/api`, with
  `ExecutionRuntimeResolver` on `AppStateMachineContext`. The kind requires a manifest.
- `CatalogExecutionRuntimeResolver` (`framework/core`) resolves a runtime only from a manifested
  bundle in `yano.plugins.allow-list`, as for authenticated-map validators. The fingerprint is the
  genesis pin, but only an open runtime reports it, so the state machine checks it right after
  `open` and before any execution. A non-empty allow-list selects only the listed bundles, so an
  operator lists every bundle the node uses.
- The host facades run every factory, runtime, program and instance call under the bundle's
  callback scope, copy inputs, close through cleanup, and pass `ExecutionEngineException`,
  `ProgramRejectedException` and results unchanged.
- Modules: `state-machines/execution` (`yano-x-execution`, bundle `org.yanoproject.x.execution`, in
  the default distribution), `state-machines/execution-abi`, `sdk/execution-tck` (with the reference
  runtime; `StateMachineConformance` stays in `framework/core`, which must not depend on JUnit), and
  `fixtures/execution-runtime-conformance`.
- The guest SDKs stay in the incubator with the runtimes that test them, which resolves the two
  places this decision listed them. The incubator mirrors the ABI's CDDL and vectors and checks the
  mirror byte for byte.

*Rejected:* experimental modules inside yano-x (the ZK precedent); a runtime registry outside the
plugin catalog (ADR-011 requires every optional behaviour to cross the catalog boundary; AGENTS.md
forbids raw `ServiceLoader` activation in yano-x).

### D14. GraalJS runtime requirements (M2)

- `SandboxPolicy.CONSTRAINED`, no host class lookup, I/O, threads, native or polyglot access; the
  prelude of D3 removes ambient nondeterminism.
- `js.locale=en-US` and `js.ecmascript-version=2024`, both fingerprint components. Without the
  locale option, GraalJS uses the JVM default locale even with `Intl` removed: on a `tr-TR` JVM
  `'I'.toLocaleLowerCase()` gives a dotless `ı` and `toLocaleString()` gives `1.234.567,891`
  (measured, r2).
- Compute is a statement limit, which Phase 0 showed deterministic across JIT, interpreter and
  JVMs for a pinned GraalJS version. The GraalJS version is a fingerprint component. The limit's
  source filter counts every non-internal source, so code from `eval` and `new Function` is
  metered too; GraalJS allows only one filter per engine.
- `readiness(CONSENSUS)` is `DEGRADED` on interpreter-only Truffle (about 70 times slower). A stock
  JDK gets the optimizing runtime with `-XX:+UnlockExperimentalVMOptions -XX:+EnableJVMCI
  --upgrade-module-path=<Graal compiler jars>` through `JAVA_OPTS`, which `yano.sh` and the Docker
  entrypoint already honour.
- A deterministic call-depth limit of its own, in the fingerprint. GraalJS turns Java stack
  overflow into a JS `RangeError` at a depth that depends on stack size and compilation, which
  fails `recursion.deterministic`. M2 uses a Truffle instrument that cancels the context, which
  guest code cannot catch, at 2,000 guest frames (r2).
- Native recursion inside built-ins (for example `String()` of a deeply nested array) has no guest
  frames. In M2 it overflowed a 16 MiB stack on a cold run but not after JIT warm-up. GraalJS
  converts the `StackOverflowError` into a catchable `RangeError` that keeps it as its Java cause,
  which guests cannot forge. The instrument records it as it passes any guest statement, and the
  invocation becomes an engine failure (D7) even if the guest catches it (r2).
- Guest code runs only on runtime-owned threads with a fixed large stack (256 MiB). On a 512 KiB
  caller thread, a stack overflow inside Truffle's class initialisation broke the engine for the
  whole JVM (r2).
- Host aborts close the context from inside the host call. A host exception would be catchable by
  the guest; a cancellation is not (r2).
- The engine version comes from the jars (D6, r3). Polyglot and Truffle record theirs in
  `META-INF/graalvm/*/version`; GraalJS only in its jar manifest, which a shaded plugin bundle
  drops, so the bundle copies it into `META-INF/graalvm/org.graalvm.js/version`. A bundle build
  must also merge `META-INF/services` files itself: Shadow 9 with `zipTree` inputs kept only the
  first copy, which dropped TRegex's language provider (JavaScript regular expressions) in M3
  (r3).
- `MemoryModel.NOT_ENFORCED`: GraalJS cannot bound guest heap under `CONSTRAINED`. A guest can
  exhaust the node heap. That is an engine failure (D7), so the node stops rather than diverges,
  but it is a denial of service by a program author (R1). **Accepted in r7:** GraalJS is for
  programs whose authors the chain's members trust (they pin the program in genesis); programs
  from authors who are not trusted run on Chicory, whose bound is exact (I18). From r11 every
  program is trusted (§3), so this is the members' choice: Chicory where an exact memory bound
  matters.

### D15. Chicory runtime requirements (M3)

As built and measured in M3 (r3):

- The load-time gatekeeper of D3 is an allowlist, so an instruction a later Chicory version adds
  is rejected until someone allows it. Its SHA-256 is a fingerprint component. A module is also
  instantiated once at load, so segments that do not fit are rejected at load and do not trap
  later. A module with 200,000 nested blocks loads without stack trouble (the parser is iterative).
- Fuel through the interpreter's `ExecutionListener`, one unit per executed instruction, exact
  (a function `i64.const 0` costs 2 including its `end`; a budget one short stops at exactly the
  budget). The `yano_alloc` calls the host makes during an invocation count too. AOT is not used
  for metered execution until modules are instrumented with gas at basic-block boundaries (Parity
  `wasm-instrument` or NEAR `finite-wasm` style), which is M5 work.
- A deterministic call-depth limit of 10,000 interpreter frames, enforced in a subclass of
  Chicory's `InterpreterMachine`, through which every call passes. Chicory recurses on the Java
  stack for each call (about 1,200 to 1,500 frames per MiB of stack, measured), and turns
  `StackOverflowError` into a catchable "call stack exhausted" at a depth set by the thread. Guests
  run on runtime-owned threads with at least 64 MiB of stack, which holds about 75,000 frames.
- `MemoryModel.DETERMINISTIC_LIMIT`: linear memory is capped at the descriptor limit, or at the
  module's declared maximum if lower; `memory.grow` past it returns -1.
- Host aborts are plain Java exceptions, which WebAssembly cannot catch, and the gatekeeper
  rejects exception handling altogether.
- The Chicory version is read from its jar and required (D6).

### D16. CONSENSUS profile only

Only the CONSENSUS profile is built. `OBSERVER` and `EFFECT` remain reserved names in
`ExecutionProfile` so that a later ADR can add them without an SPI break. External data still
enters only through Yano's authenticated observation protocol, never through a guest.

## 6. Invariants

Each invariant names the decisions it constrains and the check that tests it (TCK check names, or
adapter tests in the incubator).

| ID | Invariant | Decisions | Test |
|---|---|---|---|
| I1 | An invocation's result depends only on program digest, engine fingerprint, input, budgets and the host-call results. | D2, D6 | `determinism.corpus`, `concurrency.instances`, `environment.stable` |
| I2 | A guest stops at exactly its compute budget, with or without JIT and on any JVM. | D5 | `compute.exhaustion` (three repeats) |
| I3 | Host fuel is charged before a call takes effect, identically for every runtime, and exhaustion happens on the same call. | D3, D5 | `host.fuel-exhaustion`; `HostSessionV1Test` |
| I4 | A host abort ends the invocation even if the guest caught it. | D2, D3 | `host.abort-uncatchable` |
| I5 | A failed invocation leaves no writes and no effects, except its receipt when receipts are on. | D4, D9 | `trap.guest-error`, `transition.reject`; adapter isolation and receipts tests |
| I6 | The adapter refuses to start on a fingerprint or digest mismatch, or an `UNAVAILABLE` runtime. | D6 | adapter pinning tests |
| I7 | A non-deterministic engine failure never becomes a result. | D7 | `recursion.deterministic` (engine failure on every stack size also fails) |
| I8 | Node-local options and JVM settings never change a result. | D6 | `descriptor.stable`; `recursion.deterministic` across stack sizes |
| I9 | Guests cannot write any `~` key and cannot set an effect's source message id. | D8, D9 | `host.reserved-key`; adapter effects test |
| I10 | Every decoder accepts exactly the canonical encoding of a value. | D3 | golden vectors (14 invalid inputs), 2,000 random round trips, rejection tests |
| I11 | Recursion is bounded deterministically by the runtime. | D2, D7, D14 | `recursion.deterministic` on 512 KiB, 4 MiB, 64 MiB stacks |
| I12 | `validate` and `query` never write or emit, and `validate` fails closed. | D10 | `host.read-only`; adapter admission and query tests |
| I13 | Within a block, an invocation sees the writes of earlier committed invocations; a retried block sees none of its failed attempt. | D4 | adapter read-your-writes and retried-block tests |
| I14 | New instances share no guest state. | D2, D4 | `isolation.instances` |
| I15 | No result depends on the node's environment: clock, randomness, JVM default locale or time zone (added in r2). | D3, D14 | `environment.stable` (second runtime under `tr-TR` and `Asia/Kolkata`); GraalJS cross-locale test |
| I16 | Every invocation of an instance gets the instance's whole compute budget (added in r2). | D2, D5 | `compute.per-invocation`, with a broken-runtime self-test |
| I17 | The same engine has the same fingerprint on every JDK (added in r3). | D6, D14, D15 | runtime version tests; fingerprints probed on Liberica, Temurin and Oracle GraalVM; the two-node devnet on two JDKs |
| I18 | A runtime that claims `DETERMINISTIC_LIMIT` stops guest memory at exactly the limit (added in r3). | D2, D15 | `memory.bounded` with the memory hog, with a broken-runtime self-test |
| I19 | Guest memory carries between the committed transitions of one block and nowhere else: a new instance at every block and after every transition that is not `transition-ok`; `validate` and `query` on fresh instances (added in r5). | D4 | `isolation.instances` (runtimes keep memory within an instance); adapter `transitionsOfABlockShareOneInstanceUntilOneIsNotOk`; `InstanceScopeConformanceTest` on three runtimes; devnet `scope_scenario.py` |
| I20 | *(withdrawn in r11 with D5a)* A block runs a prefix of its messages whose summed transition budgets fit the block budgets; every later message gets a `block-budget` receipt and is never invoked. Effect results always run and are charged first (added in r10). | D4, D5a | adapter `blockComputeBudgetRunsAPrefixOfTheBlock`, `blockHostFuelBudgetBoundsTheBlockToo`, `effectResultsAlwaysRunAndAreCharged`, `retriedBlockGetsTheWholeBlockBudgetAgain`; `HostileConformanceTest` block-budget cases on both runtimes; devnet `hostile_scenario.py budget` |

## 7. Findings about the Yano API

Found while building the adapter. None blocks incubation; all affect promotion.

1. **`AppStateWriter` has no read-your-writes.** It shows committed state only, so the adapter keeps
   a block overlay. The overlay must be cleared when `apply` ends and when a callback throws, or a
   retried block reads its own failed attempt. A test covers this, and a mutation check showed the
   test fails without the reset.
2. **`AppEffectEmitter.pendingCount()` counts open CHAIN effects, not effects emitted this block.**
   The adapter tracks per-block emission itself. In a composite chain several components share the
   block's budget, which the adapter cannot see (Q4). Decided in r7: standalone chains only in v1.
   The framework enforces it already: Yano X's declarative composite accepts only components with
   a transition kernel, and the adapter offers none (Q7; adapter test
   `offersNoTransitionKernelSoCompositesRefuseIt`). The binding IR already declares
   `maxEffectsPerBlock` per component, the budget to hand a kernel if Q7 is revisited.
3. **Effect limits must be mirrored** (D8), because `FxKernel` throws at `emit`.
4. **Only `~fx/` is reserved in the trie** (Q3).
5. **`validate` reasons.** A guest's rejection code becomes the admission reason. Yano already
   bounds what remote callers see, and codes are restricted to `[a-z0-9][a-z0-9._-]{0,63}`, so a
   guest cannot leak free text.

## 8. Compatibility

- **During incubation:** no change to yano-x wire formats, storage, APIs or builds.
- **State:** an execution-backed chain writes guest keys (never starting with `~`) and receipts
  under `~exec/`. The keyspace layout is the guest's.
- **Settings:** `machines.execution.descriptor-cbor-hex`, `program-path` or `program-hex`,
  `runtime-options.*` (node-local), `allow-degraded` (node-local). The `effects.*` settings are
  read, not changed.
- **ABI versioning:** the host table is append-only. A new entry point, host function or field
  needs a new ABI version; a v1 decoder rejects unknown keys. A runtime declares the ABI versions it
  supports.
- **Descriptor version 2** (r10) added key 10, block budgets, and receipt kind 6. Withdrawn in r11
  with D5a before any release: the descriptor stays at version 1, receipts have kinds 1..5, and the
  guest ABI does not change.
- **Engine upgrades** change the fingerprint and are chain upgrades until a descriptor schedule
  exists (Q5).
- **Java packages:** `org.yanoproject.x.executors.*` during incubation. At promotion the SPI moved to
  `org.yanoproject.x.framework.api.execution`; the ABI, TCK and state machine moved to
  `org.yanoproject.x.execution.*`, because yano-x lets only framework modules define
  `org.yanoproject.x.framework.*` packages (`verifyFrameworkPackageOwnership`), as for
  `org.yanoproject.x.stdlib` (r9). The framework is prerelease, so this is an intentional break
  without forwarding classes, as in ADR-057.
- **Plugin manifest:** M4 adds one contribution kind to the framework's kind descriptor.

## 9. Milestones

| ID | Work | Entry gate | Exit criteria |
|---|---|---|---|
| M0 | Phase 0 spikes | — | Done (`9d0a8ba`): §1.1 |
| M1 | Phase 1: ABI v1, SPI, TCK, adapter draft | M0 | Done (`f578f94`): build passes; TCK passes on the reference runtime with only `memory.bounded` as WARN; broken runtimes fail the intended checks; adapter conformance roots equal a Java machine |
| M2 | GraalJS runtime, JS SDK, counter and escrow examples | this ADR reviewed (Proposed is enough to start incubator work) | Done (`da9b093`, `ce0a7cf`, devnet `fc7d31f`; Q1 in `09969a6`): TCK passes (WARN only `memory.bounded`, `load.unknown-import`), I1–I17 and I19; `StateMachineConformance` passes with roots identical across two class loaders and a restart; two-node devnet agrees on roots; per-invocation vs per-block instance measured and decided (Q1) |
| M3 | Chicory runtime, gatekeeper, Rust SDK, the same examples in Rust | M2 | Done (`5ef2c58`, devnet `fc7d31f`): TCK passes with no WARN; Rust escrow on Chicory and JS escrow on GraalJS give identical roots for one message log; no SPI change (the TCK changes were re-run on GraalJS); I18 |
| M4 | Promotion into yano-x (D13) | M3; this ADR Accepted (2026-11-22); Q3–Q6 decided (done in r7) | yano-x `check` passes with the new kind; catalog-loaded runtime passes the TCK; `~exec/` reserved if decided. Implemented in #108 (r9): yano-x gates pass; the reference runtime (fixture) and the GraalJS and Chicory bundles pass the TCK through the directory catalog, with the same roots as direct; two-node devnet agrees, also after a restart; `~exec/` reserved by `ExecutionKeys` |
| M5 | Graduation: AOT with injected gas, performance budgets, hostile multi-node tests, descriptor schedule (Q5), security review | M4 | Considered for a yano-x plugin pack in a later ADR. Done so far (r10): hostile multi-node tests (§10). Per-block budgets (D5a, I20) were built on top of #108 in r10 and withdrawn in r11. Open: AOT with injected gas, the descriptor schedule, the security review |

## 10. Verification and test vectors

Values derived from the code under test prove little on their own, so verification leans on
independent evidence:

- **Golden vectors.** `spec/vectors/abi-v1.json` is generated by the Java reference codec. In M2
  and M3 two independently written codecs checked every vector (r3). The Rust SDK, written from
  RFC 8949 and the CDDL, decodes and re-encodes all 15 valid vectors byte for byte, generically and
  as typed records, and rejects all 14 invalid ones with the expected code. The JS SDK, run on
  GraalJS, does the same for the valid vectors and the 9 CBOR-level invalid ones; the other 5 are
  outputs and effect intents, which guests only produce and the host checks.
- **CDDL.** Done (r4): `spec/tools/check_cddl.py` validates every vector against the CDDL with
  cddl-rs 0.10.7, which shares no code with the three codecs. All 15 valid vectors match; all 9
  `schema` and `unsupported-type` vectors and 6 mutation controls do not. The 5 encoding-level
  vectors are out of CDDL's scope (it describes values, not bytes). The first run found that two
  `effect-intent` rules lived only in comments (now in the schema) and that cddl-rs does not anchor
  `.regexp` as RFC 8610 §3.8.3 (XSD) requires (the script anchors patterns). Comparing the CDDL with
  the reference host found two undocumented caps, effect scope 256 bytes and payload 65,536 bytes,
  which would have given a host written from the spec different receipts on a chain with a larger
  `effects.max-payload-bytes`; both are now ABI v1 rules.
- **Differential runs.** Same message log through the JS program, the Rust program and a plain Java
  machine; roots must be identical at every height (M2, M3). Done (r3): the JS and Rust counters
  each match a plain Java counter, and the Rust escrow on Chicory matches the JS escrow on GraalJS,
  at every height.
- **Hostile corpus.** The TCK programs spin, flood host calls, catch aborts, recurse without limit,
  write reserved keys and oversize values, and probe the environment.
- **Negative TCK self-tests.** Broken runtimes must fail; a TCK that passes everything proves
  nothing.
- **Cross-JVM and cross-stack.** Metering and recursion are checked on Oracle GraalVM and a stock
  JDK, with and without the optimizing runtime, and on three stack sizes.
- **Multi-node.** A two-node devnet ran in M3 (r3): a JVM distribution from yano-x `main`, members
  on Oracle GraalVM and on Liberica, a JS escrow chain on GraalJS and a Rust escrow chain on
  Chicory. Roots agree, escrow state is byte-identical across nodes and runtimes, and the chain
  still agrees after a member restart.
- **Hostile multi-node (M5, r10).** A hostile program in JavaScript and in Rust picks a misbehaviour
  from the first byte of each message: reject, trap after a write, unbounded recursion, spin,
  host-call flood, oversize value, reserved key, garbage output, memory growth. Under Yano's
  conformance harness each runtime is deterministic over three replays including a restart, no
  misbehaving write survives, and only committed messages count. On a two-node devnet (alice on
  Oracle GraalVM, bob on Liberica with GraalJS interpreter-only) every misbehaviour gives the same
  receipt on both members, and the codes are identical between GraalJS and Chicory. Mixed bursts and
  a restart pass, and neighbouring escrow chains are unaffected. That run found the unbounded block
  (D5a). With version 2 descriptors and the r10 defaults, a flood of 250 messages, nine in ten
  spinning to their budget, ran at most 100 messages per block on both chains. The rest got
  `block-budget` receipts, identical on both members, and only the counts that ran were counted. A
  full block of 100 took 7.8 to 8.0 s from submission to final on either runtime, also after
  restarting bob. Before r10, 50 spinning messages took 36.6 s (Chicory) and 37.4 s (GraalJS). The
  conformance harness checks the same rule on both runtimes: with a budget of 8 transitions, blocks
  of 30 messages run exactly their first 8, on every replay. Incubator branches `m5-hostile` and
  `m5-block-budget`. D5a was withdrawn in r11; these block-budget results are kept as the record,
  and the per-invocation results still hold.

Passing tests are not a security review. M5 includes one before any plugin-pack release.

## 11. Risks

| ID | Risk | Mitigation |
|---|---|---|
| R1 | GraalJS guest exhausts the node heap (D14). | Node stops instead of diverging (D7); documented WARN; program authors are chain members; Chicory has an exact bound (I18). Investigated in r6: no deterministic heap bound exists for GraalJS. `js-community` has no `sandbox.MaxHeapMemory`. The Oracle edition (`truffle-enterprise`, GFTC licence) enforces it on Oracle GraalVM, but where it stops varies between runs (26,780 to 39,800 arrays under 64 MB in five runs), and it is unsupported without the Graal compiler. So it could only be a node-local safety net that turns heap exhaustion into an engine failure. It cannot become a consensus limit. **Accepted by the maintainer in r7:** GraalJS for programs whose authors are trusted, Chicory where they are not (D14). From r11 every program must be trusted on either runtime (§3). An allocation bug that a sender can trigger can stop any GraalJS node whose heap it exhausts, and so halt the chain, until the program is fixed; the per-invocation budgets do not prevent it; Chicory is the choice where that matters. |
| R2 | GraalJS statement counts change between releases. | Engine version in the fingerprint; upgrade is a chain upgrade (Q5). |
| R3 | Chicory `ExecutionListener` is marked experimental and unsupported. | Pin Chicory; gas instrumentation (M5) removes the dependency. |
| R4 | Interpreter-only Truffle is about 70 times slower. | `DEGRADED` readiness refuses CONSENSUS unless `allow-degraded`; documented JVMCI flags. |
| R5 | Per-invocation instances cost about 0.11 ms each (110 µs per message in M2). | Resolved by D4 (r5): one instance per block, about 6 times cheaper; parsed program source is shared through one GraalJS `Engine`. A block whose messages keep failing still pays for a new instance after each failure. |
| R9 | The Chicory interpreter is slow: about 413 µs and 32,800 instructions for a counter message, mostly the Rust SDK's generic CBOR decoding (r3). | A borrowing decoder in the SDK; AOT with injected gas (M5, about 25 times faster in Phase 0). |
| R10 | Plugin packaging silently drops what a runtime needs: shaded jars lose service files and jar manifests (r3). | The bundle build merges service files itself and copies the GraalJS version; the runtimes refuse to open if a version they need is missing, so a broken bundle fails closed at start-up. |
| R6 | 35 MB GraalJS bundle. | Never in yano-x Central; separate plugin pack after graduation. |
| R7 | A runtime bug passes the TCK and diverges in production. | Two independent runtimes, differential examples, pinned fingerprints, multi-node tests (M5). |
| R11 | (r11; replaces the r10 risk, which was about D5a.) A program bug that a sender can trigger, such as a loop over sender-controlled input, lets that sender fill blocks with messages that each run to the transition budget, so a block takes up to its transitions (`block.max-messages` messages plus the effect results the effect settings allow) times the transition budget (about 6 minutes of compute for the messages with the intended defaults, D5) until the program is fixed. The chain stays live and every member agrees. | As for a Java state machine: members review the program before pinning it; admission rate limits and topic writer policies decide who may send; a chain lowers the transition budget or `block.max-messages`; the fix is a program upgrade (a chain upgrade until Q5's descriptor schedule exists). |
| R8 | Effect budgets in composite chains are shared invisibly (finding 2). | Standalone chains only (Q4, decided in r7), enforced by the framework: composites accept only components with a transition kernel, and the adapter offers none. |

## 12. Open questions

All resolved by the maintainer (Q1 in r5, Q2–Q7 in r7, Q8 in r11); the table keeps the options considered.

| ID | Question | Options | Decision |
|---|---|---|---|
| Q1 | Fresh instance per invocation, or one instance per block replaced after any failed invocation? | Per invocation (strictest isolation); per block (cheaper, also deterministic because failures are) | **Resolved in r5 by the maintainer: one instance per block** (D4, I19). Measured in M2 (r2), for a 200-message block of the counter example, p50: 21.9 ms per invocation against 3.4 ms per block on Oracle GraalVM 25.0.2, and 24.8 ms against 4.0 ms on Liberica 25.0.2 with the Graal compiler; on Chicory (r3) 85.8 ms against 82.7 ms. Pinned as an ABI rule rather than a descriptor field. |
| Q2 | Receipts on by default, and pruned? | On by default; off by default; on with a retention window | **Resolved in r7: on by default, no pruning in v1** (D9); pruning needs a deterministic rule and belongs with snapshot work. |
| Q3 | Reserve `~exec/` in the framework next to `~fx/`? | Reserve in `FxKeys`-like framework code; leave it adapter-private | **Resolved in r7: reserve at promotion** (M4), once the adapter is framework code. |
| Q4 | How do execution-backed machines share effect budgets in composite chains? | Framework exposes per-block emission count; per-component budget split in settings; standalone only | **Resolved in r7: standalone only in v1**, already enforced because composites need a transition kernel. At promotion, a per-block emission count from the framework, or the per-component `maxEffectsPerBlock` the binding IR already declares, if Q7 is revisited. |
| Q5 | How are engine upgrades scheduled? | Chain upgrade only; height-gated descriptor schedule like `ActivationSchedule` | **Resolved in r7: a height-gated descriptor schedule before graduation** (M5 gate). |
| Q6 | Where do runtimes live after promotion? | Separate `execution-runtime` kind (D13); bundled with the adapter | **Resolved in r7: a separate kind** (D13), so third-party runtimes do not depend on the adapter's release. |
| Q7 | Should execution-backed machines become transition kernels in composite cascades? | Plain `AppStateMachine` only; add a kernel entry point in ABI v2 | **Resolved in r7: a plain machine in v1**; revisit with a concrete use case, which needs an ABI v2 kernel entry point. |
| Q8 | How is a block's execution time bounded? | Per-block budgets charged at whole transition budgets (D5a, r10); trust the program like a Java plugin and keep only the per-invocation budgets | **Resolved in r11 by the maintainer: trust the program** (§3, D5). D5a is withdrawn; it capped every block at about 100 transitions and added a descriptor version, a receipt kind and a prefix rule. The per-invocation budgets stay, because they cost nothing and still stop a buggy loop, a costly `query` and a costly `validate` (R11). |

## 13. Alternatives considered (overall)

| Alternative | Why not |
|---|---|
| A GraalJS-specific state machine | Not an SPI; third parties could not add runtimes (constraint 1). |
| Build the SPI with only GraalJS | The abstraction would encode one engine's shape (D12). |
| Extend CEL or the binding IR to cover transitions | ADR-031.3 §13.1 keeps the IR closed and versioned; general transitions need a general language. |
| Sandboxed Java plugins | ADR-011 explicitly does not sandbox Java; the JVM offers no deterministic metering. |
| Wall-clock limits | Not deterministic (§5, D5). |
| Experimental modules inside yano-x | ZK precedent; 35 MB footprint; incubation tests the published API as an outsider would (D13). |
| Scripted policies | ADR-031.3 §13.1. |

## 14. Related findings (out of scope)

- `adr/README.md` has no row for ADR-057.
- Tutorial 8 runs `yano-plugins validate <jar>` without `--host-artifact yano.jar`; without it the
  tool reports "contribution kind is not supported" even for stock bundles, because the host
  declares the framework-owned kinds (seen in M3, r3).
- In the M3 devnet, both nodes logged about ten "Proposal replays an already-finalized message
  identity — rejecting" warnings within one second. No message was applied twice and the members
  never diverged; not investigated (r3).
- The issue's OBSERVER and EFFECT profiles, GraalPy, MoveVM and Plutus/UPLC each need their own
  evaluation.

## Revision history

- r1 (2026-11-21): initial version.
- r2 (2026-11-21; responds to the automated review of `02dcab42` and adds M2 results): locale
  finding → D3 and D14 pin `js.locale=en-US`, D11 runs the environment check under another JVM
  locale and time zone, new I15. Budget per instance (D2, new I16), call-depth and native-overflow
  guards, runtime-owned threads and uncatchable host aborts (D14) come from M2 in the incubator at
  `da9b093`. Q1 and R5 now carry the M2 measurements.
- r3 (2026-11-21; no new review findings; adds M3 and the two-node devnet). §1.1 summarises M2
  and M3. D6 and D14: the engine version is read from the jars and required, because GraalJS's
  version API says `Development Build` on stock JDKs; new I17. D3 and D4: the full WebAssembly
  binding, with `unreachable` as `guest-error` and machine traps as `guest-fault`. D11: the memory
  hog and a real `memory.bounded` check; new I18. D15 rewritten from the built Chicory runtime. M2
  and M3 marked done (Q1 still open). §10: the vectors pass the independent JS and Rust codecs; the
  devnet ran. Q1 gains the Chicory numbers. New R9 (Chicory throughput) and R10 (plugin
  packaging). Two related findings. Incubator commits `ce0a7cf`, `5ef2c58`, `3cb79d3`, `fc7d31f`.
- r4 (2026-11-21; no new review findings; head before this revision `224e9dc7`). §10: the CDDL check
  by an independent tool is done. The D3 violation table states the ABI's effect scope and payload
  caps, which the reference host enforced but the spec did not. Incubator commit `48c9bbf`.
- r5 (2026-11-21; no new review findings; head before this revision `e88c847e`). The maintainer
  resolved Q1: one instance per block. D4 states the instance scope as an ABI rule and moves the
  per-invocation rule to its rejected alternatives; new I19; R5 resolved; §1.1 and M2 updated.
  Incubator commits `09969a6` (adapter, Rust SDK heap reset, tests) and `c50988c` (devnet run).
- r6 (2026-11-21; no new review findings; head before this revision `29d8de91`). R1 investigated:
  GraalVM's only heap control, `sandbox.MaxHeapMemory`, is missing from `js-community`, needs the
  Oracle edition and the Graal compiler, and stops at points that vary between runs. So R1 stays a
  risk to accept, with Chicory for programs whose authors are not trusted. Incubator commit `66f7c42`
  (`docs/phase-2-results.md`, probe in `docs/probes/graaljs-heap-limit`).
- r7 (2026-11-21; no new review findings; head before this revision `f79cb95c`). The maintainer
  decided the remaining questions as leaned. R1 accepted: GraalJS for trusted program authors,
  Chicory otherwise (D14, R1). Q2 receipts on by default, no pruning (D9). Q3 `~exec/` reserved at
  promotion (D9, M4). Q4 standalone only, found to be enforced already because composites need a
  transition kernel (finding 2, R8). Q5 a descriptor schedule as an M5 gate. Q6 a separate runtime
  kind. Q7 a plain machine in v1. No questions remain open. Incubator commit `f6adab0`.
- r8 (2026-11-22; head before this revision `2ee19141`). The maintainer accepted the ADR. Status
  set to Accepted; M4 may start. No design change.
- r9 (2026-11-22; head before this revision `89bc4516`). M4 implemented in #108 (incubator branch
  `m4-promotion`, `953bc08`). D13 and §8 record the implementation: the SPI package, the other
  packages under `org.yanoproject.x.execution.*` (framework package ownership), explicit
  allow-listing with the fingerprint checked at open, the facades, the module layout, and the guest
  SDKs staying in the incubator. D9: `~exec/` is reserved by API, not by a writer block. M4 exit
  evidence in §9. No change to the ABI, the SPI contract or any consensus rule.
- r10 (2026-11-22; head before this revision `7430f9e7`). The M5 hostile multi-node tests found that
  nothing bounded a block's compute: one block of spinning messages could take about an hour. The
  maintainer chose per-block budgets. New D5a: descriptor version 2 adds block compute and block
  host fuel (D6 key 10), every transition is charged its whole budgets, and messages that do not fit
  get receipt kind 6, `block-budget` (D4 table, D9). The tooling's default transition compute drops
  from 50,000,000 to 5,000,000, with block budgets of 500,000,000 compute and 100,000,000 host fuel
  (at most 100 transitions per block). New I20 and R11; §3 liveness, §8, §9 M5 and §10 updated.
  This is a consensus rule for chains that choose version 2; version 1 descriptors keep their
  behaviour. The guest ABI does not change. Implemented on top of #108; incubator branch
  `m5-block-budget`.
- r11 (2026-12-21; head before this revision `1d789b03`, then merged with `main`). The maintainer
  withdrew per-block budgets (Q8): the program is trusted like a Java state machine plugin and must
  bound its own work per message; the sandbox still keeps it deterministic, and the per-invocation
  budgets stay as a fuse for bugs, `validate` and `query`. D5a, descriptor version 2 (D6 key 10),
  receipt kind 6 (D4 table, D9) and I20 are withdrawn and kept as the record; D5 states the worst case
  per block (its messages and effect results times the transition budget); §3 program author and liveness, D14,
  §8, §9 M5, §10, R1 and R11 updated; new Q8. The intended default transition compute stays
  5,000,000 and must move to the incubator's version 1 tooling, which still writes 50,000,000.
  Effect results count towards a block's worst case next to its messages. With D5a gone, #108 ships the execution state machine bundle in the default
  distribution; it stays idle until a chain selects `state-machine = execution`, and no runtime
  bundle ships with it.
