# Installation

McGit ships as a shaded plugin jar per platform. Download the jar matching your server software from [Releases](https://github.com/NuranKarimbayli/McGit/releases) and drop it into the plugins folder.

## By platform

| Platform | Jar | Drop into |
| -------- | --- | --------- |
| Bukkit / Spigot / Paper / Purpur / Folia | `McGit-Bukkit-<version>.jar` | `plugins/` |
| Velocity 3.4 / 3.5 / 4.x | `McGit-Velocity-<version>.jar` | `plugins/` |
| BungeeCord / Waterfall | `McGit-Bungee-<version>.jar` | `plugins/` |

> **Velocity note:** one jar covers Velocity 3.4, 3.5, and 4.x. Velocity 4.x requires Java 25 — install Java 25 to run Velocity 4 itself; the plugin's Java 17 bytecode runs fine on it.

## Requirements

* **Java 17+** on the server JVM.
* **Minecraft 1.20+** on Bukkit-family servers (`api-version: '1.20'` in `plugin.yml`).

## First run

1. Start the server once — McGit creates `plugins/McGit/` (or the proxy equivalent) with `mcgit.yml`, `config.template.yml`, `bossbar.yml` (Bukkit), `discord.yml`, and `languages/`.
2. Edit `mcgit.yml`: set `repo.url` and `repo.branch`.
3. Provide a Git token (see [Secrets & local overrides](../configuration/secrets.md)).
4. Restart or run `/mcgit reload`, then `/mcgit backup` for the first snapshot.

## Building from source

```bash
./gradlew build          # all modules + tests
./gradlew shadowJar      # shaded deployable jars only
./gradlew test           # unit tests
```

Jars land in `<module>/build/libs/`. See the repository [README](https://github.com/NuranKarimbayli/McGit) for details.
