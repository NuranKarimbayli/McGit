# McGit

Minecraft server backup plugin (Spigot/Paper + Velocity + BungeeCord) that
commits server configs/scripts to a single GitHub repo, one branch per server.

## Build & test

- Build everything: `./gradlew build`
- Build core only: `./gradlew :core:build`
- Run tests: `./gradlew test` (JUnit 5, `useJUnitPlatform` is configured
  in the root `build.gradle` — keep it when adding test deps). Core has
  the full suite; each adapter module has descriptor/probe smoke tests
  (plugin.yml/velocity-plugin.json contract, permission-node parity with
  `McGitPermissions`, `@Plugin` version == project.version, `Sync` probe
  safety, Bungee `EventHandler` stub contract).
- Bytecode targets Java 17 via `options.release = 17` (JDK 21 toolchain works;
  no toolchain download needed).
- IMPORTANT: Gradle 8.14.x cannot run on Java 25. If `java -version` shows 25,
  build with `JAVA_HOME="/c/Program Files/Java/jdk-21.0.12" ./gradlew build`.

## Layout

- `core/` — platform-agnostic: `McGitCore` (facade), `GitService` (JGit),
  `SecretsScrubber`, `IgnoreManager`, `McGitConfig(Loader)`, `BackupResult`,
  `RepoInfo`, `WorldSaver`, `McGitLogger`.
- `bukkit/` — Spigot/Paper/Folia adapter: `plugin.yml` (`folia-supported:
  true`), `/mcgit` command, `WorldSaver` → per-world `save()` +
  `Bukkit.savePlayers()` — SKIPPED entirely on Folia (`Sync.isFolia()`):
  `World#save()` requires a ticking region thread and there is no globally
  consistent save moment; Folia persists chunks continuously and `world*/`
  is gitignored anyway. ALL scheduler access goes through `Sync` — it
  probes `Bukkit.getGlobalRegionScheduler()` once (absent on Spigot →
  classic `BukkitScheduler` fallback) and detects real Folia via the
  `TickRegionScheduler` class (Paper ships the region scheduler API too,
  so `modern()` alone can't distinguish). On Folia: global work (timers,
  command map, BossBar drain) → global region scheduler;
  player-bound sends/sounds → `Entity#getScheduler` via `Sync.forPlayer`.
  Never call `Bukkit.getScheduler()` or player methods off the owning
  thread. Scheduler-facing catches must use `RuntimeException` —
  `IllegalPluginAccessException` (plugin disabled mid-shutdown) is NOT an
  `IllegalStateException`. Built with the
  Shadow plugin → `bukkit/build/libs/McGit-Bukkit-<ver>.jar`; all third-party
  packages relocated under `dev.mcgit.libs.*`.
- `velocity/` — Velocity 3.4/3.5/4.x adapter: `velocity-plugin.json`,
  `SimpleCommand`-based `/mcgit`, Adventure legacy serializer replies, no
  `WorldSaver`. Compiled against `velocity-api:3.4.0` (Java 17 bytecode) —
  verified signature-identical on 4.x (Adventure 5, Java 25 runtime), so
  ONE jar serves all Velocity versions. Do NOT bump the compile dep to
  4.x: that would emit Adventure-5-only references and could break 3.4.
  If new API calls are added, re-verify them against both API jars.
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

## M6 additions (v0.2.2)

