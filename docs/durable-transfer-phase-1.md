# Phase 1 — durable transfer reliability

**The cursor can silently discard a delivered upgrade.** This happened on SQLite, MySQL and MariaDB. Paper reproduced the ordering with a real craft, a native pickup and another plugin changing the result's metadata. A second class of failures survives even perfect SQL replay. A Minecraft save can precede an acknowledged inventory or chunk mutation. A third failure accepts a structurally valid but corrupted balance.

## Baseline and execution

Investigated `399f566775c5a452f36347a0bd5a3428a3c3525c` (Block Nexus 1.0.0). The sole commit after `77e37b3ee1d79ab43b87efbf381879647c9bbcee` changed network history display, NetworkedBinsTest and PaperSmokeProbe. At entry 66 local modifications disappeared under `git diff --ignore-cr-at-eol --stat`. All were preserved. The harness changes test sources only. Nine existing PaperSmokeIT utility methods are now package-visible for reuse. No synchronization or production protocol changes.

Windows 11, Maven 3.9.15, JDK 26.0.2 for local and Paper runs, JDK 25.0.5 for the remote profile, Java 21 bytecode. Fresh SQLite files, disposable loopback MySQL 8.4.13 and MariaDB 11.4.14, generated flat worlds, offline test users. No existing world or player data needed. Paths below are relative to `src/main/java/com/example/blocknexus/` for production and `src/test/java/com/example/blocknexus/` for tests.

| Run | Result |
|---|---|
| Existing tests before adding cases, SQLite | 67 passed, six remote cases skipped |
| Maven verify with remote profile and fresh databases | **105 passed**, zero skips, including 21 TransferCrashTest and 11 TransferReliabilityTest |
| CursorGapRegression and TransferIntegrityRegression | **9 failed**, 1 passed, zero errors |
| RemoteCursorRegression | **2 failed**, zero errors |
| PaperTransferRegression, Paper 26.3 build 227 | **9 failed**, 2 passed. See physical matrix and native cursor case |
| Existing paper-smoke profile | Main scenario passed including repeated joins, native upgrades, admin scopes, pickup vetoes and filter restart. Optional Multiverse scenario skipped |
| Spigot 1.21.11 build 4598, Java 21, separate cached pickup fixture in a fresh world | 19 checks passed including partial and zero fit, ownership, delay, veto, capped overflow, Creative, Void Filter and successful/cancelled projected Q. This external fixture is supplementary and is not part of the Maven count |

### Reproduction commands

Run in a disposable source copy with the working tree changes included. Maven needs the project's normal dependencies. The explicit `*Regression` classes intentionally exit nonzero on this baseline. They contain strict safety assertions and are outside Surefire's default `*Test` selection. Run all three regression commands separately when comparing a change. A timeout, missed injection, startup error or different failed assertion requires investigation even when the failure count matches.

```powershell
mvn test "-Dtest=TransferCrashTest,TransferReliabilityTest"
mvn test "-Dtest=CursorGapRegression,TransferIntegrityRegression"
```

For the remote regression, create an **empty** `nexus_gap` schema on each disposable loopback server. The tests reject populated schemas. Supply ports, local test accounts and passwords for those fresh servers. The following example assumes disposable root accounts and the indicated environment variables. Configure the existing six backend checks separately as described under `remote-transfer-tests` in README, with distinct empty schemas for transfer, migration and writer tests per server. The remote regression selects its own schema.

```powershell
mvn -Premote-transfer-tests test "-Dtest=RemoteCursorRegression" `
  "-Dblocknexus.test.gap.mysql.port=$env:TEST_MYSQL_PORT" `
  "-Dblocknexus.test.gap.mysql.password=$env:TEST_MYSQL_PASSWORD" `
  "-Dblocknexus.test.gap.mariadb.port=$env:TEST_MARIADB_PORT" `
  "-Dblocknexus.test.gap.mariadb.password=$env:TEST_MARIADB_PASSWORD"
```

Run the Paper regression with EULA acceptance, Paper 26.3 build 227 and a compatible Geyser-Spigot JAR for ProbeClient's protocol classes. The optional cache path supplies only libraries, versions and cache. The test generates its own server directories and selects loopback ports. A fresh package step is required because the test launches the plugin JAR. In PowerShell, after setting the three input paths to absolute paths, run

```powershell
mvn -DskipTests package
mvn test "-Dtest=PaperTransferRegression" "-Dblocknexus.test.acceptEula=true" `
  "-Dblocknexus.test.pluginJar=$PWD/target/BlockNexus-1.0.0.jar" `
  "-Dblocknexus.test.paperJar=$env:TEST_PAPER_JAR" `
  "-Dblocknexus.test.geyserJar=$env:TEST_GEYSER_JAR" `
  "-Dblocknexus.test.paperCache=$env:TEST_PAPER_CACHE"
```

