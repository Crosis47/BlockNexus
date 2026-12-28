# Coordinating inventory recovery writes

Phase 12 shares serialization between the intent and ready records and overlaps the corrected writes on Linux after a partial delivery. **The four-player workload still exceeds 50 ms.** The measurements do not establish an improvement in tick time or partial-transfer latency.

## What can overlap safely

An inventory transfer has two sequential durability requirements. The plugin must publish the synchronized intent before it changes item custody. Paper must save the resulting inventory and the plugin must verify that save before publishing a replayable ready record. A shared flush across those steps would leave an interval where an inventory change could occur without its durable intent.

The plugin can prepare a private ready file early. Phase 11 already did this for a planned quantity on Linux. With a partial transfer, Phase 11 waited for the corrected intent to be published before it started writing the corrected ready candidate. Phase 12 starts both corrected writes together on the default Linux filesystem provider. There is no wait for the other writer before either file syncs.

For each quantity, the checkpoint serializes the fields once and builds separate checksummed envelopes for the two roles. Each file still receives its own synchronization and atomic rename. A replacement makes the first candidate ineligible for publication. The checkpoint verifies that the exact entry was prepared before it saves the player. A failed correction leaves the original intent for review, fences later SQL claims and discards both temporary candidates during normal cleanup. A crash can leave ignored temporary files.

The change does not reduce the number of required synchronization calls. It does not batch player saves, move Bukkit work off the server thread or alter the outbox format, database, configuration or recovery command.

## Isolated Paper comparison

The [Phase 11 workload](durable-transfer-phase-11.md) ran on Paper 26.3 build 227 with SQLite in Ubuntu under WSL2. The world and outbox used the same ext4 virtual disk. Each run checked 800 movements over 100 ticks, drained the writer, terminated the server and checked the restart. The additional trial made the two file writers wait for one another before synchronization. It added a dependency without demonstrating a benefit and was discarded.

| Run in order | Median tick (ms) | p95 (ms) | Ticks over 50 ms |
| --- | ---: | ---: | ---: |
| Phase 11 | 80.46 | 111.51 | 100 |
| Wait trial | 89.53 | 105.16 | 100 |
| Wait trial | 81.94 | 95.17 | 100 |
| Phase 11 | 88.55 | 116.80 | 100 |
| Phase 12 | 83.02 | 104.48 | 100 |
| Phase 11 | 85.32 | 105.63 | 100 |
| Phase 12 | 112.66 | 134.41 | 100 |

All seven runs passed their custody and restart assertions. Phase 12 deposit and withdrawal medians were 9.86 and 10.30 ms in the first run, then 11.96 and 12.37 ms in the second. None of those individual clicks exceeded 50 ms. Eight sequential clicks still exhausted the tick budget. The standard workload transfers full quantities, so it cannot measure the correction path.

## Partial-transfer experiment

A disposable Java harness requested five items and delivered two through the real inventory checkpoint. It simulated the player save with a forced 4 KiB file, atomic replacement and readback. The timer excluded database work, post-call record validation and acknowledgement. Each run discarded 20 warmups and measured 200 operations on ext4.

| Run in order | Median (ms) | p95 (ms) |
| --- | ---: | ---: |
| Phase 11 | 10.219 | 14.938 |
| Phase 12 | 10.586 | 16.080 |
| Phase 12 | 10.562 | 15.525 |
| Phase 11 | 10.705 | 13.872 |

The medians overlap and both Phase 12 p95 values were higher. The benefit established here is one payload serialization per quantity and earlier scheduling of the corrected write. The experiment does not measure native Paper serialization, native Ubuntu on LVM or power failure.

## Recovery checks

The new Linux regression pauses the second intent write and checks that the corrected candidate has also been written. It failed against the unchanged Phase 11 JAR because the second candidate had not started. Phase 12 reached the injected process stop with three unpublished temporary files and only the original intent visible. The test verifies that none of the temporary files authorizes replay.

Additional tests deny the corrected write, terminate after saving the partial quantity and terminate after ready publication. They check the writer fence, cleanup, manual reconciliation limits and exact-once replay through repeated restarts. A separate two-way compatibility test wrote a five-item deposit and a partial withdrawal of two items with one version, recovered with the other version and reopened with the original version. Both directions preserved stock 3, lifetime deposits 5 and cursor 2.

## Validation

- The focused Linux suites passed 120 checks each on ext4 and loop-mounted XFS. Each skipped ten platform-specific variants.
- Maven verification with MySQL 8.4.13 and MariaDB 11.4.14 enabled passed 177 checks with nine platform or synchronization variants skipped. Both additional remote cursor checks and all 13 focused SQLite and inventory checks passed.
- The Paper suite passed 16 tests, including the ordinary and bulk four-player restarts. The optional Multiverse fixture was unavailable. The isolated servers used a local HTTP mirror of cached JDBC artifacts.
- The rebuilt BlockNexus 1.0.0 JAR matched the Ubuntu test artifact. Its SHA-256 was `48d2305422f103e63d7c86072de5acab6f39d8ef10808d6792c0ee9b932e20a1`.
