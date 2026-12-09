# Upgrading

McGit follows `0.x` versioning — every release is backward compatible, so
upgrading is normally just swapping the jar and restarting.

## From any 0.3.x release

- **No migration steps.** New `mcgit.yml` keys all ship with defaults; your
  existing config keeps working untouched.
- **`secrets.local.yml` deep-merges over `mcgit.yml`.** If you want
  machine-specific values (per-server remotes, token paths, extra secret
  patterns) that shouldn't live in the shared config, move them there.
- **Token resolution is layered:** `MCGIT_GITHUB_TOKEN` env var →
  `token.local` in the plugin data dir (auto-created on first run since
  v0.3.15) → legacy `token.local` in the server root. Empty files are
  skipped, so leaving the auto-created file empty is fine when you use the
  env var.
- **The `.gitignore` managed block self-heals.** Don't hand-edit between
  its markers — McGit rewrites that section on load to keep `token.local`,
  `secrets.local.yml`, `config.local.yml`, `backups/`, worlds, plugin jars,
  and logs excluded at any depth.
- **Language files are never overwritten.** `languages/<locale>.yml` files
  you edited stay as-is; missing keys fall back to `en_us`.
- **Aliases and permissions are code-driven.** If you granted `mcgit.*`
  nodes via a permissions plugin, nothing changes — `mcgit.admin` still
  implies every node.

## From ≤ 0.3.0

- `git.auto-backup-mode` defaults to `debounced` — backups now fire only
  after your changes settle (with a max-wait flush), instead of on a fixed
  timer. Tune `debounce-settle-minutes` / `auto-backup-interval-minutes` in
  `mcgit.yml`, or set the mode back to `interval` for the old behavior.
- `/mcgit backup` now accepts multiple space-separated paths in addition to
  the single-path form.
- `secrets.local.yml` and `config.template.yml` appear next to `mcgit.yml`
  on first run after upgrading — both are gitignored.

## Security note for RAW-mode users

Secret scrubbing only protects **new** commits — values already in git
history remain there forever. If you ever ran `secrets.mode: raw` (or an
old version without scrubbing) against a repo that wasn't fully private,
rotate every credential that may have been committed.
