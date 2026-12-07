# Changelog

## 1.2.2-spacecraft.3

Reserve asynchronous write capacity at login. Coalesce autosaves for the same session and keep the final transfer save on the writer pool. Back off progressively while another backend finishes the handover.

A damaged pending file with a recognizable owner places that account on a database-backed recovery hold. Other accounts can join either backend. The original file remains beside the queue with the suffix `.quarantined`. To resolve a hold, verify the UUID, compare the local copies with the stored inventory and choose the intended revision before using `/invsync unlock <player>`. A file without an identifiable owner or an unavailable database keeps recovery paused.

## 1.2.2-spacecraft.1

Fence writes by session and capture order, preserve the quit flag on disk, and replay the queue before releasing old claims. Spread Folia inventory captures across ticks and drain final writes on shutdown. Add secondary-server first-join protection.

## 1.2.1-RELEASE

### Fixed

- Items could get lost or duplicated when a player switched servers through a proxy such as
  Velocity or BungeeCord. The proxy keeps the player on the previous server until the next one
  has accepted the login, so the next server claimed the data before the previous one could
  save. On top of that a claim was only refreshed by the auto-save and counted as abandoned
  after `ownership.stale-after-ms`, so the next server took it over and loaded the last
  auto-save, and the final save of the previous server was refused.
- Data is now claimed in the configuration phase (Paper 1.21.7 and newer). The proxy has
  dropped the player from the previous server at that point, so its final save is what the next
  server loads. The player is still not in the world.
- A running server refreshes its claims every quarter of `ownership.stale-after-ms`. Only a
  server that stopped running can lose a claim to the stale takeover.
- A login that ends before the player reaches the world releases its claim at once instead of
  after 30 seconds.

### Added

- `/invsync backups <player>` lists the copies on the server's disk, and
  `/invsync restore <player> local:<id>` applies one. Saves refused after a server switch were
  always kept there, this brings them back. Every restore keeps the replaced state as a
  snapshot. Permission `invsync.admin.backups`.
- Refused saves are filed as `-refused.snapshot` and no longer rotate out with the routine
  copies.

## 1.2.0-RELEASE

### Changed

- First stable release with Folia support. Every read and write of a player now runs on the
  thread that owns that player, auto-save and the economy settle use the global and async
  schedulers. Paper behaves exactly as before.
- Servers on the default `release` update channel now get the 1.1.0 changes as well.