- `BackupPhase` + `BackupListener` (core): `McGitCore.setBackupListener`
  receives phase events (SAVING_WORLDS → STAGING → COMMITTING → PUSHING →
  COMPLETED/FAILED) + terminal `BackupResult`. Callbacks arrive on the git
  worker thread (world-save phase on the caller's thread) — listeners MUST
  marshal to their platform main thread.
- `bossbar.yml` (Bukkit only): `BossBarConfigLoader` (core, platform-agnostic
  model) + `BossBarManager` (bukkit module). Queues phase/result events and
  drains them on a 1-tick main-thread task; all BossBar/Sound mutation happens
  there. Audience: ops|all|permission. `/mcgit reload` recreates the manager.
  Velocity/Bungee never register a listener — safe no-op.
- `GitService.commitAll` has an overload taking a `Consumer<BackupPhase>`
  that emits COMMITTING right before `git.commit()`.

## M7 additions (v0.2.9)

- `discord.yml` (all platforms): `DiscordConfigLoader` (core model) +
  `DiscordNotifier` (core, implements `BackupListener`). Adapters create it
  in `startDiscord()` and `core.addBackupListener(notifier)` — use
  `addBackupListener`, NOT `setBackupListener` (that clears BossBar too).
- `BackupTrigger` (MANUAL/AUTO/SHUTDOWN) + `BackupStats` (files/insertions/
  deletions) ride on `BackupResult` via `withMeta(...)`; scheduled backups
  call `backupNow(BackupTrigger.AUTO)`, `shutdownBackup()` uses SHUTDOWN.
- HTTP: Apache HttpClient5 already bundled via JGit — do NOT add new HTTP
  deps. POSTs run on a dedicated `mcgit-discord` daemon thread (5 s
  timeouts); `close()` flushes ~3 s on disable. `webhook-url` accepts
  `${ENV_VAR}`; only `https://` URLs are sent to.
- Rendered embed text goes through `SecretsScrubber.scrubFreeText` before
  sending — keep that call when touching `DiscordNotifier.render`.

## M7 additions (v0.2.8)

- `/mcgit diff` on all adapters → `McGitCore.diff()` →
  `GitService.diffPreview(scrubber)`: read-only dry-run (status + HEAD-blob
  vs scrubbed-worktree line counts via JGit `HistogramDiff`/`RawText`).
  Redaction-only changes are omitted; binary/>2MB files get `addedLines=-1`.
- Versioning: root `allprojects.version` is the single source — jar names
  (`McGit-<Module>-<version>.jar`) and `plugin.yml`/`velocity-plugin.json`
  (via `processResources` `expand`) derive from it. `@Plugin` annotation
  `version` is a compile-time literal — bump it by hand each release.

## Release checklist

Every release (version bump + tag + GitHub release) MUST end the final
response with ready-to-paste SpigotMC texts:

- **SpigotMC Update Title** — e.g. `[v0.2.10] Fix Discord webhook HTTP 400`
- **SpigotMC Update Message (BBCode)** — `[size=5][b]What's new in vX.Y.Z[/b][/size]`
  header, `[list]` of changes, `[i]Update:[/i]` instructions, `[i]Note:[/i]`
  caveats. Use `[code]`, `[b]`, `[i]` BBCode tags.

## M8 additions (v0.2.12)

- Permission nodes (`McGitPermissions` in core): `mcgit.use` (command gate),
  `mcgit.backup|status|diff|reload` per subcommand, `mcgit.update.notify`,
  `mcgit.admin` implies all. Bukkit plugin.yml registers nodes `default: op`;
  Velocity `CommandSource.hasPermission` and Bungee `CommandSender
  .hasPermission` both work — adapters check `node || mcgit.admin`.
- `UpdateChecker` (core): async GitHub `/releases/latest` poll on its own
  `mcgit-update` daemon thread (5s timeouts, failures silent at debug).
  `mcgit.yml` → `update-check.*` (enabled, check-interval-hours,
  notify-players, notify-on-join). Adapters own scheduling + player
  messaging; join hooks: Bukkit `PlayerJoinEvent`, Velocity `PostLoginEvent`,
  Bungee `PostLoginEvent`.
- Bungee quirk: `net.md_5.bungee.event.EventHandler` is NOT in
  `bungeecord-api` — we ship a same-FQN stub annotation in
  `bungee/src/main/java/net/md_5/bungee/event/`; the proxy's real class wins
  at runtime via parent-first delegation.

## Key invariants

- All JGit I/O runs on McGit's single daemon thread (`mcgit-git`); adapters
  must never call git ops on the main thread. `DirCache` edits require
  `dc.write()` before `dc.commit()`.
- Secrets: token via `MCGIT_GITHUB_TOKEN` env or gitignored `token.local`;
  committed blobs are scrubbed in STRICT mode without touching the worktree.
- Worlds (`world*/`) and plugin jars are gitignored by default; toggles live in
  `mcgit.yml` (`ignore.track-worlds`, `ignore.track-plugin-jars`).

## M7 additions (v0.2.13)

- Localization (core): `LanguageManager` + `Messages` in `core`; bundled
  `core/src/main/resources/languages/{en_us,ru_ru,tr_tr,es_es}.yml` are
  extracted to the
  plugin-data `languages/` dir on startup (never overwritten). `mcgit.yml` →
  `language` selects the locale; custom `<locale>.yml` files allowed
  (sanitize normalizes `-`→`_`, rejects traversal). Missing keys/files fall
  back to `en_us`; strings use `&` codes (Bukkit/Bungee → §, Velocity →
  Adventure `LegacyComponentSerializer`).
- Every user-facing adapter message must go through `messages().t(key,
  placeholders...)` — never hardcode English. Console/stack-trace output
  stays English.
- Velocity `@Plugin(version = "0.2.x")` literal must be bumped by hand each
  release alongside `project.version` in root build.gradle.

## M9 additions (v0.2.18)

- `CommandRouter` (core): single shared parse/route/suggest for all three
  adapters — grouped hierarchy (`tree tag|restore`, `commit [-m]`),
  hierarchical tab-completion, `Action` enum + `Route`. Adapters translate
  `Route` → platform replies; new subcommands go here first.
- `McGitCore.backupNow(trigger, commitMessage)` overload: verbatim
  (secret-scrubbed) message via `scrubber.scrubFreeText`; `backup`/`commit`
  both map to `mcgit.backup` node.

## M8 additions (v0.2.15)

- Command aliases (core `commands.aliases` in mcgit.yml, default git+mg):
  sanitized `[a-z0-9_-]` ≤16 chars, never `mcgit`. Bukkit registers them via
  reflection on CraftBukkit's CommandMap (`syncAliases`/`unregisterAliases`
  in McGitBukkitPlugin — main thread only, graceful warn on failure);
  Velocity via `CommandManager.register(metaBuilder(alias))` +
  `unregister(alias)`; Bungee via extra `McGitBungeeCommand(plugin, name)`
  instances + `unregisterCommand`. All re-sync on `/mcgit reload`.
