# McGit

Minecraft server backup plugin (Spigot/Paper + Velocity + BungeeCord) that
commits server configs/scripts to a single GitHub repo, one branch per server.

## Build & test

- Build everything: `./gradlew build`
- Build core only: `./gradlew :core:build`
- Run tests: `./gradlew :core:test` (JUnit 5, `useJUnitPlatform` is configured
  in the root `build.gradle` — keep it when adding test deps)
- Bytecode targets Java 17 via `options.release = 17` (JDK 21 toolchain works;
  no toolchain download needed).
- IMPORTANT: Gradle 8.14.x cannot run on Java 25. If `java -version` shows 25,
  build with `JAVA_HOME="/c/Program Files/Java/jdk-21.0.12" ./gradlew build`.

## Layout

- `core/` — platform-agnostic: `McGitCore` (facade), `GitService` (JGit),
  `SecretsScrubber`, `IgnoreManager`, `McGitConfig(Loader)`, `BackupResult`,
  `RepoInfo`, `WorldSaver`, `McGitLogger`.
- `bukkit/` — Spigot/Paper adapter (done): `plugin.yml`, `/mcgit` command,
  `WorldSaver` → per-world `save()` + `Bukkit.savePlayers()`. Built with the
  Shadow plugin → `bukkit/build/libs/McGit-Bukkit-<ver>.jar`; all third-party
  packages relocated under `dev.mcgit.libs.*`.
- `velocity/` — Velocity 3.4/3.5 adapter (done): `velocity-plugin.json`,
  `SimpleCommand`-based `/mcgit`, MiniMessage replies, no `WorldSaver`.
  NOTE: compiled against `velocity-api:3.4.0` (Java 17); Velocity 4.x requires
  Java 25 and is NOT supported yet.
- `bungee/` — BungeeCord/Waterfall adapter (done): `plugin.yml` descriptor,
  `Command` subclass, `TaskScheduler` reply hop, `TextComponent.fromLegacyText`
  for §-coded messages (sendMessage(String) is deprecated in the API).

## M5 additions

- `git.auto-backup-interval-minutes` in mcgit.yml (0 = manual). Scheduling is
  adapter-side (threading differs per platform): Bukkit `runTaskTimer` on main
  thread (WorldSaver safety), Velocity `Scheduler.buildTask`, Bungee
  `TaskScheduler.schedule`.
- `git.backup-on-shutdown` (default true): adapters call `McGitCore
  .shutdownBackup()` in their disable hook BEFORE `close()`. It waits on the
  `busy` flag (covers the world-save phase too — `lastResult` is written
  before `busy=false` for this reason) or runs `backupNow()` itself, bounded
  at 12 s.
- `/mcgit log [n]` on all adapters → `McGitCore.log()` → `GitService.recentCommits`.
- Push recovery: `GitService.pushWithRecovery` = push → on failure fetch +
  merge `origin/<branch>` → retry once. Conflicts abort the merge (hard reset)
  and are reported, not auto-resolved. `ensureIdentity` sets user.name/email
  in `.git/config` (needed for merge commits).
- `GitService.open()` deletes stale `*.lock` files under `.git` — recovers
  from `/stop` or thread-kill mid-operation.
- `GitService.status(scrubber)` treats redaction-only diffs as clean so
  STRICT mode doesn't report the worktree dirty forever.

## Key invariants

- All JGit I/O runs on McGit's single daemon thread (`mcgit-git`); adapters
  must never call git ops on the main thread. `DirCache` edits require
  `dc.write()` before `dc.commit()`.
- Secrets: token via `MCGIT_GITHUB_TOKEN` env or gitignored `token.local`;
  committed blobs are scrubbed in STRICT mode without touching the worktree.
- Worlds (`world*/`) and plugin jars are gitignored by default; toggles live in
  `mcgit.yml` (`ignore.track-worlds`, `ignore.track-plugin-jars`).
