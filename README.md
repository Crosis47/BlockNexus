# Block Nexus

Block Nexus is a Paper plugin for storing building blocks outside normal inventory space. Players can bind blocks to nodes, withdraw them, deposit pickups automatically, place them directly into the world, or connect their nodes to other players' Nexus Node Networks.

## Features

- Nexus item with custom lore, cosmetic glint, sounds, and GUI. Stored block counts persist if the physical Nexus is lost.
- Player tracking mode with bindable Nodes.
- Server-defined tracking mode driven by `tracking.server-bins.materials`.
- Nexus Node Networks that combine stock from connected nodes while tracking each node's balance.
- Direct block placement from stored blocks.
- Auto-deposit for tracked block pickups.
- Void Filter for discarding matching pickups and storing a returnable sample item.
- Optional cull mode for overflow when `nexus.blocks-per-bin` is capped.
- Configurable crafting recipe for unlocking extra Nodes.
- World-group storage separation with per-group feature gates.
- SQLite, MySQL, or MariaDB storage with admin audit logging.
- Admin inspection, adjustment, reset, merge, and world group management commands.

## Requirements

- Maven and a JDK that can compile the plugin for Java 21. The Minecraft server may require a newer Java runtime.
- The plugin declares Minecraft API 1.21.11 and compiles against Paper API 1.21.11-R0.1-SNAPSHOT. Use a tested server combination below when pack delivery is required.

### Release compatibility

| Minecraft server | Server JDK used | Pack delivery verified |
| --- | --- | --- |
| Minecraft 26.3, Paper 26.3 build 227 | Eclipse Temurin 26.0.2.1 | Java 26.3 protocol client verified offers, exact downloads, and required-pack rejection with direct, reverse-proxied HTTP, and external hosting tested. |
| Minecraft 26.3, Paper 26.3 build 227 with Geyser-Spigot 2.12.1 build 1313 | Eclipse Temurin 26.0.2.1 | Bedrock 1.26.60 protocol client (2225) received pack 1.0.2 and the matching pack stack. Geyser enforced pack refusal. |

This matrix records pack protocol tests. Graphical clients, standalone Geyser, Floodgate, Minecraft connection proxies, public HTTPS routes, and other Minecraft, server, Java or Geyser combinations are unverified for this release. The Java ZIP declares resource pack formats 75 through 97.1. A matching format is separate from server and plugin compatibility.

## Build

Run from the repository root.

```powershell
mvn clean package
```

Built artifact:

```text
target/BlockNexus-1.0.0.jar
```

## Installation

1. Build the plugin with `mvn clean package`.
2. Copy `target/BlockNexus-1.0.0.jar` into your server's `plugins/` folder.
3. Start or restart the server.
4. Edit the generated files in `plugins/BlockNexus/` if needed.
5. Run `/nexusadmin reload` after config changes, or restart the server.

### Java resource pack

Block Nexus validates and exports the bundled ZIP to `plugins/BlockNexus/resource-packs/block-nexus-java.zip` on startup. The startup log reports its SHA-1 and whether delivery is embedded, external, disabled or unavailable.

Java pack offers are enabled and required by default. The embedded host uses TCP port `31649` by default and offers a URL based on each Java client's login hostname. The client must be able to reach the HTTP port independently of its Minecraft connection. The host supports GET, HEAD, and conditional requests with the ZIP's SHA-1 as its ETag. It bounds its worker count, request queue, and response time.

For an external host, serve the exact exported ZIP at a versioned public URL. Use the same URL for unchanged bytes and a new URL when the ZIP changes. Check the URL and SHA-1 from the client network before enabling required delivery. Block Nexus reports the configured delivery mode without probing or replacing an external host.

```yaml
java:
  url: 'https://example.com/packs/v1/block-nexus-java.zip'
  port: 0
```

For an HTTP reverse proxy, set its public `java.url` and a nonzero `java.port`. The URL path must end in `/block-nexus-java.zip`. Forward that path to the embedded listener, which defaults to loopback when a URL is configured. Set `java.bind-address` to override the bind address. Set `java.required: false` to allow players to decline or `java.enabled: false` to disable the plugin's offer and keep exporting the ZIP. Restart after changes to `plugins/BlockNexus/resource-packs.yml`.

### Bedrock resource pack

With Geyser-Spigot enabled on the same server, Block Nexus validates the archive, both mappings, and their asset references before replacing the Geyser outputs. The export writes `packs/block-nexus.mcpack`, `custom_mappings/block-nexus.json`, and `custom_mappings/block-nexus-books.json` in the Geyser-Spigot data folder. Geyser offers the Bedrock pack to clients. Check Geyser's log and connect with a Bedrock client to verify delivery. Enable `gameplay.enable-custom-content` in Geyser and restart to load the mappings. Geyser's `gameplay.force-resource-packs: true` requires every pack it offers.

