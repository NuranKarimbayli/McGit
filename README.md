<p align="center">
  <img src="icon.png" alt="McGit" width="128" height="128">
</p>

<h1 align="center">McGit</h1>

<p align="center">
  <a href="https://github.com/NuranKarimbayli/McGit/releases/latest"><img src="https://img.shields.io/github/v/release/NuranKarimbayli/McGit?style=flat-square&label=release" alt="Latest release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-green?style=flat-square" alt="MIT License"></a>
  <img src="https://img.shields.io/badge/java-17%2B-orange?style=flat-square" alt="Java 17+">
  <img src="https://img.shields.io/badge/minecraft-1.20%2B-cyan?style=flat-square" alt="Minecraft 1.20+">
  <a href="https://github.com/NuranKarimbayli/McGit/actions/workflows/build.yml"><img src="https://github.com/NuranKarimbayli/McGit/actions/workflows/build.yml/badge.svg?branch=main" alt="Build status"></a>
</p>

<p align="center">
  Git-backed backups for Minecraft servers. McGit commits your server's
  <strong>configuration, scripts, and plugin data files</strong> — never worlds —
  to a single Git repository, one branch per server
  (<code>servers/lobby</code>, <code>servers/survival</code>, …).
  Pure Java via <a href="https://www.eclipse.org/jgit/">JGit</a> — no
  <code>git</code> binary required on the host.
</p>

<p align="center">
  <a href="#key-features">Features</a> ·
  <a href="#platform--version-compatibility">Compatibility</a> ·
  <a href="#quick-start">Quick start</a> ·
  <a href="#commands">Commands</a> ·
  <a href="#configuration--safety">Configuration</a> ·
  <a href="#languages--localization">Languages</a> ·
  <a href="https://nuran63.gitbook.io/mcgit">Full docs (GitBook)</a> ·
  <a href="docs/README.md">Docs source</a>
</p>

## Key features

- **Git-native snapshots** — every backup is a real commit you can diff, tag, branch, and restore with plain git tooling.
- **Debounced auto-backup** — fires only after detected changes settle, so no empty commits and no half-edited files; a max-wait safety flush guarantees nothing is lost.
- **Path-scoped backups** — `/mcgit backup plugins/Essentials` commits just that subtree.
- **Secrets-safe by default** — `secrets.mode: strict` rewrites passwords, tokens, and keys to `********` in committed blobs only; files on disk keep real values.
- **Grouped commands** — `/mcgit commit [-m "msg"]` for custom commit messages, `/mcgit tree tag|restore` for recovery points, and clean hierarchical tab-completion.
- **Dry-run diff** — `/mcgit diff` previews exactly what the next backup would commit, with secret scrubbing applied.
- **Non-destructive restore** — `/mcgit tree restore <ref>` extracts any tag/commit/branch into `backups/restore-<ts>/` without touching the live server.
- **Configurable aliases** — `/git` and `/mg` work out of the box; fully customizable via `commands.aliases`.
- **Localized UI** — English, Russian, Turkish, and Spanish bundled; custom `<locale>.yml` files supported with automatic `en_us` fallback.
- **Repo health checks** — `/mcgit doctor` audits `.git` size, oversized files vs GitHub's 100 MB limit, and unpushed commits.
- **Network dashboard** — `/mcgit dashboard` shows the last backup commit of every node in your shared repo.
- **Live network status + remote dispatch** — optional MySQL coordination: `/mcgit network` reports real-time node heartbeats, and `/mcgit backup --node <name>` / `--all` queues backups on remote nodes (`network.enabled`, off by default).
- **Discord notifications** — templated embeds after every backup, fully async with 5 s timeouts.
- **BossBar progress (Bukkit/Paper)** — live progress bar with per-phase titles and sounds during backups.
- **Update notifications** — async GitHub Releases check notifies console and permitted players.
- **Error sound (Bukkit/Paper)** — configurable sound when a player enters an invalid command.

## Platform & version compatibility

| Platform | Artifact | Deploy to | Notes |
|---|---|---|---|
| Spigot / Paper / Purpur / Folia | `McGit-Bukkit-<version>.jar` | `plugins/` | World saving, BossBar, error sound; Folia supported |
| Velocity | `McGit-Velocity-<version>.jar` | `plugins/` | 3.4/3.5/4.x — one jar for all |
| BungeeCord / Waterfall | `McGit-Bungee-<version>.jar` | `plugins/` | Proxy root is the repo root |

