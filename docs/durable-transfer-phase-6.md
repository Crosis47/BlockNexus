# Phase 6 — Synchronous transfer writes and server coverage

## Timing the transfer path

The [Phase 5 workload](durable-transfer-phase-5.md) uses a single connected player and dispatches a deposit followed by a withdrawal each tick for 100 ticks. The probe checks all 200 effects, waits for the outbox to drain, forcibly stops the server and checks inventory, balance, cursor and lifetime totals after restart.

A disposable instrumented build on Windows measured the median write and flush portion at 4.36 ms per intent and 3.73 ms per ready record. Player saving took 1.91 ms and marker verification took 0.32 ms per movement. The instrumentation was excluded from the comparison runs and plugin build.

On the default Windows filesystem the outbox now opens its temporary file with Java's `StandardOpenOption.SYNC`. Each write synchronizes contents and metadata. Other providers retain `FileChannel.force(true)`. Both strategies close the completed temporary file before the atomic move. A failed write leaves the original target intact. Cleanup runs on failure, and any cleanup I/O error is attached to the original failure. No player effect runs before the intent is published, and SQL still waits for the saved effect and sealed record.

| Isolated Paper 26.3 build 227 run | Median pair | 95th percentile | Maximum |
|---|---:|---:|---:|
| Phase 5 baseline rerun | 20.23 ms | 22.32 ms | 30.80 ms |
| Phase 6 first run | 14.91 ms | 18.03 ms | 30.56 ms |
| Phase 6 repeat | 15.04 ms | 16.85 ms | 26.17 ms |

These are elapsed times for dispatch and assertions. The 26% median reduction compares the repeat to the baseline on this machine. It excludes asynchronous SQL drain time. It does not predict multiplayer tick latency, large-world flushes, network filesystems or performance on a different OS.

With several server fixtures running concurrently, the final build took 28.53 ms median, 38.29 ms at the 95th percentile and 108.97 ms maximum on Paper. Spigot took 49.81 ms median, 69.12 ms at the 95th percentile and 99.13 ms maximum. The server workloads were different and these numbers do not rank the platforms. They show that a pair can still exceed a 50 ms tick budget under contention.

## Spigot world saves

The first placement probe timed out because the Spigot client did not read nested chat components. Once the client recognized the gesture request, the same restart check exposed a separate defect. The server saw a block and a balance of two before termination. On restart the block was absent and the balance was still two. The separately flushed control retained the block.

Spigot 1.21.11 build 4598 calls the native world save with flushing disabled in `CraftWorld.save()`. Its public API does not expose Paper's `World.save(true)`. Block Nexus now requests a synchronous save of the affected world through the native three-argument method. The adapter checks the Spigot or Mojang method name, progress listener type, boolean parameters and return type. It restores the original automatic save setting even on failure. An unknown mapping or failed call leaves the intent for review and prevents a later SQL claim. The regression for an unsupported world verifies that the no-argument save is never substituted.

The specific Spigot runtime tested here uses `WorldServer.a(IProgressUpdate, boolean, boolean)`. Other builds may change their internal names. Paper continues using the public flush API. A flush call cannot prove what survived an actual device failure.

## Reproduction

Run `mvn test "-Dtest=TransferCrashTest,AlternateSyncCrashTest"` for the 21 child-process cases on each path. The alternate suite inverts only the strategy selection in the disposable child. The harness checks the actual channel options. It interrupts after a write and at the synchronization boundary before publication. On the explicit flush path the latter is immediately after force. On the synchronous path it is after close and before rename. The injected write and rename failures, abrupt stops, custody and restart assertions apply to both paths.

Use the [Paper commands](durable-transfer-phase-1.md#reproduction-commands) with `-Dtest=PaperTransferRegression#sustainedInventoryTransfersSurviveRestart` for isolated timing. Run the full class for all custody cases.

The same test class can run on Spigot 1.21.11 build 4598 with Java 21. Make `minecraft-protocol` 1.68.0 available to Node through the normal module search path or `NODE_PATH`. Supply absolute paths for the JDK executable and Spigot JAR. Only run with Minecraft EULA acceptance. The fixture creates offline loopback servers in disposable directories.

```powershell
mvn -o -DskipTests package
mvn -o test "-Dtest=PaperTransferRegression" `
  "-Dblocknexus.test.acceptEula=true" `
  "-Dblocknexus.test.pluginJar=$PWD/target/BlockNexus-1.0.0.jar" `
  "-Dblocknexus.test.spigotJava=$env:TEST_SPIGOT_JAVA" `
  "-Dblocknexus.test.spigotJar=$env:TEST_SPIGOT_JAR"
```

Process termination verifies restart behavior with the OS still running. The tests do not cover sudden power loss, parent directory persistence, controller caches or VM resets. The plugin version, recovery formats, database schema and configuration are unchanged.

## Verification

The final build passed all 13 restart scenarios on Paper 26.3 build 227 and all 13 on Spigot 1.21.11 build 4598. Both servers reloaded a placed block with two units left in storage. Native Q drop, upgrade, pickup, saved-world-first, interrupted writer shutdown, manual craft reconciliation, the inventory cycles and all filter cases passed. The main Paper smoke scenario passed. Its optional Multiverse scenario was skipped.

Both sets of 21 child-process tests passed. The remote-enabled run passed 144 tests, including MySQL 8.4.13 and MariaDB 11.4.14. The separate remote cursor cases passed on both backends. After the Spigot adapter change and its additional unsupported-world test, the final local package passed 139 tests with six remote cases skipped. The 11 separate integrity and SQLite cursor cases also passed.

The rebuilt `target/BlockNexus-1.0.0.jar` has SHA-256 `23D60B886CFCCDFA81D73225056C9ADF79865CC431B475F5AD2EC2F329683E35`. All 254 entries matched the final Paper, Spigot and smoke test builds.