Block Nexus keeps the manifest UUID and version when the pack assets are identical. When changing Bedrock assets or mappings for release, keep the pack UUID and bump both the header and resource module versions together. Publish the pack and its two mappings as a set. Block Nexus uses a rollback journal for these three files and restores an interrupted export on the next startup before Geyser loads them. Keep the journal in place if automatic recovery reports an error.

## Getting the Nexus

Players can craft the Nexus or receive it by command.

Default crafting recipe:

```text
[Gold Ingot]        [Lapis Lazuli]     [Gold Ingot]
[Cobbled Deepslate] [Chest]            [Cobbled Deepslate]
[Gold Ingot]        [Cobbled Deepslate] [Gold Ingot]
```

To change the recipe, edit `nexus.crafting-recipe` in `config.yml` and run `/nexusadmin reload`.

Commands:

```text
/nexus give
/nexus give <player>
```

The command refuses to give a second Nexus if the target already carries one.

## Using the Nexus

Open the Nexus:

- Hold the Nexus and shift-left-click.
- Right-click the held Nexus with your other hand empty when there is no block or entity interaction to use.
- Sneak and right-click the held Nexus to open it while targeting a container or another interactable block.
- Right-click the Nexus from inside your inventory.

Inside the GUI:

- On Java, right-click a node to withdraw up to one stack. Shift-right-click to take as many as will fit.
- Shift-left-click a block from your inventory to offer it to storage.
- Click an unbound Node with a block on your cursor to bind that Node and offer the block.
- Click a matching bound Node with a block on your cursor to offer it.
- On Java, left-click a bound node to enter placement mode. Left-click it again to turn placement mode off.
- Sneak and attack while holding the selected block to exit placement mode.
- Hover over the Instructions book in the bottom row on Java. Tap it on Bedrock.
- Craft an Ender Chest to unlock its shortcut in the personal Nexus. Each player earns their own unlock, shared within a Multidimensional Nexus or linked Overworld, Nether, and End.
- Opening or closing the shortcut can trigger nearby sculk sensors. Set `nexus.ender-chest.vibrations: false` to turn off vibrations or use the shortcut on servers without vibration support.

In player tracking mode, open **Unbind Node** from the Nexus footer and select an empty, private node to release its block binding. Withdraw any stored blocks and disconnect networked nodes first. On Java, you can also right-click an empty, private node to unbind it. Locked nodes are shown as Ender Pearls.

## Node Networking

Open **Node Networking** from the Nexus footer. Select a standalone node to go straight to the invite list. Connected nodes glint and open **Node Network Members**, where you can choose **Invite a player**. The other player accepts from **Node Networking → Invitations**, where the paper glints while an invitation is pending. Two standalone nodes start a Nexus Node Network. If either node is already connected, the standalone node joins that network. If both nodes belong to different networks for that block type, accepting the invitation merges both networks and connects all their members. Any member can send an invitation.

An invite expires after five minutes. Recipients with a Nexus get a notification when invited or when they log in with a pending invite. A recipient who picks up or receives a Nexus gets the notification while the invitation is still pending.

In player tracking mode, connecting uses the matching node or binds an unlocked empty node. A player can connect to separate networks for different block types.

The **Network balance** is the stock available to all connected nodes. Hover over a member in **Node Network Members** to see their live deposit total, withdrawal total, and node balance. Deposits credit your balance. Withdrawals and placement debit your balance and can take it below zero when the network has stock available. The member screen shows negative balances in red.

When you **Disconnect node**, you keep any part of your balance available after covering the remaining network's overdrafts. If some of your balance must stay to cover those overdrafts, the credit is split in proportion to how much each remaining member owes.

If you leave overdrawn, each member with a positive balance covers a share based on how much stock they hold. For example, if they hold 10 and 20 blocks and you owe 9, they cover 3 and 6 blocks. When the shares include fractions, the largest fractions round up first, with exact ties decided randomly. You receive a private message showing how many blocks you owed and how many each contributor covered. Each member receives a message with their charge, even if it was zero. Offline members receive their message when they join. The network dissolves when only one member would remain, and that node becomes private.

## Placement Mode

1. Open the Nexus and select a bound node for placement. Left-click it on Java, or tap it in placement selection on Bedrock. The Nexus takes matching plain blocks from your inventory up to the node's capacity, so placement can start even if the node was empty.
2. Use the glinting block in hand to place it with the block's vanilla controls.
3. Sneak and attack while holding it to exit placement mode.

Changing game modes ends placement mode. Block Nexus restores the Nexus before InventoryNexus saves the outgoing profile, so you can select a node again when you return.