Use `-Dtest=PaperTransferRegression#nativeCraftAndCollision` for just the cursor case. The other method names below select each group. The parent waits for observed startup and custody markers, then either stops gracefully or forcibly terminates its own server process. Server ticks allow native event completion. The tests check SQL before restarting and read the reloaded physical state on the new server. Separate runs may have different UUIDs and ports. Only use disposable test storage. TransferRecovery actually mutates the outbox.

## Cursor investigation

1. `NexusUpgradeListener.java:139–184,221–249,257–274,360–367` validates the player, recipe, result and action, reserves an upgrade and tags its result. Settlement runs later. A subsequent click, drag, close or quit by that player can settle it earlier (186–204). The pending map excludes another simultaneous craft for the **same** player. It does not exclude pickups or another player's craft.
2. `StorageManager.java:462–493,524–540` excludes an active placement pool and network transitions where relevant. The craft never reserves that pool. `DurableTransfers.java:58–64,98–109` increments pending and queues a waiter without closing admission. `StorageDatabase.java:211–245` uses one FIFO worker. An eligible transfer can be prepared, performed, sealed and queued behind the waiter. Synchronous admin operations checking `hasPending()` are a different case (StorageManager 1052–1053,1169).
3. `DurableTransfers.java:131–155` blocks **new** admission on ambiguity and fails the observation future. The worker returns and runs the already queued drain (158–175,189–217). `TransferOutbox.java:24–25,78–92` assigns one writer ID across players, groups, stock, placements and upgrades. Network changes also consume a token and call claim directly (StorageManager 1493–1505,1536–1564).
4. `TransferOutbox.java:112–145` initially blocks startup for any unmatched intent. `TransferRecovery.java:13–20` under the lease with moved 1 seals the upgrade, or with 0 discards the intent. Neither decision writes an admin GUI audit. Listing or resolving an intent supplies no proof of a SQL grant.
5. `StorageMigration.java:102–107,160–177` checks the source endpoint and dataset and runs `DurableTransfers.recover` (220–225). `TransferPersistence.java:34–45,100–114` only advances a cursor strictly below the requested sequence. A false claim skips the entire mutation, commits normally and leads to acknowledgement (TransferOutbox 106–110). There is **no receipt for N**. An empty outbox can now coexist with the wrong capacity.

### Reproductions and controls

`CursorGapRegression.reconciliationMustSurviveLaterCommit` uses StorageManager, its real writer, SQLite, fresh leases, TransferRecovery.main, migration and cache reloads. Only the server facade and physical callback are simulated. Each variation checks that the later transfer waits, becomes durable after ambiguity, new transfers are refused, unmatched startup fails, resolution cannot be repeated, and three successive boots preserve the final state. Zero stored slots means the default one unlocked node, not zero playable capacity. Target after delivery is two.

| Case | Observed after resolution | Result |
|---|---|---|
| SAME_PLAYER, OTHER_PLAYER | Cursor 2, pickup and lifetime 3, stored slots 0 on all boots | Fail |
| OTHER_GROUP | Later player's other group credited 3, first group missing upgrade | Fail |
| NETWORK | Link token 1, craft 2, pickup 3. Active members 2, deposit 3, withdrawn 0, first player's upgrade missing | Fail |
| CONFIRMED_CRAFT | Second owner retains two slots, first has no row | Fail |
| TWO_GAPS | Two distinct owners unresolved, third operation commits. Both grants absent after resolving both | Fail |
| LOST_ACK | First JDBC commit actually succeeds, then throws. Reconnect retries pickup once logically, cursor 2 hides upgrade | Fail |
| NOT_DELIVERED | Resolution 0, no grant, later stock intact | Pass |
| membershipClaimAlsoSharesTheTransferCursor | A linked member leaves after another player's reservation. Network dissolves, claim overtakes craft, missing grant | Fail |
| TransferReliabilityTest.deliveredAmbiguityWithoutOvertakeRestoresCapacity | Same manual resolution 1 without a later claim, one row and two slots on both boots | Pass |
| RemoteCursorRegression.remoteClaim | Different player pickup, both InnoDB servers retained 3 stock, 3 lifetime, cursor 2, slots [0, 0] | Fail on both |

