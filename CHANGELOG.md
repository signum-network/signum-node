# Changelog

All notable changes to Signum Node are documented here. This file is updated
automatically by the `releaseTag` Gradle task; refine entries in the release PR.

## v3.10.1 — 2026-12-08

Bug fix release on top of 3.10.0. No new consensus rules: the 3.10.0 rules still activate at
**block 1,614,650** (expected around **2026-12-10 22:00 UTC**). If you are still on 3.9.x,
upgrade straight to 3.10.1 and read the 3.10.0 notes below.

### Fixes

- **Docker:** the 3.10.0 image reported its version as `3.10.0-dev`, and a `-dev` build
  refuses to run on mainnet. The 3.10.1 image carries the real version. Docker users should
  pull `3.10.1`.
- **Database:** on databases that keep the full history (`DB.trimDerivedTables=false`, e.g.
  explorers), MariaDB could scan the whole state history of busy smart contracts on every
  block, taking several seconds per block. The query now stays on the right index.
- **GUI:** on Linux desktops, the system tray going away (e.g. GNOME reloading its tray
  extension when the screen is locked) no longer prints an AWT stack trace or leaves the window
  hidden with no way back. The tray icon comes back when the tray does.

### Other

- Docker base image updated to Alpine 3.25.

## v3.10.0 — 2026-12-04

**Mandatory upgrade for all pool and node operators.**
New consensus rules activate at **block 1,614,650**, expected around **2026-12-10 22:00 UTC**.
That estimate assumes 240 s per block and can shift by a few hours. Please upgrade well before then.

Changes since 3.9.11.

---

### Before you upgrade

- **Upgrade before block 1,614,650.** From that height on, 3.10.0 nodes check new blocks more
  strictly. Older nodes don't, and may end up on a different chain.
- **Keep your system clock synchronized (NTP).** This matters most for pools: with a wrong clock,
  your blocks can be rejected by the network. 3.10.0 warns you when your clock drifts (see Clock
  drift detection below).
- **Check your admin keys.** The example key that older default configs contained
  (`e673529…c180`) is no longer accepted. Keys shorter than 32 characters trigger a warning at
  startup. You can create a new key with `openssl rand -hex 32` and set it in `API.adminKeyList`.
- **MariaDB: add `sslMode=disable` to `DB.Url`** if your MariaDB server has no TLS (the usual
  case for a database on the same host), e.g.
  `DB.Url=jdbc:mariadb://localhost:3306/signum?sslMode=disable`. The updated MariaDB driver
  connects with TLS by default. Without the parameter the node stops at startup with
  `Trying to connect with ssl, but ssl not enabled in the server`.
- **First start runs a database migration.** It replaces two indexes and takes about 10–20 s on a
  synced SQLite database. Let it finish.
- **SQLite memory use may go up.** `DB.SqliteCacheSize` was never applied before, so every
  connection ran with about 2 MB of cache. It now works, with a default of 32 MB per connection
  (up to 10 connections). On a Raspberry Pi or a small VPS you can lower it, e.g.
  `DB.SqliteCacheSize = -8192` for 8 MB.

---

### Security

#### Fixed in public pull requests

