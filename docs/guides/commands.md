# Commands & aliases

Every platform exposes the same `/mcgit` command tree. Commands run synchronously where safe and return quickly; heavy git work happens on McGit's background thread.

## Command reference

| Command | Permission | Description |
| ------- | ---------- | ----------- |
| `/mcgit backup [path] [--dry-run]` | `mcgit.backup` | Commit pending changes now. With a path (or several space-separated paths), commits only those files/directories. `--dry-run` previews what would change — files, line counts, masked secrets — without committing or pushing. |
| `/mcgit commit [-m] "message" [--dry-run]` | `mcgit.backup` | Backup with a custom commit message (`-m "..."`, unquoted words, or a plain quoted string). Without `-m`, uses `git.commit-message`. `--dry-run` previews instead of committing. |
| `/mcgit status` | `mcgit.status` | Show branch, HEAD, worktree state, remote, unpushed commits, last push time, and `.git` size. |
| `/mcgit diff` | `mcgit.diff` | Dry-run preview of pending changes — added/removed line counts per file, secrets masked. Touches nothing. |
| `/mcgit ignores [path]` | `mcgit.ignores` | List paths ignored by `.gitignore`/`info/exclude`. Bare form shows all ignored paths; a path argument scopes the listing (or reports the path itself when ignored). Ignored dirs are collapsed to one `dir/` line. |
| `/mcgit log [n]` | `mcgit.status` | Show the last `n` commits (default 10, clamped to 50). |
| `/mcgit last` | `mcgit.status` | Show the most recent commit details. |
| `/mcgit tag <name>` | `mcgit.tag` | Create a lightweight recovery-point tag on HEAD. |
| `/mcgit tree tag <name>` / `/mcgit tree restore <ref>` | `mcgit.tag` / `mcgit.restore` | Grouped form of tag/restore. Bare `/mcgit tree` shows group help. |
| `/mcgit restore <ref>` | `mcgit.restore` | Extract a tag/commit into `backups/restore-<timestamp>/` — never overwrites live files. Old restore dirs are pruned automatically (`restore.max-dirs` in `mcgit.yml`, default 10). |
| `/mcgit doctor` | `mcgit.doctor` | Repository health audit (see [Repository doctor](doctor.md)). |
| `/mcgit dashboard` | `mcgit.dashboard` | Multi-server status (see [Multi-server dashboard](dashboard.md)). |
| `/mcgit lang [locale]` | `mcgit.lang` | Switch UI language — writes `language:` into `mcgit.yml` (or `secrets.local.yml` when it owns the key) and applies immediately, no reload needed. Bare `/mcgit lang` shows the active language and available `languages/*.yml` files. |
| `/mcgit reload` | `mcgit.reload` | Reload `mcgit.yml`, language, BossBar and Discord config. |
| `/mcgit help` | `mcgit.use` | Localized help text. |

`/mcgit tag` and `/mcgit restore` still work as shorthands alongside the grouped `/mcgit tree …` form.

## Aliases

`/git` and `/mg` work out of the box on every platform. Customize or disable them in `mcgit.yml`:

```yaml
commands:
  aliases: ["git", "mg", "backup"]   # [] disables all aliases; /mcgit always works
```

Names must match `[a-z0-9_-]`, max 16 chars, and can't be `mcgit`. All aliases share identical routing, permissions, and hierarchical tab-completion.

## Tab completion

Completion is hierarchical — it only suggests valid next tokens at each depth:

* `/mcgit <TAB>` → top-level subcommands (permission-filtered).
* `/mcgit tree <TAB>` → only `tag` / `restore`.
* `/mcgit backup <TAB>` / `/mcgit ignores <TAB>` → real directories/files under the server root (multi-level).
* `/mcgit lang <TAB>` → locales from `languages/*.yml`, scanned live (new custom files appear without restart).
* Argument positions complete nothing.

## Permissions

| Node | Grants |
| ---- | ------ |
| `mcgit.use` | Run `/mcgit` at all |
| `mcgit.backup` | `backup`, `commit` |
| `mcgit.status` | `status`, `log`, `last` |
| `mcgit.diff` | `diff` |
| `mcgit.ignores` | `ignores` |
| `mcgit.tag` | `tag`, `tree tag` |
| `mcgit.restore` | `restore`, `tree restore` |
| `mcgit.doctor` | `doctor` |
| `mcgit.dashboard` | `dashboard` |
| `mcgit.lang` | `lang` |
| `mcgit.reload` | `reload` |
| `mcgit.admin` | Implies all of the above |
| `mcgit.update.notify` | Update-available notifications |

On Bukkit these are declared in `plugin.yml` (`default: op`); on Velocity/BungeeCord the adapter checks `hasPermission` per node.

## `/mcgit status` output

`status` runs its git inspection on McGit's background thread, so it never causes tick lag. A typical reply:

```
Branch: servers/prod
HEAD: abc1234 baseline
Worktree: clean
Remote: configured
Unpushed commits: 2
Last push: 5m ago (2026-12-03 08:50)
Repository (.git) size: 12.4 MB
```

Notes:

* **Unpushed commits** counts local commits not reachable from `origin/<branch>`. When no upstream tracking ref exists yet it shows `no upstream` instead of `0`.
* **Last push** combines the in-memory record of pushes this session with the upstream ref's reflog/file timestamps, rendered as a relative age plus absolute local time. Shows `never` when nothing is known.
* **Repository size** is the total size of the `.git` directory.
* Detached HEAD shows `(none)` for the branch; an uninitialized repo shows a single "no repository yet" line.
