# BlockNexus post-implementation codebase audit

## 1. Executive Summary

**Release readiness — NOT READY. Review lifecycle — TARGETED FOLLOW-UP REVIEW.**

BlockNexus 1.0.0 at `3ea1429781fce898982cb643db674fac86467216` has two confirmed release blockers. A Void Filter sample can disappear permanently after a successful clear and clean restart. The latest Paper pickup change can report a whole-stack pickup and then the native pickup of the same remainder to listener plugins. The existing suites pass because they check successful delivery and quantity conservation separately from these two cases.

Review scope covered transfers and custody, admin and network transactions, SQLite and remote storage, permissions and configuration, world links, recipes, personal and admin menus, optional integrations, build dependencies, and pack packaging and publication. The checkout and its reachable branch history contain no standalone previous audit or implementation plan. The current source, the hardening and pickup commits, the test probes, and the checked-in navigation matrix establish the baseline. The scoped admin operations, network settlement, placement custody, config rollback, and storage recovery paths have existing targeted coverage. This audit found no reason to reopen those implementations wholesale.

| Validation performed | Result |
| --- | --- |
| Repository `mvn -o verify` | Build passed. Of 68 tests, 62 passed and six remote database cases were skipped. |
| Fresh build and `paper-smoke` profile in a disposable copy | The same 62 Maven cases passed, along with both Paper smoke cases, including the Multiverse fixture. Paper 26.3 build 227 ran on Temurin 26.0.2.1. Geyser-Spigot supplied Java protocol libraries. Only the temporary smoke test source was instrumented for the two reproductions. |
| Limits | No fresh MySQL or MariaDB runs, Spigot runtime, graphical Java or Bedrock navigation, live Geyser/Floodgate integration, public pack-route validation, or production load measurements. The prior release matrix records narrower pack verification. |

## 2. Remaining Findings

### P0-01 — Committed Void Filter clears can permanently lose the sample

**Mandatory · Incomplete previous fix · PATCH 01**