The Nexus keeps its selected block form when you switch active hotbar slots. During placement mode, you can move it between hotbar slots or to and from the offhand. With the selected block in your main hand, use your normal drop control (Q by default on Java) to drop one block from the node's stock. End placement mode before you put the Nexus in your main inventory, use it in a workstation, store it, or drop the Nexus itself. Death ends placement mode and restores the Nexus for normal death drops or grave storage. In Creative, any bound block node can be selected for unlimited placement, even when it is empty. In Survival, each successful placement spends one block from storage. A blocked or cancelled placement preserves the balance.

## Auto-Deposit

If a player has a Nexus and the `blocknexus.autodeposit` permission, picked-up tracked blocks can go directly into storage.

In Creative, the Nexus voids those pickups just like the Void Filter. They do not count toward storage or deposit totals.

Eligible blocks go straight from the ground into the Nexus, including during placement mode and with a full inventory. Bukkit pickup listeners can veto the amount the Nexus would take. If a node fills up, Minecraft can pick up the remaining blocks separately unless overflow culling is enabled.

- In player mode, the material must already be bound to one of that player's Nodes.
- In server mode, the material must be listed in `tracking.server-bins.materials`.
- For a Networked Node, matching pickups are credited to your node balance.

With a compatible SmartPack build installed, manual and automatic inventory packing also deposit newly made tracked blocks after recipe chains finish. Keep a Nexus with you and use the same permissions and bindings as for pickups. Existing blocks, chest results, Creative outputs and excess blocks stay in place. Ground pickup filters and culling do not apply to packing.

## Void Filter

Open **Void Filter** from the Nexus footer and offer one item in an empty slot. Use the arrows with an empty cursor to change pages. Each page holds 45 samples. You start with two pages, and saving a sample on the last page adds another. All pages filter pickups while you carry a Nexus, including while using it to place blocks. Putting it away pauses filtering without removing your samples.

The filter destroys pickups of that item type regardless of durability, enchantments, names, custom data, or stack size. This applies to existing entries too. If you have multiple samples of one type, remove all of them to stop filtering that type. An extra offer that matches a saved sample voids one item per click. Click an active entry with an empty cursor to get its saved sample back and remove the entry. The entry stays active if the full sample cannot fit in your inventory.

If your inventory fills or you disconnect after the clear commits, Block Nexus keeps the sample for you across restarts. Make room and reopen the filter or reconnect to collect it. Interrupted offers are returned if the edit did not commit.

Your filter is shared across every world group that allows it. Editing and pickup filtering require `blocknexus.use`, `blocknexus.void-filter`, the global `nexus.void-filter.enabled` setting, and the current group's `allow.use` and `allow.void-filter` settings. The Void Filter setting defaults to enabled globally and in each group.

An unreadable or missing sample appears as an inactive entry and leaves matching pickups alone. Offer a replacement sample in that slot to reactivate it, or click it with an empty cursor to clear it.

## Upgrades

Nexus capacity is controlled by:

```yaml
nexus:
  bins:
    base: 1
    max: 18
```

The default crafting upgrade surrounds a Nexus with eight diamond blocks.

```text
[Diamond Block] [Diamond Block] [Diamond Block]
[Diamond Block] [Block Nexus]   [Diamond Block]
[Diamond Block] [Diamond Block] [Diamond Block]
```

Each upgrade adds the configured number of nodes up to `nexus.bins.max`. Edit `nexus.upgrades.diamond-block-craft` to enable crafting, change `add-bins`, or set the `recipe` shape and ingredients. Use `NEXUS` for exactly one slot in the upgrade recipe, then run `/nexusadmin reload`.

## Configuration

The main config is `plugins/BlockNexus/config.yml`. Configure Multidimensional Nexus groups in `plugins/BlockNexus/world-groups.yml`.

```yaml
config-version: 10

nexus:
  crafting-recipe:
    shape:
      - "GLG"
      - "DCD"
      - "GDG"
    ingredients:
      G: GOLD_INGOT
      L: LAPIS_LAZULI
      D: COBBLED_DEEPSLATE
      C: CHEST
  blocks-per-bin: -1
  bins:
    base: 1
    max: 18
  upgrades:
    diamond-block-craft:
      enabled: true
      add-bins: 1
      recipe:
        shape:
          - "DDD"
          - "DND"
          - "DDD"
        ingredients:
          D: DIAMOND_BLOCK
          N: NEXUS

tracking:
  mode: player
  server-bins:
    materials:
      - COBBLESTONE
      - COBBLED_DEEPSLATE
      - DIORITE

compatibility:
  storage-blacklist:
    - PLAYER_HEAD
```

```yaml
default-world-group: default

world-groups:
  default:
    worlds: []
    allow:
      use: true
      place: true
      autodeposit: true
      void-filter: true
      cull: true
      leaderboard: true
      upgrade: true
      upgrade-diamond: true
```