- Escrow: stricter validation of escrow amounts. (#1031)
- Block verification: a downloaded block is marked as verified only after all of its transaction
  signatures have passed. (#1095)
- API: admin keys are validated in one place and compared in constant time. The old example key
  is rejected, weak keys are reported at startup, and admin keys never appear in the logs. (#1125)
- API: `getBlocks` and `getAccountBlocks` limit the transactions in one response, so a single
  request can no longer produce a huge response. (#1085)
- WebSocket: the number of open event connections is capped. (#1086)
- Mining: `submitNonce` prefers parameters in the POST body, so miners can keep the passphrase
  out of URLs and server logs. Older miners keep working. (#1115)

#### Additional security fixes

An internal review led to several more security fixes. Some of them take effect at the
activation height. Older nodes are not necessarily forked off at that height, but under certain
conditions they can end up on a different chain. That is why 3.10.0 is a mandatory upgrade
rather than a hard fork.

The same work also made the node more robust:

- More robust handling of invalid blocks received from peers.
- A block whose timestamp is ahead of the local clock no longer makes the node pop off blocks.
  It is downloaded again and accepted once the clock has caught up.
- The block generator keeps pending nonces while fork processing runs. Before, a pool could stop
  forging for a whole round.
- Block generation is more robust when the chain tip changes while a nonce is being forged.

---

### Faster sync

In our measurements, a mainnet sync from an empty SQLite database ran about **twice as fast** as
with 3.9.11, and a testnet catch-up about four times as fast. The database-heavy part of the
mainnet chain gained about another 50% from the new SQLite settings.

- **SIMD batch verification.** The PoC proof of downloaded blocks is now checked in batches with
  SSE2/AVX/AVX2/AVX-512 (NEON on ARM, including a native linux-aarch64 build). That is about
  twice as fast as one block at a time. Setting: `CPU.VerifyBatchSize` (default 16). (#1097)
- **Decoupled sync pipeline.** Downloading and importing no longer wait for each other block by
  block. Setting: `node.experimental.decoupledSync` (default `true`). (#1097)
- **Parallel block download.** During initial sync, or when the node is far behind, block ranges
  are downloaded from several peers at once. Settings: `node.experimental.parallelDownload`
  (default `true`), `node.parallelDownload.peers` (default 4), `node.parallelDownload.blocksPerPeer`
  (default 100). (#1100)
- **P2P keep-alive and chained rounds.** Connections to peers are reused instead of opened for every
  request, and follow-up download rounds skip the handshake. Setting: `P2P.keepAlive`
  (default `true`). (#1101)
- **SQLite WAL checkpoints.** The WAL is written back after 10,000 pages instead of 500. That
  halves the disk writes during sync. Setting: `DB.SqliteWalAutocheckpoint`. (#1108)
- **SQLite cache.** `DB.SqliteCacheSize` is applied now, with a default of 32 MB per connection.
  (#1109)
- **Faster balance updates.** Partial indexes on current account balances make writing a block's
  balances about 30% faster. The total balance check takes 50 ms instead of about 500 ms.
  (#1121)

---

### Clock drift detection

A wrong system clock makes a node reject valid blocks and forge late. 3.10.0 helps you notice it:

- The node estimates its clock offset from the arrival times of new blocks and from the clocks of
  its peers. It logs a warning (at most every 10 minutes) when the offset exceeds
  `node.clockDriftWarnSeconds` (default 10 s, 0 turns the warning off). This is diagnostic only:
  the node never adjusts its own time. (#1104, #1107)
- `getBlockchainStatus` and `getState` report `clockOffsetSeconds`, `clockDrifting`,
  `clockDriftWarnSeconds`, `peerClockOffsetSeconds` and `peerClockSamples`. `getPeer` reports
  `clockOffsetMillis`. (#1104, #1107)
- Nodes exchange their clocks in the peer handshake. You can opt out with `P2P.shareClock = false`.
  (#1107)
- A block ahead of the local clock is logged as one warning that says how many seconds it is
  ahead. Before, it showed up as a SEVERE error with a stack trace.

---

### Stability and reliability

- **Sync no longer hangs** when no connected peer has a better chain, for example when all of
  them are blacklisted. Before, downloading stopped and a pop-off or shutdown could wait forever.
  (#1122)
- **Recovery from database write errors.** A failed block write no longer leaves the node retrying
  the same block forever. It rolls back, reloads its tip and retries with an increasing delay.
  Settings: `node.persistenceFailure.popOffThreshold`, `node.persistenceFailure.maxRetryDelay`.
  (#1080)
- **Background jobs survive errors.** After an `OutOfMemoryError`, the sync jobs could stop for good
  without a log line. They now log the error and keep running. (#1085)
- **Safer fork processing.** No fork processing during shutdown. All transactions of blocks that
  couldn't be restored go back to the unconfirmed pool. (#1082, #1087)
- **No wrong peer blacklisting** after certain block announcements. (#1118)
- **OpenCL is set up on first use, and the node falls back to the CPU** if OpenCL isn't available.
  Before, a broken OpenCL setup could make the node loop with stack traces or fail at shutdown.
  (#1116)
- **`isScanning` is reported correctly** in `getBlockchainStatus` and `getState` while the node
  rolls back blocks. (#1105)
- **Rollbacks and pop-offs log their progress** every 10 s and their total duration when done.
  (#1123)
- WebSocket client disconnects are logged at debug level instead of as errors. (#1066)

---

### API changes

- `getBlocks` and `getAccountBlocks` stop early once the returned blocks reach
  `API.BlocksMaxTransactions` transactions (default 10,000). Blocks are never split, and
  `nextIndex` tells the client where to continue. **Explorers and other API clients should follow
  `nextIndex` instead of assuming a full page.** (#1085)
- WebSocket connections are capped by `API.WebSocketMaxConnections` (default 500, 0 = no limit).
  Further connections get HTTP 503. (#1086)
- `submitNonce`: parameters in the POST body take precedence over the query string. The query
  parameters are documented as deprecated. (#1115)
- New clock fields in `getBlockchainStatus`, `getState` and `getPeer` (see above).
- API docs: `includeAssetInfo` also adds the trade price. (#1119)
- The bundled API documentation now shows the node's real version.

---

### Database

- **PostgreSQL support is stable.** The EXPERIMENTAL label is gone. (#1111)
- **Setup scripts for MariaDB and PostgreSQL** create the database and user and apply tuned
  settings. You can run them again safely: `scripts/db/signum-postgres.sql`,
  `scripts/db/signum-mariadb.sh` (Linux/macOS) and `scripts/db/signum-mariadb.ps1` (Windows).
  The scripts are in the source repository. (#1113)
- **Measured server tuning** for MariaDB and PostgreSQL is documented in `DB_SETUP_MARIADB.md`
  and `DB_SETUP_POSTGRESQL.md`. (#1112)
- New migration V14: partial indexes for current account balances, and a redundant index on
  `indirect_incoming` is dropped. (#1121)

---

### New tool: chain integrity scan

The node jar can re-check a synced database against the consensus rules, without changing it:

```
java -jar signum-node.jar --verify-chain [--from-height <h>] [--to-height <h>] [--checks tx|block|poc|all]
```

It checks transaction signatures, ids and hashes, block links, payload hashes and generation
signatures, and with `--checks poc` also block deadlines. The database is opened read-only, and no
peers, API or GUI start. Findings go to a JSON Lines report. See `CHAIN_SCAN.md` in the source
repository. (#1096, #1099)

---

### Configuration overview

New settings, all optional. The defaults are tuned, so most operators don't need to change anything.

| Setting | Default | Purpose |
|---|---|---|
| `CPU.VerifyBatchSize` | 16 | Blocks per SIMD verification batch |
| `node.experimental.decoupledSync` | true | Decoupled download/import pipeline |
| `node.experimental.parallelDownload` | true | Download from several peers during sync |
| `node.parallelDownload.peers` | 4 | Peers per parallel round (1–16) |
| `node.parallelDownload.blocksPerPeer` | 100 | Blocks per peer and round (1–100) |
| `P2P.keepAlive` | true | Reuse peer connections |
| `P2P.shareClock` | true | Tell peers this node's clock |
| `node.clockDriftWarnSeconds` | 10 | Clock drift warning threshold, 0 = off |
| `node.persistenceFailure.popOffThreshold` | 5 | Failed block writes before auto pop-off |
| `node.persistenceFailure.maxRetryDelay` | 60000 | Max retry delay after a failed write (ms) |
| `DB.SqliteWalAutocheckpoint` | 10000 | WAL pages before a checkpoint |
| `DB.SqliteCacheSize` | -32768 | SQLite cache per connection (negative = KiB) |
| `API.WebSocketMaxConnections` | 500 | Max open WebSocket connections, 0 = no limit |
| `API.BlocksMaxTransactions` | 10000 | Transaction limit per `getBlocks` response |

Changed: `API.adminKeyList` no longer has an example value. Set your own long random key.

---

### Build and development

- Version from a single source, tag-driven release flow, `-dev` marking for local builds. (#1032)
- Tests no longer use PowerMock, and the tests it had disabled run again. (#1092, #1093)
- Dependency updates, including Flyway 12.9 → 13.12, sqlite-jdbc 3.53 → 3.54, MariaDB client
  3.5 → 4.0 and signumj 1.3.2 → 1.4.1 (libshabal 1.5.0).


## v3.9.11 — 2026-06-25

- Baseline entry created when introducing the automated release flow.
