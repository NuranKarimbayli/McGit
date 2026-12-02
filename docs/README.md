# McGit

McGit backs up your Minecraft server's configuration, plugins' configs, and scripts into a **Git repository** — one branch per server — with automatic commits, safe restores, secret redaction, and multi-server visibility.

It runs on **Bukkit/Spigot/Paper/Folia**, **Velocity**, and **BungeeCord/Waterfall**, sharing one platform-agnostic core (`core/`) with thin adapters per platform.

## What it does

* Commits your server files to Git on a schedule you control — debounced (recommended) or fixed-interval.
* Redacts secrets (tokens, passwords, API keys) inside committed files automatically.
* Lets you inspect pending changes with `/mcgit diff` before committing.
* Creates recovery points with `/mcgit tag` and restores them safely into a staging folder.
* Reports repository health (`.git` size, oversized files, unpushed commits) via `/mcgit doctor`.
* Shows last-backup status across your whole network via `/mcgit dashboard`.

## How it works

```
server files ──► JGit commit (secrets scrubbed) ──► push to your Git host
```

McGit manages a real `.git` repository inside your server directory. Everything it commits respects `.gitignore` rules — worlds and plugin jars are excluded by default. You can point it at any Git remote (GitHub, GitLab, a self-hosted server); pushing uses a personal access token stored outside version control.

## Requirements

| Requirement | Version |
| ----------- | ------- |
| Java        | 17+     |
| Minecraft   | 1.20+ (Bukkit `api-version: '1.20'`) |
| Proxy       | Velocity 3.4/3.5/4.x or BungeeCord/Waterfall (Java 17+; Velocity 4.x itself needs Java 25) |

## Next steps

* [Installation](getting-started/installation.md) — pick your platform and drop in the jar.
* [Commands & aliases](guides/commands.md) — the full `/mcgit` command reference.
* [mcgit.yml reference](configuration/mcgit-yml.md) — every configuration option.