Important options:

- `config-version`: identifies the bundled config layout.
- `nexus.crafting-recipe`: use one to three quoted rows of equal width, with up to three characters per row. Spaces leave slots empty. Map each letter to an item ID or a quoted item tag such as `"#minecraft:bundles"`.
- `nexus.upgrades.diamond-block-craft.recipe`: uses the same format and requires exactly one `NEXUS` ingredient.
- `nexus.blocks-per-bin`: maximum stored amount per material. Use `-1` or `0` for unlimited.
- `nexus.bins.base`: starting Node count for new Nexuses.
- `nexus.bins.max`: hard cap for unlocked Nodes.
- `tracking.mode`: `player` for player-bound Nodes or `server` for fixed server Nodes.
- `compatibility.storage-blacklist`: blocks listed materials from being offered or bound in the Nexus. `PLAYER_HEAD` is included by default for compatibility with custom-item plugins.
- `tracking.server-bins.materials`: server-mode GUI slots and auto-deposit material list.
- `default-world-group`: fallback group for worlds without a manual entry or a linked Overworld.
- `world-groups.<group>.worlds`: worlds that share the same ledger and Node bindings.
- `world-groups.<group>.allow`: feature settings for a world group, layered on top of permission plugins.

The plugin adds missing settings to `config.yml` during reload and startup. It backs up the previous file before writing any changes.

The Nexus accepts supported placeable blocks and refuses shulker boxes. Materials listed in `compatibility.storage-blacklist` are refused even if they are valid blocks; by default this includes `PLAYER_HEAD` to avoid conflicts with custom-item plugins that use heads internally.

## Multidimensional Nexus

A Multidimensional Nexus is a group of worlds that shares Block Nexus storage, node bindings, and feature settings. Define each group in `world-groups.yml`. Add the Overworld to a group and its Nether and End follow automatically. This example assigns the Overworld named `world` to a group called `survival`.

```yaml
default-world-group: default
world-groups:
  default:
    worlds: []
  survival:
    worlds:
      - world
    allow:
      use: true
      place: true
      autodeposit: true
      cull: true
```

Storage lookup and the admin **Linked dimensions** list use the same rules. An explicit Block Nexus assignment takes priority. Without one, Block Nexus checks for an explicit Multiverse-NetherPortals return link to a single Overworld first, then a single incoming Overworld link. Explicit links that identify no Overworld or several possible Overworlds leave the dimension independent. With no explicit portal links, Block Nexus tries Multiverse's automatic prefix and suffix rules, then the vanilla dimension keys and the usual `_nether` and `_the_end` names. An independent world uses the default group unless assigned explicitly.

Block Nexus can resolve an unloaded Overworld from a Multiverse registration or from a world already seen during the server run. A standard sibling name can also match an explicitly listed Overworld before it loads.

A Multidimensional Nexus stores Ender Chest unlocks in its first listed world. If that world is a linked dimension and its Overworld is listed in the same group, the Overworld stores the unlock. Without a Block Nexus assignment, a world shares its linked family's unlock. Multiverse-Inventories can share that unlock across families when its group shares Ender Chests. These inventory shares have no effect on Block Nexus storage groups.

An unloaded anchor keeps its group and unlock location. The shortcut and crafting unlock are temporarily unavailable until that world loads. A recreated anchor starts with fresh unlock data even if it has the same name.

World group feature keys:

- `use`
- `place`
- `autodeposit`
- `void-filter`
- `cull`
- `leaderboard`
- `upgrade`
- `upgrade-diamond`

World group commands:

- `/nexusadmin world-group list` shows the configured groups and linked dimensions.
- `/nexusadmin world-group show <group>`
- `/nexusadmin world-group create <group>`
- `/nexusadmin world-group delete <group>`
- `/nexusadmin world-group default <group>`
- `/nexusadmin world-group setgroup <world> <group>`
- `/nexusadmin world-group clearworld <world>`
- `/nexusadmin world-group allow <group> <feature> <true|false>`

## Storage

SQLite is the default and stores data in `plugins/BlockNexus/storage.db`. For MySQL 8.4 or MariaDB, create a database and grant a dedicated user `CREATE`, `SELECT`, `INSERT`, `UPDATE`, and `DELETE` privileges on it. Block Nexus creates its tables at startup. Use a database dedicated to one Minecraft server instance.

If all tables are dropped from the recorded database, Block Nexus recreates them on startup and resets Ender Chest unlocks. Keep `storage-state.yml` in place. This creates empty storage. To recover deleted data, restore a consistent backup before starting the server. Pending transfers or unresolved filter commits still require the original dataset.

### Pending item transfers

