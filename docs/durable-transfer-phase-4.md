# Phase 4 — Recovery record integrity

The [Phase 3 build](durable-transfer-phase-3.md) still credited five blocks after a single bit changed a saved balance of four. The lifetime total remained four. The old record decoded successfully and the SQL transaction had no way to identify the error.

## Changes

* New records wrap the previous binary payload in a four-byte version and role header and a four-byte CRC32C trailer. The checksum covers the header and the complete payload, including admin audit details and serialized filter samples. An intent renamed to a ready file is rejected.
* The decoder continues to accept legacy stock, admin, upgrade and filter records. It checks the filename, sequence, representable previous balance, binding slot and upgrade fields. Negative balances remain valid for network debt.
* When an intent survives, replay derives the expected result from its plan and the magnitude of the actual movement. The result must exactly match the ready entry and stay within the original quantity. This allows partial effects and zero delivery. Standalone ready records are still required for binding edits and interrupted acknowledgement cleanup.
* Startup reads filter custody and validates the complete transfer batch before making a replay claim. A malformed later record leaves the earlier files untouched. The existing SQL cursor, dataset, membership and manual reconciliation rules still apply. No schema or configuration migration is required.

## Operator response

Stop the server and preserve the entire outbox, storage state, original database and relevant Minecraft files. Keep the exact error and filename. A checksum mismatch cannot establish the correct quantity. Do not remove a damaged intent, regenerate its checksum, or use a guessed movement to force startup. Recover from a consistent backup or reconcile against independent evidence. A valid unresolved handoff still uses the [offline recovery command](../README.md#pending-item-transfers).

CRC32C detects accidental damage. It cannot authenticate a file, detect deletion of a whole file, or prove physical delivery. A legacy standalone record has no checksum and some plausible changes remain undetectable. The new checks apply when reading recovery files. Normal live writes use the in-memory transfer.

## Regression coverage

Run `mvn test "-Dtest=TransferIntegrityRegression,RecoveryRecordTest,TransferReliabilityTest,CursorGapRegression"`. The original bit-flip test now writes the historical v1 fixture independently so it continues to exercise the identical corruption and assertions. The default suite separately flips the balance in a current standalone record. It also covers damage to paired intents, filter evidence, swapped file roles, mismatched owners, overdelivery, invalid slots, repeated restarts, legacy decoding and a rejected offline resolution.

| Check | Outcome |
|---|---|
| Same legacy bit-flip fixture against the preserved Phase 3 sources | Failed with five credited for four moved |
| Same fixture after the fix | Rejected before any SQL claim, both files retained |
| Current standalone balance corruption | Rejected on two consecutive boots with no stock, lifetime or cursor writes |
| Remote-enabled Maven verification | 122 passed including 10 record tests and 21 crash cases |
| Separate cursor suites | Nine SQLite and two remote cases passed on MySQL 8.4.13 and MariaDB 11.4.14 |
| Local package | 116 passed with six remote cases skipped |
| Paper 26.3 build 227 | 12 restart cases and the main smoke scenario passed. Optional Multiverse was skipped |
| Spigot 1.21.11 build 4598 | Six restart cases passed using the [Phase 3 client and collision adaptations](durable-transfer-phase-3.md#verification) |

All 252 JAR entries in the local package matched the server-tested builds. The local `BlockNexus-1.0.0.jar` SHA-256 is `13D3066CF3C0ECF357A87F062EA5B69E281499F9246666699593CB4770EB090E`.