**Live admission proof.** `smoke/TransferProbe` prepares a real Survival workbench and ProbeClient sends a result-drop packet. During CraftItemEvent MONITOR, after BlockNexus reserves N, it invokes the server's native item collision method on an eligible three-cobblestone entity. The plugin performs its normal pickup checks and removes the entity. During PlayerDropItemEvent a second plugin adds a provenance tag. Exact equality with the reserved result fails. The grid was consumed and one two-slot Nexus was physically spawned. Paper logged unconfirmed sequence 1, then the pickup was acknowledged with cursor 2. After clean shutdown, actual CLI resolution with 1 and two independent boots without the probe, both files were gone, stock and lifetime were 3, upgrade rows were zero. This establishes reachability with plugin interaction, without invoking private BlockNexus admission or manufacturing an observation. Frequency in unmodified vanilla play remains unknown.

## Fault and custody matrix

`TransferCrashTest` creates a private classpath overlay from compiled TransferOutbox bytecode using Mockito's existing test dependency on Byte Buddy. Hooks execute in the child immediately after specific I/O calls in `writeAtomically` and `acknowledge`. The original operations still run. No plugin flags, production callbacks or agent in the server JAR. The parent asserts the fault marker, exit 79 and absent shutdown hook for each `Runtime.halt`, with normal exits as controls. An unexpected process failure is a test error. The child uses direct execution for a single operation, a real SQLite update listener during SQL, and a separate file representing five physical units. It moves up to four. Additional tests use the real asynchronous ordered writer.

The parent inspects recovery files and SQL **before** replay. Unmatched intents block two automatic attempts before offline resolution using the known physical evidence. A separate process then replays and the parent runs startup again. The oracle checks physical remainder, player, material, group, mode, balances, lifetime, cursor, bindings, network and audit rows. Orphaned temporary files have no replay authority and may remain.

| Boundary or failure | Evidence and outcome | Result |
|---|---|---|
| BEFORE_INTENT, IN_INTENT, SYNCED | Before prepare, after temporary write, after force before move. Five remain, no published operation | Pass |
| RENAMED, BEFORE_EFFECT | Published intent, zero moved. Manual 0 clears it without SQL | Pass |
| PARTIAL, BEFORE_SEAL | Two or four moved. Manual 2 or 4 produces exactly that balance, three or one left | Pass |
| IN_SEAL, SEAL_SYNCED | Ready temporary written or forced. Intent remains ambiguous. Manual 4 required | Pass |
| SEALED, BEFORE_SQL | Ready published, SQL empty. Automatic recovery credits four once | Pass |
| IN_SQL | Halt inside SQLite update of nexus_storage after cursor claim. No committed cursor or stock. Automatic replay | Pass |
| AFTER_COMMIT, CLEANUP | SQL committed before acknowledgment or intent deleted before ready. Four credited once, acknowledged after replay | Pass |
| MANUAL then REPLAY | Halt after force during CLI resolution, reject over-limit amount, resolve again, halt after replay commit, restart twice | Pass |
| FULL_INTENT, DENIED, RENAME | Injected IOException before publication. No physical effect or ledger write | Pass |
| FULL_SEAL | Injected failure at seal and retry, admission suspended. Intent remains for manual 4 | Pass |
| DELETE | Injected ready deletion failure after discard, interrupted writer, exceptional completion. Ready retained and replay safe | Pass |
| Lease contention | Second JVM refused during held lease, successful acquisition after release | Pass |
| SQL unavailable, sustained backlog, disable | 128 alternating one-item deposits during writer outage. Shutdown interrupt left 128 sealed pairs. Two boots retained 64 per owner with lifetime 64 each and cursor 128 | Pass |
| Truncated intent or ready, bad format, trailing byte | Two startup attempts fail closed, bytes retained, no claim | Pass |
| Wrong SQLite endpoint or dataset | StorageMigrationTest rejects before mutation and preserves pending records | Pass |
| Legacy records | Independently encoded v1 stock replays. Existing tests cover admin and upgrade records and old schema migration | Pass |
| Structurally valid balance bit flip | TransferIntegrityRegression credits five after a four-item deposit, lifetime four, cursor one, files gone | **Fail** |
| SQL rollback and lost response | Existing DurableTransfersTest and NetworkedBinsTest exercise failed audit, missing membership, reconnect, committed retry and accounting once. Separate gap failure above | Pass for ordered prefix |
| Node binding and clearing | Replayed acknowledged-in-SQL bind followed by clear, one empty marker, exactly two scoped admin actions, no stock | Pass |
| Signed network balances and exit | Lender 8, borrower −3, inventory 3. Reopen then leave, lender 5, borrower 0, one notice for 3 to the lender, no active members. Existing tests include proportional settlement | Pass |
| Cancellation and intentional destruction | Placement cancellation releases pool with zero debit. Paper and Spigot pickup vetoes, eligible Creative voiding, cap culling, filter voids and cancelled native drops exercised. Existing admin tests cover audited adjustments | Pass for exercised paths |
| Thread boundary | Off-thread ordinary transfer rejected before prepare. Backlog effects ran on calling thread. Paper server ran actual events. No whole-plugin thread-access instrumentation | Pass for checked calls, remainder unverified |

