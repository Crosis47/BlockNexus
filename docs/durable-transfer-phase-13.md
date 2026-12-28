# Personal menu transfer pacing

The optional server-wide limit trades throughput for shorter ticks. It does not speed up a player save or guarantee 20 TPS. A single slow save can still exceed 50 ms.

## Enabling pacing

The plugin adds the setting to existing configurations with a default of zero. To try the measured limit, edit the existing `nexus` section in `plugins/BlockNexus/config.yml` and run `/nexusadmin reload`.

```yaml
nexus:
  menu-transfers-per-tick: 2
```

Use a nonnegative integer. Set it back to `0` to restore immediate handling. With a limit of two, 20 TPS allows up to 40 starts per second across the server. A request that finds a full inventory, an empty node or a changed snapshot can consume a slot without moving anything.

## Which clicks count

- Personal menu shift-click deposits of a stack or all matching items, Java node withdrawals and Bedrock withdrawal taps share one allowance.
- Cursor offers, drag actions, admin menus, crafting, automated pickups, placement and drops retain their existing behavior. A shift deposit with an occupied cursor can run immediately within budget, but cannot wait.
- When the allowance runs out, each player can have one request waiting. Further requests from that player and requests beyond ten ticks of queue capacity receive a busy message. Do not assume a second click will run after a queued deposit.
- Waiting requests run in arrival order on the server thread. The scheduler waits at least one tick. New arrivals cannot bypass the queue. Requests expire after ten ticks.

## Custody

The menu cancels vanilla handling of the original click. A queued request has no inventory reservation, journal record or sequence number. Closing the menu, reloading or disabling cancels pending work. A restart drops any requests that have not begun, leaving the items where they were.

Before executing, the plugin checks the player, world, game mode, open view, permission, cursor, page, inventory contents, world group, binding revision, network membership and balances. A mismatch cancels the request. A deferred withdrawal cannot unbind an empty node. The normal transfer path still checks capacity and eligibility and records the actual quantity. The [Phase 12 checkpoint and recovery protocol](durable-transfer-phase-12.md) is unchanged.

## Paper measurements

The same plugin JAR ran in disposable Paper 26.3 build 227 servers with four local clients and SQLite on Ubuntu under WSL2. Player files and the outbox were on ext4. The plugin uses Paper's server tick counter. The figures below are whole-tick durations reported by Paper. They do not predict a native Ubuntu server on LVM.

### Completing 800 movements

With pacing disabled, each player deposited three blocks and withdrew them immediately on each of 100 ticks. With pacing enabled, all four players requested deposits together, waited for both pairs to finish, then requested withdrawals together. This repeated for 100 rounds. The two workloads completed the same amount of work with different click timing. The test checked inventory and ledger state every tick, then checked all four players, lifetime deposits, empty stock and cursor 800 after forced termination and restart.

| Limit in run order | Median tick | p95 | Over 50 ms | Elapsed through drain |
| --- | ---: | ---: | ---: | ---: |
| Disabled | 90.42 ms | 122.75 ms | 100 / 100 | 9.48 s |
| 2 | 20.62 ms | 27.19 ms | 5 / 400 | 19.80 s |
| 2 | 22.02 ms | 29.97 ms | 2 / 400 | 19.76 s |
| Disabled | 91.03 ms | 112.35 ms | 100 / 100 | 9.38 s |

### Sustained overload

The separate overload case submitted eight clicks every tick for 100 ticks with the limit set to two. During that window 200 item movements completed. The median was 32.18 ms, p95 was 52.88 ms and 7 of 100 ticks exceeded 50 ms. The slowest tick took 438.99 ms. This includes the first tick with fixture setup. Several clicks targeted slots emptied by earlier movements, and excess requests could be refused. The difference between clicks and movements is not a count of queued requests.

After the input stopped, the harness let outstanding actions drain and withdrew remaining stock. All four players made progress. The test verified each player's lifetime deposits and inventory, zero outstanding stock and the exact sequence after restart. It enforces the two-start limit through the drain and cleanup ticks as well.

### Validation and limits

The first development run exposed a scheduler loop when zero-delay work ran again during the same Paper scheduler heartbeat. The disposable server was stopped and the implementation now uses an explicit one-tick delay. A separate run changed a pending deposit's amount, closed another view, rebound a node and changed a cursor. The stale clicks moved no items. All subsequent 800 movements and restart checks passed. With other suites running concurrently, that run measured 38.15 ms median, 61.44 ms p95 and 46 of 400 ticks over 50 ms.

The queue tests cover FIFO order, one pending action per player, tick rollover, capacity, cancellation, expiry and sharing the tick allowance between queued and immediate work. The focused ext4 and loop-mounted XFS suites each passed 123 checks with ten platform-specific skips. Maven verification with MySQL and MariaDB enabled passed 180 checks with nine skips. The separate cursor suite passed two checks and the focused SQLite, inventory and queue suite passed 16.

The combined Paper suite passed 18 checks with zero failures. The optional Multiverse fixture was unavailable. The tests used an isolated local mirror of cached JDBC artifacts. The timed clients exercised Java menu clicks. Live Bedrock input latency remains unmeasured.

The tested BlockNexus 1.0.0 JAR has SHA-256 `28c2264c8e0ccf1b2e3d2ed7ab9e48bc52b33d43ad2588fad2fe6283fdce92a5`.
