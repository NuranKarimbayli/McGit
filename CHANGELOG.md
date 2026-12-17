# Changelog

All notable changes to McGit are documented here. Format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/); versioning is
`0.x` until the API surface (config keys, commands, permissions) is declared
stable.

## [1.1.0] - 2026-12-17

### Added

- **Network coordination Phase 2 (remote task dispatch)** —
  `/mcgit backup --node <name>` and `/mcgit backup --all` enqueue durable
  `BACKUP` tasks into the self-provisioned `mcgit_tasks` table. Each node
  claims its pending work with an atomic `UPDATE … WHERE status='pending'`
  on the coord thread after every heartbeat, executes it via
  `backupNow(BackupTrigger.REMOTE)` marshalled onto the platform's
  backup-safe thread (new `McGitCore.setPlatformExecutor` hook — Bukkit
  uses `Sync.run`, proxies their scheduler), and writes the outcome back.
  Tasks expire after `network.task-ttl-seconds` (default 900, min 60),
  stale claims are reclaimed after 10 min (max 10 attempts), busy nodes
  requeue instead of failing, and each node is capped at 8 pending tasks.
  Paths are re-validated on the target node; `--dry-run` cannot be
  combined with remote dispatch. Dispatch still requires `mcgit.backup`;
  results surface as each node's last backup in `/mcgit network`.
- **Network coordination Phase 1 (read-only)** — optional MySQL/MariaDB
  node registry: every node heartbeats into the self-provisioned
  `mcgit_nodes` table on a dedicated `mcgit-coord` thread, and
  `/mcgit network` (permission `mcgit.network`) shows live online/offline
  status, platform/version/branch, heartbeat age, and last reported backup
  outcome. Disabled by default via `network.enabled: false`; credentials
  go in `secrets.local.yml` or `${ENV_VAR}` references — never logged.
  Heartbeat freshness uses the database clock (`UNIX_TIMESTAMP()`) so
  application clock skew can't corrupt status. DB outages warn once and
  retry with exponential backoff without touching git/backup threads.
  `mysql-connector-j` is shaded and relocated to `dev.mcgit.libs.mysql`
  in all three adapter jars. Remote task dispatch is deferred to Phase 2.

### Fixed

- Remote dispatch (`/mcgit backup --node/--all`) now shows a dedicated
  "Dispatching remote backup…" message (`command.dispatching-backup`, all
  four locales) instead of the local "Starting backup…" text.
- `shutdownBackupWaitsForInflightBackup` test made deterministic: it now
  waits for the in-flight backup's busy flag before calling
  `shutdownBackup()`, removing a CAS race that could return
  `ALREADY_RUNNING` in ~10 ms.

## [1.0.0] - 2026-12-09

**First stable production release.** McGit is now 1.0: the feature set is
complete and the API surface (config keys, commands, permissions) is
stable. This release ships the fixes from a full live multi-platform smoke
test (Paper, Folia, Velocity, Waterfall against a shared git remote) plus
the deep audit hardening of the 0.3.x series.

### Fixed (live smoke test)

- **Folia backups aborted on world save** — `World#save()` must run on a
  ticking region thread; calling it from the command/global thread threw
  inside `ChunkHolderManager` and failed every `/mcgit backup`. On Folia the
  manual world/player flush is now skipped (Folia persists chunks
  continuously and `world*/` is gitignored by default anyway).
- **Shutdown `IllegalPluginAccessException`** — `BossBarManager`'s drainer
  scheduling and cleanup only caught `IllegalStateException`/
  `IllegalArgumentException`; on shutdown Bukkit throws
  `IllegalPluginAccessException` (a `RuntimeException`), which escaped as an
  error in the console. Both sites now catch `RuntimeException`.
- **Folia detection hardened** — `Sync.isFolia()` now probes for Folia's
  `TickRegionScheduler` class (absent on Paper/Spigot) instead of relying on
  scheduler API presence, which Paper also ships.
- **`Sync.forPlayer` Folia fallback crash** — a retired entity's scheduler
  rejection no longer falls through to `Bukkit#getScheduler()` (which does
  not exist on Folia); the player-bound task is dropped instead.
- **BossBar mid-drain shutdown** — `Sync.timer`/`Sync.later` calls inside
  `BossBarManager.drain()` are now guarded against
  `IllegalPluginAccessException` when the plugin disables mid-drain.

### Added

- Adapter smoke tests for all three platforms (plugin descriptor contract,
  permission-node parity with `McGitPermissions`, `@Plugin` version
  consistency, `EventHandler` stub contract, `Sync` probe safety).

## [0.3.16] - 2026-12

Deep audit pass — correctness, lifecycle, and hardening fixes.

### Fixed

- `GitService.abortMerge` no longer overwrites live worktree files with
  scrubbed blobs; the pre-merge worktree state is preserved.
- `headBlob` capped at 2 MB (`DIFF_MAX_BYTES`) — diff previews can no longer
  blow up memory on huge files.
- `--dry-run` is now a boundary-only flag (a path literally named
  `--dry-run` still works as a path).
