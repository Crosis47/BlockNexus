# Elapsed time during menu bursts

Phase 14 adds an optional elapsed-time check to [personal menu pacing](durable-transfer-phase-13.md). When a player already has a request waiting, repeated shift deposits and withdrawal clicks skip redundant inventory and node checks. A player receives at most one busy notice per 20 ticks while the menu stays open. Closing the menu clears that player's pending action and notice cooldown.

## Configuration

The plugin merges missing settings into the existing `nexus` section of `plugins/BlockNexus/config.yml`. Both limits default to zero. For the combination tested here, use the following values and run `/nexusadmin reload` after editing.

```yaml
nexus:
  menu-transfers-per-tick: 2
  menu-transfer-budget-ms: 18
```

The count must be positive for the timer to apply. Setting the timer to zero preserves count-only pacing. The first start in each tick is always allowed. The next start needs both a remaining count slot and elapsed time below the configured threshold. Immediate and queued requests share the same clock. The interval starts at the first admission and includes any intervening work. It does not measure the entire Paper tick.

The 18 ms setting can defer a second transfer after a slow first one. It cannot cap the duration of an individual transfer or guarantee a 50 ms tick. A lower threshold can reduce throughput and cause more clicks to be refused or expire under the existing one-request-per-player and ten-tick limits. The checkpoint, save verification and ordered database writer are unchanged.

## Isolated overload results

Four local clients issued eight clicks every tick for 100 ticks on Paper 26.3 build 227, SQLite and an Ubuntu ext4 virtual disk under WSL2. Every run used a count limit of two. The harness checked inventory and ledger state during the burst, drained the queue, withdrew outstanding stock and verified the database cursor and lifetime deposits across a forced restart. Movement counts cover the 100 input ticks only. Some clicks target empty slots or arrive while the player already has a request waiting.

| Run in order | Movements | Median tick | p95 tick | Ticks over 50 ms |
| --- | ---: | ---: | ---: | ---: |
| Phase 13 | 200 | 21.48 ms | 33.83 ms | 2 |
| Phase 14, count only | 200 | 23.30 ms | 41.98 ms | 4 |
| Phase 14, 18 ms | 199 | 23.68 ms | 36.24 ms | 3 |
| Phase 14, 18 ms | 199 | 23.57 ms | 43.13 ms | 3 |
| Phase 14, count only | 200 | 23.40 ms | 38.21 ms | 4 |
| Phase 13 | 200 | 23.38 ms | 39.09 ms | 4 |

These results show no consistent speedup on the unmodified test storage. The number of completed movements changed little. The timer is intended for servers where one transfer sometimes consumes most of the available tick time. Native Ubuntu on LVM and live Bedrock inputs were not measured.

## Simulated slow saves

A separate disposable JAR requested an 18 ms pause with `LockSupport.parkNanos` before each inventory checkpoint's real `player.saveData()`. This call can return early. The pause was guarded by the generated fixture marker and is absent from the delivered JAR. Both modes used the same instrumented JAR and the same 800-click workload. A timer-specific preflight ran before measurement to check that a click arriving after the cutoff was deferred and cancelled on close.

| Run in order | Movements | Median tick | p95 tick | Ticks over 50 ms |
| --- | ---: | ---: | ---: | ---: |
| Count only | 200 | 62.84 ms | 74.00 ms | 100 |
| 18 ms timer | 108 | 30.09 ms | 52.22 ms | 9 |
| 18 ms timer | 110 | 32.89 ms | 55.91 ms | 7 |
| Count only | 200 | 60.26 ms | 66.77 ms | 99 |

The timer reduced over-budget ticks from 199 of 200 to 16 of 200 by admitting fewer starts. It completed 218 movements during the two bursts compared with 400 for count-only pacing. Both timer runs still exceeded 50 ms at the 95th percentile. All four runs passed the restart and custody checks.

## Validation

The ext4 and loop-mounted XFS suites each passed 125 checks with ten platform skips. Maven verification with MySQL and MariaDB enabled passed 182 checks with nine skips. Both remote cursor checks and 18 focused SQLite, inventory and queue checks passed. Paper passed 19 checks including the late-click preflight. The optional Multiverse fixture was unavailable. The isolated servers used a local mirror of cached JDBC dependencies.

The rebuilt BlockNexus 1.0.0 JAR matched the Ubuntu test artifact with SHA-256 `ec0552dd5550e7918bfb19d9ee5cb734eac87311954fb9097392e18a3dee9be4`.
