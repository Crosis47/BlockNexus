# Concurrent inventory transfers on Paper and Windows NTFS

## Finding

Tiny synchronous file writes were a substantial part of the tick cost on this machine. Changing the allocation of the unpublished temporary file brought the median four-player tick below 50 ms. The slowest ticks still exceeded the budget. This result applies to the measured Windows NTFS setup. It does not establish a maximum player count or guarantee 20 TPS.

## Workload and controls

The [Phase 7 workload](durable-transfer-phase-7.md) runs four loopback clients on one Paper 26.3 build 227 server using SQLite. Each tick the server dispatches four deposit and withdrawal pairs against real inventory views, sequentially on the main thread. Each movement transfers three cobblestone and checks inventory and personal stock. The probe waits for the outbox to drain, the harness kills the JVM and reconnects all four clients to the same world. It checks the cursor, absolute stored balances and each player's lifetime total before and after restart. Each player must still have three cobblestone.

The previous timings measured event dispatch and assertions alone. The probe now also samples [Paper's tick duration](https://jd.papermc.io/paper/1.21.11/com/destroystokyo/paper/event/server/ServerTickEndEvent.html) once per workload round. These are server-reported durations at tick end. They exclude client latency and sleep between ticks. The first tick includes fixture setup. No warm-up outliers were removed. Elapsed time runs from the first dispatch through observed outbox drain, including scheduling delays. Paper can run catch-up ticks.

The comparison used the preserved Phase 8 plugin and the changed plugin, with separate disposable directories, the same machine and no concurrent test suites. Both used a loopback Maven mirror for the cached JDBC libraries. Each short run dispatched 800 transfers. Run order is shown below. All times are milliseconds. Counts use a strict greater-than-50 threshold.

| Build | Dispatch median | Dispatch p95 | Dispatch over | Tick median | Tick p95 | Tick max | Ticks over | Elapsed |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Previous 1 | 56.13 | 64.28 | 100 | 58.11 | 70.28 | 259.18 | 100 | 6001 |
| Updated 1 | 37.93 | 46.88 | 5 | 40.02 | 57.60 | 263.54 | 11 | 4843 |
| Updated 2 | 38.15 | 50.82 | 7 | 40.32 | 59.29 | 310.89 | 11 | 4849 |
| Previous 2 | 57.34 | 67.53 | 100 | 59.49 | 75.41 | 336.67 | 100 | 6237 |
| Previous 3 | 55.87 | 67.84 | 100 | 57.84 | 76.34 | 267.25 | 100 | 6094 |
| Updated 3 | 37.79 | 65.79 | 15 | 39.90 | 99.72 | 353.51 | 23 | 5272 |

All six restarts passed. The median of the three tick medians fell from 58.11 to 40.02 ms. Ticks over budget fell from 300/300 to 45/300. The third updated run had a worse p95 and maximum than any control, so the median improvement cannot be applied to tail latency.

## Sustained comparison

One additional run per build used 500 consecutive rounds and 4,000 transfers. Both restarts passed with cursor 4,000, lifetime deposits of 1,500 per player, three physical items per player and no remaining balance. Each final drain check took 4 ms.

| Measurement | Previous | Updated |
|---|---:|---:|
| Dispatch median | 53.42 ms | 34.43 ms |
| Dispatch p95 | 62.99 ms | 42.59 ms |
| Dispatch maximum | 111.90 ms | 247.76 ms |
| Dispatch rounds over 50 ms | 496 | 15 |
| Paper tick median | 54.48 ms | 35.51 ms |
| Paper tick p95 | 66.81 ms | 48.59 ms |
| Paper tick maximum | 318.15 ms | 267.15 ms |
| Paper ticks over 50 ms | 500 | 23 |
| Elapsed | 28.128 s | 24.889 s |

The longer comparison supports a sustained reduction on this machine. It also shows why dispatch alone is insufficient. Eight additional ticks exceeded budget after other server work was included. The p95 has little headroom and the maximum dispatch time increased. The experiment used a small flat world with automated views. Other plugins, real network arrivals, larger saves, remote databases and chunk flushes may yield different results.

### Remaining spikes

An additional 500-round diagnostic on the updated plugin captured per-tick times in memory and enabled JVM garbage collection and safepoint logging. The median tick was 35.06 ms, p95 was 49.09 ms and 24 ticks exceeded 50 ms. The restart passed. Eleven overruns occurred in the first 50 rounds. Across the subsequent 450 ticks, 13 exceeded budget and p95 was 40.00 ms. These subsets are for diagnosis only.

The first tick took 266.39 ms with 50.02 ms in transfer dispatch. The worst tick, round 390, took 271.39 ms with 270.37 ms inside dispatch. Matching safepoint completion timestamps to that tick with a 1 ms tolerance accounted for about 1.56 ms. Only seven of the 24 over-budget ticks had more than 1 ms of associated safepoints. This does not support JVM pauses alone as the explanation. The separate instrumented run recorded a single 40.06 ms intent write. It did not sample round 390, so that specific spike cannot be attributed to disk I/O. Correlating slow individual operations with OS file I/O and scheduling traces would be the next diagnostic step.

## Why the file size mattered

In a disposable instrumented copy, the median synchronized intent write alone took 2.02 ms per movement. The median Paper player save took 2.97 ms, and reading and verifying the saved marker took 0.34 ms. Waiting for the staged ready file took about 0.001 ms. The player save already overlaps that write. The SQL commit runs on the ordered writer. Adding these overlapping measurements would overstate server-thread work.

The second instrumented run used the updated code. Each column below covers 800 movements, with times in milliseconds. Instrumented copies emitted per-movement timings and were excluded from the comparative runs.

| Operation | Previous median | Updated median |
|---|---:|---:|
| Intent temporary file creation | 0.216 | 0.212 |
| Intent open including any resizing | 0.030 | 0.196 |
| Intent write including updated length check | 2.020 | 0.754 |
| Intent atomic move | 0.274 | 0.303 |
| Ready file write on worker | 1.244 | 0.226 |
| Player save on main thread | 2.972 | 1.946 |
| Player verification | 0.338 | 0.323 |
| Waiting for staged ready file | 0.001 | 0.001 |
| SQL commit on writer | 1.390 | 1.365 |

The staging worker and Paper write to the same volume concurrently. Reduced storage contention is a plausible explanation for the faster player save, but this experiment does not establish causation. The largest remaining median server-thread operation was the player save.

Inspection of the tested Paper JAR with `javap -c` showed that `CraftPlayer.saveData` calls `PlayerDataStorage.save`, which serializes the player, writes compressed data to a temporary file and calls `Util.safeReplaceFile`. A save can return without writing, so the fresh nonce and complete gzip verification remain necessary. Moving live player serialization to a worker, deferring saves across inventory actions, disabling SQLite synchronization or bypassing verification would alter the failure guarantees.

An isolated Java file test timed opening, writing and closing freshly created files on the same NTFS volume. Over 160 samples per case, a 220-byte write-through operation took about 1.33 ms median, a 4096-byte operation about 0.25 ms and an explicit force on the small file about 3.2 ms. A size sweep showed a drop between 512 and 768 bytes on this host. These thresholds can vary. Windows `fsutil file queryextents` reported no separate extent for a fresh 200-byte file and one cluster for a 200-byte file after expansion and truncation. This is consistent with [NTFS resident and nonresident attributes](https://learn.microsoft.com/en-us/windows/win32/devnotes/attribute-record-header). The measurements do not isolate kernel or storage-controller internals.

A disposable 4096-byte padded record experiment reached 47.65 ms median dispatch with 37/100 rounds over budget. It would have changed recovery encoding. Expanding the empty temporary file and shrinking it before writing the original payload reached 38.00 ms with 7/100 over in the initial trial. Only the latter approach was retained.

## Implementation and tradeoffs

The outbox checks the filesystem once at construction. On the default Windows provider with NTFS, for transfer records smaller than 1024 bytes, it expands a fresh scratch file to 4096 bytes and resets its length to zero. The [length changes](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/io/RandomAccessFile.html#setLength(long)) are only an allocation hint. No bytes from the extension are read or published. The plugin writes the complete original record with [SYNC](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/nio/file/StandardOpenOption.html#SYNC), checks the final length, closes it and atomically renames it. Other providers retain their existing synchronization strategy. No padding, schema, configuration or recovery tool changes are required.

Intent publication still precedes the effect. Ready publication still requires a verified save. Temporary files are never replayed. Allocation errors take the existing I/O failure path. The technique can cost an extra cluster per small file while outstanding, which matters during an extended database outage. Performance varies with filesystem, available space, filters, hardware and concurrent I/O. [Windows write-through](https://learn.microsoft.com/en-us/windows/win32/api/fileapi/nf-fileapi-createfilew) and process termination tests do not prove power-loss durability or parent directory persistence.

## Safety checks and reproduction

All 14 Paper restart scenarios and the main Paper smoke test passed. Optional Multiverse integration was skipped. The 255 entries of the rebuilt JAR matched each updated comparison build and both live test builds. Profiling instrumentation was confined to disposable copies.

The database-enabled suite ran with SQLite, MySQL 8.4.13 and MariaDB 11.4.14. It passed 165 checks. Five duplicate Windows-specific cases were inapplicable when the child harness deliberately switched off write-through. The normal suite ran all five. All 57 applicable crash and injected I/O cases passed, including termination immediately after growing or resetting the scratch file for both intent and ready, and an injected access failure. The format test replaces records with exact lengths of 1023, 1024, 1025, 8192 and 220 bytes and verifies both intent and ready on each pass. The additional 11 SQLite integrity and cursor checks and two remote cursor checks passed.

The concurrent case also ran during the parallel regression suites. With other server fixtures on the same machine, dispatch reached 61.37 ms median and the Paper tick reached 65.14 ms median and 121.83 ms p95. All 100 ticks exceeded budget. This is a real limitation under contention. It is excluded from the isolated comparisons.

Use the [Paper fixture instructions](durable-transfer-phase-1.md#reproduction-commands) with `-Dtest=PaperTransferRegression#concurrentInventoryTransfersSurviveRestart` and the desired plugin JAR. Run one isolated server at a time. The default is 100 rounds. Add `-Dblocknexus.test.rounds=500` for the sustained test. Compare `TRANSFER_CYCLES`, `TRANSFER_TICKS` and `GROUP_COMMITTED`. A timing comparison is valid only after the restart assertions pass. The fixture accepts 100 to 500 rounds and requires the original number of movements per player every round. Use `mvn -o test "-Dtest=RecoveryRecordTest,TransferCrashTest,AlternateSyncCrashTest"` for the focused offline safety checks with cached dependencies.