- `/mcgit help` output is built by core `CommandHelp.lines(Messages)` —
  keep it adapter-agnostic; help.* and command.unknown-subcommand keys live
  in languages/*.yml.
- Error sound (Bukkit only): `errors.*` in mcgit.yml (sound-enabled,
  sound=Sound enum name normalized upper-snake, volume, pitch). Proxies
  no-op. `McGitBukkitPlugin.playErrorSound(sender)` guards Player-only.
- Alias tab-completion: core `CommandHelp.suggest(partial)` is THE shared
  suggestion source — all adapters (incl. every alias) must delegate to it
  and add their own permission filter (`McGitPermissions.requiredNode`).
  Bukkit aliases override `Command.tabComplete` (plain `Command` has no
  setTabCompleter; `PluginCommand` ctor is package-private). Velocity: same
  `SimpleCommand.suggest` instance serves all registered names. Bungee:
  `McGitBungeeCommand implements TabExecutor.onTabComplete`.

## M9 additions (v0.2.17)

- `/mcgit tag <name>` + `/mcgit restore <ref>`: GitService.createTag
  (lightweight tag on HEAD, git refname validation via isValidTagName) and
  restoreTo(ref, dir) extracting the peeled tree into backups/restore-<ts>/
  — worktree never touched. McGitCore.tag/restore wrap on the git thread.
  `backups/` added to IgnoreManager defaults. Permissions mcgit.tag /
  mcgit.restore (plugin.yml nodes default op).
- Console color fix: `ConsoleText.strip` removes §/& legacy codes before
  console logging — console loggers print them literally. Use it for ANY
  localized string sent to getLogger()/logger, never for player messages.
- SpigotMC rule: update messages must NOT use [code]...[/code] BBCode —
  it renders poorly there; use [B]/[I]/[ICODE] or plain text instead.
- SpigotMC WAF rule: Cloudflare blocks posts containing code-like syntax.
  Update Title/Message must be plain English prose — NEVER include angle
  brackets (no <version>, <path>, placeholders like <tag>), URLs, shell
  commands, config snippets, or dense symbol runs. Use only [B], [I],
  [LIST], [*], [ICODE] for short single tokens (e.g. [ICODE]repo.url[/ICODE]).
  Keep it short; one idea per bullet.

## M10 additions (v0.3.0)

- Debounced auto-backup: `git.auto-backup-mode` = debounced (default) |
  interval. `DebouncedBackup` (core) is a pure state machine — adapters poll
  `McGitCore.changeSignature()` on `debounce-check-minutes`, fire
  `backupNow(AUTO)` after `debounce-settle-minutes` of quiet, flush at
  `auto-backup-interval-minutes` max-wait. Manual backups reset the window.
- Path-scoped backup: `/mcgit backup <path>` → `backupNow(trigger, msg,
  paths)`; `McGitCore.validateBackupPaths` rejects traversal/.git/missing;
  GitService partial-add via pathspec. Tab-completion via `suggestPaths`.
- `/mcgit doctor`: GitService.gitDirSize/largeFiles(minBytes,max)/
  unpushedCount/remoteConfigured → DoctorReport → DoctorFormatter (shared,
  all keys in languages/*.yml). unpushedCount null = no upstream ref.
- `/mcgit dashboard`: `dashboard.nodes` in mcgit.yml (name+branch or plain
  "servers/x" string). McGitCore.dashboard() does one fetchRemote() then
  branchTip() per node (origin ref preferred, local fallback) →
  DashboardFormatter. Local node always first.
- secrets.local.yml: sibling of mcgit.yml, deep-merged OVER it at load
  (McGitConfigLoader.loadOrCreate, LoadResult.localOverridesApplied).
  config.template.yml extracted once via ensureTemplate — never overwritten.
  Both gitignored via IgnoreManager managed block.
- Doctor/DashboardFormatter are core classes — adapters only join lines;
  add new report types the same way (formatter in core, keys in locales).

## M11 additions (v0.3.1, audit fixes)

- Scoped commits (`commitAll` pathspec) must keep EVERY index-mutating pass
  scope-aware: `untrackIgnoredFiles` and `applyScrub` take the scope and use
  `GitService.inScope` — applyScrub rebuilds blobs from worktree bytes, so
  an unscoped pass leaks unrelated edits into a `/mcgit backup <path>`
  commit (regression-tested).
- `validateBackupPaths` rejects `.`/`..`/empty segments, `.git` at ANY
  depth (case-insensitive), and git pathspec magic chars `* ? [ :`.
- `fetchRemote(List<String> branches)` fetches only listed branches —
  dashboard passes local+node branches. NOTE: JGit push creates
  `refs/remotes/origin/*` tracking refs itself, so tests must delete them
  before asserting fetch behavior.
- Debounced tick callbacks capture the `DebouncedBackup` instance and
  guard `debouncer == d` — a `/mcgit reload` mid-flight must not tick/fire
  on the swapped core (all three adapters).

## M12 additions (v0.3.7)

- `/mcgit lang <locale>` (node `mcgit.lang`): `LanguageFiles` (core) lists
  `languages/*.yml` live, matches input case/`-`↔`_`-insensitively, and
  rewrites the top-level `language:` key line-wise (comments preserved).
  secrets.local.yml is updated INSTEAD of mcgit.yml when it already defines
  `language` — it wins the config merge, so editing mcgit.yml there would
  silently do nothing.
- Adapters track `activeLocale` separately from `core.config().language`
  (stale until reload) — `reloadMessages(String)` overload applies a locale
  immediately; each adapter exposes `availableLanguages()`/`applyLanguage()`.
- Depth-2 tab-completion branches in all three adapters: `backup` →
  suggestPaths, `lang` → languageCompletions — both permission-gated.

## M13 additions (v0.3.8)

- `/mcgit status` is rendered by core `StatusFormatter.lines(RepoInfo,
  Messages)` — all three adapters delegate; never re-implement per-platform.
  `RepoInfo` gained `unpushedCommits` (null = no upstream ref),
  `lastPushMillis` (null = never/unknown), `gitDirBytes`.
- `GitService.lastPushTime(branch)`: in-memory `lastPushAt` (set inside
  `push()` on success) → reflog of `refs/remotes/origin/<branch>` →
  loose-ref/reflog file mtimes. JGit 7.x: `repo.getReflogReader(refName)`
  takes the ref name; `getReverseEntries()` is no-arg.
- `status()` fills the extra fields guarded (try/catch per field) — status
  must never fail because of the audit extras; all git I/O stays on the
  `mcgit-git` thread via `McGitCore.status()`.

## M14 additions (v0.3.9)

- Commit-message templates: core `CommitTemplate.render(template, branch,
  EnvSnapshot)` resolves `{timestamp} {date} {time} {branch} {hostname}
  {server} {worlds-count} {platform}`; blank/null template → DEFAULT;
  values sanitized of control chars; unknown `{...}` left as-is.
- `McGitCore.setEnvSupplier(Supplier<EnvSnapshot>)` — adapters MUST set it
  on every `new McGitCore` (onEnable AND reloadCore): Bukkit passes
  `Bukkit.getWorlds().size()` + "bukkit", proxies pass `null` worlds →
  rendered "n/a". `EnvSnapshot.localHostname()` = InetAddress w/ "unknown"
  fallback. Supplier runs on the git thread — keep it cheap.
- `git.commit-message` already deep-merges via secrets.local.yml; `/mcgit
  commit -m` bypasses the template (scrubFreeText path unchanged).

## M15 additions (v0.3.10)

- `/mcgit ignores [path]` (node `mcgit.ignores`): core `GitService
  .ignoredPaths(filter)` scans the worktree with the SAME IgnoreNode sources
  as commits (.gitignore + .git/info/exclude via loadIgnoreNode) and PRUNES
  ignored dirs to a single `dir/` entry — world/, logs/ never flood output.
  `isIgnored(node,path,isDir)` overload exists because dir-only patterns
  (world*/) need isDir=true; the 2-arg form is file-semantics for index paths.
  NEVER write `*/` inside a javadoc comment — it closes the comment early.
