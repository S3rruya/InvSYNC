# Planning: economy synchronisation over Vault

Status: implemented as described, behind `economy.enabled` plus an explicit
acknowledgement switch. Both default to off. Option A below is still the better
answer whenever it is available.

## The problem in one paragraph

Everything InvSYNC syncs today is state that Minecraft itself owns and that lives
in the world's playerdata. Money does not. It lives inside the economy plugin, in
its own storage, written by its own code paths. Syncing it means InvSYNC becomes a
second writer to data it does not own, and Vault does not offer the primitives
needed to do that safely. Every design below is a way of managing that, not of
avoiding it.

## Option A: shared economy backend (recommended)

Point the economy plugin on every server at one shared database. Balances are then
global by construction and InvSYNC never touches money.

- InvSYNC code required: none.
- Duplication surface: none.
- Offline payouts, `/pay` to offline players, `eco give` from the console: all work.
- Requirement: the economy plugin must support shared storage. XConomy is built for
  it, CMI and several others support MySQL directly, EssentialsX needs a storage
  extension.

This is the correct answer whenever it is available. It should be the documented
recommendation in the README even if option B ships.

## Option B: snapshot sync through Vault

Read the balance on quit, store it in the player row, write it back on join. This
is what MySQL Player Data Bridge does and what is usually being asked for.

It works, and it rides on the ownership lock that already exists, so the classic
"join the second server before the first one wrote" duplication is covered for free.
That is the one real argument for putting money into InvSYNC rather than into a
separate plugin.

Five problems have to be solved, and one of them cannot be.

### 1. Load ordering on join

Economy plugins load accounts asynchronously, often after the join event. Writing
a balance before the plugin has loaded the account means the plugin's own load
overwrites it moments later, silently.

Fix: a settle loop. After the inventory apply, poll every 10 ticks up to a
deadline: once `Economy#hasAccount` is true, write the balance, read it back, and
only treat it as done when the read matches. On timeout, do not write at all and
log loudly.

### 2. Save ordering on quit

The balance has to be read before the economy plugin unloads the account. The
current quit handler runs at MONITOR, which is late.

Fix: a second listener at `EventPriority.LOWEST` that reads the balance into a
holder, which the existing MONITOR handler then folds into the snapshot.

### 3. Offline changes (this one is unsolvable in option B)

`/pay` to an offline player, a shop paying out an offline seller, an admin running
`eco give` while the player is offline: all of those write into the economy
plugin's own store, on whichever server ran the command. InvSYNC's snapshot is from
the player's last quit and knows nothing about it. On the next join the stale
snapshot is applied and the offline change is gone.

There is no fix inside option B. The mitigations are partial:

- Only write when the stored value differs from the live one, and log every write.
  This makes the loss visible but does not prevent it.
- Require the economy plugin to use shared storage anyway, at which point option A
  applies and option B is redundant.

This limitation has to be stated in the config and the README in plain words. It is
the single most likely source of "InvSYNC ate my money" reports.

### 4. Vault has no setBalance

The only way to set a balance is `withdrawPlayer(getBalance())` followed by
`depositPlayer(target)`. Two non-atomic transactions, and both fire economy events
that transaction loggers, tax plugins and anti-cheat money watchers will see as
real movement.

Consequences to plan for: log noise on every login, possible double counting in
statistics plugins, and a window between the two calls where the player has a
balance of zero.

### 5. Precision and currencies

Vault is `double` based. Repeated withdraw/deposit cycles accumulate rounding
error over hundreds of logins. Store the balance as `DECIMAL(20,4)`, not as a
float, and compare with a tolerance rather than for equality.

Vault 1 has no multi-currency support. VaultUnlocked (Vault 2) does, and is the
right target if more than one currency matters. Vault's bank API is a separate
interface that most economy plugins do not implement, so banks stay out of scope.

## Option C: delta log

Store transactions rather than absolute balances and replay them. Solves offline
changes, but requires intercepting every money movement network wide, does not
solve concurrent writes on its own, and is a larger project than the rest of
InvSYNC combined. Not recommended.

## Design sketch if option B is built

**Gating**

- `sync.economy: false` by default.
- Enabling it also requires `economy.i-understand-offline-changes-are-lost: true`.
  A second switch is unusual, but this failure mode is bad enough to be worth it.
- Vault as `softdepend`. Missing Vault means the module stays off without an error.

**Schema**

Built differently from the first sketch: the balance rides inside the snapshot
payload (format 3) rather than in its own column. It therefore shares the
revision and the ownership lock with the inventory, and cannot drift out of sync
with it. A `hasBalance` flag keeps "not tracked" and "zero" distinguishable,
exactly like the inventory sections.

The audit table is separate and is not optional:

    invsync_economy_log (
      id, uuid, server, before_value, after_value, note, created_at
    )

**Flow**

- Quit, LOWEST priority: read balance into the holder.
- Quit, MONITOR: fold into the snapshot, write with the existing revision.
- Join: apply inventory as today, then start the settle loop from problem 1.
- On settle failure: `economy.on-settle-failure: keep-local | kick`, default
  `keep-local`, since money is recoverable from the audit log and a kick loop is not.

**Commands**

- `/invsync balance <player>` shows stored value, live value and the difference.
- `/invsync economy-log <player>` shows the last entries from the audit table.

## Effort and risk

Roughly M in size. The code is not large; the settle loop, the audit trail and the
test matrix are what take the time.

Risk is higher than anything currently in the plugin. Inventory bugs are visible
immediately and recoverable from snapshots. Money bugs are quiet, compound over
time, and get noticed weeks later.

## Test status

Automated, in `BalanceSettlerTest`:

- A balance written before the account has loaded is corrected afterwards.
- 1000 randomised load delays, with the fake economy plugin overwriting our write
  on its own late load. Every round ends either settled with a verified correct
  balance, or in an explicit give up. Never in a wrong balance reported as success.
- An already matching balance fires no transaction, so logins do not spam
  transaction loggers.
- Rounding differences below the tolerance count as equal, so the loop terminates.
- An account that never loads gives up and writes nothing.
- No stored balance means the economy is not touched at all.

Still open, needs a real server:

1. Normal server switch with a real economy plugin.
2. `/pay` to an offline player, then that player joins. Expected: the payment is
   lost. Confirm the audit log makes it obvious what happened.
3. Leaving server killed with `kill -9` mid-handover.
4. Database unreachable at join with economy enabled.
5. Behaviour with a transaction logging plugin installed, to see how loud the
   withdraw/deposit pair is in practice.

## Recommendation

Ship option A as the documented default and only build option B behind the double
gate, with the audit log, and with the offline limitation stated in the config file
itself. Do not describe it as safe, because against offline changes it is not.