- **Affected code.** [NexusGUI.java, `queueTrashFilterEdit`, `publishTrashFilterEdit`, and `returnTrashFilterSample`](../src/main/java/com/example/blocknexus/NexusGUI.java#L1282), [StorageManager.java, `TrashFilterWrite`, `changeTrashFilter`, `persistTrashFilterChange`, and `close`](../src/main/java/com/example/blocknexus/StorageManager.java#L783). The advertised return behavior is in the [Void Filter guide](../README.md#void-filter).
- **Evidence.** On Paper, the probe saved a tagged sample, clicked to clear it with room available, and let the database writer commit while the server thread still held the GUI callback. It filled the inventory before that callback ran, modeling intervening pickups or an inventory change. The entry was inactive and the exact sample existed only in the in-memory `trashFilterReturns` map. After a clean stop and restart, neither the filter entry nor the pending return contained the item. Logs recorded `AUDIT_VOID_FILTER_DEFERRED_BEFORE_RESTART` and `AUDIT_VOID_FILTER_RETURN_LOST_AFTER_RESTART`. The once-per-tick session check can cancel only before `COMMITTING`. SQL acknowledgement, callback scheduling, disconnect, and disable are distinct steps. A rejected or cancelled callback after the SQL commit can therefore also strand a sample. The existing warm restart probe verifies filter rows, while the normal clear probe returns into an inventory that still has room. [Existing clear and restart probes](../src/test/java/com/example/blocknexus/smoke/PaperSmokeProbe.java#L4269)
- **Impact.** A routine restart can erase an item the plugin is holding for return, including its original custom data. The tester reproduced the loss with SQLite. The SQL-to-server-thread handoff is shared by the remote backends.
- **Correction.** Preserve durable custody from the committed edit until the item can be returned. Couple an active clear and its refundable sample in one recoverable operation, and account for offers taken from the cursor when SQL or shutdown interrupts the edit. Reconcile uncertain commit outcomes before refunding or retrying. Replace the memory-only fallback when the durable route covers it.
- **Regression risk.** High within the filter. A retry can duplicate a sample if a previous delivery or commit already succeeded. Preserve old inactive rows, exact item matching, live policy and session checks, and asynchronous writes.

### P1-01 — Paper pickup callbacks can report more items than the player picked up

**Mandatory · Introduced regression in `3ea1429` · PATCH 02**

- **Affected code.** [NexusPickupListener.java, `permitsDirectDeposit`, `onAttempt`, `onPickup`, and `deposit`](../src/main/java/com/example/blocknexus/NexusPickupListener.java#L87) and [PaperSmokeProbe.java, `NativePickupHooks` and `NexusFirstProbe`](../src/test/java/com/example/blocknexus/smoke/PaperSmokeProbe.java#L3552).
- **Evidence.** With an 11-block drop, a Nexus cap of five, a free inventory slot, and a non-vetoing Bukkit listener, Paper reported two successful `EntityPickupItemEvent` callbacks to that listener. The audit logged `AUDIT_PICKUP_CALLBACKS [Pickup[presented=11, remaining=0, cancelled=false], Pickup[presented=6, remaining=0, cancelled=false]]`. Five blocks reached the Nexus and six reached the player. `permitsDirectDeposit` also calls the legacy pickup event before the transfer. Both synthetic events precede successful outbox admission, so a failed transfer can advertise a pickup before vanilla processes the drop. The reproduced case demonstrated erroneous callback quantities. No specific third-party reward or logging effect was observed in this run.
- **Impact.** Plugins that count accepted Bukkit pickups can count 17 items for one 11-item ground stack. Side effects can also start when the Nexus transfer subsequently fails. The existing tests verify vetoes, final quantities, lifetime totals, and sound but omit the accepted callback sequence for a protected partial pickup.
- **Correction.** Use the native pickup path where a protected positive-fit pickup would otherwise announce units again through the vanilla remainder. Preserve Nexus-first behavior where it can safely account for the actual transfer, including the full-inventory Paper route. Keep both veto checks and delay, owner, permission, metadata, and amount checks. Perform storage admission before any preflight callback that can announce a direct pickup which the plugin is unable to attempt.
- **Regression risk.** Medium to high in event order. The zero-fit fallback, legacy and entity vetoes, Creative and Void Filter behavior, overflow culling, and sound timing all need regression checks.

### P2-01 — Removed admin and networking routes left redundant helpers

**Non-blocking cleanup · Residual redundancy · PATCH 01**

- **Affected code.** [StorageManager.java, `logAdminAudit`](../src/main/java/com/example/blocknexus/StorageManager.java#L1295) and [`getBinTotal`](../src/main/java/com/example/blocknexus/StorageManager.java#L415), [NexusGUI.java, `availableNetworkNodeSlot`](../src/main/java/com/example/blocknexus/NexusGUI.java#L363), and [StorageManagerTest.java, legacy audit schema test](../src/test/java/com/example/blocknexus/StorageManagerTest.java#L227).
- **Evidence and impact.** Repository-wide symbol searches found no callers for `getBinTotal` and `availableNetworkNodeSlot`. The only `logAdminAudit` caller is a test. It exercises a standalone queued write even though production admin edits audit within their transaction or durable transfer. The similarly named production paths have different contracts, which makes the unused helpers easy to reuse incorrectly.
- **Correction and risk.** Remove the three package-private helpers while touching the same files. Keep the legacy schema test and verify its scoped write through a real admin edit. The removal is low risk after compiling and running the existing storage, admin, and network tests. No documented command, public API, integration, database column, or configuration key uses these helpers.

## 3. Residual Code Cleanup

| Item | Disposition |
| --- | --- |
| Memory-only Void Filter return queue and its keep/take methods | PATCH 01 replaces this route when the new custody path handles restart, reconnect, and retry. Retain the existing delivery triggers that still apply. |
| Uncalled network helpers and test-only audit writer | P2-01 in PATCH 01. Keep the live scoped binding and ledger paths and the real transactional audit writer. |
| Obsolete entries in `TODO.md`, including resource packs and node capacity pagination | Deferred. Editing this planning list provides little release value. |
| Legacy Nexus items and settings, inactive filter rows, Spigot pickup and login fallback, Geyser and Multiverse adapters, JDBC loaders, old-dataset reset handling, and transfer or pack recovery | Retain. Source entry points, supported configurations, or existing fixtures give each a current purpose. The dependency and pack-resource pass produced no deletion with sufficient evidence and benefit. |

## 4. Optimized Implementation Run Order

Apply PATCH 01 and verify custody before PATCH 02. Both use the same smoke probe. Keeping the changes sequential avoids merging competing changes to the fixture and isolates storage failures from pickup failures. Run TEST 01 once against the combined release candidate.

### PATCH 01 — Preserve Void Filter custody across interruptions

**Model** `gpt-6.2-sol` **Reasoning** High

~~~text
Work in C:/Users/crosi/Documents/GitHub/BlockNexus. Implement a narrow Void Filter custody fix. Start from the current checkout and preserve unrelated changes. Do not release or deploy.

NexusGUI.queueTrashFilterEdit removes one offered sample from the cursor before asynchronous SQL. Active clears atomically delete nexus_trash_filter rows but the returned object reaches the player later through publishTrashFilterEdit and returnTrashFilterSample. When the player cannot receive it, StorageManager.keepTrashFilterReturn currently holds it only in memory. On Paper 26.3 build 227 a clear with initial inventory room, an inventory fill after the ordered writer commits and before GUI publication, and a clean restart permanently loses a tagged sample.

Change NexusGUI.java and StorageManager.java. Use StorageMigration.java, TransferOutbox.java, or nearby persistence helpers only as needed to preserve restart and backend-switch behavior. Establish durable custody of the original serialized item before it can become unrecoverable. Couple an active row clear to its return record in the same SQL transaction or in an equivalent recoverable protocol. Preserve an offered item if its cursor reservation is interrupted. Handle COMMITTING, a failed or uncertain commit response, a disabled scheduler, and an undelivered return without loss or double refund. Use existing recovery conventions for ambiguous physical delivery. Do not declare an uncertain handoff complete. Remove the memory-only return path once fully covered. Preserve exact metadata, inactive legacy row behavior, live feature gates, one pending edit per player, nonblocking database waits, and all existing filter interactions. If adding persistent state, cover old database startup, migration, reset semantics, and backend parity. Update README.md only for changed player or operator behavior.

Batch three package-private cleanup items in the files already touched. Remove StorageManager.getBinTotal, StorageManager.logAdminAudit, and NexusGUI.availableNetworkNodeSlot after confirming references in the current checkout. Keep the old audit schema regression in StorageManagerTest and use a real scoped admin edit to check the new columns if logAdminAudit is still its sole caller. Keep transactional admin edits and TransferPersistence audit unchanged.

Extend PaperSmokeProbe/PaperSmokeIT for a tagged clear whose result cannot fit after commit, clean restart or disable before delivery, and exactly one return after making room and reconnecting. Cover an interrupted offer or failed clear, one retry, and unchanged inactive legacy behavior through existing fixtures. Include fault injection for a lost commit acknowledgement if the persistence boundary changes there. Run the fast suite and targeted Paper smoke. Report changed files, actual improvements, validation results, and any skipped, failed, or deviated requirements concisely.
~~~

### PATCH 02 — Reconcile Paper pickup notifications and quantities

**Model** `gpt-6.2-sol` **Reasoning** High

~~~text
Work in C:/Users/crosi/Documents/GitHub/BlockNexus. Fix a Paper pickup listener regression in NexusPickupListener.java. Preserve unrelated changes and do not release or deploy.

On Paper 26.3 with Nexus cap five, inventory room, an 11-block tracked drop, and a non-vetoing foreign pickup listener, permitsDirectDeposit reports an uncancelled EntityPickupItemEvent for all 11, then vanilla reports another for six. The final ledger and inventory are correct but listener plugins count units twice. The same preflight runs before storage can reject an outbox reservation. Look at register, permitsDirectDeposit, onAttempt, onPickup, finishPickup, and deposit and the NativePickupHooks/NexusFirstProbe sections of PaperSmokeProbe.java.

Use a real pickup and the existing reconciliation path where protected positive-fit pickups cannot keep the two paths consistent. Preserve Nexus-first zero-fit Paper deposits, including the full-hotbar projection case, the legacy and entity vetoes (including the no-fit case), later attempt-veto fallback, and Spigot compatibility. Only announce units a direct path can take and avoid a success-looking preflight followed by vanilla reporting the same units after storage failure. Keep owner, delay, pickup permission, drop mutation, metadata, original quantity, overflow, Creative, Void Filter, and one successful-deposit sound semantics. Keep the existing pickup code as the shared path where practical. Document any observable protected-pickup fallback in README.md.

Extend the existing Paper probe to assert the callback amounts and cancellation states for partial acceptance with a non-vetoing listener, a storage admission failure with vanilla fit, and the two zero-fit veto types. Verify inventory, ground, ledger, lifetime and sound for partial/zero/full fit, with and without relevant listeners. Reuse PaperSmokeIT, PaperSmokeProbe and ProbeClient. Run the fast suite and Paper smoke; use the existing mcMMO veto fixture if available, and report whether it ran. Report changed files, actual improvements, validation results, and any skipped, failed, or deviated requirements concisely.
~~~

### TEST 01 — Validate the combined release candidate

**Model** `gpt-6.2-sol` **Reasoning** Medium

~~~text
In C:/Users/crosi/Documents/GitHub/BlockNexus, validate the combined release candidate after the Void Filter durable-return fix and the Paper pickup callback fix. Test the same candidate JAR on each available platform. Do not deploy to production or publish. Keep all test data disposable.

Run mvn clean verify. Run the README paper-smoke profile with Paper 26.3 build 227, compatible Java protocol libraries from Geyser-Spigot 2.12.1 build 1313, and the optional Multiverse fixture if available. Inspect real server/client logs for the durable return across a restart, one delivery with exact sample metadata, both no-fit pickup veto types, nonduplicated callback quantities, and existing placement/custody, creative, and navigation smoke markers. Verify a pre-fix database opens and supplies inactive and active filters correctly. Run the README remote-transfer-tests profile on separate empty MySQL and MariaDB schemas, including backend switch and the new recovery path if persistent state was added. Count assumption skips explicitly.

On Spigot 1.21.11 build 4598 exercise actual partial and zero-fit pickup fallback, normal and cancelled drops, and Void Filter clear and return. On real Java and Bedrock clients run docs/nexus-navigation-matrix.md on a disposable server, including offhand placement, displaced inventory, filter close/reopen, and Java/Bedrock resource pack acceptance and visuals. Check the exported pack route and declared required-pack behavior for the release deployment configuration. If a fixture or client is unavailable, report that check as outstanding rather than using a simulated pass. Verify the release JAR version, resources and driver declarations.

Report the commit and candidate JAR hash, commands and environments, results and actual test counts, any changed test files, and skipped, failed, or deviated checks. Treat either unresolved custody or invalid pickup quantity assertions as release blockers.
~~~

## 5. Final Validation

| Validation level | Required evidence |
| --- | --- |
| Targeted, PATCH 01 | Real GUI clear, injected post-commit/pre-publication interruption, clean restart, exact metadata, and one return. Check pending offers and lost-acknowledgement handling at the changed boundary. Run the existing storage and admin tests for the batched cleanup. |
| Targeted, PATCH 02 | Paper callback sequence, real amounts and both vetoes, failed journal admission, positive and zero fit, and sound after successful deposit. Reuse the current Paper fixtures. |
| Cross-component | One clean Maven pass, one combined Paper/Multiverse pass, old SQLite data, and migration and recovery on disposable remote backends. Check that a pending return survives a supported backend transition and obeys the documented reset behavior. |
| Manual and platform-specific | Spigot pickup fallback and the real-client Java/Bedrock navigation matrix. Check hand swaps, filter cancellation and return, Geyser close timing, and rendered packs. |
| Final release | Use a single candidate JAR across the supported checks. Record its SHA-256, plugin version, driver declarations, verified pack routes and compatibility claims, and any untested combinations. |

## 6. When to Stop Reviewing

Fix P0-01 and P1-01. The three internal deletions fit in an already-scoped patch and do not warrant a separate review. Review only the Void Filter custody state transitions and the Paper pickup event boundary after implementation. Close those reviews once the failure cases reproduce on the old build, pass on the candidate, and have appropriate automated coverage. Use the combined release pass for remaining integration and client checks.

The benefit of broader rewrites is unproven. Keep the existing compatibility adapters, ordered writer, pack publication, and menu architecture. Perform another comprehensive review only if the residual changes expand into shared persistence or event architecture beyond the proposed scope, or the release pass uncovers failures across independent subsystems.

## 7. Release Readiness & Final Recommendation

**NOT READY.** Resolve the reproduced item loss and pickup callback overcount before releasing. The batched internal cleanup and TODO edits can safely be deferred. Confirm the combined candidate on the supported backends and server platforms, and complete the Java and Bedrock client checks.

**TARGETED FOLLOW-UP REVIEW.** Review Void Filter custody from SQL to item delivery and Paper pickup dispatch from veto to native remainder. Existing coverage and the current audit do not justify another unrestricted codebase review.
