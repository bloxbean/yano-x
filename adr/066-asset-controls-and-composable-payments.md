# ADR-066 — Asset controls in the payment ledger, and `asset-payments` as a composable machine

- **Status:** Proposed (2026-12-01, r1).
- **Extends:** ADR-059 r26 (the asset gateway and the `asset-payments` ledger), ADR-061 r7 (CIP-113
  custody) and ADR-065 r18 (the open vault). All three are Accepted in PR #120.
- **Builds on (Yano X app layer):** app-layer/031.1 (declarative event bindings), app-layer/031.3
  (policy plane: admission rules), app-layer/031.4 (typed views: state reads and map writes),
  app-layer/013.2 (deterministic composites) and app-layer/015 (governed profile evolution).
- **Issues:** [#109](https://github.com/bloxbean/yano-x/issues/109) (multi-asset payments),
  [#110](https://github.com/bloxbean/yano-x/issues/110) (asset ingress and settlement).
- **Evidence base:** Yano X branch `feat/exit-app` at `b0a9bfe9a` (PR #121, the tip of the ADR-059
  stack). Every Yano X path and line below was read at that commit.
- **Numbering note:** core Yano uses 062–064 and Yano X uses 065; 066 is unused in both
  repositories and in every open pull request.
- **Risk:** high. It gives an asset's issuer a signed power to move ledger balances, amends 061-I36,
  and changes the execution form of a machine that moves real Cardano value.

**Notation.** As in ADR-065: `059-D8g`, `061-D14`, `065-D6` name items of those ADRs; plain D1, I59
are this ADR's. Invariant numbers continue the shared series (059: I1–I33, 061: I34–I48, 065:
I49–I58). No on-chain validator changes, so no V rule is added.

## 1. Context

### 1.1 The issuer's rules stop at the vault

A CIP-113 token carries its issuer's rules in its transfer logic and third-party logic, which run
on L1 (CIP-113 l.82-87, l.411-450). The reference stablecoin substandard, freeze-and-seize, uses
them to freeze holders, unfreeze them, and seize their tokens (CIP-113 l.807-811).

Inside the ledger none of that runs. `asset-payments` credits a deposit, and from then on the
balance moves by owner-signed intents (059-D14). So today:

1. **A holder the issuer has frozen on L1 can still send and receive the token in the ledger.** The
   issuer's rule bites only at payout, where the recipient is refused and the claim stays
   `RESERVED` (061-D7, "Issuer refusal"). Every ledger transfer before that is unrestricted.
2. **The issuer's only seizure tool is the pooled vault.** The vault is one smart wallet holding
   every holder's custody. A seizure from it does not change ledger balances (061-I36); it is a
   reserve shortfall whose loss "falls on the last to exit" (061-D14 item 7). A court order against
   one holder therefore hurts other holders.

A regulated issuer will not list a token on a ledger where both hold. The maintainer asked whether
the ledger can apply such rules itself: a blacklisted account cannot transfer, and an asset can be
frozen, when the rules are defined with the app chain.

### 1.2 Operators want deployment policy too

Independently of issuers, an operator may need its own rules: transfer limits, KYC tiers,
allowlists, sanctioned accounts. Yano X already has the general mechanism: **admission rules**
(app-layer/031.3), forbid-only clauses in restricted CEL, committed in the composite profile, which
read command fields, verified facts and (031.4) typed state reads, with limits held in a governed
map collection ("governed parameters", 031.4 §6.1).

They are not available to `asset-payments`:

- Rules attach only to components of a `declarative-composite`. "A chain selected with
  `state-machine=<id>` runs the machine standalone, outside the cascade engine, and has no policy
  plane" (031.3 §5.13).
- A component must expose a `TransitionKernel` (031.1 §5.10 rule 1): decide each command into a
  `TransitionPlan` without writing. An inline-writing machine cannot be a step, and an adapter for
  one was rejected (031.1 §13.10).

### 1.3 Why `asset-payments` is not a kernel today

`AssetPaymentsStateMachine` (`ledgers/asset-payments/ledger/.../AssetPaymentsStateMachine.java`,
1,962 lines) implements `AppStateMachine` directly (l.153) and applies a whole block in `apply`
(l.321-359):

- It reads six kinds of L1 observations by topic (deposits, CIP-113 wiring, payouts, forced
  requests, exit mode, shard bootstrap and anchors), each through
  `context.l1ObservationAt(originalMessageIndex)` (l.331-351).
- It has per-block duties that belong to no message: pruning single-use intent markers
  (l.468-479), dropping expired session grants (l.1089-1090), and queueing and flushing settlement
  batches as effects (`flushSettlementBatches`, l.359 and l.1634).
- Intents authorize themselves: the owner's CIP-8 signature or a session key's signature travels in
  the body (`PaymentsMessageV1`: `Owner`, `Session`, `Rotation`). The envelope sender is the node
  the client posted to, and the machine ignores it for intents; it uses it only for governance
  (l.509).

The framework already has the dual-mode pattern this ADR needs. `BalancesStateMachine` exposes its
kernel through `transitionKernel()` (l.69), and its standalone `apply` decodes each message, calls
the same `decide`, and commits with `TransitionPlans.commitIfApproved` (l.103-117). The same
machine therefore runs standalone or as a composite component.

Two framework pieces are missing for `asset-payments`. `TransitionContext`
(`framework/api/.../transition/TransitionContext.java`) carries height, timestamp, index, message
id, topic and sender, but not the sequenced L1 observation. And a kernel has no block-boundary
step.

### 1.4 What already exists at the asset level

Asset-level brakes exist and stay:

- `ASSET_STATUS` moves any vault or lane between `ACTIVE`, `DEPOSITS_PAUSED`, `TRANSFERS_PAUSED`,
  `WIND_DOWN` and `RETIRED` by threshold governance (059-D14, 065-D6). `TRANSFERS_PAUSED` is an
  asset freeze in the ledger.
- `ASSET_HOLD` / `ASSET_RESUME` put a CIP-113 asset in `ISSUER_HOLD` after an issuer event
  (061-D14): deposits are held, transfers and voluntary withdrawals refused, forced withdrawals and
  proof exits unchanged.

What is missing is control of **one account**, and a seizure that lands on that account.

## 2. Goals and non-goals

### 2.1 Goals

1. An issuer of a CIP-113 asset can freeze and unfreeze one account for that asset in the ledger,
   and seize from it, with its own signatures, when the asset declared these powers at genesis.
2. Members can put one account on hold across the domain by threshold governance.
3. No control ever stops the escape hatch or loses a deposit: funds are never locked by the ledger.
4. `asset-payments` exposes a transition kernel, so it can be a component of a declarative
   composite: a binding source, a pass-through binding target, and a component that admission
   rules attach to.
5. The standalone machine keeps working, with the same state, receipts and effects as before for
   everything it already does.

### 2.2 Non-goals

- Any change to on-chain validators or to how L1 enforces an issuer's rules.
- Issuer controls for assets that are not CIP-113 (D1 explains why).
- Burning ("wipe") in the ledger. It changes liabilities and needs a coordinated L1 burn.
- **Program accounts**: accounts whose debits a component authorizes without a fresh user
  signature (escrow released by an approval). That needs the delegation policy that 031.1 §13.5
  deferred and gets its own ADR (Q7).
- Converting a running standalone chain into a composite in place. A composite has a different
  state namespace (031.3 §5.13), so that is a new chain.

## 3. Threat model delta

| Actor | New power | Bound |
|---|---|---|
| **Issuer** (the asset's pinned control authority) | Freeze, unfreeze and seize one account's balance of its own asset in the ledger. | Only for an asset whose genesis registry entry declares the power (D2). Only with the pinned key set's threshold of signatures (D3). Seizure moves available balance to another registered account; it never mints, burns, or touches reserved claims (D5). Never another asset (I60). |
| **Members** | Hold one account across the domain by threshold governance. | Refusals only; the hold is in the decision history (D6). They already could censor by not sequencing; this makes it visible. |
| **Composite author** | Bind payment events to other machines; attach admission rules. | Rules only refuse. Bindings carry the originator's authority and the user's signed intent byte for byte (031.1 §5.11). Neither can refuse or undo an L1-driven step (I59). |
| **Holder** | None. | Gains a stated label: which controls exist on each asset (D9). |

The trust model of 061 is unchanged in one respect that matters: the issuer could already freeze
and seize on L1. D1 makes the ledger **mirror** those powers, at a finer grain, and never exceed
them.

## 4. Pinned references

| Reference | Version | Used for |
|---|---|---|
| CIP-0113 | cardano-foundation/CIPs `e759a4a56c03c87175f3561b136283398fefccfe` (the commit 061 pins) | Substandard components and third-party logic (l.82-87); third-party actions and seizure balance rules (l.411-450); unfracking and per-policy freezes (l.452-462); substandard verification (l.630, l.675); existing substandards and the admin set (l.798-819). |
| app-layer/031.1 | as in this branch | Composability rules (§5.10), cascade atomicity (§1.5, §5.6), effect boundaries (§5.7), authority of derived commands (§5.11), deferred delegation policy (§13.5), rejected adapter (§13.10). |
| app-layer/031.3 | as in this branch | Forbid-only rules (§1.3), inputs (§1.4), slots (§1.5), single-machine usage (§5.13). |
| app-layer/031.4 | as in this branch | State reads (§1.1), governed parameters (§1.3, §6.1). |

## 5. Decisions

### D1. Two kinds of control, and one principle

| Kind | Examples | Effect on funds |
|---|---|---|
| **Refusal** | Account freeze, account hold, asset `TRANSFERS_PAUSED`, KYC limits | Refuses ledger operations. The holder can always leave through the escape hatch (059-D8g), so nothing is locked. |
| **Balance change** | Seizure | Moves a balance between accounts. Total liabilities of the asset are unchanged. |

**Principle: the ledger mirrors an issuer's L1 powers and never exceeds them.** A balance change is
allowed only for an asset whose own L1 rules already let the issuer take tokens without the
holder's consent, and only by that issuer. For any other asset nobody can move a holder's balance
without the holder's signature, which is 059's guarantee today.

Refusals are allowed for any asset, by issuers (on their own asset) and by members (D6), because
they never lock funds.

Consequence: issuer controls (D2–D5) are offered only for **CIP-113 vaults** whose substandard has
permissioned third-party logic (061-D12 requirement 1). Open-vault lanes cannot be CIP-113
(065-D6 item 5), so lanes never carry issuer controls.

### D2. Controls are declared at genesis in the vault's registry entry

A CIP-113 vault's genesis registry entry gains an optional `AssetControlsV1`:

```
AssetControlsV1 = [
  authority : [threshold : uint, keys : [+ bytes .size 28]],   ; issuer admin key hashes, 1..8
  powers    : uint,                                            ; bit 0 FREEZE, bit 1 SEIZE
]
```

- Absent means no issuer controls; that is the default and today's behaviour.
- The authority is the issuer's key set, not the operator's. At genesis, members check that it
  equals the substandard's admin set at registration, the same way 061-D12 pins the registry-node
  baseline. It is informational after that: a later L1 rewrite of the admin set is registry-node
  drift (061-D14) and does not change the ledger's authority.
- **Genesis-fixed, like the vault set (059-D5).** No governed command adds or widens controls. A
  holder therefore knows, before depositing, exactly which controls apply. Whether governance may
  remove a power is Q4.
- `SEIZE` requires `FREEZE` (an issuer that can seize but not freeze has no orderly way to stop a
  holder moving funds first).

### D3. Issuer commands

A new message type, `IssuerCommandV1`, on a new topic `asset-payments.issuer`:

```
IssuerCommandV1 = [
  body       : IssuerBodyV1,
  signatures : [+ [keyHash : bytes .size 28, coseSign1 : bytes, coseKey : bytes]],
]
IssuerBodyV1 = [
  domain    : bytes,                 ; the intent domain (059-D4)
  vaultId   : bytes .size 32,
  action    : FreezeAccount / UnfreezeAccount / Seize,
  commandId : bytes .size 32,        ; single-use
  notAfterMs: uint,                  ; same TTL bound as intents
]
FreezeAccount   = [0, account : bytes .size 28, reasonHash : bytes .size 32]
UnfreezeAccount = [1, account : bytes .size 28]
Seize           = [2, from : bytes .size 28, to : bytes .size 28, amount : uint,
                   reasonHash : bytes .size 32]
```

- Each signature is a CIP-8 `COSE_Sign1` over the canonical `IssuerBodyV1` bytes, verified with the
  059-D13 wallet authorization library, by a distinct key in the vault's `authority`. At least
  `threshold` must verify.
- `commandId` is consumed like an intent's single-use marker and pruned after `notAfterMs`, with the
  same bounds (l.468-479).
- The action must be in the vault's `powers`; otherwise the command is refused with
  `ISSUER_POWER_ABSENT`.
- `reasonHash` commits to the issuer's off-ledger reason (an order, a case number). The ledger does
  not interpret it; it is kept in the record for audit.
- Every outcome writes a receipt, like an intent's.

### D4. What an account freeze refuses

`FreezeAccount` writes `ap/frozen/<vaultId>/<account>`. A frozen account, for that asset only:

| Activity | While frozen |
|---|---|
| Transfer out, owner- or session-signed | Refused, `ACCOUNT_FROZEN`. |
| Transfer in | Refused, `RECIPIENT_FROZEN`, so payers do not strand funds in a frozen account. |
| Voluntary withdrawal | Refused, `ACCOUNT_FROZEN`. |
| `CLAIM_DEPOSIT` of a held deposit (065-D8) | Refused, `ACCOUNT_FROZEN`. |
| `RELEASE_DEPOSIT` (065-D9) | **Allowed.** The refund is an L1 payment that runs the issuer's transfer logic, so the issuer's L1 rule decides. |
| A deposit observed for the account | **Recorded**, as `UNCREDITED(ACCOUNT_FROZEN)`, a new releasable reason with the 065-D9 refund path. Never dropped (I59). |
| Forced withdrawal (059-D8g) | **Unchanged.** Reserved and processed as today. |
| Proof `Exit`, `BalanceExit`, exit mode | **Unchanged.** |
| Session authorize and revoke, owner rotation | Allowed. The freeze is keyed by account id, which a rotation does not change (059-D14a), so rotating keys does not escape it. |
| Other assets of the same account | Unaffected. |

Why the escape hatch stays open: under the 059 invariant, no ledger party can lock a holder's funds.
Every exit of a CIP-113 asset pays a smart wallet and runs the issuer's transfer logic (061-D14
item 9). If the issuer freezes the holder on L1 as well, the exit is refused there, by the issuer,
as 061-D14 item 6 already states ("the escape hatch does not override the issuer"). The ledger adds
no lock of its own.

So a ledger freeze alone can be escaped through the forced path, slowly and at the holder's cost.
An issuer that needs a hard freeze freezes on L1 too; the ledger freeze then makes the ledger agree
with L1 instead of letting the holder trade until payout.

### D5. Seizure

`Seize(from, to, amount)` on vault `v`, applied only if all hold:

1. `v`'s controls include `SEIZE`;
2. `from` and `to` are registered accounts and differ;
3. `amount` is positive and at most `from`'s **available** balance of `v`'s asset. Amounts reserved
   for in-flight claims (059-D7) and forced withdrawals are never seized;
4. `to` is not frozen for `v`.

It debits `from` and credits `to` in one write set. `from` need not be frozen, but an issuer will
normally freeze first. The ledger writes a `SeizureRecordV1(commandId, from, to, amount,
reasonHash, height)` that the account views and the explorer show.

**Amendment to 061-I36.** 061-I36 says no issuer action changes ledger liabilities. It becomes: no
issuer, third-party or upgrade-authority action **on L1** changes ledger liabilities, and the only
ledger-side issuer action that changes a balance is a D5 seizure, which leaves the asset's total
liabilities unchanged (I61).

Why this helps holders: a seizure on the ledger takes exactly the named holder's balance and leaves
L1 custody whole. The issuer no longer needs to seize the pooled vault, whose loss would fall on the
last holders to exit (061-D14 item 7). The issuer still can seize the vault on L1; nothing in the
ledger can stop that, and 061-D14's detection and `ISSUER_HOLD` still apply.

### D6. Account hold by members

Two governed actions on 059-D14's privileged governance route, after `AssetRegister` (code 6):

- `ACCOUNT_HOLD(account, reason)`, code 7: writes `ap/account-hold/<account>`;
- `ACCOUNT_RESUME(account)`, code 8: removes it.

A held account is refused exactly as a frozen one (D4 table), for **every** asset, with code
`ACCOUNT_HELD`. Deposits to it are recorded `UNCREDITED(ACCOUNT_HELD)`, releasable. Forced
withdrawals and exits are unchanged. Each decision is in the governance decision history, so the
hold is public and attributable to the approving members.

This is the native form of an operator blacklist. It needs no composite and works on every
standalone payments chain. Deployment-specific rules beyond it (limits, tiers, allowlists) are
admission rules on the composite form (D8).

### D7. Plan form, with the standalone machine kept

`AssetPaymentsStateMachine` is restructured on the `BalancesStateMachine` pattern:

- A kernel, `AssetPaymentsKernel`, decides one message into a `TransitionPlan`: its state
  mutations, effects, single-use consumptions, receipts and events. Every message kind is a
  command: intents, issuer commands, governance commands and L1 observations.
- `transitionKernel()` returns it.
- Standalone `apply` becomes: for each message, decode, `decide`, `commitIfApproved`; then the
  block-boundary step (below). Chains configured with `state-machine=asset-payments` keep working
  unchanged.

Two framework additions, both in Yano X `framework/api` (no Yano host change, ADR-064):

1. **The sequenced L1 observation in the transition context.** `TransitionContext` gains an
   optional `l1Observation` for messages on `~l1/<observer-id>` topics, filled from
   `AppBlockExecutionContext.l1ObservationAt` by the standalone driver and by the composite.
   Composites already accept `~l1/` topics (`CompositeValidation.java:53`).
2. **A block-boundary step.** `TransitionKernel.blockEnd(BlockContext, AppStateReader) →
   TransitionPlan`, default empty. It runs once per block after every message: standalone, by the
   machine's `apply`; in a composite, by the runtime for each component in component order, after
   all cascades. It is never a binding source and never rule-selectable. `asset-payments` moves
   marker pruning, grant expiry and settlement batch flushing into it.

The refactor is gated on byte parity (I63): every existing conformance, ingress, open-vault and
forced-withdrawal fixture must produce identical state roots, receipts and effects before and after.

### D8. `asset-payments` as a composite component

**Commands.** The kernel publishes command descriptors for the intent kinds (`REGISTER_ACCOUNT`,
`TRANSFER`, `AUTHORIZE_SESSION`, `REVOKE_SESSION`, `REQUEST_WITHDRAWAL`, `ROTATE_OWNER`,
`CLAIM_DEPOSIT`, `RELEASE_DEPOSIT`; a session payment is a `TRANSFER` in a `Session` envelope). For
each, the signed envelope (`Owner`, `Session` or `Rotation`) is an **evidence field**, so a binding
can supply it only by copying an event field (031.1 §5.3).

L1-observation, issuer, governance and block-boundary steps are **not selectable**: no admission
rule may name them and no binding may target them. Profile construction rejects either statically.

**Events.** Declared events only for intent outcomes, for example
`asset-payments.transfer.accepted.v1 {intentId, from, to, asset, amount}`,
`asset-payments.withdrawal.reserved.v1 {claimId, account, asset, amount}`,
`asset-payments.session.authorized.v1 {account, grantId}`. Their account fields are the
**verified** account, never `context.sender` (which is the submitting node, §1.3).

L1-observation steps emit no declared events and **no baseline event**. This needs a framework
switch: a kernel marks a command kind as `cascadeSource = false`, and the engine derives no
baseline event for it. Reason: under 031.1 §5.6 a downstream rejection makes the whole source
message a no-op. For a deposit observation that would mean a real L1 deposit is never recorded.
Bindings on payouts and deposits are Q6.

**Rules.** The kernel declares, for admission rules (031.3, 031.4):

- verified facts: `account`, `ownerKeyHash`, `viaSession` (fact slot, after signature verification);
- value views: `accounts` (registered, frozen and held flags) and `balances` (available, reserved
  per asset);
- command fields: `asset`, `amount`, `toAccount`, `vaultId`, `recipient`.

A rule that reads only command fields runs in the admission slot, before signature verification.
That is safe: rules only refuse, and a message that lies about its account fails verification in
`decide` anyway.

Example, a KYC tier limit held in a governed map collection (the 031.4 §6.1 pattern):

```yaml
composite:
  components:
    - id: payments
      machine: asset-payments
      admission:
        - rule: kyc-tier
    - id: registry
      machine: authenticated-map-component
  rules:
    - id: kyc-tier
      command: TRANSFER
      deny: TIER_LIMIT_EXCEEDED
      reads:
        holder: { component: registry, namespace: holders, key: { fact: account } }
      require:
        - expr: 'reads.holder.present && command.amount <= reads.holder.value.maxTransfer'
```

**Payments as a binding source.** For example, `transfer.accepted` to a merchant account marks an
order paid in an `authenticated-map`, atomically with the transfer.

**Payments as a binding target: signed intents only.** A derived payment needs the account owner's
signature, which no binding can make (031.1 §5.11). The supported pattern is pass-through: the user
signs a `TRANSFER` intent in advance; another component holds it; when its condition is met, a
binding copies the signed envelope unchanged into the payments command; payments verifies and
consumes it exactly as a direct submission. Intent markers are single-use and not sequential, so a
held intent blocks none of the user's other payments. The condition must be met before the intent's
`notAfterMs`, bounded by `maxIntentTtlMs`. Anything else (escrow released without a fresh
signature) is the program-accounts ADR (Q7).

### D9. Surfaces

- The 059-D18 trust label gains the asset's controls: "Issuer can freeze accounts", "Issuer can
  seize from accounts", with the authority's key hashes. Shown wherever `ISSUER_CONTROLLED` is.
- The payments client shows a frozen or held account, the refusal codes in plain words, and
  seizure records. The domain API serves `ap/frozen`, `ap/account-hold` and seizure records.
- The exit app needs no change: exits are unaffected (D4).

## 6. Invariants

| ID | Invariant | Decisions |
|---|---|---|
| I59 | No issuer control, account hold, admission rule or binding refuses, drops or reverses an L1-driven step: deposit observation, payout confirmation, forced request, exit mode, wiring, shard bootstrap or anchor. A deposit for a frozen or held account is recorded with a refund path. | D4, D6, D8 |
| I60 | Issuer controls exist only for a CIP-113 vault whose genesis registry entry declares them, are exercised only with at least `threshold` distinct signatures of the pinned authority, and apply only to that vault's asset. | D1, D2, D3 |
| I61 | A seizure moves available balance of one asset between two registered accounts. It never changes the asset's total liabilities and never touches amounts reserved for claims or forced withdrawals. | D5 |
| I62 | A freeze or hold never stops the ledger from reserving and processing a forced withdrawal, nor any exit path of 059-D8g. | D4, D6 |
| I63 | The standalone machine after D7 produces byte-identical state roots, receipts and effects to the machine before D7 for every existing fixture. | D7 |
| I64 | A command derived into `asset-payments` carries the user's signed envelope unchanged, and is verified and consumed as a direct submission would be. No binding creates payment authority. | D8 |

## 7. Compatibility

The payments formats are unreleased, so they are amended in place, with arity changes so that old
bytes fail decode instead of being misread (the 031.3 §1.12 convention):

- `RegistryEntryV1` gains the optional `AssetControlsV1`.
- New: `IssuerCommandV1`, topic `asset-payments.issuer`, `SeizureRecordV1`, the `ap/frozen/` and
  `ap/account-hold/` keys, governance actions 7 and 8, deposit reasons `ACCOUNT_FROZEN` and
  `ACCOUNT_HELD`, refusal codes `ACCOUNT_FROZEN`, `RECIPIENT_FROZEN`, `ACCOUNT_HELD`,
  `ISSUER_POWER_ABSENT`.
- Framework: `TransitionContext.l1Observation`, `TransitionKernel.blockEnd`, and the
  `cascadeSource` flag on command descriptors. All are additive defaults; existing kernels are
  unchanged.
- Existing devnet chains are re-created; no migration is offered.

## 8. Milestones

| Milestone | Scope | Entry gate | Exit criteria |
|---|---|---|---|
| **M1** native controls | D2–D6, D9 on the standalone machine | This ADR accepted | I59–I62 tested; DevKit drill: freeze, refused transfer, recorded deposit, forced withdrawal of a frozen account still reserved, seizure, account hold. |
| **M2** plan form | D7 and the two framework additions | M1 merged | I63: parity on every existing fixture; standalone DevKit drill unchanged. |
| **M3** composite | D8: descriptors, events, `cascadeSource`, facts and views | M2 merged | A composite drill with one rule (KYC tier from a governed map), one source binding (transfer marks an order paid), one pass-through target binding; static rejection of rules and bindings on L1-driven steps; I64 tested. |

M1 does not depend on M2 or M3, and delivers the issuer and operator controls on its own.

## 9. Consequences

- A regulated CIP-113 issuer can list on a payments ledger with controls that match L1, applied to
  the named holder instead of the pooled vault.
- Holders of a controlled asset accept a stated issuer power over their ledger balance. Holders of
  every other asset keep 059's guarantee unchanged.
- A ledger freeze alone does not stop a determined holder leaving through the forced path. That is
  the cost of never locking funds; the issuer's hard lever stays on L1.
- `asset-payments` joins the composable machines, so operators get the full policy plane without a
  fork.
- The refactor touches a machine that moves real value, which is why M2 is parity-gated and
  separate.

## 10. Verification

- **Issuer commands:** threshold met and not met; duplicate keys; key outside the authority;
  wrong domain or vault; expired; replayed `commandId`; power absent; seizure above available, of
  reserved funds, to self, to a frozen account, to an unregistered account.
- **Freeze and hold:** every row of the D4 table, for direct intents and session payments; another
  asset of the same account unaffected; owner rotation does not lift a freeze.
- **I59:** deposits, payouts, forced requests and exit mode for a frozen and a held account, with
  receipts and records compared against the unfrozen case.
- **I61:** total liabilities per asset before and after every seizure, in a property test over
  random sequences of intents and issuer commands.
- **I63:** byte parity on the existing fixtures, plus a differential run of random message
  sequences through the old and new machines.
- **M3:** static rejection of a rule or binding on a non-selectable command; a rule reading an
  unverified field cannot admit a message that fails verification; a pass-through binding with a
  modified envelope is rejected by the target.
- **Live:** the M1 and M3 drills on DevKit with a freeze-and-seize token registered through the
  061 fixture deployment.

## 11. Risks

- **Issuer key compromise** lets an attacker freeze and seize that asset's balances in the ledger,
  bounded by I61 (balances move to a registered account and can be traced). The same compromise
  already gives L1 freeze and seize. Mitigation: the threshold, and the stated label.
- **A refactor regression** in M2 could change balances. Mitigation: I63 parity and the
  differential run.
- **Operator abuse of `ACCOUNT_HOLD`**: censorship, now visible in the decision history; exits
  remain (I62).

## 12. Production and audit gates

In addition to 059-§12 and 061's gates: an audit of the issuer command verification and of the
seizure write set; M2's parity evidence attached to its PR; the trust-label text reviewed for
every controlled asset before listing.

## 13. Open questions

- **Q1. Freeze per asset or per policy.** CIP-113 freezes per policy (061-D1). Lean: per vault
  (asset) in the ledger, so an issuer acts precisely; an issuer with two assets sends two commands.
- **Q2. Mirror the issuer's L1 freeze list automatically.** An L1 observer could read the
  substandard's own freeze state and freeze accounts without issuer commands. Lean: not in v1. The
  state is substandard-specific, and mapping an L1 credential to a ledger account is not unique
  after an owner rotation.
- **Q3. Receiving while frozen.** Lean: refused (D4), to protect payers. Some issuers may want
  receive allowed.
- **Q4. Removing a power.** Lean: a governed `ASSET_CONTROLS_RELAX(vaultId, powers)` that can only
  clear bits, never set them. Not in v1 unless asked.
- **Q5. Account hold scope.** Lean: domain-wide (D6). A per-asset member hold may be wanted.
- **Q6. Bindings on deposits and payouts.** Allowed only if a downstream rejection cannot undo the
  L1-driven step, for example by committing the step first and running the cascade as a separate
  source. Lean: out of v1.
- **Q7. Program accounts.** A separate ADR, following 031.1 §13.5.

## 14. Alternatives considered

- **Admission rules only, no native controls.** Rejected: rules need the composite form (031.3
  §5.13), so standalone chains would get nothing, and rules cannot express a seizure (they only
  refuse).
- **Seizure through a binding.** Rejected: a binding acts with the originator's authority (031.1
  §5.11); it cannot debit an account the originator does not own.
- **Leave everything to L1.** Rejected: §1.1's two problems remain.
- **An adapter so the inline machine can be a step.** Rejected by 031.1 §13.10; plan form is the
  contract.
- **Controls for every asset.** Rejected by D1: it would give the operator or an issuer powers that
  the asset itself does not have.

## 15. Related findings (out of scope)

- 061-D14 item 7 (a vault seizure's loss falls on the last to exit) remains for seizures made on
  L1. D5 removes the reason to make them but cannot prevent them.

## Revision history

- r1 (2026-12-01): initial draft, from the maintainer's questions on composing `asset-payments` with
  declarative bindings and on CIP-113 blacklist, freeze and seize rules.
