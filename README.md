# Block Nexus

Block Nexus adds a storage item that stores, shares, and places building blocks. Each node tracks one type of block.

The plugin is built for Paper/Spigot-style Minecraft servers and supports SQLite, MySQL, and MariaDB for persistent storage.

## Features

- Block Nexus item with custom lore and glint.
- Player-bound nodes in `tracking.mode: player`, or server-defined nodes in `tracking.mode: server`.
- Stored block counts persist even if the physical Nexus is lost.
- Shift-left-click opens the Nexus while held.
- Right-click the held Nexus to open it when the other hand is empty and no other interaction takes priority.
- Right-click the Nexus in a player inventory to open it.
- On Java, right-click a node to withdraw a stack or shift-right-click to fill available inventory space.
- Shift-left-click blocks from the player inventory into the GUI to offer them to storage.
- On Java, left-click an assigned node to enter placement mode.
- Sneak and attack while holding the selected block to exit placement mode.
- Optional pickup auto-deposit for tracked blocks.
- Void Filter for surrendering offered items and matching pickups to the void.
- Optional overflow culling when a per-node item maximum is enabled.
- A configurable crafting upgrade for unlocking more nodes.
- Admin GUI and admin commands for viewing, adjusting, resetting, and merging data.
- A Multidimensional Nexus is a group of worlds that shares Block Nexus storage and node assignments.

## Requirements

- Java 21 or newer.
- A Paper/Spigot-compatible Minecraft server matching the plugin API target.
- Maven for building from source.

Build:

```powershell
mvn -f block-nexus/pom.xml clean package
```

The jar is written to `block-nexus/target/`.


## Basic Use

Players can receive a Nexus with:

```text
/nexus give [player]
```

Inside the Nexus GUI:

- On Java, right-click a stored block to withdraw up to one stack. Shift-right-click to take as many as will fit.
- Shift-left-click a block from your inventory to deposit it.
- Click an Unbound Node with a block on your cursor to bind that node.
- On Java, left-click an assigned node to enter or leave placement mode. On Bedrock, tap an assigned node in placement selection. An empty node can take matching blocks from your inventory to start placement.
- Open **Node Networking** to invite players, connect nodes, or merge networks of the same block type.
- Hover over the Instructions book in the bottom row on Java. Tap it on Bedrock.

The Nexus accepts supported placeable blocks. Shulker boxes are intentionally refused, and materials listed in `compatibility.storage-blacklist` are also blocked by config. By default that list includes `PLAYER_HEAD` to avoid conflicts with custom-item plugins.

## Configuration

Main config: `plugins/BlockNexus/config.yml`

Key options:

- `config-version`: identifies the bundled config layout.
- `nexus.blocks-per-bin`: maximum block count per material. Use `-1` or `0` for unlimited.
- `nexus.bins.base`: starting node count for new Nexuses.
- `nexus.bins.max`: maximum unlocked node count.
- `compatibility.storage-blacklist`: blocks listed materials from being offered or bound in the Nexus. `PLAYER_HEAD` is included by default for compatibility with custom head-based items from other plugins.
- `tracking.mode`: `player` for player-bound nodes, `server` for fixed nodes from `tracking.server-bins.materials`.
- `tracking.server-bins.materials`: server-mode GUI slots and auto-deposit material list.
- `world-groups.yml`: Multidimensional Nexus world groups and feature settings.
- Set `storage.type` to `sqlite` (default), `mysql`, or `mariadb`. Restart the server after changing database settings.

On startup and `/nexusadmin reload`, Block Nexus adds missing settings and saves a backup before writing the config.

## Multidimensional Nexus

Define each Multidimensional Nexus in `plugins/BlockNexus/world-groups.yml`. Worlds in the group share Block Nexus storage, node assignments, and feature settings. List an Overworld once. Its linked Nether and End automatically use the same group. An explicit dimension entry takes precedence. Worlds without a group or linked Overworld use `default-world-group`.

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

Run `/nexusadmin world-group list` to see the configured groups and linked dimensions.

## Commands

| Command | Description | Permission |
| --- | --- | --- |
| `/nexus give [player]` | Give a Nexus to yourself or another player | `blocknexus.admin.give.self`, `blocknexus.admin.give.others` |
| `/nexus leaderboard` | Show the top stored block totals | `blocknexus.leaderboard` |
| `/nexus cull [on|off|status]` | Toggle pickup overflow culling | `blocknexus.cull` |
| `/nexusadmin inspect <player>` | Open the admin GUI for a player | `blocknexus.admin.inspect` |
| `/nexusadmin set <player> <material> <amount>` | Set a stored block amount | `blocknexus.admin.adjust` |
| `/nexusadmin add <player> <material> <delta>` | Add or subtract stored blocks | `blocknexus.admin.adjust` |
| `/nexusadmin reset <player>` | Clear a player's current-mode storage | `blocknexus.admin.reset` |
| `/nexusadmin merge <player> [group]` | Preview cloning server-mode storage into player mode | `blocknexus.admin.merge` |
| `/nexusadmin merge <player> confirm [group]` | Commit the previewed merge | `blocknexus.admin.merge` |
| `/nexusadmin reload` | Reload config and GUI data | `blocknexus.admin.reload` |

## Permissions

- `blocknexus.use`: open and use the Nexus.
- `blocknexus.place`: use placement mode.
- `blocknexus.autodeposit`: allow pickup auto-deposit.
- `blocknexus.cull`: allow `/nexus cull`.
- `blocknexus.leaderboard`: view leaderboard totals.
- `blocknexus.admin.*`: admin command families.

World-group configuration acts as a second layer after permissions. For example, a player can have `blocknexus.place`, but placement still stays disabled in a world group where `allow.place: false`.

## Storage

Both backends store:

- block amounts by player, tracking mode, world group, and material.
- Player-bound node materials by player and world group.
- Group-specific unlocked node counts per player.
- Player cull preferences.
- Admin audit entries.
- Networked Node membership and per-player deposits and withdrawals.
- Lifetime gameplay deposits per player for `/nexus leaderboard lifetime`.

Block Nexus transfers stored data automatically when you switch storage types to a different database. Use the [storage instructions](block-nexus/README.md#storage) to prepare MySQL or MariaDB and switch databases.

For a server reset, run `/nexusadmin reset-database confirm` and restart. See [Resetting the database](block-nexus/README.md#resetting-the-database) for what it clears.


## License

You may use this plugin on public, private, or commercial servers, and you may redistribute exact unmodified official releases without additional permission.

Forks, rebrands, modified versions, and derivative redistributions require written permission from the original author. See the [LICENSE](LICENSE) file in the repository root for the authoritative terms and conditions.
