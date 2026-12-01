# mcgit.yml reference

`mcgit.yml` is the main configuration file, created on first run in the plugin data folder. `config.template.yml` (extracted alongside it, never overwritten) contains the same options fully commented as a reference.

For secrets and per-machine overrides see [Secrets & local overrides](/configuration/secrets.md).

## Top level

```yaml
language: "en_us"        # UI language — see Localization
```

## repo

```yaml
repo:
  url: "https://github.com/you/mcgit-backups.git"  # any Git remote (HTTPS)
  branch: "servers/lobby"                          # this server's branch
```

## git

```yaml
git:
  author-name: "McGit"
  author-email: "mcgit@localhost"
  commit-message: "mcgit backup {timestamp}"   # {timestamp} replaced at commit time
  auto-push: true        # push after each commit; false = local commits only
  backup-on-shutdown: true  # final backup on /stop (bounded ~12s wait)
  auto-backup-mode: "debounced"   # debounced | interval — see Auto-backup guide
  auto-backup-interval-minutes: 60  # interval period / debounced max-wait; 0 disables
  debounce-settle-minutes: 15      # quiet period before debounced backup fires
  debounce-check-minutes: 5        # change-poll frequency
  credential-username: "x-access-token"  # any non-empty value works for PATs
```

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

McGit maintains a managed `.gitignore` block in your server root — worlds, plugin jars, `token.local`, `backups/`, runtime files, and `extra-patterns` are covered. Ignored files already tracked are automatically untracked on the next full commit.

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

See [Multi-server dashboard](/guides/dashboard.md).

## update-check

```yaml
update-check:
  enabled: true
  check-interval-hours: 24   # 0 = check once at startup only
  notify-players: true       # announce to permitted online players
  notify-on-join: true       # tell permitted players on join
```

Checks GitHub Releases asynchronously; permission `mcgit.update.notify`.
