# Path-scoped backup

`/mcgit backup <path>` commits **only** the given file or directory subtree instead of the whole server root — perfect for frequently-edited plugin configs:

```
/mcgit backup plugins/Essentials
/mcgit backup bukkit.yml
/mcgit backup plugins/WorldEdit/config.yml
```

The scoped commit uses a git pathspec: only matching paths are staged, scrubbed, and committed. Out-of-scope changes stay pending for the next full backup — and cannot leak into the scoped commit (index passes are scope-aware).

## Path rules

Paths are resolved relative to the server root and validated before any git work:

* Forward slashes (`plugins/Essentials`); backslashes are normalized.
* Leading `/` is stripped; `.` / `..` segments, empty segments, and `~` are rejected.
* `.git` is rejected at **any** depth (e.g. `plugins/x/.git/config`).
* Git pathspec magic characters `* ? [ :` are rejected.
* The path must exist on disk — files and directories both work.

Invalid paths fail fast with `FAILED` and never touch the repository.

## Behavior notes

* Deletions inside the scope are staged correctly (a deleted file under `plugins/Essentials/` is recorded as removed).
* Secret scrubbing and `.gitignore` rules apply inside the scope exactly as for full backups.
* Stats in the result (`/mcgit status`, Discord embed) reflect the scoped diff.
* Tab-completion suggests real directories and files at every depth.

## Examples

```
# Snapshot just one plugin's config folder
/mcgit backup plugins/Essentials

# Single file works too
/mcgit backup bukkit.yml
```

> `/mcgit commit` always covers the full tree — use `backup <path>` for scoped snapshots.

## Multiple paths

Several space-separated paths commit together in one commit:

```
/mcgit backup plugins/Essentials plugins/LuckPerms
/mcgit backup plugins/Essentials server.properties plugins/LuckPerms
```

Each path is validated independently; if a single directory literally named `a b` exists, the joined form still wins for backwards compatibility.
