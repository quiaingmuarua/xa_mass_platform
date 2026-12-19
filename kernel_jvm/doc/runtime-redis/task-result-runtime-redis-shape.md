# Task Evidence And Result Redis Shape

Status: active Java Kernel Task evidence and Result storage contract.

## Evidence Handoff

```text
xa_mass:<scope>:result:routing:success
xa_mass:<scope>:result:routing:failure
xa_mass:<scope>:result:routing:observation
```

Each key is a Redis LIST of deterministic `DeliveryReport` JSON.
`TaskEvidenceRuntime.appendTaskEvidence(type, reports)` performs one bounded
`RPUSH`; `consumeTaskEvidence(type, limit)` uses Redis 7 `LPOP key count`.
`EXECUTION_SUCCESS`, `EXECUTION_FAILURE` and `OUTCOME_OBSERVATION` select the
three keys respectively. Corrupt members are consumed and skipped. Appends to
different lanes are independent, and concurrent batch completion need not follow
FIFO consumption order.

The Runtime validates the type, bounded input and Report encoding only. Server
owns producer and exact event admission; Result Policy owns JSON and `forward`
interpretation. `diagnosticCode` never selects a lane. There is no pending/ack,
replay, repair scan, producer partition or cross-key transaction.

## TaskItem Result Projection

`TaskRuntime` owns one projection:

```text
xa_mass:<scope>:task:<taskId>:results
  HASH messageId -> encoded Result

success:
  {"code":"200","observedAtMillis":1001,"opaqueResultPayload":"reply","tag":9}
failure:
  {"code":"failed","opaqueResultPayload":"TaskItem ended without a successful result"}
```

Success writes accept `messageId -> TaskItemSuccessResult(tag, observedAtMillis,
opaqueResultPayload)`, at most 100 entries. Content retains the RPC contract of
a nonempty opaque string; the observation admission additionally rejects blank
content. Tags 2..9
and times 0..9_999_999_999_900 are legal mechanical ordering inputs; the caller
supplies their meaning. Ordinary execution uses the Server-supplied success tag
6 and the Result Policy's observed time. Business observations retain their
reported millisecond time and tag.

One bounded Lua first checks the Task descriptor dataPhase is OPEN. For PARK RPC
data, each ID must also have an Item Score in that same commit; missing retired
identities are ignored. It then validates existing values and conditionally
writes its Result HASH batch:

- a success may replace a failed Result;
- a higher tag replaces a lower tag, even with an earlier time;
- at the same tag, only a strictly greater millisecond time replaces content;
- equal or smaller targets do not write;
- corrupt or legacy success values fail as Owner data errors and are not overwritten.

Terminal failure uses the same atomic Task data fence and RPC Score-membership
check around bounded `HSETNX` and cannot replace any observed Result. Success is canonically encoded before storage. No companion
classification key, version counter, reply history or separate content queue
exists. `TaskItemResult(code, opaqueResultPayload)` remains the read projection;
ordering fields are validated by the Owner and are not exposed in Server Result
responses.

Non-consuming point reads use one `HMGET`; scans use bounded `HSCAN COUNT 1000`
pages. Neither reads Item Score. `takeTaskItemResults` consumes 1..1000 requested
RPC fields in one Lua: validate the OPEN descriptor, PARK_WHEN_IDLE disposition
and every present Result before deleting any field. It returns the validated
code/payload projection. Missing fields remain not observed. Concurrent takes
compete for current content; a write after a take remains available.

RPC writes refresh the whole Result HASH's configured idle TTL in the same Lua,
only when at least one success or failure is actually added or replaced. Reads,
takes, unchanged/ignored writes, Item submission and preparation do not renew it.
Partial consumption keeps the existing expiration; an empty or expired HASH can
be created again by a valid write. No Item, Score, Worker lease or Task is removed
by Result consumption or expiration. Finite Results do not receive this TTL.
Boot supplies the positive duration (default 7d) through Server assembly.

The TTL is idle reclamation, not a per-Result age bound. A continuously active
Task can retain unclaimed fields. No consumed-field tombstone, ordering watermark
or acknowledgment is stored: ordering compares current content only. Loss after
a committed take may lose the response and the content. This contract provides
neither exactly-once delivery nor automatic execution retry.

## Execution And Observation Calls

Ordinary execution success keeps its existing order:

