# Inventory and menu work on Paper

Phase 11 reduces work per click. The four-player workload still misses the 50 ms tick budget. No configuration, schema or recovery file migration is needed.

## Changes

- A bulk withdrawal computes capacity once. Withdrawals and Void Filter returns stop comparing stacks once the requested amount fits. Paper still supplies the storage contents array. Partial stacks must be similar, and both stack limits still apply.
- A matching deposit checks eligibility again at removal, prepares all replacements, then writes only affected storage slots. A partial removal clones the source. Armor and offhand are outside this operation.
- Nexus detection uses Paper's read-only item tags for both current and legacy markers. Server-mode clicks with an empty cursor skip the possession scan when no offer is possible. Personal menu rendering uses the same world group for every binding and balance on a page. Existing next-tick coalescing and changed-cell rendering remain in place.
- The probe now times each inventory click event separately, excluding its subsequent custody assertion. Whole-tick timing includes the assertions and Paper's other tick work.

The transfer protocol is unchanged. The plugin still publishes intent before mutation, verifies player saves before publishing replayable records and preserves ordered database settlement.

## Ubuntu ext4 measurements

The [Phase 10 environment](durable-transfer-phase-10.md) used Ubuntu 24.04 under WSL2, Paper 26.3 build 227 and SQLite. Both player and plugin data were on the ext4 virtual disk. These figures cannot predict native Ubuntu performance on LVM. Each isolated run included 100 ticks, four players and eight movements per tick, followed by a forced process stop and restart. Each run passed its custody, lifetime, balance and sequence checks. The first baseline was recorded before adding click timers.

| Run order | Median tick (ms) | p95 tick (ms) | Median deposit (ms) | Median withdrawal (ms) |
| --- | ---: | ---: | ---: | ---: |
| Phase 10 | 96.83 | 139.24 | — | — |
| Phase 11 | 90.34 | 118.39 | 10.93 | 11.15 |
| Phase 10 | 95.49 | 116.52 | 11.29 | 11.56 |
| Phase 11 | 112.06 | 132.89 | 12.36 | 12.53 |
| Phase 10 | 88.59 | 109.67 | 10.58 | 11.16 |

Both Phase 11 runs exceeded 50 ms on all 100 ticks. None of their 1,600 individual clicks exceeded 50 ms. The work accumulates across the tick. Eight serial movements would have less than 6.25 ms each after allowing for other server work. These measurements show no consistent tick improvement. This comparison uses single-stack clicks, so it does not measure the bulk-only savings.

## Recovery file experiment

A disposable Java test alternated 220-byte and 360-byte payloads on ext4. Each trial included writing, truncating to the exact length, forcing data and metadata, atomically renaming, then deleting or atomically returning the file to a private path. Byte-for-byte readback preceded simulated acknowledgement and was excluded from timing. Two runs of 200 operations per mode used fresh, recycled, recycled, fresh order. With two writers the foreground measurement ran alongside a second write to a separate path, joining before the next pair.

| Writers | Fresh medians (ms) | Recycled medians (ms) |
| --- | --- | --- |
| 1 | 3.801, 4.017 | 3.565, 3.577 |
| 2 | 3.684, 3.858 | 3.581, 3.696 |

The two-writer ranges overlap. This experiment excludes real database acknowledgement, leasing, crash cleanup and player saves. The small difference does not justify a file pool or any change to synchronization. The next useful measurement is the cost of the two remaining synchronous steps, intent publication and Paper player saving, on native server storage under load.

## Regression results

- The remote-enabled Maven run passed 171 tests with seven platform or synchronization variants skipped. Both additional MySQL and MariaDB cursor checks passed. The separate SQLite and inventory run passed 13 checks, including early exit and exact slot writes.
- The focused Linux suite passed 112 checks on each of ext4 and loop-mounted XFS, with ten assumption skips each.
- Paper passed 15 checks in the combined run. The optional Multiverse fixture was unavailable. The disposable servers used a local mirror of cached JDBC artifacts.
- The additional bulk restart scenario passed 800 movements. Each player began with three plain blocks spread across two slots and seven named blocks of the same material. The test checked the named stack after every click and after restart. Two withdrawals exceeded 50 ms while other suites ran concurrently, including one at 166.09 ms. This run is excluded from the isolated comparison.

The SHA-256 of the tested BlockNexus 1.0.0 JAR was `5aa022c8a3a08b5bf2a7b0fd754a8b82520088b1da0b29c564049801edad6e9f`.
