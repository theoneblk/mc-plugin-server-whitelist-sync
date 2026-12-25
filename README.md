# mc-plugin-server-whitelist-sync

WhitelistSync: a Paper plugin that keeps several Minecraft servers' whitelists in step through a
shared database.

Supported databases (pick one with `database-type` in `config.yml`):

| `database-type` | Database | Aliases |
| --- | --- | --- |
| `h2` (default) | Embedded H2 file database, no server needed | |
| `mongodb` | MongoDB | `mongo` |
| `mariadb` | MariaDB **and** MySQL | `mysql` |
| `postgresql` | PostgreSQL | `postgres`, `pg` |

All drivers are declared as Paper libraries and downloaded by the server at
startup, so switching database is a config change only.

## How it works

Each cycle (every `sync-interval-seconds`) publishes this server's whitelist
changes since the last cycle, fetches the shared whitelist, and applies the
difference locally.

- Whitelist edits made while a cycle is talking to the database are kept.
  An addition is published by the next cycle. A removal is published by the
  next cycle and is not undone in this cycle.
- Edits made before the first sync (for example while the database is down at
  startup) and edits made just before `/whitelistsync reload` are published by the next
  cycle. Local players missing from the database are added to it.
- If entries disappear from the database (a dropped or emptied table, or an
  older backup), each server puts its own players back instead of removing them.
  To remove a player, use the whitelist commands, not SQL `DELETE`. An older
  backup can still bring back players removed since it was made.
- When the plugin is disabled, changes made since the last cycle are published
  first, waiting up to 5 seconds for the database. If that fails, the log names the
  changes that were not published, so you can repeat them. Changes made while it is
  disabled are not published, so after a restart shared players are applied
  again.
- A player whom another server removes is kicked if they are online here, unless
  the whitelist is off, they are an operator, or they hold `whitelist.bypass`.
  Set `kick-removed-players: false` to only stop them from joining again. For
  removals made on this server, Minecraft's own `enforce-whitelist` decides.
- If the database cannot be reached, this server's own whitelist entries stay as
  they are and every cycle tries again. The first failure is logged in full;
  `/whitelistsync status` shows the current one.

## Install

1. Build or download `WhitelistSync-<version>-<paper target>.jar`.
2. Put it in `plugins/` on every server and start them. Paper downloads the
   database drivers from Maven Central on first start (`libraries` in
   `plugin.yml`), so the server needs outbound access then.
3. Edit `plugins/WhitelistSync/config.yml` so that all servers use the same database,
   then run `/whitelistsync reload`.

## Configuration

If `config.yml` is not valid YAML, `/whitelistsync reload` changes nothing and keeps
the running settings, and a server start leaves the plugin disabled. The file is
never overwritten; the message names the line to look at.

Out of the box the plugin uses H2 and needs no configuration: the database is a
file in the plugin's data folder.

```yaml
database-type: "h2"

h2:
  file: "data/whitelistsync"   # <file>.mv.db; relative to the plugin data folder
  table: "shared_whitelist"
  auto-server: true     # lets servers on this machine share the file
```

Earlier versions of this README used `shared_bans` here, which is BanSync's
name. If you copied it and also run BanSync, give the two plugins different
tables: set `table` to `shared_whitelist` and run `/whitelistsync reload` on
every server. Each server then seeds the new table from its own whitelist.

Stop all servers before upgrading. The old default `shared_whitelist` now
selects `data/whitelistsync`. Startup moves the old database if present.
Custom paths stay unchanged.

### Sharing an H2 database

An H2 file can only be opened by one process at a time. With `auto-server`
(the default), the first server to open the file also starts a local TCP
listener and the others connect through it, so **several servers on the same
machine share one database** if you give them the same *absolute* `h2.file`
path (for example `/srv/minecraft/shared/shared_whitelist`). If the server that owns
the listener stops or crashes, another one takes over automatically; commits are
flushed to disk immediately (`WRITE_DELAY=0`), so a hard kill does not lose
data.

H2 **cannot** be shared between different machines or over a network drive.
For that, use MongoDB, MariaDB/MySQL or PostgreSQL:

```yaml
database-type: "mariadb"

mariadb:
  host: "127.0.0.1"
  port: 3306
  database: "minecraft"
  username: "whitelistsync_user"
  password: "..."
  table: "shared_whitelist"
  connect-timeout-ms: 5000
  socket-timeout-ms: 30000
  properties:            # optional, passed to the JDBC driver unchanged
    sslMode: "verify-full"
```

`postgresql:` takes the same keys (default port 5432). `mongodb:` takes `uri`,
`database`, `collection`, `connect-timeout-ms`, `server-selection-timeout-ms`,
and optional `properties` containing MongoDB URI options. Only the section for
the selected type is read. Every server sharing data must use the same database
and table/collection name. `h2.properties`, MongoDB URI options and JDBC
`<type>.properties` are passed to their drivers unchanged. Table names accept
letters, digits and underscores only.

### Database setup

The plugin creates its table (and indexes) on first connect, so the database
user needs `CREATE`/`INDEX` as well as `SELECT`/`INSERT`/`UPDATE`.

```sql
-- MariaDB / MySQL
CREATE DATABASE minecraft CHARACTER SET utf8mb4;
CREATE USER 'whitelistsync_user'@'%' IDENTIFIED BY '...';
GRANT SELECT, INSERT, UPDATE, CREATE, INDEX ON minecraft.* TO 'whitelistsync_user'@'%';

-- PostgreSQL
CREATE USER whitelistsync_user WITH PASSWORD '...';
CREATE DATABASE minecraft OWNER whitelistsync_user;
```

### Tables created (SQL backends, including H2)

