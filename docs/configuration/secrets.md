# Secrets & local overrides

McGit keeps credentials out of version control and gives you a clean way to hold per-machine secrets.

## Token resolution

Push/pull credentials resolve in this order (`token.*` in `mcgit.yml`):

1. **Environment variable** — `token.env-var` (default `MCGIT_GITHUB_TOKEN`).
2. **Local file** — `token.file` (default `token.local`), a gitignored file in the server root containing just the token.

```yaml
token:
  env-var: "MCGIT_GITHUB_TOKEN"
  file: "token.local"
```

`token.local` is covered by McGit's managed `.gitignore` block — it can never be committed. HTTPS auth uses `git.credential-username` (default `x-access-token`, correct for GitHub PATs).

## Secret scrubbing in commits

With `secrets.mode: strict` (default), committed blobs have values of secret-looking keys redacted (`password: hunter2` → `password: ********`) **without touching the files on disk**. Detection covers common key names (`password`, `token`, `api-key`, `secret`, …) plus `secrets.extra-key-patterns`. `secrets.local.yml` itself is gitignored, so real secrets can live there safely.

`/mcgit diff` and `/mcgit backup --dry-run` apply the same scrubbing — previews never leak secrets either, and both report how many values were masked. Every commit also logs a `Secret scrubber redacted N value(s)` line to the console when masking occurred, so you can see at a glance when sensitive fields were caught.

> **Git history is forever.** Scrubbing only rewrites what is committed *from now on*. Secrets committed before STRICT mode was enabled (or under `secrets.mode: raw`) remain readable in the repository's history forever — no amount of scrubbing removes them retroactively. If a credential ever reached a commit, **rotate it** and consider rewriting history (`git filter-repo`) or deleting and re-creating the repo.

> **`secrets.mode: raw` is dangerous.** The plugin warns at startup and on every `/mcgit reload` when raw mode is active, because file contents — including anything a plugin wrote to disk — are committed verbatim. Only use it for private repositories you fully trust.

## config.template.yml

Extracted next to `mcgit.yml` on first run (never overwritten): a fully-commented reference of every option. Use it as documentation; your live `mcgit.yml` is what the plugin reads.

## secrets.local.yml

A sibling file deep-merged **over** `mcgit.yml` at load time — local values win. Typical use: per-machine tokens, different `repo.branch` on a test box, or disabling auto-push on one node.

```yaml
# secrets.local.yml (gitignored — never committed)
repo:
  branch: "servers/test-box"
token:
  env-var: "MCGIT_GITHUB_TOKEN"
git:
  auto-push: false
```

* Deep merge: nested maps merge key-by-key; scalars and lists replace.
* `/mcgit reload` re-applies the overlay.
* Both `secrets.local.yml` and `token.local` are added to `.gitignore` automatically via the managed block.

## .gitignore best practices

McGit maintains a marked block in the server-root `.gitignore` (between `# >>> mcgit managed >>>` and `# <<< mcgit managed <<<`), covering worlds, runtime artifacts (`/*.jar`, `libraries/`, `versions/`, `logs/`, `*.log`, `session.lock`, `*.lck`, …), `backups/`, `token.local`, `config.local.yml`, `secrets.local.yml`, plugin jars, and your `ignore.extra-patterns`:

```
# >>> mcgit managed >>>
world*/
/*.jar
libraries/
versions/
.paper/
forwarding.secret
logs/
backups/
cache/
crash-reports/
*.log
session.lock
*.lck
token.local
config.local.yml
secrets.local.yml
plugins/**/*.jar
# <<< mcgit managed <<<
```

* Edit `ignore.extra-patterns` in `mcgit.yml` rather than hand-editing the managed block — your custom lines survive reloads.
* Never commit real tokens; use env vars, `token.local`, or `secrets.local.yml`.
* If you self-host the repo privately and want verbatim contents, `secrets.mode: raw` exists — but prefer `strict`.
