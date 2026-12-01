# BossBar & Discord

Optional per-platform extras for backup visibility. Both configs live in the plugin data folder and are re-created with commented defaults on first run; `/mcgit reload` re-reads them.

## bossbar.yml (Bukkit only)

Shows backup progress as a BossBar to selected players while a backup runs, with per-phase titles/colors and optional sounds.

```yaml
enabled: true

# Who sees the bar: ops | all | permission
audience: ops
# Only used when audience: permission
notify-permission: "mcgit.notify"

# Seconds the finished (green/red) bar stays before hiding.
hide-delay-seconds: 5
# Smoothly animate progress toward each stage instead of jumping.
animate: true

stages:
  # Keys map to backup phases; colors: BLUE GREEN RED YELLOW PINK PURPLE WHITE
  # styles: SOLID SEGMENTED_6 SEGMENTED_10 SEGMENTED_12 SEGMENTED_20
  saving-worlds:
    title: "&bMcGit &7— &fSaving worlds…  &8{elapsed}s"
    color: "YELLOW"
    style: "SEGMENTED_10"
  staging:
    title: "&bMcGit &7— &fStaging & scrubbing…  &8{elapsed}s"
    color: "BLUE"
    style: "SEGMENTED_10"
  committing:
    title: "&bMcGit &7— &fCommitting…  &8{elapsed}s"
    color: "BLUE"
    style: "SEGMENTED_10"
  pushing:
    title: "&bMcGit &7— &fPushing to GitHub…  &8{elapsed}s"
    color: "PURPLE"
    style: "SEGMENTED_10"
  completed:
    title: "&bMcGit &7— &aBackup complete &8({commit})&7 — &f{branch}"
    color: "GREEN"
    style: "SOLID"
  failed:
    title: "&bMcGit &7— &cBackup failed &8— &f{stage}"
    color: "RED"
    style: "SOLID"

# Sound names are Bukkit Sound enum names (e.g. BLOCK_NOTE_BLOCK_PLING).
# Invalid/empty names are silently ignored. volume 0-1, pitch 0-2.
sounds:
  on-start:
    sound: "BLOCK_NOTE_BLOCK_PLING"
    volume: 0.6
    pitch: 1.2
  on-push:
    sound: "BLOCK_NOTE_BLOCK_BIT"
    volume: 0.5
    pitch: 1.4
  on-success:
    sound: "ENTITY_PLAYER_LEVELUP"
    volume: 0.7
    pitch: 1.0
  on-error:
    sound: "ENTITY_VILLAGER_NO"
    volume: 0.8
    pitch: 0.8
```

Placeholders: `{stage}` `{progress}` `{branch}` `{commit}` `{elapsed}` `{duration}`.

Invalid colors/styles/audiences fall back to safe defaults — a typo can never break backups. Velocity and BungeeCord never register the listener (safe no-op).

## discord.yml (all platforms)

Posts a rich embed to a Discord webhook after each backup — disabled by default.

```yaml
enabled: true

# Discord webhook URL — literal https://discord.com/api/webhooks/... or
# an env-var reference like "${MCGIT_DISCORD_WEBHOOK}".
webhook-url: ""

# Optional sender overrides shown in Discord.
username: "McGit"
avatar-url: ""

# Which backup outcomes send a message.
notify-on-success: true
notify-on-failure: true
notify-on-no-changes: false
# Set false to skip notifications for the shutdown backup.
notify-on-shutdown-backup: true

# Optional mention prepended to failure messages, e.g. "<@&123456789>" (role)
# or "<@123456789>" (user). Leave empty for none.
failure-mention: ""

# Embed templates — success and failure sections each support:
#   title, description, color ("#RRGGBB" hex or decimal),
#   thumbnail-url, footer-text, footer-icon-url, timestamp, fields[]
# Placeholders: {server} {platform} {branch} {commit} {short-commit}
#   {files-changed} {insertions} {deletions} {pushed} {duration}
#   {trigger} {error} {timestamp}
success:
  title: "Backup complete — {server}"
  description: "**{files-changed}** file(s) changed on `{branch}`."
  color: "#2ECC71"
  thumbnail-url: ""
  footer-text: "McGit • {short-commit}"
  footer-icon-url: ""
  timestamp: true
  fields:
    - name: "Commit"
      value: "`{commit}`"
      inline: true
    - name: "Pushed"
      value: "{pushed}"
      inline: true
    - name: "Changes"
      value: "+{insertions} / -{deletions}"
      inline: true
    - name: "Duration"
      value: "{duration}"
      inline: true
```

* Only `https://` URLs are sent; POSTs run on a dedicated daemon thread with 5 s timeouts and never block the server.
* Rendered embed text passes through `SecretsScrubber.scrubFreeText` — webhook messages can't leak secrets.
* `close()` flushes pending notifications (~3 s) on shutdown.

> Keep webhook URLs out of public repos — use `${ENV_VAR}` or rely on `secrets.local.yml` for per-machine values.
