# Transfer persistence without world saves

Block Nexus no longer calls `World.save()`, `World.save(true)` or the save-all command. Paper controls its own world saves. The plugin does not toggle autosave. Player inventory transfers still use player saves and verify the marker in the player file.

## What replaces the world save

1. Keep the transfer intent and the actual movement quantity. Stage the private recovery file on the file worker as before.
2. Batch affected chunks by world. Use the placed blocks, including multi-block placements, or the interaction target. For pickups and drops, include the item locations observed from addition through settlement. Keep earlier chunk positions when items move or merge. Wait for the spawn event to finish.
3. On the server thread, ask the selected live Moonrise holders to save their dirty chunk data, entities and points of interest. Wait for queued region IO for that level, then flush the cached region files for the selected regions. This can wait behind unrelated queued disk work. It does not request snapshots of unrelated chunks or serialize level metadata.
4. A successful checkpoint permits publication of the ready files. The ordered database writer and replay protocol are unchanged. A detected checkpoint failure leaves the intent for reconciliation and stops further transfers. There is no world-save fallback.

The legacy setting `nexus.world-save-interval-ticks` still accepts 20–100 ticks and defaults to 20. It now spaces ordinary chunk batches. First requests and urgent craft drops still run promptly. No configuration or database migration is required. A slow checkpoint warning includes the world, number of chunks, request counts, `chunkMs` and `completionMs`. These durations cover only the plugin checkpoint.

## Regression evidence

The test server used Paper 26.3 build 227, Java 26, SQLite and Ubuntu under WSL2 on ext4. The test counts whole ticks via `ServerTickEndEvent` and observes `WorldSaveEvent` during the workload. An external save event can record an intermediate item location but never confirms durability.

| 100 pickups, 300 items, 20-tick interval | World save events | Ticks over 50 ms |
| --- | ---: | ---: |
| Phase 15, new zero-save assertion | 11 | Assertion failed as expected |
| Phase 16, final build | 0 | 0 of 203 |

The peak whole tick in that final run was 31.53 ms. After forced termination and restart, the SQL cursor was 100, stock and lifetime deposits were both 300, and the player and ground held zero test items. The earlier [Phase 15 isolated runs](durable-transfer-phase-15.md) also stayed under budget. The demonstrated change is removal of the 11 full world saves. This sample does not establish a production latency ceiling.

An initial prototype that saved only the pickup chunk reproduced duplication. An item saved in another chunk returned after forced restart with three items on the ground and three already credited. The corrected test moves the item from the pickup chunk into a negative-coordinate chunk, explicitly saves it from the test fixture, then moves it back in the same tick. After restart the ledger holds three and the original entity is absent. A gold block placed in an unrelated chunk after the fixture save is also absent, confirming that the transfer did not persist that dirty chunk.

## Final verification

| Suite | Passed | Skipped or aborted | Failed |
| --- | ---: | ---: | ---: |
| Windows offline Maven package | 188 | 15 | 0 |
| Ubuntu ext4 safety and recovery | 113 | 5 | 0 |
| Paper smoke and selected transfer regressions | 9 | 1 | 0 |

The suites overlap. Paper covered pickup, item movement, placement, drop, save before SQL, unload and disable, interrupted crafting with reconciliation, and the broader admin and inventory smoke test. The optional Multiverse fixture was unavailable. No remote database servers were exercised in this phase.

The tested Linux copy and Windows package matched SHA-256 `D5ED024A9A4300C0332F002B6D23FD903A18F5A8E7C2A1925543CCA7DE9ED187`. A method reference scan of all 218 packaged classes found no calls to Bukkit `World.save` or `World.setAutoSave`. The player save call remains.

## Compatibility and limits

Paper's public API lacks a durable completion signal for both block and entity data in an individual chunk. The bridge uses internal Moonrise methods. Their signatures were checked on Paper 1.21.11 and 26.3. Only the latter was exercised here on a running server. Missing required methods prevent plugin startup. Recheck on Paper upgrades.

The tracker samples active dropped items at tick end and observes external save events. Its cost scales with loaded items. Very large item farms, arbitrary third-party teleports and independent changes to containers or other chunks were not exhaustively tested. A detected world change or unavailable required chunk can suspend transfers for review. Paper can log internal IO errors without propagating them to callers. A process-kill test cannot establish atomicity across Minecraft and SQL or protection against hardware failure. The production Ubuntu LVM volume and live world have not been tested.