- `IgnoreReport` + `IgnoresFormatter` (core) — adapters only join lines;
  formatter caps display at 20 + "… and N more". Filters: ignored path →
  itself; existing dir → ignored descendants; `..`/absolute → empty.
- Depth-2 tab-completion: `ignores` shares `suggestPaths` with `backup`
  (permission-gated by mcgit.ignores).

## M16 additions (audit fixes)

- `SecretsScrubber` now covers non-`key:value` secret material: PEM
  `PRIVATE KEY` armor blocks are body-redacted (CERTIFICATE/PUBLIC KEY
  untouched), and single-line `.key`/`.token`/`.secret`/`.pem` files are
  treated as bare secrets → whole content becomes `********`. `.env` is
  NOT a bare container (structured KEY=value). `isSecretContainer(path)`
  lets `GitService.applyScrub` warn ONCE per path when such a file commits
  unscrubbed (multi-line/unparseable content still passes through).
- `GitService.redactSecrets(text)` strips `scheme://user:pass@` userinfo
  and `?token=`/`?access_token=`/`?sig=` etc. query values — applied to
  push logs, PushResult details, recovery warnings, `backupConfigError`,
  and the doBackup catch-all, because `repo.url` may embed a PAT.
- `McGitCore.backupNow` world-save failure now emits FAILED phase +
  BackupResult like every other outcome — previously listeners (BossBar,
  Discord) hung on SAVING_WORLDS forever.

