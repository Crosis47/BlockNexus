# Phase 3 — Minecraft saves and item custody

This work addresses the eight stale-save cases in the [Phase 1 investigation](durable-transfer-phase-1.md) and retains the [Phase 2 ordering rule](durable-transfer-phase-2.md). Version 1.0.0 uses the existing database schema, transfer formats and configuration.

## When a transfer can commit

1. The server thread prepares an intent before a physical effect. The original owner, world group, tracking mode, network, material, signed change and context stay with the transfer. Inventory operations include the initial count and cursor. Ground pickups include the world, entity, position, original quantity and culling policy. Placement reservations include the world and gesture context. A partial movement narrows the intent to the observed amount before requesting a save.
2. The live cache reflects the effect once. The writer retains the FIFO position while the intent waits for Minecraft. A player save must contain a fresh random marker in that player's current compressed data file. Admin inventory edits save the actor, even when the ledger belongs to someone else. A pickup completed through vanilla inventory and the ground needs both saves.
3. World effects wait for event processing to finish. The first batch runs on the following tick. Repeated batches in an active world aim for one save per second. A dropped craft result accelerates its batch to the next tick. Paper receives an explicit flush request. Spigot uses its public world save. Shutdown drains pending batches while the worlds remain available.
4. Only a successful checkpoint permits sealing and ordered SQL settlement. A failed save leaves an unresolved intent, blocks further admission and prevents later claims. A failed filter offer or delivery retains its existing TAKING_OFFER or DELIVERING evidence. A successful filter handoff checks the player's file before advancing custody. No replay repeats a physical effect.

## Recovery

Keep the database, outbox, storage state, player data and world files together. Use the [offline recovery instructions](../README.md#pending-item-transfers) with the original database. An intent can mean the effect never ran, the save failed, or the save finished before sealing. Inspect the surviving state before deciding. If several operations used the same balance, compare all later absolute balances and reconcile the physical side consistently before replay. Do not guess a partial amount from the last cursor.

Cursor and crafting-grid items can exist outside saved inventory slots. During a forced player save Block Nexus includes their item data in the player's persistent data, excluding placement previews. It immediately removes this temporary snapshot from the live player. A subsequent regular save supersedes it. If the checkpoint is loaded on login, the plugin writes the snapshot to a stable player-and-checkpoint `.review` file and warns the operator. This is evidence for manual review only. Confirm what survived and what is still owed before compensating. Repeated logins never grant items from a snapshot.

## Verification

The Phase 2 Paper 26.3 build 227 run recorded eight failures and three passing controls. The Phase 3 run uses the same assertions and adds a cursor remainder check. Reproduction uses the [existing test commands](durable-transfer-phase-1.md#reproduction-commands). The new `MinecraftSavesTest` runs in the normal Maven suite. It covers a failed save with a partial pickup and a sealed successor, manual resolution followed by two restarts, interruption before a placement checkpoint, and stale or truncated player files.

All 12 Paper cases passed, including the saved-world-first, lifecycle and ambiguous craft controls. The main Paper smoke scenario passed. Its optional Multiverse case was skipped.

Six additional Spigot 1.21.11 build 4598 restart checks passed against the same JAR. Disposable harness copies used Java 21 and a matching offline protocol client for deposit, withdrawal, pickup, filter insertion, return and cursor review. The first pickup attempt failed to locate Paper's named collision method. The retry used the Spigot mapping `a_` for `playerTouch` with the same custody assertions. Spigot placement, Q and upgrade packets remain untested.

| Operation | Phase 2 restart | Phase 3 restart |
|---|---|---|
| Ground pickup | 3 ground and 3 credited | 0 ground and 3 credited |
| Deposit | 3 in inventory and 3 credited | 0 in inventory and 3 credited |
| Withdrawal | 0 in inventory and 0 stored | 3 in inventory and 0 stored |
| Upgrade | 8 diamond blocks restored with 2 slots | 0 diamond blocks with 2 slots |
| Placement and native Q drop | Each missing with 2 stored | Each present with 2 stored |
| Filter insertion | 1 in inventory and 1 stored | 0 in inventory and 1 stored |
| Filter return | 0 in inventory and 0 stored | 1 in inventory and 0 stored |

The local package passed 106 tests and skipped six remote cases. Verification with isolated MySQL 8.4.13 and MariaDB 11.4.14 passed all 112. Separate cursor runs passed nine SQLite and two remote tests. The independent `TransferIntegrityRegression` still recovered five for a four-item movement after the injected bit flip.

## Limits

The database and Minecraft remain independent stores. The player check requires a readable gzip file under `players/data` or `playerdata` in the primary world and limits decompressed data to 16 MiB. Disabled player saving, custom storage or a missing marker require investigation. A world save has no per-entity or per-block readback guarantee. A silently failed write, a plugin changing the outcome after observation, or a subsequent rollback can still cause disagreement. These process-stop tests do not demonstrate power-loss durability.

Player serialization, file verification and world flushes use the server thread. World batching also delays dependent SQL work. Measure tick latency and backlog with representative worlds before production use. No high-load or power-cut result is claimed. Recovery-record integrity is a separate outstanding defect.
