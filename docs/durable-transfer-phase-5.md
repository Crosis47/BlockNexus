# Phase 5 — Replay balances and player save verification

## Replay

The Phase 4 decoder accepted a legacy ready record with no surviving intent after a bit flip changed its balance from seven to six. In the new regression the preceding deposit adds three and the damaged record adds four. The correct balance is seven. The baseline failed to reject the file.

Startup now validates the ordered batch against the original database before replaying any transfer. It starts each balance from the row for the player, tracking mode, world group and material, treating an absent row as zero. Each pending stock movement must produce the recorded balance from the preceding balance and signed change. Arithmetic uses long values and permits network debt. Exact cursor retries are already in the starting balance. A stale sequence below the cursor still blocks cleanup.

Replay repeats the check inside each SQL transaction after claiming its sequence. SQLite holds the write lock at this point. MySQL and MariaDB use a locking read. A disagreement rolls back the claim and preserves the file. This also protects against inconsistent later balances after manual reconciliation. Normal live writes, the schema, existing file formats and the recovery command are unchanged.

This comparison cannot detect every plausible legacy change. For example, changing both the delta and balance consistently may leave no contradictory evidence. Upgrades, bindings and filter samples do not have stock deltas that can establish their historical contents. A mismatch can also indicate a restored database or a missing earlier movement. Preserve all copies and investigate before altering anything.

## Player save verification

The marker scan now reads 8 KiB chunks with enough overlap to detect a split UUID. It always reads through the gzip trailer and retains the 16 MiB decompression bound, even when the marker occurs near the beginning. Tests place the marker across a boundary and verify that a bad CRC, truncation or a one-byte size overrun still fails.

A local Java allocation measurement used repeated synthetic data compressed with gzip and the same UUID starting at offset 8191. Values below are approximate bytes allocated per scan on the calling thread, measured using ThreadMXBean. The late-marker control placed the UUID at the very end and gave similar allocation counts.

| Decompressed size | Scans | Phase 4 | Phase 5 |
|---|---:|---:|---:|
| 64 KiB | 400 | 214,944 | 17,667 |
| 1 MiB | 64 | 3,165,892 | 17,667 |
| 16 MiB | 10 | 50,364,865 | 17,664 |

This measures the readback step only. File and world saves still run on the server thread. Small-file timing varied while other fixtures were running. No production throughput or power-loss guarantee follows from these measurements.

## Regression results

* The new standalone legacy regression rejected both restarts before any SQL claim. Both ready files remained intact. The separate SQLite integrity and cursor suites passed all 11 checks.
* Remote-enabled verification passed all 123 tests. The two additional MySQL 8.4.13 and MariaDB 11.4.14 cursor cases passed, including rollback of a mismatched claim. The local package passed 117 tests and skipped six remote cases.
* Paper 26.3 build 227 passed the 12 existing restart cases and the main smoke scenario. Optional Multiverse was skipped. Spigot 1.21.11 build 4598 passed the six [adapted cases](durable-transfer-phase-3.md#verification).
* The new Paper test `PaperTransferRegression#sustainedInventoryTransfersSurviveRestart` ran twice. One connected player deposited and withdrew three blocks through dispatched menu events for 100 consecutive ticks. Each movement was checked in memory. After the outbox drained the server was forcibly stopped. Both restarts retained three inventory items, zero saved stock, 300 lifetime deposits and cursor 200.

| Time to dispatch and check one pair | Median | 95th percentile | Maximum |
|---|---:|---:|---:|
| Concurrent server fixtures | 34.78 ms | 44.42 ms | 83.60 ms |
| Isolated repeat | 20.94 ms | 23.03 ms | 31.32 ms |

These intervals cover the two event calls and assertions, excluding the later asynchronous SQL drain. They do not measure whole ticks. The isolated run still consumed a substantial share of the 50 ms tick budget. Large-world flush latency and sustained multiplayer load remain open. The test JARs matched all 254 entries of the local 1.0.0 package.