## M17 additions (v0.3.12, medium audit fixes)

- SSH remotes actually work now: `org.eclipse.jgit.ssh.apache` + `net.i2p
  .crypto:eddsa` are core deps (sshd 2.16, ed25519 deploy keys). All three
  shadow jars relocate `org.apache.sshd`, `org.apache.commons.logging`
  (jcl-over-slf4j) and `net.i2p.crypto` — keep those relocate lines when
  touching build.gradle files.
- `GitService.IgnoreScopes` (inner class) = deep ignore evaluation:
  per-dir `.gitignore` nodes cached by repo-relative dir, `info/exclude`
  evaluated LAST at root (lowest precedence), deepest-scope-first decisive
  matching, parent-dir exclusion checked before the path itself. Used by
  `untrackIgnoredFiles` (commit path) AND `ignoredPaths` (`/mcgit ignores`)
  — they must stay consistent. `isIgnored(node,…)` helpers remain ONLY for
  `largeFiles` (root-level approximation is fine for doctor).
- `GitService.open()` calls `abortStaleMerge()` after `clearStaleLocks()` —
  leftover MERGE_HEAD from an interrupted push-recovery merge is aborted
  (hard reset + merge-file cleanup) so the next commit can't become a
  surprise merge commit.
- Size caps: `SCRUB_MAX_FILE_BYTES` = 32 MiB — `applyScrub` commits larger
  scrub-eligible files verbatim + warns once; `onlySecretDiffs` returns
  "dirty" for them and skips non-`appliesTo` files entirely (no more
  readAllBytes on every modified file); `diffPreview` summarizes ALL files
  >2 MB without reading (scrub-eligible giants included).
- `GitService.fetchRemote(branches, credentials)` overload — dashboard
  passes the resolved push token so private repos get fresh tips instead of
  silently-stale local refs.