**Integrity reproduction.** Run `TransferIntegrityRegression#singleBitChangeToReadyBalanceMustNotMintStock`. It changes only the low bit in the ready record's absolute balance, preserving the original intent and delta. `TransferOutbox.java:147–174,181–205` checks framing, path and selected field syntax without integrity protection. `TransferPersistence.java:56–64,116–126,153–160` writes absolute stock and independently increments lifetime by the delta. This is injected file damage. It gives no estimate of real storage corruption rates.

## Minecraft save matrix

All rows below ran on disposable Paper servers. For the forced stops, the probe saves a chosen earlier state, executes the effect, waits for the specified SQL/outbox boundary and the parent kills the server. The next server reads the same temporary files. Client packets drive native crafting, block placement and Q. Inventory and filter clicks use dispatched Bukkit events on genuine open views. Pickup uses the native collision method. The save points and external plugin behavior are deliberately controlled. They establish possibility, not incident frequency.

| PaperTransferRegression method and input | Actual state on restart | Classification and locations |
|---|---|---|
| creditedGroundMustNotReappear | Previously removed entity with the same UUID restored with 3, ledger 3 | **Fail**, duplication. NexusPickupListener.java:140–166,253–270 |
| stalePlayerSave, deposit | Inventory 0 → 3 while ledger retained 3 | **Fail**, duplication. NexusGUI.java:1117–1148 and NexusMenuOperations.java:52–57,160–163 |
| stalePlayerSave, withdrawal | Delivered 3 → 0, ledger stayed 0 | **Fail**, loss. NexusMenuOperations.java:59–63,81–95,165–169 |
| chunkSave, place | One placed block → air, ledger 3 → 2 | **Fail**, lost block. NexusPlacementListener.java:794–823 |
| chunkSave, saved-first | Pause writer, save and flush placed block with sealed debit while SQL still 3. Replay retains one block and reduces stock to 2 | **Pass**, automatic. StorageManager.java:524–540 |
| chunkSave, drop | One spawned plain block → no dropped item, ledger 3 → 2 | **Fail**, loss. NexusPlacementListener.java:1025–1066 |
| stalePlayerSave, upgrade | Eight consumed diamond blocks restored, two slots retained | **Fail**, free upgrade. NexusUpgradeListener.java:221–248 and StorageManager.java:491–506 |
| sampleSave, sample-insert | One flint returns to inventory, filter also stores it | **Fail**, duplication. NexusGUI.java:1307–1318, StorageManager.java:857–867,934–963 |
| sampleSave, sample-return | Returned flint absent, filter empty. Both filter cases retained a SQL receipt and no .filter obligation | **Fail**, loss. NexusGUI.java:1388–1403, StorageManager.java:809–818 and VoidFilterCustody.java:112–127 |
| unloadAndDisableDuringSettlement | Sealed pickup while writer held, actual quit, temporary world unloaded and saved, plugin disabled and writer interrupted. No cursor before restart. Three stock and lifetime, one cursor, no pending file after | **Pass**, ledger replay. NexusPlugin.java:272–300 and StorageManager.java:1941–1964. No second world load or interrupted world save asserted |

The common boundary is `DurableTransfers.java:66–91,112–129,189–216`. A callback or event determines what happened **in memory**. The outbox and SQL transaction have no durable acknowledgement from the Minecraft player file, chunk or entity store. The filter receipt proves a SQL edit, not delivery to a saved player. Once the records have been deleted, these mismatches are generally **unrecoverable from BlockNexus alone**. They need outside evidence and manual repair. Guessing or reapplying the physical effect could create another error.

## What recovery can guarantee today

