# Network coordination

`network.enabled: true` connects every McGit node to a shared **MySQL/MariaDB**
database. Each node upserts a heartbeat row into the self-provisioned
`mcgit_nodes` table, and `/mcgit network` shows which nodes are online, their
platform/version/branch, heartbeat age, and last reported backup outcome.

Phase 2 adds **remote task dispatch**: `/mcgit backup --node <name>` or
`/mcgit backup --all` enqueues a `BACKUP` task into the self-provisioned
`mcgit_tasks` table. The target node claims it on its next heartbeat
(atomic `UPDATE … WHERE status='pending'`), runs a normal backup, and writes
the outcome back — visible as that node's *last backup* in `/mcgit network`.

Permission: dispatching still requires `mcgit.backup`; status requires
`mcgit.network`.

## Configuration

```yaml
network:
  enabled: true
  jdbc-url: "jdbc:mysql://dbhost:3306/mcgit?useSSL=false&allowPublicKeyRetrieval=true"
  username: "mcgit"
  password: "${MCGIT_DB_PASSWORD}"   # or put it in secrets.local.yml
  node-name: ""                      # default: last segment of repo.branch
  heartbeat-seconds: 5               # upsert interval (min 1)
  stale-seconds: 30                  # no heartbeat this long = offline (min 5)
  task-ttl-seconds: 900              # queued task expiry (min 60)
```

* `jdbc-url` must be a MySQL/MariaDB JDBC URL. The `mcgit_nodes` table is
  created automatically (`CREATE TABLE IF NOT EXISTS`) — the DB user needs
  `CREATE`/`INSERT`/`SELECT` on the schema (or `ALTER` for first provisioning).
* `password` (and the other fields) accept `${ENV_VAR}` references, resolved
  at load time. Prefer `secrets.local.yml` for real credentials — it is
  gitignored and deep-merged over `mcgit.yml`.
* `node-name` defaults to the last `repo.branch` segment
  (`servers/lobby` → `lobby`), sanitized to `[A-Za-z0-9_-]` (max 64 chars).
* Timestamps are written and compared with the **database clock**
  (`UNIX_TIMESTAMP()`), so application clock skew cannot corrupt freshness.

## Task dispatch semantics

* `/mcgit backup --node lobby [path…]` queues one `BACKUP` task for `lobby`;
  `--all` (or `--node=*`) queues one per **registered** node, including
  offline ones — tasks simply expire if the target never comes back.
* Paths are re-validated on the **target** node (`validateBackupPaths`),
  so a crafted path can't escape the remote server root.
* Tasks expire after `task-ttl-seconds` (default 15 min) rather than
  executing stale work; claimed-but-crashed tasks are reclaimed after
  10 min (max 10 attempts, then `failed`).
* At most 8 pending/claimed tasks per node — further dispatches are
  rejected with `queue full`.
* A node that is mid-backup **requeues** the task instead of failing it;
  `ALREADY_RUNNING`/`SHUTTING_DOWN` are transient, everything else is
  terminal (`done`/`failed` + result + detail in `mcgit_tasks`).
* `--dry-run` cannot be combined with `--node`/`--all` — a remote node
  cannot preview *this* server's worktree.

## Behavior & failure modes

* Heartbeats run on a dedicated `mcgit-coord` daemon thread — a slow or dead
  database can never block the `mcgit-git` thread or backups.
* DB outages log **once** per outage and retry with exponential backoff
  (1s → 60s cap); `/mcgit network` reports `unreachable` until recovery.
* The JDBC driver (`mysql-connector-j`) is shaded into every adapter jar and
  relocated to `dev.mcgit.libs.mysql`; nothing loads unless `enabled: true`.
* Claimed tasks execute `backupNow` marshalled onto the platform's
  backup-safe thread (Bukkit main/global region via `Sync.run`; proxies run
  it on their scheduler) — the `mcgit-coord` thread itself never touches
  worlds or git.
* For databases on non-loopback hosts, prefer TLS:
  `jdbc:mysql://host:3306/mcgit?sslMode=VERIFY_CA&trustCertificateKeyStoreUrl=...`.