- `GitService.redactSecrets` is also applied inside `doBackup`'s catch-all.
- `/mcgit reload` is ASYNC on all adapters: `reloadCoreAsync()` closes the
  old core on a worker (close() can block ~15s), rebuilds via
  `rebuildCore()` on the platform thread (Sync.run / proxy scheduler),
  guarded by `reloadInProgress` AtomicBoolean → "reload already in
  progress". Commands complete via `whenComplete` + platform reply hop.
- `DiscordNotifier.reload()` warns when `webhook-url` is a literal http(s)
  URL — discord.yml is committed to the repo; prefer `${ENV_VAR}`.
- Bukkit `bukkitEnv()` guards `Bukkit.getWorlds()` separately — a Folia/API
  failure degrades only `{worlds-count}` to "n/a", not the whole snapshot.
- Bungee `onEnable` returns early when `core.start()` fails (was NPE cascade).

## M18 additions (v0.3.13, low audit fixes)

- `GitService.ensureBranch` catches `CheckoutConflictException` and falls
  back to `checkoutCarryingLocalChanges`: snapshot conflicting regular
  files → `checkout().setForced(true)` → write bytes back. Local runtime
  edits survive a branch switch; the backup then commits current worktree
  state on the target branch. Non-file conflicts (dirs/symlinks) are NOT
  preserved — logged as warn.
- `McGitCore.submitGit(Supplier)` wraps every `supplyAsync` — futures are
  tracked in `pendingGit` and `close()` completes drained ones
  exceptionally (CancellationException) so command replies can't hang.
- `Messages.t(key, pairs)` is single-pass: substituted values are never
  re-scanned for `{placeholder}` tokens.
- `/mcgit backup a b` (joined arg, no literal "a b" path) splits into
  multiple paths via `expandSpacedPaths`; real space-containing dirs still
  win because the joined path exists.
- `GitService.diffPreview` includes `st.getConflicting()` as MODIFIED;
  dead `fetchRemote()` overload removed; `collectIgnored` capped at
  10 000 entries.
- `UpdateChecker.check()` catches RejectedExecutionException (close()
  race) and resets `inFlight` — previously checks would silently stop
  forever after a late-fire during shutdown.
- `LanguageFiles.updateLanguage` writes `language: "locale"` quoted,
  matching the generated template.
- plugin.yml usage gained `lang`; velocity-plugin.json url is the real
  repo; writeDefault comments list es_es + all commit-message
  placeholders + warn that extra-key-patterns are regexes.
- `SecretsScrubber.scrubFreeText` intentionally ignores secrets.mode —
  documented as defense-in-depth for outbound text (commit messages,
  Discord embeds).

## M14 additions (v0.3.14, production hardening)

- `McGitCore.configWarnings()` → `ConfigWarning(key,arg,console)` records;
  `ConfigWarnings.lines(warnings, Messages)` renders localized chat lines
  (max 8 + overflow count). `start()` logs all warnings to console in
  English; all three adapters append the localized lines after a
  successful `/mcgit reload`. Checks: missing/bad-scheme/credentialed
  `repo.url` (URLs pass through `GitService.redactSecrets` before display),
  shared default branches (`main`/`master`/`default`), invalid branch
  names (`GitService.isValidTagName`), missing `languages/<locale>.yml`,
  `secrets.mode: raw`. Locale keys `config.warn.*` in all 4 language files.
- `McGitCore.dryRun(paths)` → `DryRunReport` (repoExists/error/diffs/
  redactedValues): read-only preview via `GitService.diffPreview` on the
  git thread — never stages/commits/saves/pushes. `--dry-run` flag parsed
  by `CommandRouter` for `backup`/`commit` only (`Route.dryRun`); adapters
  render via `DryRunFormatter.lines` (reuses `diff.*` suffix keys).
- `SecretsScrubber.redactionCount()`/`resetRedactionCount()` (AtomicInteger,
  counts every masked value incl. PEM armor + bare-secret files).
  `GitService.applyScrub`/`diffPreview` log counts when >0; dryRun reports
  the delta. NOTE: `scrubLine`/`scrubFreeText` are intentionally
  mode-INDEPENDENT (RAW mode still masks free text — defense in depth);
  only file-level `scrub()` is gated by `appliesTo`/`isActive`.