```text
LPOP EXECUTION_SUCCESS
  -> TaskRuntime conditional success Result write
  -> TaskItemScoreBandCore promotion to the supplied success tag 6
  -> Worker execution event exact-releases the original lease
```

`EXECUTION_FAILURE` only processes the correlated Worker lease. Dispatch alone
stores terminal failed Result before requesting tag 5 for exhaustion or TTL.
A failed Result write leaves that Item Score unchanged for another Dispatch round.

An observation follows a separate finite TaskItem event method:

```text
LPOP OUTCOME_OBSERVATION
  -> decode original Task/Item correlation and verify Worker source
  -> one per-Task batch Score promotion
  -> conditionally store available content for TRANSITIONED or NOOP Items
  -> finish without Worker lease or Task score operations
```

Batch reduction independently retains each Item's maximum state target and
maximum content-bearing observation. A content-free observation cannot erase
content. Missing, invalid or corrupt Item Scores do not create Result content.
`NOOP` still permits a Result comparison: two observations within the same 100ms
Score slot may have different millisecond content times. No Score confirmation
read is added. Up to 100 Items of one Task cost one Score Lua plus zero or one
Result Lua, excluding the evidence append and consume.

## Independent Commit Semantics

Item Score owns scheduling finality. Result owns observed content. Neither is
derived from the other, and both owners commit independently:

- loss after `LPOP` may lose the evidence;
- execution success interrupted after Result storage may leave content with
  ACTIVE or tag 5; there is no unconditional eventual promotion guarantee;
- observation interrupted after Score promotion may leave a newer state with
  older or absent content;
- execution success interrupted before Worker release relies on existing lease
  expiry/recovery; later business observations never release that lease again.

Task scheduling lifecycle and Item outcome observation lifecycle are independent.
The service retirement marker on a parked RPC Task seals append and initialization
only. Both existing scripts read that field with the data phase. This adds no
submission round trip. The exact park, zero ACTIVE check and marker write share
one [close operation](../score/task-score-band-scheduling.md#terminal-retention-observation).
While the Task data phase is OPEN, valid monotonic observations can continue after
execution or Task closure. Finite Task retention freezes this window after the
Server-configured grace period; closure itself does not immediately freeze it. No Task reopen or new execution lease is needed.
`freezeTaskData` and `releaseTaskPayloads` remain strictly `CLOSE_WHEN_IDLE`-only;
`beginTaskPurge`, `purgeTaskData` and `finishTaskPurge` reclaim both `CLOSE_WHEN_IDLE`
and closed `TERMINAL` `PARK_WHEN_IDLE` Tasks under the same exact negative terminal
Score fence. Data retention remains separate, and observations cannot recreate a missing
Item. State-only observations do not invent a successful Result payload.
Frozen or removed Task data makes late writes normal no-ops, including ordinary
execution success, so the existing exact Worker release still runs. The fence may
land between independent Score and Result commits; no reconciliation is implied.
No ACK, replay, Result-to-Score repair or cross-owner compensation is provided.

The opt-in [RPC terminal-item policy](../../../server_jvm/README.md#rpc-terminal-item-retention)
is independent of Result take/idle expiration. It can release old input while
Score and Result remain, and finally reclaim all three under an unchanged terminal
Score. An unconsumed Result may therefore be removed by that configured policy
before the whole HASH's idle TTL. Missing input alone does not reject a valid
Result; missing retired RPC Score does. Ignored late success still reaches the
original exact Worker lease-release path. The GC cutover may fall between the
existing independent Score/Result commits; no repair or replay is introduced.

## Related Owners And Migration

[Result Policy](../../../kernel_pacer_jvm/doc/result/result-routing-scheduling.md)
owns admission interpretation, grouping and semantic event publication.
[Pacer assembly](../../../kernel_pacer_jvm/doc/application-assembly.md) owns
shared capacity and lifecycle. [TaskItem Score](../score/task-item-score-band-scheduling.md)
owns encoding and legal Score transitions.

Deploy through the agreed stopped-scope rebuild: stop all users of the explicitly
selected scope, clear only that scope with `SCAN` plus `UNLINK`, and rebuild.
Old success JSON without ordering fields, legacy raw Results and retired
classification sets have no compatibility reads or background migration. No
non-test data is cleared without an explicitly named scope. Proofs use unique
`test_*` scopes.
