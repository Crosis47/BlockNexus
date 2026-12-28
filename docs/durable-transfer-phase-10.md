# Ubuntu inventory transfer measurements

The [Windows optimization](durable-transfer-phase-9.md) uses an NTFS allocation property. On Linux, the plugin now overlaps two independent file synchronizations for inventory-only transfers. This needs no configuration or data migration. The Windows allocation path remains separate.

## Checking the relevant filesystem

Run this from the Minecraft server directory. If the plugin has not yet created its directory, substitute the intended parent directory. For a container, check the host path backing the data volume as well.

```bash
findmnt -T plugins/BlockNexus -o TARGET,SOURCE,FSTYPE
```

Check the primary world directory separately if player saves live on a different mount. Storage latency depends on the underlying disk, virtualization and other writers as well as the filesystem type.

## Ordering and failure handling

On Linux's default Java filesystem provider the file worker writes the planned quantity to a private temporary file while the server thread writes and synchronizes the intent. The worker sees only encoded bytes, a path and a file allocation flag. It has no access to Bukkit, the database or the decision to publish.

1. The inventory effect still waits for successful intent publication. A failed intent discards the candidate. A process crash can leave an ignored temporary file.
2. For a full effect the server thread saves the player and verifies the fresh marker. It joins the candidate write and atomically publishes the ready record only after successful verification.
3. For partial delivery the existing checkpoint corrects the intent. A separate temporary file records the actual movement. The full-quantity candidate cannot be published. Zero movement, a thrown effect and a failed save retain their existing semantics.
4. The ordered writer still waits for settlement. A failed candidate write after a saved effect uses the existing seal retry and transfer fence. Unused candidates are joined and discarded before returning.

Both Linux files still use `FileChannel.force(true)`. No synchronization is skipped or shared across transfers. The extra temporary write on a cancelled or partial operation is a tradeoff. The Linux scheduling change also applies on other default-provider filesystems, where performance has not been established.

## Environment and investigation

These tests used an isolated Ubuntu 24.04.5 LTS userland on the WSL2 Linux 6.18.58.1 kernel, OpenJDK 26.0.2.1, Paper 26.3 build 227 and SQLite. The first test directory was on the WSL ext4 volume with ordered data. The second was on a private loop-mounted XFS image backed by that volume. Both the world and plugin storage were inside the test directory. No timed server files were on the Windows workspace mount or tmpfs. XFS had an extra storage layer, so these measurements cannot rank the filesystems or predict latency on a native Ubuntu server.

The separate ext4 profile measured 5.85 ms median for the intent write and sync, 6.48 ms for the Paper player save, 0.09 ms for marker verification and 3.02 ms for the background ready write. The main thread spent only about 0.001 ms waiting for the ready file. The ready write overlapped the player save, so its time cannot simply be added to main-thread time. Inspection of Paper's `NbtIo` showed synchronous output options on this build. The profile motivated moving that competing write earlier.

A separate trial wrote the temporary ready bytes first, then synchronized the intent and ready file serially before the effect. That took 111.65 ms median per tick on ext4 and 195.77 ms on the XFS image. This variant was discarded. Fresh-file tests also found no consistent advantage to switching Linux to `SYNC`. Data-only synchronization and changes to host mount settings were excluded.

## Paired comparisons

Each run used four players on one disposable Paper server. Each player deposited three cobblestone and withdrew them every tick for 100 ticks. The harness checked each movement, waited for the outbox to drain, terminated the process, restarted it and verified all four players. The database cursor had to be 800, with 300 lifetime deposits per player and no remaining stock. All eight comparisons passed the custody and restart assertions. The Linux experiment used a local HTTP mirror of cached JDBC dependencies. Both builds used the same harness.

| Filesystem | Pair | Previous tick median | Updated tick median | Previous p95 | Updated p95 |
|---|---:|---:|---:|---:|---:|
| ext4 | 1 | 105.19 ms | 88.47 ms | 118.28 ms | 112.47 ms |
| ext4 | 2 | 106.26 ms | 86.08 ms | 123.56 ms | 114.09 ms |
| XFS image | 1 | 165.95 ms | 136.40 ms | 185.23 ms | 156.45 ms |
| XFS image | 2 | 150.07 ms | 132.38 ms | 182.82 ms | 158.22 ms |

These are Paper tick durations. Median ext4 ticks improved by 16% and 19%. All 100 ticks exceeded 50 ms in every run. Peak latency did not consistently improve. The Windows percentage of ticks under budget does not carry over to these Linux tests.

## Recovery verification

All 14 Paper restart scenarios and the main smoke test passed on the Ubuntu ext4 fixture. Optional Multiverse integration was skipped. The rebuilt plugin and the JAR exercised in the Ubuntu comparisons had identical SHA-256 hashes.

The focused Linux suites passed 112 checks per filesystem. Ten additional invocations per filesystem were Windows-only cases. The new child-process tests stop the JVM after the private candidate is written but before the intent is published, and inject an intent write failure. Other checks cover partial delivery, zero delivery, exceptions, failed saves, SQL ordering and repeated recovery. The cleanup test initially injected an exception before the temporary filename was returned to the caller. The final version fails inside the write cleanup scope and still requires an empty temporary directory. The earlier separate creation-fault test remains in place.

The Windows regression run with SQLite, MySQL 8.4.13 and MariaDB 11.4.14 passed 169 checks. Seven OS or synchronization-specific invocations were inapplicable. The separate 11 SQLite and two remote cursor and integrity checks passed. The database runs verify correctness and do not measure remote database throughput on Ubuntu.

## Reproducing on Ubuntu

Use an isolated test checkout and an empty test directory on the intended filesystem. Use a compatible Java runtime and set the three absolute fixture paths described in the [original test setup](durable-transfer-phase-1.md#reproduction-commands). The command below assumes Minecraft EULA acceptance. Run each version separately with the same dependencies. The directory for the test server must have space for the disposable Paper cache, world and database.

```bash
mkdir -p "$PWD/target/transfer-fixtures"
findmnt -T "$PWD/target/transfer-fixtures" -o TARGET,SOURCE,FSTYPE
mvn -DskipTests package
mvn test '-Dtest=PaperTransferRegression#concurrentInventoryTransfersSurviveRestart' \
  "-Djava.io.tmpdir=$PWD/target/transfer-fixtures" \
  "-Dblocknexus.test.pluginJar=$PWD/target/BlockNexus-1.0.0.jar" \
  "-Dblocknexus.test.paperJar=$TEST_PAPER_JAR" \
  "-Dblocknexus.test.paperCache=$TEST_PAPER_CACHE" \
  "-Dblocknexus.test.geyserJar=$TEST_GEYSER_JAR" \
  -Dblocknexus.test.acceptEula=true
```

Use `TRANSFER_TICKS` for Paper's tick duration and `TRANSFER_CYCLES` for the time spent dispatching and checking eight movements. Only compare successful runs. Power-loss behavior, storage-controller caching, LVM performance and production tick latency remain unverified.