- `DiscordNotifier.render` now runs `scrubFreeText` unconditionally AND
  `GitService.redactSecrets` on every outbound embed — webhook payloads
  never carry URL credentials even in RAW mode.
- `restore.max-dirs` (default 10, `restore:` section in mcgit.yml):
  `McGitCore.pruneRestoreDirs` deletes oldest `backups/restore-*` dirs by
  LAST-MODIFIED time (not name — pruned timestamp names get reused by
  later restores, so lexical order lies). Runs on the git thread after a
  successful `restore()`.
- `GitService.restoreTo` skips any tree entry named `.git` (or under a
  `.git/` dir) — a crafted tree can't plant repository metadata.

## M15 additions (v0.3.15, plugin-dir token.local)

- `token.local` now lives in the PLUGIN DATA DIR — `configFile.getParent()`
  in core (`plugins/McGit/` on Bukkit/Bungee, `plugins/mcgit/` on Velocity);
  no adapter changes needed. `McGitCore.ensurePluginTokenFile()` runs in
  `start()` (covers enable AND reload): creates the file EMPTY if missing,
  never overwrites, POSIX `rw-------` best-effort (no-op on Windows).
- `resolveToken` order: env var → plugin-dir `token.file` → legacy
  server-root `token.file`. Empty/whitespace files are skipped; first
  non-blank line wins. Package-private for tests.
- `IgnoreManager.addTokenPattern` now emits BOTH `tokenFile` and
  `**/tokenFile` — the `**/` variant covers the plugin data dir at any
  depth so the token can never be staged even when `plugins/` is tracked
  or `secrets.mode: raw`. Bare `token.local` (no slash) already matched
  any depth; `**/` makes custom/nested `token.file` names safe too.

## M19 additions (v0.3.16, deep audit fixes)

- `GitService.abortMerge` no longer blind `reset --hard`s: STRICT mode
  leaves scrubbed files dirty in the worktree, so the reset would have
  overwritten live configs (rcon.password etc.) with redacted blobs.
  It snapshots non-conflicted modified files first and writes them back —
  same carry-over pattern as `checkoutCarryingLocalChanges`.
- `GitService.headBlob` returns null for blobs > DIFF_MAX_BYTES (was an
  unbounded read — a large-then-truncated file could allocate the whole
  old blob in `diffPreview`).
- `McGitCore.restore` computes the `restore-<stamp>` dir name ON the git
  thread (single-threaded executor serializes it) — two concurrent
  restores in the same second can no longer pick the same dir.
- `CommandRouter` `--dry-run` is boundary-only (first/last arg):
  `commit -m "fix --dry-run bug"` keeps the token in the message instead
  of silently becoming a dry run.
- `McGitConfigLoader` reports invalid `secrets.mode` / `git.auto-backup-mode`
  values via `LoadResult.warnings` → `McGitCore.loadWarnings` →
  `configWarnings()` (keys `config.warn.bad-secrets-mode` /
  `bad-auto-mode` in all 4 locales). Previously they silently fell back.
- `McGitCore.backupConfigError` rejects invalid `repo.branch` names and
  unsupported `repo.url` schemes BEFORE busy-flag/world-save/git init —
  backups fail fast with a clear message.
