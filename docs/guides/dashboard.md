# Multi-server dashboard

`/mcgit dashboard` gives you at-a-glance backup status across your network. McGit uses the **single-repo-per-network** layout — every backend commits to its own branch (`servers/lobby`, `servers/survival`, …) in one shared repository — so the dashboard just reads each branch's tip commit.

Permission: `mcgit.dashboard`.

## Configuration

```yaml
dashboard:
  nodes:
    - name: "lobby"
      branch: "servers/lobby"
    - name: "survival"
      branch: "servers/survival"
    - name: "proxy"
      branch: "servers/proxy"
```

* A plain string also works — `"servers/lobby"` derives the display name from the last path segment.
* The **local server is always listed first**; configured nodes follow.
* On each invocation McGit does a single best-effort `git fetch` limited to exactly the branches it displays, then resolves each branch tip (prefers `origin/<branch>`, falls back to the local ref).

## Output

```
McGit — network backup status:
  lobby (servers/lobby) [this server] — a1b2c3d 2026-01-02 14:30 nightly configs
  survival (servers/survival) — d4e5f6a 2026-01-02 14:15 auto backup
  proxy (servers/proxy) — no commits yet
Tips are read from the shared repo — run mcgit backup on each node to refresh.
```

Each line shows node name, branch, an optional `[this server]` tag on the local node, then either the tip's short SHA + timestamp + commit message, or `no commits yet` for empty branches.

## Scope of 0.3.x

This is the **foundation**: aggregation of last-backup state per node. Richer per-node fields (pending changes, repo health, uptime) are planned for `0.3.x+` — the `DashboardNode`/`DashboardFormatter` core types are designed to grow without adapter changes.

## Tips

* Keep `repo.branch` conventions consistent (`servers/<name>`) so dashboard entries are predictable.
* If a node shows a stale tip, its server may be down or its push failing — check that node's console and `/mcgit doctor`.
* The fetch is best-effort: offline remotes still render from local refs with a console warning.
