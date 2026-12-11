# EnthusiaCurrency

Vault-backed token economy plugin with physical deposits, withdrawals, payments, balance leaderboards, and the supported EnthusiaStaff destructive-currency provider.

For the current **player-facing Enthusia SMP economy**—Raw Gold denominations, bank vs physical balance, `/deposit`, `/withdraw`, `/pay`, `/baltop`, offline payments, and placeholders—see **[`PLAYER_GUIDE.md`](PLAYER_GUIDE.md)**. This README remains the technical/moderation API reference.

## Build and verification

```powershell
mvn -B -ntp verify
```

The standalone source is mirrored into `EnthusiaStaff` and must satisfy that aggregate repository's static-analysis policy without aggregate-only product-source edits, so component parity remains verifiable.

Vault is a required runtime dependency. If Vault is unavailable during startup, EnthusiaCurrency disables itself and returns from `onEnable` immediately instead of registering commands, listeners, placeholders, or scheduled runtime work after disablement.

## Balance persistence and recovery

Deposits, withdrawals, and payments request an immediate flush on the existing background SQLite writer. Successful commands still return without waiting for disk. The writer batches concurrent requests, writes both bank entries of a payment in the same SQLite transaction, and retries outstanding changes on a later flush if a write fails.

The writer also creates a consistent SQLite snapshot on the first successful flush and at most once every five minutes after further changes. It keeps five completed snapshots in the plugin data directory under `backups/`. Snapshot errors are logged separately from balance write errors.

To restore, stop the server and move the existing `balances.db` and any associated `balances.db-wal` and `balances.db-shm` files together to a separate location. Check the selected snapshot with SQLite's `PRAGMA integrity_check`, copy it into the plugin data directory as `balances.db`, and restart the server. A restore rolls bank balances back to the snapshot. Player inventory and Ender Chest data have their own persistence and must be reconciled separately.

## EnthusiaStaff moderation API

EnthusiaCurrency publishes `CurrencyModerationApi` version `1` through Bukkit's `ServicesManager`. The API has no player-facing command and does not grant moderation authority: EnthusiaStaff performs permission, case, and audit authorization before invoking it.

A destructive operation acquires an expiring operation-owned movement lease, snapshots bank/inventory/Ender Chest state, creates an exact source-ordered plan, and applies the plan only when the before checksum and persistent bank revision still match. Repeated apply calls are idempotent when the replacement state is already present. Concurrent or stale state is rejected instead of overwritten.

Restoration requires the same operation-owned lease and the checksum of the state being replaced. It restores the exact serialized item state and bank balance while advancing the persistent bank revision so old snapshots cannot become current again. Bank mutations complete successfully only after the SQLite writer flushes; ambiguous persistence failures return a quarantine-required result.

The provider fails closed when the player is offline, the lease is missing, the plan is stale/invalid, or exact denomination removal is impossible. EnthusiaStaff separately fails closed when this service is absent or its API version is incompatible.

Representative live destructive balances and production rows are deliberately outside this repository validation; the EnthusiaStaff package defers that acceptance to `ES-V03`.