New `.intent`, `.ready` and `.filter` records carry a versioned CRC32C checksum. This build also reads earlier formats. Use the matching plugin JAR for offline recovery. Older builds cannot read new records, so finish recovery before downgrading. On checksum failure or disagreement between an intent and a ready record, keep the files intact and preserve the database and Minecraft saves. Compare them with a consistent backup before attempting repairs. See [recovery record integrity](docs/durable-transfer-phase-4.md).

Startup also checks that pending stock movements agree with the original database balance for each player, mode, world group and material. A **replay balance mismatch** stops recovery. Preserve the original database and all pending files, including earlier records. Confirm the correct dataset and compare the complete sequence with the saved player and world state before attempting any repair. See [replay checks and save verification](docs/durable-transfer-phase-5.md).

Player deposits, withdrawals, auto-deposits, and placement record their effects under `plugins/BlockNexus/transfer-outbox/`. One background writer commits each completed transfer, its network or lifetime accounting, and any new node binding in one database transaction. If the database is unavailable, completed records stay in the outbox and replay in order on startup against the original database. Include the outbox and `storage-state.yml` with consistent storage backups. MySQL and MariaDB transfer tables use InnoDB.

Block Nexus saves the affected player's data and checks for a fresh marker in the player file. Player data must be accessible in the primary world's `playerdata` or `players/data` folder. See the [player save and recovery notes](docs/durable-transfer-phase-3.md) before using custom player storage.

Block Nexus no longer requests full world saves. For ground pickups, placements and drops it asks Paper's internal Moonrise chunk system to persist the affected chunks. The plugin requires compatible Paper internals at startup. A detected checkpoint failure keeps the intent for reconciliation and suspends transfers. Disk waits can still add tick latency.

The existing `nexus.world-save-interval-ticks` key now controls the spacing of ordinary chunk checkpoints. Its default is 20 ticks. Raising it delays database settlement and can leave more unresolved transfers after a crash. See [chunk persistence and compatibility](docs/durable-transfer-phase-16.md).

For inventory-only transfers, Block Nexus writes a temporary recovery file. The file becomes replayable only after the actual movement and player save are verified. On Linux, the planned transfer's temporary file can be written alongside the intent. On Windows NTFS, small transfer files may use an extra cluster while outstanding to reduce write latency. Heavy simultaneous transfers can still exceed a tick's 50 ms budget. See the [coordinated write results](docs/durable-transfer-phase-12.md), [per-click timings](docs/durable-transfer-phase-11.md), [Ubuntu measurements](docs/durable-transfer-phase-10.md), [Windows measurements](docs/durable-transfer-phase-9.md) and [Paper checkpoint notes](docs/durable-transfer-phase-8.md).

To spread bursts of personal-menu shift deposits and withdrawals across ticks, set `nexus.menu-transfers-per-tick` in `plugins/BlockNexus/config.yml`. The default `0` keeps immediate clicks. A value of `2` allows two starts per server tick across all players. One request per player can wait up to ten ticks. Keep the menu open and wait for the result before clicking again. Excess clicks can be refused. See [menu pacing and its throughput cost](docs/durable-transfer-phase-13.md).

With a positive count limit, `nexus.menu-transfer-budget-ms` can also defer the next request when the first one takes longer than expected. The timer defaults to `0` (off). It never interrupts a save. See [elapsed time and overload tests](docs/durable-transfer-phase-14.md).

If a pending inventory effect cannot be confirmed, Block Nexus stops advancing the transfer cursor at that operation. Later completed effects remain in the outbox for ordered replay. Do not repeat those item movements. Queued network membership changes behind the unresolved operation are rejected and can be requested again after recovery.

After an interrupted player save, the next login can produce a `.review` file in the outbox. It describes items on the cursor or in a crafting grid at the checkpoint. Compare the file with the surviving inventory, drops and any outstanding transfer or filter records before manually restoring missing items. Block Nexus never issues items from these snapshots. Keep the file with the incident record and avoid compensating the same item twice.

An abrupt process stop can also leave an inventory effect unconfirmed. Block Nexus keeps the intent and suspends startup replay until you reconcile it. With the Minecraft server stopped, list the unconfirmed intents using the plugin JAR.

```powershell
java -cp plugins/BlockNexus-1.0.0.jar com.example.blocknexus.TransferRecovery plugins/BlockNexus
```

Back up the player and world data, the active database, and the outbox. Compare the listed operation with the surviving inventory or world state. To resolve an intent, run the same command with its filename and the number of items that actually moved. For an effect that never happened, use `0`. Start the server on the original storage settings to replay the result. A hard stop can also roll back Minecraft world or player saves independently of the SQL ledger. Restore those data sources together when recovering from a server backup.