- Token file reads are contained: `pluginTokenFile`/`rootFile` normalize
  and require `startsWith` their root — `token.file: "../x"` or absolute
  paths are ignored (can't exfiltrate arbitrary files as credentials).
- `suggestPaths` filters `.git` case-insensitively (Windows `.Git` dirs).
- Bukkit: plugin.yml `permission:` removed — the `mcgit.use` gate lives
  in `McGitCommand.onCommand`/`onTabComplete` so `mcgit.admin` implies it.
  Alias `Command`s get NO `setPermission` for the same reason.
  `syncAliases`/`unregisterAliases` keep `registeredAliases` entries on
  partial failure so aliases can't leak; `disabled` flag + `reloadInProgress`
  guard reload-after-shutdown (same pattern in Velocity + Bungee).
- Velocity `register` throws on taken aliases → caught+warned; Bungee
  `registerCommand` SILENTLY OVERRIDES — adapters now check
  `getPluginManager().getCommands()` / Velocity's manager first and skip
  collisions.
- `DiscordNotifier.post` scrubs the response body (cap 500) and strips
  the literal webhook URL from exception messages before logging — the
  URL path embeds the webhook token which `redactSecrets` doesn't cover.

## M20 additions (unreleased, network coordination Phase 1)

- `CoordinationService` (core): optional MySQL/MariaDB node registry.
  `network.enabled` (default false) in mcgit.yml; `jdbc-url`/`username`/
  `password`/`node-name`/`heartbeat-seconds`/`stale-seconds`. Password
  fields accept `${ENV_VAR}` like the Discord webhook; prefer
  secrets.local.yml. Own `mcgit-coord` daemon thread — DB failures warn
  once and retry with exponential backoff (1s→60s cap), never blocking
  `mcgit-git` or backups.
- Schema self-provisions `mcgit_nodes` (CREATE TABLE IF NOT EXISTS);
  heartbeats upsert every `heartbeat-seconds` (min 1). ALL timestamps are
  DB-clock (`UNIX_TIMESTAMP()`) — never compare app time to DB time.
- `McGitCore.network()` returns `NetworkReport` (enabled/reachable/
  localNode/staleSeconds/nodes/error); `NetworkNode` carries
  name/platform/version/branch/heartbeatAge/lastBackup fields.
  `NetworkFormatter.lines(report, Messages)` is THE renderer — adapters
  only join lines; keys `network.*` in languages/*.yml.
- `/mcgit network` → `CommandRouter.Action.NETWORK` → permission node
  `mcgit.network` (registered in plugin.yml + McGitPermissions). Wired
  through all three adapters' NETWORK case; adapters supply a
  `versionSupplier` (String) to `McGitCore` for the version column —
  wired in BOTH onEnable and reload paths of all three plugins.
- `mysql-connector-j` 9.x in core/build.gradle, shaded+relocated to
  `dev.mcgit.libs.mysql` in ALL THREE adapter shadowJar blocks
  (mergeServiceFiles already present). Driver only loads when enabled.
- Phase 2 (deferred): `mcgit_tasks` table, `/mcgit backup --node/--all`.
- Tests: `NetworkFormatterTest`, `CoordinationServiceTest` (no live DB —
  unreachable-report + close-idempotency), loader/permissions/router
  coverage for the `network` section and `mcgit.network` node.

## M21 additions (unreleased, network coordination Phase 2)

- `mcgit_tasks` table (self-provisioned alongside `mcgit_nodes`): id,
  target_node, type ('BACKUP'), paths TEXT, message, status
  (pending/claimed/done/failed/expired), result, detail, created_by,
  attempts, created_at/claimed_at/finished_at/expires_at — ALL timestamps
  DB-clock (`UNIX_TIMESTAMP()`).
- `/mcgit backup --node <name>` / `--all` (aliases `--node=x`, `--all`)
  → `CommandRouter.Action.BACKUP` with new `Route.remote` field
  (`null`=local, `"*"`=all, else node name). `--node`+`--all`, missing
  values, and `--dry-run`+remote → `Action.BACKUP_USAGE` → adapters print
  `command.backup-usage` / `command.dry-run-remote`. Dispatch keeps the
  `mcgit.backup` permission; `commit` does NOT accept remote flags.
- `CoordinationService.dispatchBackup` enqueues per-target rows on the
  coord thread (≤8 pending+claimed per node, `task-ttl-seconds` expiry,
  default 900 min 60). `pollTasks()` runs after each successful heartbeat:
  expire overdue → reclaim stale claims (>600s, attempts<10 → pending,
  else failed 'stale') → SELECT next pending → atomic CLAIM UPDATE →
  `TaskRunner.run(task, TaskCompletion)`.
- `McGitCore.setPlatformExecutor(Consumer<Runnable>)` — NEW adapter hook
  (default `Runnable::run`, correct for proxies/tests). Bukkit MUST wire
  `r -> Sync.run(this, r)` (world-save thread safety); wired in BOTH
  onEnable and rebuildCore of all three plugins. Claimed BACKUP tasks run
  `backupNow(BackupTrigger.REMOTE, msg, paths)`; ALREADY_RUNNING/
  SHUTTING_DOWN → `done.requeue()` (back to pending), others → finish.
- `network.task-ttl-seconds` in mcgit.yml/config.template.yml; loader
  clamps ≥60. `NetworkDispatchReport` + `NetworkFormatter.dispatchLines`
  render per-node queue outcomes (`network.dispatch-*` keys, en_us only —
  other locales fall back).
- `BackupTrigger.REMOTE` added — Discord/BossBar render it as "remote".