Column names are snake_case. Entries are never deleted; a removal sets
`active = false` (a tombstone) so other servers see it, and `revision`
increments on every change. `updated_at` is epoch milliseconds from the
publishing server's clock (MongoDB uses the database server's clock).

```sql
-- MariaDB/MySQL
CREATE TABLE IF NOT EXISTS `shared_whitelist` (
  `uuid` VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  `username` VARCHAR(255) NULL,
  `active` BOOLEAN NOT NULL,
  `changed_by` VARCHAR(64) NULL,
  `change_source` VARCHAR(64) NULL,
  `updated_at` BIGINT NOT NULL,
  `revision` BIGINT NOT NULL,
  PRIMARY KEY (`uuid`), KEY `active_lookup` (`active`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

PostgreSQL and H2 get the same columns plus a separate `active` index.

## Commands and permissions

`/whitelistsync` requires `whitelistsync.admin` (default: op).

- `/whitelistsync sync` syncs the whitelist now instead of waiting for the next cycle.
- `/whitelistsync status` shows the database in use, the last successful sync and the
  current error, if any.
- `/whitelistsync reload` re-reads `config.yml` and reconnects to the database.

## Upgrading

### From the MongoDB-only versions

The default database is now **H2**, so an existing MongoDB install must opt in
explicitly by adding `database-type: "mongodb"` to its `config.yml`. Also,
`mongo-batch-size` is now `db-batch-size`; the old key is ignored.

Data is **not** migrated between database types. If you switch, the plugin
re-seeds the new database from each server's local state
(`startup-mode: merge`); removals made before the switch are not carried over.

## Project layout

```
sync-core/        database abstraction + backends (no Bukkit dependency)
  SyncStatus      text of the status command
  store/          SyncStore, EntrySchema, StoreRegistry, StoreProvider ...
  store/mongo/    MongoDB backend
  store/sql/      generic JDBC store + H2, MariaDB/MySQL and PostgreSQL dialects
whitelist-sync/   WhitelistSync plugin
```

`sync-core` is a copy shared with `mc-plugin-server-banlist-sync`; keep the two
identical. The plugin never touches a database API. It describes its data as an
`EntrySchema` (a key plus typed fields) and talks to a `SyncStore`
(`initialize`, `ping`, `fetchActive`, `publish`, `seedIfAbsent`,
`deactivateExpired`).

## Adding another database

**Another SQL database that is reached over the network** (SQL Server, ...):
implement `ServerSqlDialect` (extend `AbstractSqlDialect`; you supply identifier
quoting, the key column type, the upsert/insert-if-absent syntax, the JDBC URL
and connection properties), add the driver dependency to
`sync-core/build.gradle.kts`, and register it in `StoreRegistry.withDefaults()`:

```java
.register(new SqlStoreProvider(new MyDialect(), Set.of("alias")))
```

**An embedded SQL database** (SQLite, ...): implement `SqlDialect` and write a
small `StoreProvider` that builds the JDBC URL and returns a `SqlStore`; see
`H2StoreProvider`.

**A non-SQL database**: implement `SyncStore` and a `StoreProvider`. A
provider's `type()` is both the `database-type` value and the config section it
reads. Register it the same way.

Finally add one test class extending `StoreContractTest` (about 20 lines, see
`H2StoreContractTest`). It runs the shared behavioural suite -- tombstones,
partial updates, seeding, case-sensitive keys, unicode, connection loss,
simultaneous startup -- against your backend.

## Testing

`./gradlew test` runs the unit tests and the H2 backend tests, which need no
server. The contract tests for the other databases run against real servers and
are skipped for any that is not configured:

| Variable | Meaning |
| --- | --- |
| `SYNC_TEST_MARIADB_HOST` (+ optional `_PORT`, `_DATABASE`, `_USER`, `_PASSWORD`) | enables the MariaDB/MySQL tests |
| `SYNC_TEST_POSTGRESQL_HOST` (same optional suffixes) | enables the PostgreSQL tests |
| `SYNC_TEST_MONGODB_URI` | enables the MongoDB tests |

Defaults: database `minecraft`, user `sync`, password `sync_pw`.

## Building

```
make test        # run the test suite
make build       # test and build a jar for the default Paper target
make build-all   # test and build a jar for every supported Paper target into dist/<target>/
make clean       # remove all build output
```

`make build-all` builds the targets in parallel; limit how many run at once with
`make build-all JOBS=2`. The supported Paper targets and their Java releases are
listed in the `PAPER_TARGETS` variable in the `Makefile`.

The jar bundles `sync-core`. `make build` writes it to `whitelist-sync/build/libs/`.

## Releases

`.forgejo/workflows/ci.yml` builds and tests every Paper version in the `Makefile` on each push to
`master`, pull request and `v*` tag. Pushes to `master` and pull requests that change no source or
Gradle files are skipped; the `paths` lists in the workflow say which files count. When all of them
pass, a push to `master` publishes snapshots of `dev.example.sync:whitelist-sync` to the Forgejo
package registry, such as `1.0.1-26.1-SNAPSHOT`. A tag such as `v1.0.0` publishes `1.0.0-26.1` and
so on, then creates a release without attached files. The version comes from the latest `v*` tag.
Publishing needs the Actions secret `PACKAGES_TOKEN`: an access token with the `write:package`
scope.

A tag also uploads each jar to Modrinth as a release. This needs the Actions variable `MODRINTH_PROJECT_ID` and the Actions secret
`MODRINTH_TOKEN`: a Modrinth token with the `CREATE_VERSION` scope. The Minecraft versions listed
for each jar are `game` in the workflow's `modrinth` job; update them when a new patch version is
supported. Without `MODRINTH_PROJECT_ID` the upload is skipped.