For a crafted upgrade, report `1` for a confirmed delivery or `0` for a confirmed non-delivery. If startup reports a transfer **behind cursor**, the database already recorded a later operation from that writer. The older transfer's outcome cannot be inferred from the cursor. Startup stops and keeps the evidence. Preserve the files and original database for review. Do not lower the cursor or delete records to force startup. If the outcome cannot be established, restore a consistent backup of all affected data together.

The same command lists unconfirmed Void Filter handoffs as `.filter` records. For `TAKING_OFFER`, report how many items left the cursor. For `DELIVERING`, report how many items reached the player. Block Nexus keeps any amount still owed for collection. Unconfirmed handoffs pause that player's filter edits until reconciled. An edit with an uncertain SQL result is checked against the original database during restart, before switching storage or applying a scheduled reset.

### MySQL

Block Nexus uses the MySQL Connector/J driver supplied by the Minecraft server. Set these options in `plugins/BlockNexus/config.yml` and restart the server. The default TLS mode, `VERIFY_IDENTITY`, checks the certificate and hostname using the Java trust store.

```yaml
storage:
  type: mysql
  mysql:
    host: db.example.com
    port: 3306
    database: block_nexus
    username: block_nexus
    password: "your-database-password"
    ssl-mode: VERIFY_IDENTITY
```

### MariaDB

Paper resolves the pinned MariaDB Connector/J and SQLite JDBC libraries declared in `plugin.yml`. A first start with an empty server library cache needs repository access. Later starts can use the verified JARs in the server's `libraries/` directory offline. The default MariaDB TLS mode is `verify-full`.

```yaml
storage:
  type: mariadb
  mariadb:
    host: db.example.com
    port: 3306
    database: block_nexus
    username: block_nexus
    password: "your-database-password"
    ssl-mode: verify-full
```

### Configuration backups and database credentials

When startup or reload upgrades an existing configuration, Block Nexus first copies the entire previous `config.yml` to `plugins/BlockNexus/config.yml.bak-YYYYMMDD-HHMMSS` (with a suffix if needed). If it cannot make the copy, it leaves `config.yml` in place. The console identifies the backup by filename and warns when either the MySQL or MariaDB password field is populated, including when SQLite is active. The copy retains both remote sections, comments, and any other values. Treat every copy as sensitive. `storage-state.yml` records the active database endpoint and dataset ID without the database username or password.

Limit access to the plugin directory, its copies, and off-server backups to the Minecraft service account and administrators who need them. Check the file and parent directory permissions or ACLs, and encrypt off-server copies. Leave configuration files and backups out of support bundles. Share only a redacted copy when troubleshooting.

Keep a recoverable copy while you are validating an upgrade or switching backends. If you need the previous settings, stop the server and restore the matching settings with the current valid credentials before starting it again. Keep the previous database available until migration and pending transfers are confirmed. After recovery is no longer needed, have an authorized administrator retire expired copies according to your retention policy, including exported copies. Rotate an exposed credential at the database and update the active configuration; old copies can still contain the previous value. Block Nexus keeps existing copies until an operator retires them.

### Switching storage types

1. Start Block Nexus on its current storage at least once so it can record the active database.
2. Stop the Minecraft server. Keep the previous database and its connection settings available, and set `storage.type` to the desired backend.
3. Start the server. Block Nexus transfers balances, node bindings, upgrades, Networked Node ledgers, and other stored settings before it enables gameplay. If you already use the MySQL driver to reach your MariaDB database, use that same database in both sections to switch to the native driver in place.

The source database is retained. Switching back replaces its older copy with the currently active data. A destination with unrelated Block Nexus data is rejected. If the transfer fails, Block Nexus stays disabled for that startup and keeps the previous database recorded so you can correct the settings and retry.

All backends store:

- Stored block amounts by player, material, tracking mode, and world group.
- Player-bound Node materials by player and world group.
- Group-specific unlocked Node counts.
- Player cull preferences.
- Lifetime gameplay deposits per player.
- Admin audit entries.

Player and server tracking modes are stored separately so switching modes does not overwrite the other mode's data.

Network membership and deposit and withdrawal totals are stored alongside the individual stock balances.

### Resetting the database

1. Run `/nexusadmin reset-database` to review what will be cleared.
2. Run `/nexusadmin reset-database confirm` from the console or with `blocknexus.admin.reset-database`.
3. Restart the Minecraft server using the same storage settings. Use `/nexusadmin reset-database cancel` before restarting to cancel.

The reset clears block quantities in all tracking modes and world groups, Node assignments and networks, upgrades, player preferences and Void Filters, lifetime leaderboard totals, admin audit history, and Ender Chest shortcut unlocks. Samples already awaiting return are kept. Players can unlock the shortcut again by crafting an Ender Chest. Their Ender Chest contents are kept. The reset applies to the active Block Nexus database. Your plugin configuration, world-group definitions, and Minecraft world and player files are kept. A reset starts a new dataset. If you later switch to a previously used backend, configure a fresh database there.