- **Minecraft:** 1.20+ (`api-version: '1.20'`)
- **Java:** 17+ on the server JVM (1.20.5+/1.21 require Java 21 anyway)
- **Git:** none — JGit is bundled; pushes authenticate via `MCGIT_GITHUB_TOKEN` or `token.local`

## Quick start

1. **Drop the jar** into `plugins/` and start the server. McGit generates
   `plugins/McGit/mcgit.yml` (Bukkit/Bungee) or `plugins/mcgit/mcgit.yml`
   (Velocity).
2. **Edit `mcgit.yml`:**

   ```yaml
   repo:
     url: "https://github.com/you/mcgit-backups.git"
     branch: "servers/lobby"        # unique per server!
   git:
     auto-push: true
     auto-backup-mode: "debounced"      # settle-based auto-backup (default)
     debounce-settle-minutes: 15        # quiet period before a backup fires
     auto-backup-interval-minutes: 60   # debounced max-wait; 0 = manual only
     backup-on-shutdown: true           # final backup on /stop (bounded ~12s)
   secrets:
     mode: strict                  # strict | raw
   ```

   A commented reference of **every** option is extracted as
   `config.template.yml` next to `mcgit.yml` — see
   [secrets.local.yml workflow](#secretslocalyml-local-overrides) for keeping
   tokens out of the committed config.

3. **Provide a GitHub token**, either:
   - environment variable `MCGIT_GITHUB_TOKEN`, or
   - `plugins/McGit/token.local` — **created empty automatically on first
     run**; just paste the token in (gitignored, never committed). A legacy
     `token.local` in the server root still works as a fallback.

   Use a fine-grained PAT scoped to the single repo with **Contents: Read and write**.
4. **Run `/mcgit backup`** (console: `mcgit backup`).

## Commands

Subcommands are grouped by topic — `commit`/`backup` for snapshotting,
`status`/`log`/`last`/`diff` for inspection, and the `tree` group for
recovery points. Tab-completion is hierarchical: it only suggests valid
next tokens at each depth (e.g. `tree ` completes `tag`/`restore`).

| Command | Permission | Description |
|---|---|---|
| `/mcgit backup [path…] [--dry-run] [--node \| --all]` | `mcgit.backup` | Save worlds → commit → push; path(s) scope the commit, `--dry-run` previews, `--node`/`--all` dispatch remotely via `network.enabled` |
| `/mcgit commit [-m "msg"] [--dry-run]` | `mcgit.backup` | Backup with a custom commit message; `--dry-run` previews instead |
| `/mcgit status` | `mcgit.status` | Branch, HEAD, worktree, remote, unpushed commits, last push, repo size |
| `/mcgit log [n]` | `mcgit.status` | Last n commits (default 10, max 50) |
| `/mcgit last` | `mcgit.status` | Result of the most recent backup |
| `/mcgit diff` | `mcgit.diff` | Dry-run preview of uncommitted changes |
| `/mcgit ignores [path]` | `mcgit.ignores` | List paths ignored by `.gitignore` (optionally scoped to a path) |
| `/mcgit doctor` | `mcgit.doctor` | Repo health: `.git` size, >50 MB files, unpushed commits |
| `/mcgit dashboard` | `mcgit.dashboard` | Tip-commit status of every configured network node |
| `/mcgit network` | `mcgit.network` | Live cross-server node status via shared MySQL (`network.enabled`) |
| `/mcgit lang [locale]` | `mcgit.lang` | Switch UI language live — updates `mcgit.yml` and applies instantly |
| `/mcgit tree tag <name>` | `mcgit.tag` | Create a named restore point at HEAD |
| `/mcgit tree restore <ref>` | `mcgit.restore` | Extract a tag/commit/branch into `backups/restore-<ts>/` |
| `/mcgit reload` | `mcgit.reload` | Reload `mcgit.yml`, `bossbar.yml`, `discord.yml`, languages, aliases and reschedule |
| `/mcgit help` | `mcgit.use` | List all commands with descriptions |

`tree tag` / `tree restore` also work as top-level `/mcgit tag` and
`/mcgit restore` shorthands. Backends save all worlds before committing
(on Folia this step is skipped — it has no globally consistent save moment
and persists chunks continuously); proxies skip it entirely.

### Custom commit messages

`/mcgit commit` runs a backup using the `git.commit-message` template from
`mcgit.yml` (default `"mcgit backup {timestamp}"`). The template applies to
manual, debounced, and scheduled backups. Placeholders: `{timestamp}`,
`{date}`, `{time}`, `{branch}`, `{hostname}`/`{server}`, `{worlds-count}`
(world count on Bukkit, `n/a` on proxies), `{platform}`. Pass `-m` for a
custom message — quoted multi-word or bare words both work:

```
/mcgit commit -m "before world edit"
/mcgit commit -m hotfix now
/mcgit commit "manual snapshot"
```

The message is secret-scrubbed before committing, exactly like file content.

### Path-scoped backups

`/mcgit backup <path>` commits only a subtree instead of the whole server —
handy for snapshotting one plugin's config before a risky update:

```
/mcgit backup plugins/Essentials
/mcgit backup server.properties
```

Paths are validated: they must exist under the server root, `..`/absolute
traversal and `.git` internals are rejected, and tab-completion suggests
real directories and files at every level (`plugins/` → `plugins/Essentials/`).
Pass several paths at once — `/mcgit backup plugins/A plugins/B` commits both
subtrees in one commit (a real directory whose name contains spaces still
works). World saving, secret scrubbing, and push behavior are unchanged.

`--dry-run` on `backup` or `commit` previews exactly what would change —
files, `+`/`-` line counts, and how many secret values would be masked —
without staging, committing, or pushing anything.

### Automatic backups (debounced)

`git.auto-backup-mode` selects how scheduled backups fire:

- **`debounced`** (default) — McGit polls the worktree every
  `debounce-check-minutes` (default 5) and fires a backup only after changes
  have been **stable for `debounce-settle-minutes`** (default 15). No empty
  commits, no snapshots of half-written files. `auto-backup-interval-minutes`
  acts as a **max-wait safety flush**: if changes keep appearing, a backup is
  forced at most that long after the first change.
- **`interval`** — the legacy fixed-period timer: a backup every
  `auto-backup-interval-minutes` regardless of activity.

No-op commits are always skipped (clean tree → no commit), and manual
`/mcgit backup` / `commit` runs suppress a pending debounced backup so the
same change is never committed twice. `auto-backup-interval-minutes: 0`
disables automatic backups entirely in both modes.

### Repository doctor

`/mcgit doctor` audits repository health and prints a short report:

- total `.git` directory size
- tracked files **larger than 50 MB** — flagged with a warning when they
  exceed GitHub's **100 MB** hard push limit
- unpushed commits vs the `origin/<branch>` tracking ref (`unknown` — not
  zero — when no upstream exists yet)

### Network dashboard

`/mcgit dashboard` shows the tip commit of every node in your shared
single-repo layout (`servers/lobby`, `servers/survival`, …). The local
server is always listed first; add the other nodes in `mcgit.yml`:

```yaml
dashboard:
  nodes:
    - name: "lobby"
      branch: "servers/lobby"
    - "servers/survival"        # plain string works — name is derived
```

Each line shows the node's last commit id, timestamp, and message. McGit
attempts one best-effort `git fetch` first so remote tips are fresh, then
falls back to local refs when offline. This is the `0.3.x` foundation —
status fields (last backup time, dirty state, health) can be layered on
top without changing the config shape.

### Command aliases

`/mcgit` also answers to `/git` and `/mg` by default. The alias list is fully
configurable in `mcgit.yml` — replace it to rename, disable, or add aliases
(applied on `/mcgit reload`):

```yaml
commands:
  aliases: ["git", "mg"]   # [] disables all aliases; /mcgit always works
```

Alias names are lowercased and limited to `a-z 0-9 _ -` (max 16 chars);
invalid entries are ignored. Aliases that collide with an existing command
are skipped with a console warning. Aliases get identical tab-completion.

### Help, invalid commands & error sound

`/mcgit help` (or bare `/mcgit`) prints a readable list of every subcommand
with a one-line description — localized via `languages/`. An unknown
subcommand replies with a clean `Unknown command 'x'` message pointing to
`/mcgit help` instead of a usage wall, and — on Bukkit/Paper — plays the
configured error sound to the player:

```yaml
errors:
  sound-enabled: true
  sound: "ENTITY_VILLAGER_NO"   # any Bukkit Sound enum name
  volume: 1.0
  pitch: 1.0
```

Proxies have no player sound API, so the sound is a safe no-op there.

### Permissions

`/mcgit` is gated by `mcgit.use`; each subcommand additionally requires its
own node (all default to **op** in `plugin.yml` on Bukkit; grant them via
your permissions plugin on proxies):

| Node | Allows |
|---|---|
| `mcgit.use` | Run `/mcgit` at all |
| `mcgit.backup` | `/mcgit backup`, `/mcgit commit` |
| `mcgit.status` | `/mcgit status`, `log`, `last` |
| `mcgit.diff` | `/mcgit diff` |
| `mcgit.ignores` | `/mcgit ignores` |
| `mcgit.doctor` | `/mcgit doctor` |
| `mcgit.dashboard` | `/mcgit dashboard` |
| `mcgit.lang` | `/mcgit lang` |
| `mcgit.tag` | `/mcgit tree tag` |
| `mcgit.restore` | `/mcgit tree restore` |
| `mcgit.reload` | `/mcgit reload` |
| `mcgit.update.notify` | Receive update notifications in chat |
| `mcgit.admin` | **Implies every node above** |

### Dry-run diff

`/mcgit diff` shows what the next backup **would** commit — added, modified,
deleted, and untracked files (respecting `.gitignore`) with `+`/`-` line
counts — without staging, committing, or touching the repository. Content is
compared after secret scrubbing, so files whose only difference is redaction
are correctly reported as clean, and binary or very large files are
summarized instead of diffed.

### Tags & restore points

`/mcgit tree tag <name>` creates a lightweight git tag on HEAD — a named
recovery point to mark "the state before I did X". Tag names follow git
ref rules (`pre-update`, `v1.2-bak`, `release/2026-01`, …); duplicates and
invalid names are rejected with a clear message. Tags are local recovery
points (not pushed by default).

`/mcgit tree restore <ref>` accepts a tag, commit SHA, or branch and **extracts**
its full tree into `backups/restore-<timestamp>/` under the server root —
the live server directory is never modified. Review the extracted files,
then copy back what you need. `backups/` is gitignored so restore output is
never committed, and `restore.max-dirs` (default 10) prunes the oldest
restore folders automatically so they can't fill the disk.

### Shutdown backup

With `git.backup-on-shutdown: true` (default), McGit runs one final backup
during plugin shutdown — on `/stop`, restart, or crash-free disable — before
the git thread is torn down. If a backup is already running it waits for that
one instead of duplicating it; if the tree is clean it exits without an empty
commit. The wait is bounded (~12 s) so shutdown is never hung by a slow push;
anything unfinished is picked up by stale-lock cleanup on next start. Set to
`false` to disable.

## Configuration & safety

### What gets committed

The git repo root is the **server root** (the folder containing `server.properties`
/ `velocity.toml` / `config.yml`). Tracked by default:

- `server.properties`, `bukkit.yml`, `spigot.yml`, `paper-*.yml`, `config/`, proxy configs
- `plugins/<plugin>/` **data/config folders** — the stuff that makes a server *yours*

Excluded by default (see the managed block in the generated `.gitignore`):

- `world*/` — world data (huge, churn-heavy; use a real backup tool for worlds)
- `plugins/**/*.jar` — plugin binaries
- `logs/`, `cache/`, `crash-reports/`, `*.log`, `session.lock`
- `token.local`, `config.local.yml`, `secrets.local.yml`
- `/*.jar` (server binaries), `libraries/`, `versions/`, `.paper/`,
  `forwarding.secret` (Velocity), `backups/` (restore output)

Toggles in `mcgit.yml` → `ignore.track-worlds`, `ignore.track-plugin-jars`,
`ignore.extra-patterns`. Anything you add outside the `# >>> mcgit managed >>>`
markers in `.gitignore` is preserved.

On startup and every `/mcgit reload` McGit validates the config and reports
non-fatal problems — missing/unsupported `repo.url`, credentials embedded in
the URL, shared default branch names, invalid branch names, missing language
files, `secrets.mode: raw`, and unrecognized `secrets.mode` /
`git.auto-backup-mode` values. Warnings go to the console in English and, on
reload, as localized chat lines to the issuer. A missing/invalid `repo.url`
scheme or branch name fails backups fast with a clear message instead of a
cryptic git error.

### Secrets handling

`secrets.mode: strict` (default) rewrites values of secret-looking keys
(`password`, `token`, `api_key`, `webhook`, `credential`, …) to `********`
**in the committed blobs only** — files on disk keep real values. Works on
YAML, `.properties`, JSON, TOML, INI, etc. Extend detection with
`secrets.extra-key-patterns`.

`secrets.mode: raw` commits file contents verbatim — only for private repos
you fully trust. The GitHub token is **never** written into the repo
either way (env var / `token.local` + in-memory credentials only).

#### secrets.local.yml — local overrides

`mcgit.yml` is meant to be committed and shared across your network, so keep
machine-local or sensitive values in **`secrets.local.yml`** — a sibling of
`mcgit.yml` in the plugin data folder (`plugins/McGit/`). It uses the same
YAML shape and is **deep-merged over `mcgit.yml` at startup: every key it
sets wins**, everything else is inherited. It is gitignored by default, so
it can never be committed accidentally.

```yaml
# secrets.local.yml — gitignored, never commit
repo:
  url: "https://github.com/you/mcgit-backups.git"   # per-machine remote
token:
  file: "token.local"
secrets:
  extra-key-patterns: ["internal-hostname"]
```

Typical uses: a per-server `repo.url`, `token.env-var`/`token.file`
overrides, or extra secret patterns that shouldn't live in the shared
config. After editing either file run `/mcgit reload`. A commented reference
of every option is also extracted once as `config.template.yml` next to
`mcgit.yml` — it is never overwritten, so edit or delete it freely.

### Push rejection recovery

If a push is rejected non-fast-forward (e.g. two machines used the same
branch), McGit automatically fetches, merges `origin/<branch>` into HEAD, and
retries once. Merge conflicts are reported, not auto-resolved — resolve them
in the server directory and re-run `/mcgit backup`.

### Update notifications

On startup (and every `update-check.check-interval-hours`, default 24) McGit
queries the GitHub Releases API for a newer version — asynchronously, with
short timeouts, and silently ignored when offline or rate-limited. When a
newer release is found:

- the console logs a yellow warning: `There is a newer version of McGit
  available: vX.Y.Z (you are running vA.B.C). Download: <release URL>`
- permitted online players (`mcgit.update.notify` or `mcgit.admin`) get a
  chat message, and permitted players are told again when they join

Config (`mcgit.yml`):

```yaml
update-check:
  enabled: true
  check-interval-hours: 24   # 0 = startup check only
  notify-players: true       # announce to permitted online players
  notify-on-join: true       # tell permitted players on join
```

### BossBar progress (Bukkit/Paper only)

On the first backup McGit generates `plugins/McGit/bossbar.yml` — a live
progress bar shown to players while worlds save, files stage/scrub, the
commit is created, and the push runs. Velocity and BungeeCord have no BossBar
API, so the file is simply ignored there.

Highlights:

- `enabled`, `audience` (`ops` | `all` | `permission` + `notify-permission`),
  `hide-delay-seconds`, `animate` (smooth progress easing)
- `stages.<phase>` — per-phase `title` (placeholders `{stage}` `{progress}`
  `{branch}` `{commit}` `{elapsed}` `{duration}`, `&` color codes), `color`,
  `style`
- `sounds.<event>` — `on-start` / `on-push` / `on-success` / `on-error` with
  Bukkit sound name, `volume`, `pitch`; invalid names are ignored

All bar/sound work is marshalled onto the main thread; bars are removed on
completion, `/mcgit reload`, and shutdown — they can never get stuck.
`/mcgit reload` picks up `bossbar.yml` changes too.

### Discord notifications (all platforms)

McGit can post a Discord embed after every backup — success, failure, or
"nothing to commit" — on Bukkit/Paper, Velocity, and BungeeCord alike. On
first start it generates `plugins/McGit/discord.yml` (or
`plugins/mcgit/discord.yml` on proxies) with `enabled: false`; to activate:

1. In Discord: **Server Settings → Integrations → Webhooks → New Webhook**,
   copy the webhook URL.
2. Paste it into `discord.yml` under `webhook-url` (or set
   `webhook-url: "${MCGIT_DISCORD_WEBHOOK}"` and export that env var so the
   URL never sits in a file), then set `enabled: true`.
3. `/mcgit reload` or restart.

Everything is customizable: `username`/`avatar-url` overrides, per-event
toggles (`notify-on-success`, `notify-on-failure`, `notify-on-no-changes`,
`notify-on-shutdown-backup`), an optional `failure-mention` role/user ping,
and fully templated `success` / `failure` / `no-changes` embeds — `title`,
`description`, `color` (`#RRGGBB`, `#RGB`, or decimal), `thumbnail-url`,
`footer-text`/`footer-icon-url`, `timestamp`, and custom `fields`.

Placeholders work in every text field: `{server}` `{platform}` `{branch}`
`{commit}` `{short-commit}` `{files-changed}` `{insertions}` `{deletions}`
`{pushed}` `{duration}` `{trigger}` (`manual`/`auto`/`shutdown`) `{error}`
`{timestamp}`.

Delivery is asynchronous on a dedicated thread with 5 s timeouts — a slow or
down Discord can never stall a backup or shutdown, and webhook failures only
log a warning (a successful git push is never marked failed). Rendered text
passes through the secret scrubber, so `key: value` secrets can't leak into
the channel. Blank or non-HTTPS webhook URLs are a silent no-op.

## Languages & localization

McGit ships with `en_us.yml`, `ru_ru.yml`, `tr_tr.yml`, and `es_es.yml`
(English, Russian, Turkish, Spanish — thanks to @stan8dad2). On startup the
plugin creates
`languages/` inside its data folder and extracts the bundled files there —
existing files are **never overwritten**, so your edits survive updates.

Or switch at runtime without editing the file: `/mcgit lang tr_tr` validates
the locale against `languages/*.yml`, writes `language:` back into
`mcgit.yml` (or `secrets.local.yml` when that file owns the key), and swaps
the message bundle immediately — `/mcgit lang` with no argument lists the
current language and everything available, and tab-completion suggests
locales live, including custom files dropped in at runtime.

You can also set it statically in `mcgit.yml` (applies on `/mcgit reload`):

```yaml
language: "en_us"   # or "ru_ru", "tr_tr", "es_es", or any custom <locale>.yml you add
```

### Custom translations

Drop a file like `languages/de_de.yml` (or `az_az.yml`, `fr_fr.yml`, …) into
the data folder, copy `en_us.yml` as a template, translate the values, and set
`language:` accordingly. File names are sanitized (`tr-tr`, `TR_TR` →
`tr_tr.yml`); path-traversal characters are rejected.

### Fallbacks

- Missing keys in a custom file fall back to bundled `en_us.yml`.
- A missing/invalid language file falls back to `en_us` entirely.
- Messages never render as raw `null` — unknown keys log a warning and return
  the key itself.
- Console/diagnostic output stays in English; localization covers all
  player/admin-facing command replies, status/diff output, permission
  denials, and update notifications. Strings use legacy `&` color codes —
  Bukkit/Bungee translate them to `§`, Velocity renders them through Adventure.

## Build

Requires JDK 21+ (bytecode targets Java 17).

```bash
./gradlew build
```

Outputs (in each module's `build/libs/`):

| File | Deploy to |
|---|---|
| `McGit-Bukkit-<version>.jar` | `plugins/` on Spigot/Paper |
| `McGit-Velocity-<version>.jar` | `plugins/` on Velocity **3.4/3.5/4.x** |
| `McGit-Bungee-<version>.jar` | `plugins/` on BungeeCord/Waterfall |

> One Velocity jar covers 3.4, 3.5, and 4.x: the adapter only uses API
> signatures verified identical across those versions (Velocity 4.x itself
> requires Java 25 — a Velocity requirement, not a plugin one).

## Architecture

```
core/       platform-agnostic: McGitCore, GitService (JGit), SecretsScrubber,
            IgnoreManager, McGitConfig(Loader), CommandRouter, CommandHelp,
            LanguageManager/Messages, WorldSaver, McGitLogger
bukkit/     Spigot/Paper adapter (plugin.yml, WorldSaver = world.save())
velocity/   Velocity 3.4/3.5/4.x adapter (velocity-plugin.json, SimpleCommand)
bungee/     BungeeCord/Waterfall adapter (plugin.yml, Command)
```

```mermaid
%% Generated by [https://gitdiagram.com/nurankarimbayli/mcgit](https://gitdiagram.com/nurankarimbayli/mcgit)
flowchart TD

subgraph group_platform_adapters["Platform Adapters"]
  node_bukkit_plugin["Bukkit Plugin"]
  node_bungee_plugin["Bungee Plugin"]
  node_velocity_plugin["Velocity Plugin"]
  node_bukkit_command["Bukkit Command<br/>[McGitCommand.java]"]
  node_bungee_command["Bungee Command"]
  node_velocity_command["Velocity Command"]
end

subgraph group_backup_core["Backup Core"]
  node_mcgit_core["McGit Core<br/>[McGitCore.java]"]
  node_debounced_backup["Debounced Backup"]
  node_world_saver["World Saving<br/>[WorldSaver.java]"]
  node_backup_events["Backup Events"]
  node_core_data_types["Core Data Types"]
end

subgraph group_git_engine["Git Engine"]
  node_git_service["Git Service<br/>[GitService.java]"]
  node_ignore_manager["Ignore Manager<br/>[IgnoreManager.java]"]
end

subgraph group_config_localization["Configuration and Localization"]
  node_configuration["Configuration"]
  node_language_manager["Language Manager"]
  node_messages["Localized Messages<br/>[Messages.java]"]
  node_permissions["Permissions"]
end

subgraph group_notifications_reporting["Notifications and Reporting"]
  node_discord_notifier["Discord Notifier"]
  node_update_checker["Update Checker<br/>[UpdateChecker.java]"]
  node_bossbar_manager["BossBar Manager"]
  node_command_router["Command Router<br/>[CommandRouter.java]"]
  node_command_help["Command Help<br/>[CommandHelp.java]"]
  node_report_formatters["Report Formatters"]
end

node_admin_user(("Server Admin"))
node_remote_git[("Remote Git Repository")]
node_discord_webhook(("Discord Webhook"))
node_github_releases(("GitHub Releases"))

node_admin_user -.->|"runs commands"| node_bukkit_command
node_bukkit_plugin -.->|"registers"| node_bukkit_command
node_bungee_plugin -->|"registers"| node_bungee_command
node_velocity_plugin -->|"registers"| node_velocity_command
node_bukkit_plugin -->|"creates core"| node_mcgit_core
node_bungee_plugin -->|"creates core"| node_mcgit_core
node_velocity_plugin -->|"creates core"| node_mcgit_core
node_bukkit_plugin -->|"schedules via"| node_debounced_backup
node_bungee_plugin -->|"schedules via"| node_debounced_backup
node_bukkit_plugin -.->|"saves worlds via"| node_world_saver
node_bukkit_plugin -->|"starts"| node_bossbar_manager
node_bukkit_plugin -->|"registers listener"| node_discord_notifier
node_bungee_plugin -->|"registers listener"| node_discord_notifier
node_bukkit_plugin -->|"reloads via"| node_language_manager
node_bukkit_command -->|"delegates to"| node_mcgit_core
node_bungee_command -->|"delegates to"| node_mcgit_core
node_velocity_command -->|"delegates to"| node_mcgit_core
node_bukkit_command -->|"routes via"| node_command_router
node_bukkit_command -->|"renders via"| node_report_formatters
node_command_router -->|"uses"| node_command_help
node_mcgit_core -->|"calls"| node_git_service
node_git_service -->|"pushes to"| node_remote_git
node_discord_notifier -->|"reads scrubber from"| node_mcgit_core
node_discord_notifier -.->|"posts to"| node_discord_webhook
node_update_checker -.->|"checks"| node_github_releases
node_bossbar_manager -->|"listens to"| node_backup_events
node_language_manager -->|"produces"| node_messages
node_mcgit_core -.->|"queries ignores via"| node_ignore_manager

click node_bukkit_plugin "https://github.com/NuranKarimbayli/McGit/blob/main/bukkit/src/main/java/dev/mcgit/bukkit/McGitBukkitPlugin.java"
click node_bungee_plugin "https://github.com/NuranKarimbayli/McGit/blob/main/bungee/src/main/java/dev/mcgit/bungee/McGitBungeePlugin.java"
click node_velocity_plugin "https://github.com/NuranKarimbayli/McGit/blob/main/velocity/src/main/java/dev/mcgit/velocity/McGitVelocityPlugin.java"
click node_bukkit_command "https://github.com/NuranKarimbayli/McGit/blob/main/bukkit/src/main/java/dev/mcgit/bukkit/McGitCommand.java"
click node_bungee_command "https://github.com/NuranKarimbayli/McGit/blob/main/bungee/src/main/java/dev/mcgit/bungee/McGitBungeeCommand.java"
click node_velocity_command "https://github.com/NuranKarimbayli/McGit/blob/main/velocity/src/main/java/dev/mcgit/velocity/McGitVelocityCommand.java"
click node_mcgit_core "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/McGitCore.java"
click node_debounced_backup "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/DebouncedBackup.java"
click node_world_saver "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/WorldSaver.java"
click node_backup_events "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/BackupListener.java"
click node_core_data_types "https://github.com/NuranKarimbayli/McGit/tree/main/core/src/main/java/dev/mcgit/core"
click node_git_service "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/GitService.java"
click node_ignore_manager "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/IgnoreManager.java"
click node_configuration "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/McGitConfigLoader.java"
click node_language_manager "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/LanguageManager.java"
click node_messages "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/Messages.java"
click node_permissions "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/McGitPermissions.java"
click node_discord_notifier "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/DiscordNotifier.java"
click node_update_checker "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/UpdateChecker.java"
click node_bossbar_manager "https://github.com/NuranKarimbayli/McGit/blob/main/bukkit/src/main/java/dev/mcgit/bukkit/BossBarManager.java"
click node_command_router "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/CommandRouter.java"
click node_command_help "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/CommandHelp.java"
click node_report_formatters "https://github.com/NuranKarimbayli/McGit/blob/main/core/src/main/java/dev/mcgit/core/StatusFormatter.java"

classDef toneNeutral fill:#f8fafc,stroke:#334155,stroke-width:1.5px,color:#0f172a
classDef toneBlue fill:#dbeafe,stroke:#2563eb,stroke-width:1.5px,color:#172554
classDef toneAmber fill:#fef3c7,stroke:#d97706,stroke-width:1.5px,color:#78350f
classDef toneMint fill:#dcfce7,stroke:#16a34a,stroke-width:1.5px,color:#14532d
classDef toneRose fill:#ffe4e6,stroke:#e11d48,stroke-width:1.5px,color:#881337
classDef toneIndigo fill:#e0e7ff,stroke:#4f46e5,stroke-width:1.5px,color:#312e81
classDef toneTeal fill:#ccfbf1,stroke:#0f766e,stroke-width:1.5px,color:#134e4a
class node_bukkit_plugin,node_bungee_plugin,node_velocity_plugin,node_bukkit_command,node_bungee_command,node_velocity_command toneBlue
class node_mcgit_core,node_debounced_backup,node_world_saver,node_backup_events,node_core_data_types,node_remote_git toneAmber
class node_git_service,node_ignore_manager,node_admin_user,node_discord_webhook toneMint
class node_configuration,node_language_manager,node_messages,node_permissions toneRose
class node_discord_notifier,node_update_checker,node_bossbar_manager,node_command_router,node_command_help,node_report_formatters,node_github_releases toneIndigo
```

Threading: all JGit I/O runs on a single daemon thread (`mcgit-git`); adapters
never touch git on the main thread. Reentrancy is guarded — a second
`/mcgit backup` while one runs returns `ALREADY_RUNNING`.

## Testing

```bash
./gradlew :core:test
```

Core tests cover scrubbing, ignore generation, commit/push against local bare
repos (`file://`), nothing-to-commit detection, commit history,
non-fast-forward recovery, command routing/tab-completion, localization
loading/fallback, and update-checker logic. Real-server smoke tests
(Paper/Velocity/Waterfall + GitHub) are the remaining manual verification step.

## Smoke test checklist (~5 min)

Verifies the plugin end-to-end on a real server before production use.

1. **Build & deploy** — `./gradlew :bukkit:build`, copy
   `bukkit/build/libs/McGit-Bukkit-<version>.jar` into a test Paper/Spigot
   server's `plugins/` folder, start it. Confirm `McGit enabled` in console
   and that `plugins/McGit/mcgit.yml` was generated.
2. **Create the GitHub repo** — new *private* repo, e.g. `mcgit-backups`.
   Create a **fine-grained PAT**: Repository access → only that repo,
   Permissions → **Contents: Read and write**. Copy the token.
3. **Configure** — edit `plugins/McGit/mcgit.yml`:
   `repo.url: "https://github.com/<you>/mcgit-backups.git"`,
   `repo.branch: "servers/test"`. Paste the PAT into
   `plugins/McGit/token.local` (created automatically — or set env
   `MCGIT_GITHUB_TOKEN`; a legacy root `token.local` also works).
4. **Backup** — run `mcgit backup` in console. Expect
   `Backup complete — pushed`. Check the GitHub repo: branch
   `servers/test` should contain `server.properties`, `bukkit.yml`,
   `plugins/McGit/mcgit.yml`, `.gitignore` — and **no** `world/` files.
5. **Verify commands** — `mcgit status` (branch/HEAD/remote),
   `mcgit log` (commit listed), `mcgit commit -m "smoke test"` → new commit
   with your message appears in `mcgit log` and on GitHub. Then `mcgit backup`
   again → `Nothing to commit.`

Repeat with `velocity/build/libs/McGit-Velocity-<version>.jar` on a Velocity
3.4/3.5/4.x proxy and `bungee/build/libs/McGit-Bungee-<version>.jar` on Waterfall —
same steps, proxy root instead of server root.

## Contributing

- Build and test: `./gradlew build` / `./gradlew :core:test` (JUnit 5).
- Bytecode targets Java 17 (`options.release = 17`); compile against the
  newest API your module supports — `paper-api:1.20.4` for Bukkit,
  `velocity-api:3.4.0` for Velocity.
- All user-facing strings must go through `messages().t(key, ...)` — add new
  keys to `core/src/main/resources/languages/en_us.yml` **and** `ru_ru.yml` /
  `tr_tr.yml` / `es_es.yml`; missing keys fall back to `en_us` automatically.
- New subcommands start in `core`'s `CommandRouter` — adapters translate the
  `Route` result; keep tab-completion hierarchical.
- See `AGENTS.md` for module layout, threading invariants, and release
  checklist.
