# Phase 7 — Concurrent inventory transfers

## Four players on one server

The fixture connects four offline loopback clients to one disposable server. Each player starts with three cobblestone and a personal Nexus. On each of 100 successive ticks the probe dispatches a deposit and withdrawal for each player's open view. The server processes these events sequentially on the main thread. It checks the physical inventory and personal stock after every movement.

The probe waits for the outbox to drain, kills the server process and reconnects all four clients after restart. Each must have three cobblestone, zero stored and 300 lifetime deposits. The database cursor must be 800 before and after the restart. The single-player control remains available separately.

## Windows measurements

Isolated Paper 26.3 build 227 with SQLite, using the same workload in both orders. Each row represents 400 pairs. The first three timing columns cover dispatch and checks for all eight movements in one round. The elapsed column includes scheduling and the final drain check.

| Build in run order | Median ms | p95 ms | Max ms | Rounds over 50 ms | Elapsed ms | Final drain check ms |
|---|---:|---:|---:|---:|---:|---:|
| Phase 6 | 55.37 | 66.29 | 76.11 | 100 | 5923 | 4 |
| Phase 7 | 51.45 | 61.11 | 85.06 | 86 | 5559 | 3 |
| Phase 7 | 52.71 | 60.35 | 93.76 | 99 | 5679 | 5 |
| Phase 6 | 55.70 | 65.29 | 88.00 | 100 | 5948 | 4 |

Median and p95 improved in both comparisons. Worst-case latency did not consistently improve. Dispatch alone exceeded the 50 ms tick budget in 185 of 200 updated rounds. These measurements exclude other tick work and client network latency. They do not establish sustainable 20 TPS under this load. Other filesystems, player save sizes and simultaneous world flushes can change the result.

One isolated Spigot 1.21.11 build 4598 comparison used the same SQLite workload. Median dispatch fell from 92.50 to 86.88 ms and p95 from 98.40 to 92.99 ms. The maximum rose from 133.96 to 145.87 ms. All 100 rounds exceeded 50 ms on each build. Total elapsed time fell from 9672 to 9145 ms, including a 1 ms final drain check in both runs. Both restarts passed.

## Save and recovery boundaries

Inventory-only transfers still synchronously publish an intent before moving items and correct the intent for partial delivery. After the effect, one file worker writes and synchronizes the actual quantity in a temporary file while the server thread saves and verifies the player. The worker receives bytes and a path. It cannot publish a ready record or access Bukkit.

The server thread joins the write and atomically renames the temporary file only after successful verification. The next transfer cannot enter during this checkpoint. The SQL writer keeps its original queue position and never performs staging. A blocked SQL writer therefore cannot block a later saved effect from getting a ready record.

If the player save fails, the temporary file is discarded and the intent remains for review. If staging or publication fails after a successful save, the ordered writer retries sealing under the existing transfer fence. A process stop can leave a stray temporary file, which recovery ignores. No changes to database schema, recovery formats or configuration are required. Ground, placement, upgrade and filter checkpoints retain their existing paths.

## Regression coverage

All 14 scenarios passed on each of Paper 26.3 build 227 and Spigot 1.21.11 build 4598. When these suites shared the machine with other fixtures, the four-player median rose to 83.78 ms on Paper and 154.83 ms on Spigot. Every round exceeded 50 ms on both servers. Different fixtures ran at different times, so those numbers cannot rank the servers.

The 158 checks with MySQL 8.4.13 and MariaDB 11.4.14 enabled included 52 child-process crash and I/O cases. All passed, as did 11 additional SQLite integrity and cursor checks and two remote cursor checks. The main Paper smoke test passed. Optional Multiverse coverage was skipped.

## Reproduction

Use the [Paper fixture setup](durable-transfer-phase-1.md#reproduction-commands) or [Spigot setup](durable-transfer-phase-6.md#reproduction) with `-Dtest=PaperTransferRegression#concurrentInventoryTransfersSurviveRestart`. Run it by itself when timing. Look for `TRANSFER_CYCLES` and `GROUP_COMMITTED` in the test output. The full class also runs the original custody scenarios.

Run `mvn -o test "-Dtest=MinecraftSavesTest,TransferCrashTest,AlternateSyncCrashTest"` for checkpoint failures, partial delivery, blocked SQL, abrupt stops and injected I/O faults on both sync paths. Process termination leaves the operating system running. Power loss is untested.