- Restore commit-stamp check runs serialized on the git thread (closes a
  race where a concurrent commit could be mistaken for the restore's).
- `suggestPaths` `.git` filter is now case-insensitive (`equalsIgnoreCase`).
- `backupConfigError` validates `repo.branch` as a real git refname.
- `token.file` paths are contained to their root — traversal/absolute paths
  are ignored.
- `DiscordNotifier` strips the webhook URL from error messages and caps the
  request body.
- Bukkit `plugin.yml` no longer declares a static `mcgit.use` permission —
  the gate is enforced in code so `mcgit.admin` implies it correctly.
- Alias unregister/reload hardened: `unregisterAliases` can't leak aliases,
  and reload-after-shutdown is guarded (`disabled`/`reloadInProgress`) in
  all three adapters. Bungee alias registration now checks for collisions
  with existing proxy commands.
- Config loader reports invalid `secrets.mode`/`auto-backup-mode` values as
  warnings (`config.warn.bad-secrets-mode`, `config.warn.bad-auto-mode` in
  all four languages) instead of silently defaulting.

## [0.3.15]

- `token.local` is auto-created in the plugin data dir on first run
  (owner-only permissions on Linux), with layered token resolution:
  env var → plugin-dir file → legacy server-root file. Empty files skipped.
- `.gitignore` managed block now covers `token.local`/`secrets.local.yml`/
  `config.local.yml`/`backups/` at any depth — tokens can't be committed even
  in RAW mode.

## [0.3.14]

Production hardening: startup/reload config validation with clear warnings,
`/mcgit backup --dry-run` and `/mcgit diff` previews (secret-scrubbed, with
masked-secret counts), `restore.max-dirs` retention for `backups/restore-*`,
redaction telemetry in commit output.

## [0.3.13]

Low-severity audit fixes: branch-switch carry-over state, shutdown-safe
futures, single-pass i18n lookup, multi-path `/mcgit backup a b c`.

## [0.3.12]

Medium-severity audit fixes: async `/mcgit reload`, deep `.gitignore`
coverage, SSH transport support (`ssh://`, `git@host:path`), file-size caps,
merge-state recovery.

## [0.3.11]

Security audit: secret-container scrubbing (whole `secrets:`/`token:` blocks,
not just scalar keys), URL credential redaction, world-save failure
signaling to callers.

## [0.3.10]

`/mcgit ignores [path]` — inspect which paths `.gitignore` rules cover.

## [0.3.9]

Configurable commit-message templates (`git.commit-message`) with
`{timestamp} {date} {time} {branch} {hostname} {server} {worlds-count}
{platform}` placeholders.

## [0.3.8]

`/mcgit status` enriched: unpushed commit count, last push time, `.git`
directory size — rendered by shared `StatusFormatter`.

## [0.3.7]

`/mcgit lang <locale>` — live language switching; rewrites the `language:`
key (respecting `secrets.local.yml` precedence) and applies instantly.

## [0.3.6]

Velocity 4.x support — one jar now serves Velocity 3.4/3.5/4.x.

## [0.3.5]

Fix `tree` tab-completion on Bukkit; fail fast with a clear error when
`repo.url` is unset.

## [0.3.4]

Folia support for the Bukkit adapter — all scheduler access routed through
`Sync` (global region scheduler on Folia/Paper, classic fallback on
Spigot).

## [0.3.3]

Spanish (`es_es`) localization bundled — four languages total.

## [0.3.2]

GitBook documentation site; doctor locale fix.

## [0.3.1]

Audit fixes: scoped-commit isolation (partial commits can't leak unrelated
edits), stricter backup-path validation (traversal, `.git` at any depth,
pathspec magic), performance improvements.

## [0.3.0]

Major feature release:

- **Debounced auto-backup** (`git.auto-backup-mode: debounced`) — commits
  only after changes settle, with a max-wait safety flush; no empty commits.
- **Path-scoped backup** — `/mcgit backup plugins/Essentials` commits just
  that subtree.
- **`/mcgit doctor`** — repository health audit (.git size, oversized files
  vs GitHub's 100 MB limit, unpushed commits).
- **`/mcgit dashboard`** — last-backup status across every node in a shared
  multi-server repo.
- **`secrets.local.yml`** — per-machine config overrides deep-merged over
  `mcgit.yml`; **`config.template.yml`** — fully commented reference
  extracted once, never overwritten.

## [0.2.x]

Earlier milestones: Bukkit + Velocity + BungeeCord/Waterfall adapters,
JGit-based commit/push with push-conflict recovery, STRICT/RAW secret
scrubbing, `.gitignore` management, `/mcgit tag` + `/mcgit restore` (safe
staging restores), Discord webhook notifications, BossBar progress
(Bukkit), `secrets.local.yml` groundwork, per-subcommand permissions +
`mcgit.admin`, command aliases (`/git`, `/mg`), `/mcgit help`, error
sounds, update checker, en_us/ru_ru/tr_tr localization, commit-message
templates groundwork, GitBook docs.

---

## Upgrading from ≤ 0.3.x

No migration steps are required — every release is backward compatible:

- New `mcgit.yml` keys all have defaults; your existing config keeps working.
- `secrets.local.yml` is deep-merged **over** `mcgit.yml` — move machine-
  specific values (tokens' file paths, per-server remotes) there to keep
  `mcgit.yml` shareable.
- Legacy `token.local` in the server root still resolves as a fallback;
  new installs get one auto-created in the plugin data dir.
- The `.gitignore` managed block self-heals on load — don't hand-edit
  inside its markers.
- Language files in `languages/` are never overwritten; add
  `<locale>.yml` for custom translations and set `language:` to match.
- If you ran ≤ 0.3.0 with secrets committed in RAW mode, rotate anything
  sensitive — scrubbing only protects *new* commits, never history.
