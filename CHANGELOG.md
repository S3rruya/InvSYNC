# Changelog

## 1.2.0-RELEASE

### Changed

- First stable release with Folia support. Every read and write of a player now runs on the
  thread that owns that player, auto-save and the economy settle use the global and async
  schedulers. Paper behaves exactly as before.
- Servers on the default `release` update channel now get the 1.1.0 changes as well.
