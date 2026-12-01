# Repository doctor

`/mcgit doctor` runs a read-only health audit of the backup repository and prints a multi-line report. Permission: `mcgit.doctor`.

## What it reports

The report opens with a header, then `.git` directory size, current branch, remote state, unpushed-commit count, and a large-files section.

### `.git` directory size

Total size of the repository's `.git` directory — objects, packs, refs. Useful for spotting unbounded history growth on long-lived servers.

### Large tracked files

Files over **50 MB** that could actually reach the repository, sorted by size descending (max 20 shown):

* Files **over GitHub's 100 MB hard push limit** get a `⚠ over GitHub's 100 MB push limit` flag — pushing them will be rejected, so remove or exclude them first.
* Files covered by `.gitignore` (plugin jars when `track-plugin-jars: false`, logs, `token.local`, …) are **not** reported — they can never be committed.
* `world*/` directories are always skipped.

### Unpushed commits

Commits on the current branch not yet on `origin/<branch>`:

* A number means that many local commits are waiting to push — check connectivity/token if it keeps growing.
* `unknown` means no upstream tracking ref exists yet (fresh repo, or remote never fetched) — shown with the branch name, not an error.
* `0` means local and remote are in sync.

## Example output

```
Repository health:
.git directory size: 182.4 MB
Branch: servers/lobby
Remote: configured
Unpushed commits: 3
Large tracked files (>50 MB):
  world-export.zip — 187.3 MB ⚠ over GitHub's 100 MB push limit
  plugins/backup.jar — 54.1 MB
```

(Actual output follows your configured `language` and uses that locale's wording.)

## Tips

* Run it after enabling backups on a new server, and periodically on busy networks.
* If a large file is reported, either delete it, add a pattern to `ignore.extra-patterns`, or set the relevant `ignore.track-*` toggle — then commit the change.
* Doctor never modifies the repository or the worktree.
