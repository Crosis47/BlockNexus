# Phase 2 — transfer ordering and recovery

This updates the [Phase 1 baseline](durable-transfer-phase-1.md) for the cursor defect only. The checkout was based on `399f566` with the uncommitted Phase 1 harness. The plugin remains version 1.0.0. No schema, configuration, record format or synchronization changes are required.

## Ordering rule

The writer can advance past a known cancellation or a failed preparation with no physical effect. It must stop before an unresolved observation. A sequence number alone cannot distinguish those outcomes.

* `DurableTransfers.dispatchObservation` stops further claims when the FIFO worker reaches an ambiguous or interrupted observation. Earlier confirmed operations can finish even if the server thread reported the ambiguity before those operations drained.
* `DurableTransfers.drain` still seals the accepted quantity of later effects. It leaves the files for recovery and completes their live commit futures exceptionally. A drain that exits without acknowledgment also prevents subsequent claims. No Bukkit effect runs again during replay.
* `StorageManager.saveNetworkChange` checks the same condition inside the queued task, before calling the membership transaction. The usual main-thread rejection path releases reservations. The member stays linked and any debt remains unchanged. A new request can be made after recovery.
* The operator uses the existing offline `TransferRecovery` command. A confirmed zero discards the intent. A positive amount seals it. Startup still refuses to replay while any transfer intent is unresolved. `StorageMigration` checks the original dataset and uses `TransferPersistence.replay` in sequence order.
* During replay, a failed claim requires an exact cursor match in the same transaction before cleanup. This covers a successful commit followed by lost acknowledgment. A record below the cursor may be an old gap or stale backup. Startup fails with the writer, sequence, player, context and cursor, leaving the files intact. Preserve all evidence for manual review. Already deleted historical records cannot be reconstructed by this fix.

## Results

| Check | Before | After |
|---|---|---|
| SQLite `CursorGapRegression` | 8 failed, 1 passed in the preserved Phase 1 source copy | 9 passed |
| `RemoteCursorRegression` on MySQL 8.4.13 and MariaDB 11.4.14 | Both failed in Phase 1 | Both passed, including exact-cursor retry and stale-record refusal |
| Paper 26.3 build 227 `nativeCraftAndCollision` | Delivered upgrade missing after two restarts | Two slots and three pickup credits after each restart, cursor 2 and empty outbox |
| Paper saved-block-first and quit/unload/disable | Both passed | Both passed |

The pre-fix tests explicitly observed an overtake. The updated intermediate assertions require the later physical effect, its retained sealed record, no later SQL claim and an exceptional live completion. The membership case requires rejection before validation or publication, then successful retry after restart. Final ownership, balances, lifetime, capacity, cursor and recovery checks remain in place. The lost-response case now interrupts the later pickup commit during replay because the live writer cannot commit it across a gap.

Run `mvn test "-Dtest=CursorGapRegression,TransferReliabilityTest,TransferCrashTest"` for local coverage. The [Phase 1 commands](durable-transfer-phase-1.md#reproduction-commands) also run the remote and Paper probes. Use `-Dtest=PaperTransferRegression#nativeCraftAndCollision+unloadAndDisableDuringSettlement` for the two targeted Paper checks.

The remote-enabled Maven verification passed 108 tests with no skips. A subsequent local package run passed 103 tests and skipped the six remote cases. It included an additional interrupted-drain control and exercised the guarded replay path in the child JVM. The main Paper smoke scenario passed. Its optional Multiverse case was skipped.

## Remaining failures

The full Paper regression run passed three cases and failed eight physical-save checks. Pickup, deposit, upgrade ingredients, withdrawal, placement, native drop, filter insertion and filter return still diverge under deliberately stale Minecraft saves. The independent single-bit balance corruption regression still credits five for four. These remain separate from cursor ordering.
