# Debounced auto-backup

Fixed-interval backups commit whatever happens to be on disk when the timer fires — including half-edited files — or create empty commits when nothing changed. McGit's default **debounced** mode waits until changes *settle* before committing.

## How it works

```
change detected ──► quiet for N minutes ──► backup fires
       ▲                                    │
       └──── any new change resets the window┘
              (max-wait flush caps the delay)
```

* The worktree is polled every `debounce-check-minutes` via a cheap change signature (no full git status).
* A backup fires after `debounce-settle-minutes` of quiet — no changes detected in that window.
* `auto-backup-interval-minutes` acts as a **max-wait safety flush**: a backup is forced at most that long after changes first appear, even if files keep changing.
* Clean trees never produce commits; manual backups (`/mcgit backup`, `/mcgit commit`) reset the quiet window.
* All secret scrubbing, gitignore rules, and push recovery apply exactly as for manual backups.

## Configuration

```yaml
git:
  auto-backup-mode: "debounced"        # or "interval" for the legacy timer
  auto-backup-interval-minutes: 60     # interval mode: period; debounced: max-wait (0 disables auto-backup)
  debounce-settle-minutes: 15          # quiet period before firing
  debounce-check-minutes: 5            # poll frequency
```

### Recommended starting points

| Server type | `debounce-settle-minutes` | `auto-backup-interval-minutes` |
| ----------- | ------------------------- | ------------------------------ |
| Small / low churn | 10–15 | 60 |
| Busy survival | 15–30 | 120 |
| Proxy-only config | 15 | 60 |

## Interval mode (legacy)

```yaml
git:
  auto-backup-mode: "interval"
  auto-backup-interval-minutes: 30
```

Fires unconditionally every N minutes — `NOTHING_TO_COMMIT` results are skipped cleanly, but you can still catch files mid-edit. Kept for compatibility; debounced is the default since v0.3.0.

## Related

* [Path-scoped backup](/guides/scoped-backup.md) — combine with manual scoped commits.
* [mcgit.yml reference](/configuration/mcgit-yml.md) — all `git.*` keys.
