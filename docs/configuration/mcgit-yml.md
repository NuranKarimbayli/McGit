# mcgit.yml reference

`mcgit.yml` is the main configuration file, created on first run in the plugin data folder. `config.template.yml` (extracted alongside it, never overwritten) contains the same options fully commented as a reference.

For secrets and per-machine overrides see [Secrets & local overrides](secrets.md).

## Top level

```yaml
language: "en_us"        # UI language — see Localization
```

## repo

```yaml
repo:
  url: "https://github.com/you/mcgit-backups.git"  # any Git remote — https://, ssh://, git://, file://
  branch: "servers/lobby"                          # this server's branch
```

## git

```yaml
git:
  author-name: "McGit"
  author-email: "mcgit@localhost"
  commit-message: "mcgit backup {branch} @ {hostname} — {timestamp}"
  auto-push: true        # push after each commit; false = local commits only
  backup-on-shutdown: true  # final backup on /stop (bounded ~12s wait)
  auto-backup-mode: "debounced"   # debounced | interval — see Auto-backup guide
  auto-backup-interval-minutes: 60  # interval period / debounced max-wait; 0 disables
  debounce-settle-minutes: 15      # quiet period before debounced backup fires
  debounce-check-minutes: 5        # change-poll frequency
  credential-username: "x-access-token"  # any non-empty value works for PATs
```

`commit-message` is a template resolved at commit time for manual, debounced,
and scheduled backups alike. Placeholders:

| Placeholder | Value |
| ----------- | ----- |
| `{timestamp}` | `yyyy-MM-dd HH:mm:ss` at commit time |
| `{date}` / `{time}` | `yyyy-MM-dd` / `HH:mm:ss` |
| `{branch}` | Active git branch (e.g. `servers/survival`) |
| `{hostname}` / `{server}` | Machine or proxy hostname (`unknown` if unresolvable) |
| `{worlds-count}` | Loaded world count on Bukkit servers; `n/a` on proxies |
| `{platform}` | `bukkit`, `velocity`, or `bungee` |

A blank or missing value falls back to `"mcgit backup {timestamp}"`. Values
are sanitized (control characters stripped) so they can't break the commit
message. `/mcgit commit -m "msg"` bypasses the template entirely, and
`secrets.local.yml` can override `commit-message` per server.

## token

```yaml
token:
  env-var: "MCGIT_GITHUB_TOKEN"  # environment variable checked first
  file: "token.local"            # filename resolved in the plugin data dir
                                # (plugins/McGit/ on Bukkit/Bungee,
                                # plugins/mcgit/ on Velocity — auto-created
                                # empty on first run), then the legacy
                                # server-root copy as fallback
```

See [Secrets & local overrides](secrets.md) for the full resolution order.

## secrets

```yaml
secrets:
  mode: strict          # strict = redact secret-looking keys in committed blobs
                        # raw    = verbatim contents (private repos only)
  extra-key-patterns: []  # extra regex fragments, e.g. "discord\\.gg"
```

## ignore

```yaml
ignore:
  track-worlds: false        # commit world*/ dirs (not recommended)
  track-plugin-jars: false   # commit plugin .jar binaries
  extra-patterns: []         # more .gitignore patterns, e.g. "plugins/WorldEdit/history/"
```

McGit maintains a managed `.gitignore` block in your server root — worlds, plugin jars, `token.local` (plugin dir **and** server root via `**/token.local`), `backups/`, runtime files, and `extra-patterns` are covered. Ignored files already tracked are automatically untracked on the next full commit.

## commands

```yaml
commands:
  aliases: ["git", "mg"]   # extra /mcgit aliases ([] disables; /mcgit always works)
```

## errors

```yaml
errors:
  sound-enabled: true
  sound: "ENTITY_VILLAGER_NO"   # Bukkit Sound enum name
  volume: 1.0
  pitch: 1.0
```

Bukkit/Paper only — proxies no-op.

## dashboard

```yaml
dashboard:
  nodes:
    - name: "lobby"
      branch: "servers/lobby"
    # or plain strings: nodes: ["servers/lobby", "servers/survival"]
```

See [Multi-server dashboard](../guides/dashboard.md).

## update-check

```yaml
update-check:
  enabled: true
  check-interval-hours: 24   # 0 = check once at startup only
  notify-players: true       # announce to permitted online players
  notify-on-join: true       # tell permitted players on join
```

Checks GitHub Releases asynchronously; permission `mcgit.update.notify`.

## restore

```yaml
restore:
  max-dirs: 10   # backups/restore-* dirs kept; oldest pruned after each restore. 0 disables.
```

## Startup & reload validation

On startup and every `/mcgit reload`, McGit validates the loaded config and reports non-fatal problems — missing or unsupported `repo.url`, credentials embedded in the URL, shared default branch names (`main`/`master`/`default`/`servers/default`), invalid branch names, missing language files, `secrets.mode: raw`, and unrecognized enum values (`secrets.mode` other than `strict`/`raw`, `git.auto-backup-mode` other than `debounced`/`interval` — the loader falls back to the safe default and warns). Warnings go to the console in English and, for `/mcgit reload`, as localized chat lines to the issuer (`config.warn.*` keys).

Separately, `/mcgit backup`/`commit` run a pre-flight check: an unsupported `repo.url` scheme or an invalid `repo.branch` name fails the backup **before** any world save or git work, with a clear message. None of the warnings stop the plugin — they exist so misconfigurations surface immediately instead of failing later at backup time.
