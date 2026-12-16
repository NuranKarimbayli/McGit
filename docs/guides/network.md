# Network coordination (Phase 1)

`network.enabled: true` connects every McGit node to a shared **MySQL/MariaDB**
database. Phase 1 is **read-only**: each node upserts a heartbeat row into the
self-provisioned `mcgit_nodes` table, and `/mcgit network` shows which nodes
are online, their platform/version/branch, heartbeat age, and last reported
backup outcome.

Remote task dispatch (`mcgit_tasks`, `/mcgit backup --node`, `--all`) is
deliberately **not** part of Phase 1.

Permission: `mcgit.network`.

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

## Behavior & failure modes

* Heartbeats run on a dedicated `mcgit-coord` daemon thread — a slow or dead
  database can never block the `mcgit-git` thread or backups.
* DB outages log **once** per outage and retry with exponential backoff
  (1s → 60s cap); `/mcgit network` reports `unreachable` until recovery.
* The JDBC driver (`mysql-connector-j`) is shaded into every adapter jar and
  relocated to `dev.mcgit.libs.mysql`; nothing loads unless `enabled: true`.
* For databases on non-loopback hosts, prefer TLS:
  `jdbc:mysql://host:3306/mcgit?sslMode=VERIFY_CA&trustCertificateKeyStoreUrl=...`.
