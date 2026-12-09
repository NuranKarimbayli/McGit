# Platforms & compatibility

McGit is a Gradle multi-module project: a shared `core` module plus one thin adapter per platform. All adapters expose the same `/mcgit` command surface and behavior — only platform-specific extras differ.

## Compatibility matrix

| Platform | Deploy target | Java | Minecraft | Extras |
| -------- | ------------- | ---- | --------- | ------ |
| **Core** | library | 17+ | — | shared logic: git, config, localization |
| **Bukkit / Spigot / Paper / Purpur / Folia** | `plugins/` | 17+ | 1.20+ | BossBar progress, error sounds, world save, alias registration |
| **Velocity** | `plugins/` | 17+ | proxy | MiniMessage replies, `PostLoginEvent` update notices |
| **BungeeCord / Waterfall** | `plugins/` | 17+ | proxy | `TaskScheduler` replies, `PostLoginEvent` update notices |

## Bukkit-family notes

* `plugin.yml` declares `api-version: '1.20'` — the plugin cannot load on servers older than 1.20.
* Custom command aliases (`/git`, `/mg`, your own) are registered through CraftBukkit's command map via reflection; on exotic forks that lack it, aliases degrade gracefully to `/mcgit` with a console warning.
* BossBar progress and error sounds are Bukkit-only — proxies have no player sound/BossBar API and no-op safely.
* **Folia** is supported: `plugin.yml` declares `folia-supported: true`, and all scheduling goes through a `Sync` helper that routes timers and command-map work to Folia's global region scheduler while player-bound sends/sounds use each entity's region scheduler. Folia has no globally consistent world-save moment (`World#save()` requires a ticking region thread), so the pre-backup world/player flush is skipped there — Folia persists chunks continuously and `world*/` is gitignored by default anyway. On Spigot (no Folia API) it transparently falls back to the classic Bukkit scheduler.

## Velocity notes

* Built against `velocity-api:3.4.0` (Java 17 bytecode) and verified to run on Velocity **3.4, 3.5, and 4.x** — the adapter only uses API signatures identical across those versions. Velocity 4.x itself requires Java 25 (a Velocity requirement, not a plugin one).
* `org.slf4j` is intentionally not bundled/relocated — Velocity injects it.
* **Permissions:** Velocity has no `plugin.yml` defaults — every node (`mcgit.use`, `mcgit.backup`, `mcgit.status`, `mcgit.diff`, `mcgit.doctor`, `mcgit.dashboard`, `mcgit.tag`, `mcgit.restore`, `mcgit.ignores`, `mcgit.lang`, `mcgit.reload`, `mcgit.update.notify`, `mcgit.admin`) must be granted by a permissions plugin (e.g. LuckPerms: `lp group default permission set mcgit.use true`). Without it, even ops may get "no permission".

## BungeeCord notes

* Uses the `bungeecord-api` from Maven Central; works on BungeeCord and Waterfall.
* Ships a stub `net.md_5.bungee.event.EventHandler` annotation because the proxy's real class wins at runtime via parent-first delegation.

## Data locations

| Platform | Plugin data folder |
| -------- | ------------------ |
| Bukkit | `plugins/McGit/` |
| Velocity | `plugins/mcgit/` |
| BungeeCord | `plugins/McGit/` |

Each contains `mcgit.yml`, `config.template.yml`, `languages/`, and (Bukkit) `bossbar.yml` + `discord.yml`.
