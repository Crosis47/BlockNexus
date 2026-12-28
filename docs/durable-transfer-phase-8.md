# Phase 8 — Paper save and pickup handling

Block Nexus builds against Paper API 1.21.11 and targets Java 21 bytecode. The runtime fixture used Paper 26.3 build 227. The older Spigot results in the investigation describe historical builds. The Geyser-Spigot integration on Paper remains available.

## Two failure cases

Paper temporarily enables world saving during `World.save(true)`. In the tested build, the normal restoration step is skipped if the native save throws. A simulated exception reproduced a disabled world ending up with autosave enabled. The plugin now restores the disabled setting even on failure, leaves the batch unconfirmed and propagates the failure. It uses Paper's public flush method directly.

After a recent world save, ordinary requests share a delayed flush. Previously, 100 urgent requests for the same delayed batch scheduled 100 additional callbacks. The test now observes one promotion to the next tick. A batch already due next tick needs no promotion. The delayed callback checks batch identity so it cannot flush a later batch. The number of physical saves for the same set of requests is unchanged.

Run `mvn -o test "-Dtest=MinecraftSavesTest"` with dependencies cached to exercise both regressions. The suite also checks malformed player data. Verification closes the underlying file even when a broken header prevents the gzip stream from opening.

## Transfer workload

Paper pickup attempts use the typed event and retain the listener ordering and veto checks. Inventory checkpoints create a YAML snapshot only when an actual cursor or crafting item needs review. Every inventory save still requires the fresh marker and full gzip validation.

The [four-client test](durable-transfer-phase-7.md) ran on isolated disposable servers with SQLite. In run order, the previous build took 51.73 ms median, the updated inventory path took 52.25 and 53.19 ms, and a repeat of the previous build took 51.93 ms. The updated path exceeded 50 ms in 198 of 200 rounds versus 184 of 200 previously. These runs preceded the urgent world scheduling fix, which the inventory-only workload does not exercise. All four restarts passed. There is no demonstrated inventory latency improvement. Dispatch time excludes the rest of the tick.

After the full suites, the final JAR took 66.54 ms median and 84.13 ms p95. A separate Phase 7 control immediately afterward took 68.20 ms median and 83.65 ms p95. Both exceeded 50 ms in every round. Both passed the forced restart and all four players' inventory and ledger checks.

All 14 Paper restart scenarios and the main smoke test passed. Optional Multiverse coverage was skipped. The database-enabled suite passed all 159 checks, along with 11 separate SQLite checks and two remote cursor checks.

Maven Central did not supply the JDBC libraries during the initial server launch. The disposable test harness used a loopback HTTP mirror of locally cached Maven artifacts for both builds. This verifies loading the libraries into a fresh server, without verifying external repository availability.
