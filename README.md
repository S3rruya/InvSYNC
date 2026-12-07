<div align="center">

## SpaceCraft fork

Based on [LucasTHCR/InvSYNC 1.2.1](https://codeberg.org/LucasTHCR/InvSYNC). Each login gets a new database lease. Autosaves and final saves carry that lease and a capture sequence through disk recovery. A secondary arena can set `safety.seed-local-data: false` so the first inventory always comes from the main server. Use distinct server IDs and upgrade every backend sharing the database together. Back up the database and pending folders before upgrading. Unversioned pending files are retained as manual local backups.

An optional network-aware build of VariableEnderChests can keep rank-sized ender chests in the same transaction as the player inventory. Enable `sync.variable-enderchest` only after installing a compatible bridge on every participating server and migrating its native rows and case-sensitive player names to the shared database. The stock VariableEnderChests JAR does not implement this bridge. The default remains disabled for installations using the vanilla ender chest.

On Windows, `python scripts/windows-lab.py "<MariaDB bin directory>" mvn.cmd clean verify` exercises the real database in a disposable local instance.
  <img src="assets/logo.png" alt="InvSYNC" width="128" height="128">

[![Discord](https://img.shields.io/badge/Discord-dc.gg%2Fpaperstream-5865F2?style=flat-square&logo=discord&logoColor=white)](https://dc.gg/paperstream)
[![Release](https://img.shields.io/modrinth/v/inv-sync?style=flat-square&label=release&color=00AF5C)](https://modrinth.com/plugin/inv-sync/versions)
[![Downloads](https://img.shields.io/modrinth/dt/inv-sync?style=flat-square&label=downloads&color=00AF5C)](https://modrinth.com/plugin/inv-sync)
[![Servers](https://img.shields.io/bstats/servers/33584?style=flat-square&label=servers&color=1E90FF)](https://bstats.org/plugin/bukkit/Inv-Sync/33584)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue?style=flat-square)](https://www.gnu.org/licenses/gpl-3.0.txt)

[![Built with Java 21](https://raw.githubusercontent.com/intergrav/devins-badges/v3/assets/cozy/built-with/java21_vector.svg)](https://adoptium.net/)
[![Available for Paper](https://raw.githubusercontent.com/intergrav/devins-badges/v3/assets/cozy/supported/paper_vector.svg)](https://papermc.io/)
[![Available for Bukkit](https://raw.githubusercontent.com/intergrav/devins-badges/v3/assets/cozy/supported/bukkit_vector.svg)](https://dev.bukkit.org/)

[![Chat with us on Discord](https://raw.githubusercontent.com/intergrav/devins-badges/v3/assets/cozy/social/discord-plural_vector.svg)](https://dc.gg/paperstream)
[![Available on Codeberg](https://raw.githubusercontent.com/intergrav/devins-badges/v3/assets/cozy/available/codeberg_vector.svg)](https://codeberg.org/LucasTHCR/InvSYNC)

</div>

[![bStats](https://bstats.org/signatures/bukkit/Inv-Sync.svg)](https://bstats.org/plugin/bukkit/Inv-Sync/33584)

# InvSYNC

Cross-server player data synchronisation over MySQL, for Paper and Folia 1.21+.

Author: LucasTHCR - <https://dc.gg/paperstream>

---

## What it does

Shares inventory, armour, offhand, ender chest, XP, health, hunger, potion
effects and status values (absorption, exhaustion, air, burning, fall distance)
between any number of servers through one MySQL database. Every part can be
switched off individually.

Custom and modded items are stored through the server's own item format, so full
NBT and component data survives. No ProtocolLib, no extra dependency.

## What makes it different

Most inventory sync plugins write on quit, read on join and put a fixed delay in
between. When the timing does not hold, items duplicate or a session is lost.
InvSYNC does not rely on timing.

**Ownership instead of a delay.** A player's row is claimed by exactly one server
at a time. When the player leaves, that server writes their data and hands the row
back. The next server waits for the handover, not for a timer. Two servers can
never hold the same player at once.

**Everything happens before the player enters the world.** Claiming, reading and
decoding run in the configuration phase, after a proxy has already dropped the
player from the previous server and before they spawn. A failure ends as a login
refusal rather than a half applied inventory. Behind a proxy this needs Paper
1.21.7 or newer; older servers claim in pre-login, which is too early for a
proxy switch.

**Failures never destroy data.**

| Situation | What happens |
|---|---|
| Another server still owns the data | Login refused, retry in a moment |
| Stored data cannot be decoded | Login refused, stored data untouched, copy kept for inspection |
| Data written by a newer Minecraft version | Refused. Item data can be upgraded, never downgraded |
| Database unreachable at login | Login refused, because letting a player in without their data means saving that emptiness later |
| Database unreachable at save | Write parked on disk and retried; ownership stays held so no other server serves the outdated revision |
| Inventory cannot be read | Previous revision stays, ownership handed back |
| Server crashed while holding rows | Released automatically on next start |
| A save was refused | Kept on disk, `/invsync backups` lists it, `/invsync restore <player> local:<id>` applies it |

**Empty is not the same as missing.** A synchronised but empty inventory is
applied, a section that is switched off is left alone. Collapsing the two
duplicates items: a player who empties their inventory on one server gets the
contents back on the next one.

**Snapshots.** Every save keeps a restorable copy. `/invsync snapshots <player>`
lists them, `/invsync restore <player> <id>` rolls one back.

## Install

1. Create an empty MySQL database. InvSYNC creates the tables itself.
2. Drop the jar into `plugins/` on every server that should share data.
3. Start once to generate `config.yml`, then stop.
4. Fill in the database section.
5. Give every server its own `server-id`. Leave it empty to derive one from the
   hostname and port, which is fine as long as no two servers collide.
6. Start.

All servers must run the same Minecraft version, or at least never an older one
than the version that last wrote the data.

## Commands

| Command | Purpose |
|---|---|
| `/invsync status` | Connection, ownership, parked saves |
| `/invsync save <player>` | Write their data now |
| `/invsync unlock <player>` | Release data stuck on a server that will not come back |
| `/invsync snapshots <player>` | List restorable copies |
| `/invsync backups <player>` | List copies kept on this server's disk |
| `/invsync restore <player> <id>` | Roll back to a snapshot, or `local:<id>` for a copy listed by `backups` |
| `/invsync reload` | Re-read config.yml |

Permissions: `invsync.admin` covers all of them, or grant
`invsync.admin.<subcommand>` individually.

`invsync.sync` (default true) marks a player as synchronised, `invsync.bypass`
excludes them entirely.

## Configuration notes

`database.*` and `server-id` are only read on startup. Everything else is picked
up by `/invsync reload`.

`ownership.on-timeout` decides what happens when the previous server does not hand
the data back in time. `deny` refuses the login and loses nothing. `takeover`
loads the data anyway and can duplicate items. The default is `deny`.

`auto-save` only protects against crashes. A normal quit always saves.

## Building

```
mvn clean package
```

Produces `target/InvSYNC-<version>.jar`. MySQL Connector and HikariCP are shaded
and relocated, so the jar has no external dependencies.

## Tests

```
mvn test
```

The ownership tests start a real MariaDB for the run, because the locking depends
on MySQL behaviour that a compatibility layer does not reproduce: `INSERT IGNORE`,
affected row counts and InnoDB row locking. That server binary is a 149 MB test
artifact; `mvn package -DskipTests` avoids it entirely.

What is covered:

- 1000 races between 8 servers claiming the same player, exactly one winner each.
- 500 consecutive server switches without losing or forking a revision.
- Stale takeover, crash recovery scoping, refused writes after ownership moved,
  snapshot pruning, maintenance skipping claimed rows.
- 2000 randomised snapshot round trips, plus format 1 and format 2 payloads
  decoding correctly under the current version.
- Truncated, foreign and newer-format payloads raising an error rather than
  producing plausible looking data.
- 1000 randomised economy settle runs against a fake economy plugin that loads
  late and overwrites, asserting no run ever reports success with a wrong balance.

Not covered: anything that needs a running Paper server, which includes item
serialisation itself and the real Vault path.

## Limits worth knowing

- Ender chest size is assumed to be the vanilla 27 slots. Plugins that resize it
  are not accounted for.
- Economy balances can be synchronised through Vault, but the feature is off by
  default and needs a second switch to enable. A balance changed while the player
  is offline is overwritten on their next login, and no design inside this plugin
  can prevent that. Pointing the economy plugin at a shared database is the better
  answer. See `docs/vault-economy-plan.md`.
- Homes, claims and other plugin data are not synchronised.

## Metrics

InvSYNC reports anonymous usage data to [bStats](https://bstats.org/plugin/bukkit/Inv-Sync/33584):
server software and version, Java version, player count, and a handful of InvSYNC settings
(timeout behaviour, which sections are synchronised, snapshot count, whether economy sync is
on, and how many saves are currently parked on disk). No player names, no UUIDs, no inventory
data, no database credentials.

Opt out for every plugin at once in `plugins/bStats/config.yml`.

## License

GNU General Public License v3.0. See [LICENSE](LICENSE).
