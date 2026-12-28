# World save spikes

The two reported 88.15 ms and 84.98 ms ticks included a call to Paper's world save. The samples establish that the main thread entered that path. The profiles do not identify the triggering transfer, the number of waiting operations or the total cost of disk synchronization.

## What changed

In Phase 14 a single successful world flush could release many transfer callbacks at once. Each callback wrote and synchronized a ready file on the server thread. This added serial disk waits to a tick that had already saved the world.

Phase 15 prepares a private temporary file for the actual quantity on the existing file worker while the transfer waits for its world batch. The server thread still publishes the intent before moving items, corrects partial quantities and performs required player saves. Only encoded bytes and filesystem arguments reach the file worker. A successful world save permits atomic publication. If a write is still running at that point the callback waits for it. The work can overlap, but the number of required synchronizations stays the same.

Failed world saves discard temporary candidates and preserve the intents for review. A process stop can leave temporary files, which cannot authorize replay. If staging fails after items move, the existing ordered writer can retry sealing only after a successful save. A failed seal fences new transfers. The database cursor and manual reconciliation protocol are unchanged.

Paper 1.21.11's public World and Chunk interfaces expose no per-chunk save completion guarantee for both block and entity data. Inspection of Paper 26.3 build 227 showed that CraftWorld checks for asynchronous calls and delegates to ServerLevel. A world save event fires before completion. Using the event alone as proof, calling the world save from a worker, or omitting the flush would undermine the existing recovery boundary. An individual `World.save(true)` can still exceed 50 ms.

## Server settings and diagnostics

Start with the default of 20 in the existing `nexus` section of `plugins/BlockNexus/config.yml`. The plugin adds the setting when missing. Early file preparation works with the default. If warnings show frequent world saves during sustained play, the following optional setting targets roughly three seconds between ordinary batches at 20 TPS.

```yaml
nexus:
  world-save-interval-ticks: 60
```

The accepted range is 20 through 100. Run `/nexusadmin reload` after changing it. A batch that is already scheduled keeps its deadline. The first request after an idle period still schedules promptly. Dropped craft results can promote a batch, and shutdown drains pending work. Each world has separate scheduling. Elapsed time since the previous successful save reduces the scheduled delay, so this is an approximate interval.

Longer intervals keep the ordered database writer waiting longer. Other writes and administrative actions may wait as well. More effects may need manual review after a crash. Higher settings do little for infrequent isolated saves. The menu limits from Phases 13 and 14 do not govern these operations.

For a successful checkpoint taking at least 50 ms, the plugin logs a warning at most once per world per 30 seconds. Fine logging includes the other successful checkpoints. The log lists the world and counts of pickup, placement, drop and dropped crafting requests. `saveMs` measures Paper's synchronous save including its callbacks and autosave restoration. `completionMs` measures subsequent batch completion including waiting for and publishing recovery files. Neither field measures the entire tick or isolates disk latency. A shorter checkpoint can still contribute to a tick exceeding 50 ms.

## Pickup workload

The new `PaperTransferRegression#sustainedWorldPickupsSurviveRestart` scenario uses one local player and two native item collisions every four ticks for 50 waves. Each pickup transfers three cobblestone. It checks that all 100 entities disappear and that the balance increases by the exact amount each time. After the outbox drains, the harness forcibly stops the server, verifies stock 300, lifetime deposits 300 and cursor 100, then restarts and checks that the items are absent from both the ground and the inventory and the database is unchanged.

The test records whole Paper ticks via `ServerTickEndEvent`. It identifies save ticks via `WorldSaveEvent` for the player's world. The sample window starts with the first wave and includes the final drain. The harness uses 20 ticks unless overridden with `-Dblocknexus.test.worldInterval=60`. Measurements used Paper 26.3 build 227, Java 26, SQLite and an Ubuntu userland on WSL2 ext4. Both the world and the outbox were on the virtual disk. These are isolated measurements in a small flat world. A busy native Ubuntu server on LVM can have different serialization, plugin and storage costs.

| Build | Interval | Save ticks | Median save tick | Max save tick | All ticks over 50 ms |
| --- | ---: | ---: | ---: | ---: | ---: |
| Phase 14 | 20 | 11 | 52.00 ms | 61.90 ms | 8 / 206 |
| Phase 14 | 20 | 11 | 52.41 ms | 58.71 ms | 8 / 206 |
| Phase 15 final | 20 | 11 | 20.99 ms | 40.79 ms | 0 / 205 |
| Phase 15 final | 60 | 5 | 20.33 ms | 39.96 ms | 0 / 245 |
| Phase 14 repeat | 20 | 11 | 55.22 ms | 66.06 ms | 8 / 206 |
| Phase 15 final repeat | 20 | 11 | 21.08 ms | 39.91 ms | 0 / 205 |

All rows passed the restart checks. The 60-tick run took 40 extra ticks to settle the last pickup. The default already reduced save-tick times in this workload without increasing the interval. Earlier development trials also showed the remaining risk. In one, Paper's save took 57.95 ms followed by 1.22 ms of completion work. A world save alone can still take longer than the tick budget.

## Final validation

In the combined Paper suite, the same workload at the default interval recorded 11 save ticks with a median of 24.76 ms and a maximum of 54.34 ms. One of 207 ticks exceeded 50 ms. The isolated results show a repeatable improvement for this workload, but do not establish a production ceiling.

The new staging regression failed both cases on Phase 14. It expected one private file before the save completed and found none. Both cases passed on Phase 15. Recovery tests covered partial quantities, failed saves, forced exits around flush and publication, disk-full retry, shutdown and repeated restarts.

| Suite | Passed | Skipped or aborted | Failed |
| --- | ---: | ---: | ---: |
| Ubuntu ext4 safety | 136 | 10 | 0 |
| Ubuntu loop-mounted XFS safety | 136 | 10 | 0 |
| Maven verification including MySQL 8.4.13 and MariaDB 11.4.14 | 193 | 9 | 0 |
| Separate remote database cursor tests | 2 | 0 | 0 |
| Focused SQLite, inventory, queue and physical save tests | 32 | 0 | 0 |
| Windows offline Maven package | 187 | 15 | 0 |
| Paper smoke and transfer regression | 20 | 1 | 0 |

The suites overlap. The filesystem runs skipped platform-specific cases. The Paper suite aborted one optional test because the Multiverse fixture was unavailable. The test setup used a local mirror of cached JDBC dependencies.

The Windows build and Linux test JAR matched. The SHA-256 of `BlockNexus-1.0.0.jar` was `29B290FFA2FA39574770781A29410D87C84B915D16E7FA7130E7A9BD8BB723C4`.