* Local exclusion uses a channel lock (TransferOutbox.java:62–76). Preparation writes a temporary file, forces it, then atomically replaces the target (181–219). Publication of an intent precedes the callback. Sealing records the actual accepted amount. The code does not explicitly force the parent directory. A process halt only tests visibility to a surviving OS.
* A lone stock or upgrade intent prevents **all** normal transfer replay. A paired ready record authorizes SQL replay without another physical effect. A known unused observation may delete the intent without a cursor update. This is why requiring every next sequence to equal last + 1 would incorrectly reject legitimate gaps.
* The single SQL transaction includes cursor, absolute balance or upgrade, binding, network activity, lifetime and applicable audit changes (TransferPersistence.java:34–76,85–162). Ordered retries with a previously committed prefix avoid double counting. A high-water mark proves the prefix only when nothing unresolved was overtaken. An SQL rollback cannot undo a Bukkit callback.
* Startup verifies the active dataset before normal replay and before migration. StorageDatabase.java:229–270 retires a failed writer session. A blocked writer retries after SQL or I/O errors. StorageManager.java:1941–1964 shuts down asynchronously, tries to drain, interrupts after the timeout and normally holds the lease until termination. Outstanding completion futures cannot be relied on after process death. The backlog test checks persistent obligations independently.
* Filter edit recovery has separate semantics (StorageMigration.java:179–199, VoidFilterCustody.java:112–149,163–185). RESERVED rolls back custody. COMMITTING consults the edit receipt. RETURN remains owed to that owner. TAKING_OFFER and DELIVERING require evidence and manual resolution, blocking that player's edits. A receipt can outlive a delivered or lost sample. The earlier reset, cold-start and return-on-join probes exercise these paths.
* A prepared effect interrupted before sealing is **ambiguous**, even where the test knows precisely how many moved. Safe manual resolution depends on external evidence. Neither a sequence nor a craft token alone can reconstruct missing physical saves.

## Ranked remediation for later phases

1. **Prevent cursor overtaking and protect existing gaps.** Smallest conservative change to evaluate is closing admission while an observation is outstanding, including direct network claims, then reopening after a confirmed seal or proven no-op. Measure the gameplay impact of globally blocking other players. Also fence queued work after interruption or ambiguity, preserving sealed successors and failing their live completions explicitly. For already affected datasets, detect resolution at or below a writer cursor before deleting evidence. Require an explicit audited repair when status cannot be proven. Do not rewind the cursor or blindly reapply older absolute balances. If concurrent admission is required, evaluate per-operation SQL receipts plus ordering for dependent absolute writes. A receipt alone cannot safely apply a stale snapshot. Retain the transition tests and adapt their intermediate expectations if admission intentionally changes.
2. **Preserve evidence across Minecraft saves.** First document the lack of atomicity and retain operation-specific evidence and unresolved delivery obligations until a verifiable save or reconciliation. Track player, group, material, signed amount, pre/post inventory or sample identity, relevant chunk/entity or coordinates, and the SQL outcome. Prioritize withdrawals, returns and debits that can destroy player value. Quarantine uncertain differences for operator review. Automatic refunds or retries need durable destination evidence. No isolated change to SQL commit order can provide this guarantee.
3. **Reject damaged records before making a claim.** Introduce a versioned integrity check over the complete record, validate semantic bounds and intent/ready correspondence where available, and keep malformed evidence for manual review. Continue decoding known historical versions. A checksum cannot repair old records or prove physical delivery.
4. **Extend validation before performance work.** Make all failure reproductions required comparisons for candidate fixes. Preserve both crash and healthy controls. Separate timing and throughput experiments from the custody assertions.

## Unverified or limited

* No OS panic, VM reset, power cut, controller-cache or directory-durability tests. These need a disposable block device or VM plus verified flush behavior. The disk-full, access-denied, rename and deletion cases inject Java exceptions at the applicable phase. They do not exhaust a real volume, revoke real ACLs or force a real filesystem to reject a move. Partial physical effects are modeled by a separate file in the child.
* MySQL and MariaDB ran the cursor and existing compatibility suites. The entire child halt grid ran on SQLite. Database-server death, a network proxy dropping a real COMMIT response, simultaneous remote failover and concurrent restoration of a different dataset remain open.
* Live stale saves ran on Paper only. Repeat the crash matrix on Spigot with compatible native collision and packet adapters. Test Bedrock/Geyser, Multiverse, external inventories, persistent full-world restore, mid-save disconnects, ambiguous unsealed placements, member removal during database-server failure, and hostile late event modifications separately. The Paper probe does not require the cached external Spigot fixture.
* Off-thread checking is bounded to the instrumented tests. No claim of global Bukkit thread safety. Existing callbacks such as NexusUpgradeListener.java:236–243 consult plugin state and schedule from a completion stage. Check with a thread-access tracer before making that broader claim.
* The v1 case is an independently serialized historical format fixture. Production records, archives and live operators were not used. There is no production evidence of how often these windows occur.