New databases omit the retired shared-storage archive tables. Older databases keep any existing archive tables until an administrator runs a confirmed reset. On MySQL or MariaDB, the reset needs `DROP` privileges on those retired tables if they are present.

## Commands

```text
/nexus give
/nexus give <player>
/nexus leaderboard
/nexus leaderboard lifetime
/nexus cull [on|off|status]
/nexus sound [on|off|status]
/nexus recover
/nexus recover <material>
/nexusadmin reload
/nexusadmin inspect <player|uuid> [<group> <server|player>]
/nexusadmin set <player|uuid> <material> <amount> [<group> <server|player>] [confirm]
/nexusadmin add <player|uuid> <material> <delta> [<group> <server|player>] [confirm]
/nexusadmin reset <player|uuid> [<group> <server|player>] [confirm]
/nexusadmin reset-database [confirm|cancel]
/nexusadmin merge <player|uuid> [group]
/nexusadmin merge <player|uuid> confirm <group> <code>
/nexusadmin world-group list
/nexusadmin world-group show <group>
/nexusadmin world-group create <group>
/nexusadmin world-group delete <group>
/nexusadmin world-group default <group>
/nexusadmin world-group setgroup <world> <group>
/nexusadmin world-group clearworld <world>
/nexusadmin world-group allow <group> <feature> <true|false>
```

Use `/nexus recover` to list hidden stock in your current world group and tracking mode. Use `/nexus recover <material>` to withdraw as much of that stock as your inventory can hold. Both commands require `blocknexus.use` and a world group that allows Nexus use.

Admin GUI:

- `/nexusadmin inspect <player|uuid> [<group> <server|player>]` opens a scoped admin view. Supply both scope fields when opening an offline target for the first time. Reopening a target restores the previously selected group, ledger, and page during the current server session.
- `set`, `add`, and `reset` require a world group and tracking mode for offline targets and on servers with multiple configured groups. With one group and an online target, they use the target's active scope.
- Resetting, lowering a stored amount with `set`, and using a negative `add` show the affected scope before applying the change. Use the confirmation command from the preview within two minutes. A player-ledger reset also clears that group's bindings and restores its base node limit.
- Admins can withdraw, offer, delete, inspect player and server ledgers, and lock or unlock Nodes when player tracking is enabled.

### Leaderboards

`/nexus leaderboard` ranks the ten largest positive net balances in the active tracking mode. It sums each player's stored blocks across all world groups in that mode. A negative share in a Networked Node subtracts from the player's total, and players with a zero or negative net balance are left off the list.

`/nexus leaderboard lifetime` ranks the ten players with the most accepted gameplay deposits since tracking began or the last database reset. Both commands break ties by player UUID.

The lifetime total combines both tracking modes and all world groups. Manual deposits, automatic pickups, and deposits into a Networked Node count for the player who deposited them. Withdrawals leave the total intact, and redeposits count as new deposits. Admin balance edits are excluded. Existing server-wide totals cannot be attributed to individual players, so the per-player count starts with new deposits.

For an external leaderboard, query `nexus_lifetime_player_totals`. The `amount` column is a 64-bit count and `uuid` is the Minecraft player UUID.

```sql
SELECT uuid, amount
FROM nexus_lifetime_player_totals
ORDER BY amount DESC, uuid
LIMIT 10;
```

Cull overflow:

- `/nexus cull` toggles personal overflow culling.
- `/nexus cull on`, `/nexus cull off`, and `/nexus cull status` are also supported.
- Culling only matters when `nexus.blocks-per-bin` is set to a positive per-material Node cap.

Merge preview:

- `/nexusadmin merge <player|uuid> [group]` previews cloning that player's server-mode blocks into player mode in one group. Supply the group for offline targets or when multiple groups are configured.
- `/nexusadmin merge <player|uuid> confirm <group> <code>` commits the preview within 2 minutes.
- Use the one-time code shown in the preview. Changes to either ledger, the destination layout, or the slot limit require a fresh confirmation.
- An empty server ledger leaves the player ledger intact. The merge is blocked when the replacement layout exceeds `nexus.bins.max`.
- Set and add require the selected material to be standalone. Reset requires every node in the selected ledger to be standalone, and merge requires both ledgers in the selected group to be standalone. Have the affected player leave any linked nodes through **Node Networking** and let settlement complete before retrying.

## Permissions

Primary permission nodes:

| Permission | Default | Description |
| --- | --- | --- |
| `blocknexus.use` | `true` | Allows opening and using the Nexus. |
| `blocknexus.place` | `true` | Allows placement mode. |
| `blocknexus.autodeposit` | `true` | Allows pickup auto-deposit. |
| `blocknexus.void-filter` | `true` | Allows editing and using the Void Filter in permitted world groups. |
| `blocknexus.enderchest` | `true` | Allows opening your Ender Chest from the personal Nexus after crafting one in a world that shares the unlock. |
| `blocknexus.upgrade` | `true` | Master permission for upgrades. |
| `blocknexus.upgrade.diamond` | `true` | Allows the configured crafting upgrade. |
| `blocknexus.leaderboard` | `true` | Allows the current and lifetime leaderboards. |
| `blocknexus.cull` | `true` | Allows `/nexus cull` overflow cleanup. |
| `blocknexus.admin.give.self` | `op` | Allows `/nexus give`. |
| `blocknexus.admin.give.others` | `op` | Allows `/nexus give <player>`. |
| `blocknexus.admin.reload` | `op` | Allows `/nexusadmin reload`. |
| `blocknexus.admin.inspect` | `op` | Allows `/nexusadmin inspect`. |
| `blocknexus.admin.adjust` | `op` | Allows editing stored block amounts. |
| `blocknexus.admin.reset-database` | `op` | Allows scheduling or cancelling a full Block Nexus database reset. |
| `blocknexus.admin.reset` | `op` | Allows resetting a player's Nexus ledger. |
| `blocknexus.admin.world-groups` | `op` | Allows managing world groups and feature flags. |
| `blocknexus.admin.bins` | `op` | Allows changing unlocked Node counts. |
| `blocknexus.admin.merge` | `op` | Allows cloning server-mode ledgers into player mode. |
| `blocknexus.reload` | `op` | Compatibility alias for `blocknexus.admin.reload`. |

See [Perms.txt](Perms.txt) for inherited permissions. World-group `allow` settings can still disable a feature after the permission check passes. For example, `allow.place: false` disables placement in that group even for players with `blocknexus.place`.


## Development Notes

Run `mvn clean verify` for the fast suite. It exercises ledger handoff, native placement reservations, shared stock and overdraft settlement, and SQLite restart recovery. Unit tests also run during `mvn package`.

For backend switches, use `mvn verify -Premote-transfer-tests` with `-Dblocknexus.test.migration.mysql.url=jdbc:mysql://127.0.0.1:3306/nexus_migration` or `-Dblocknexus.test.migration.mariadb.url=jdbc:mariadb://127.0.0.1:3306/nexus_migration`. Supply `.user`, `.password`, and `.ssl-mode` under the same property prefix if needed. The migration suite needs an empty disposable database and permission to create and drop a trigger. It checks recovery on the old backend, rollback after a failed copy, retry after a lost state update, restart on the new backend, and migration back to SQLite. The lower-level remote transfer tests use separate empty schemas passed as `blocknexus.test.mysql.url` or `blocknexus.test.mariadb.url`. Tests leave records in the disposable schemas for inspection.

To exercise real Paper events, run the opt-in profile with a JDK supported by that Paper build. Paper 26.3 build 227 and Geyser-Spigot 2.12.1 build 1313 are a compatible test pair.

```powershell
mvn verify -Ppaper-smoke "-Dblocknexus.test.acceptEula=true" "-Dblocknexus.test.paperJar=C:/test/paper.jar" "-Dblocknexus.test.geyserJar=C:/test/Geyser-Spigot.jar"
```

Set `acceptEula` after reviewing the Minecraft EULA. Maven starts a fresh loopback-only Paper fixture under `target/paper-smoke-*` and uses Geyser's bundled Java protocol client. Geyser is only needed as a client library for this profile. Optionally point `blocknexus.test.paperCache` at a Paper install with the same build to reuse downloaded runtime libraries. The run checks actual pickup event quantities and cancellation, normal and keep-inventory deaths, and recovery across two real joins. Paper and client logs remain in the fixture directory.

Pass `-Dblocknexus.test.multiverseJars=C:/test/multiverse` to also run the linked-world fixture with Multiverse enabled. The directory must contain `multiverse-core.jar`, `multiverse-netherportals.jar`, and `multiverse-inventories.jar`.

Follow the [Java and Bedrock navigation matrix](docs/nexus-navigation-matrix.md) on real clients to exercise menus, forms, and client close handling.

## License

Block Nexus is governed by the repository's all-rights-reserved [LICENSE](LICENSE), which retains the title `Tome of Echoes All Rights Reserved License`. You may use this plugin on public, private, or commercial servers, and you may include exact unmodified official releases in modpacks or similar collections with credit to Shraeder and the original notices intact.

Modifying the plugin, creating forks or rebrands, or redistributing it as a standalone download requires written permission from the copyright holder.
