# Localization

McGit's user-facing strings are fully localized — command responses, help text, doctor/dashboard reports, permission denials, and update notices.

## Bundled languages

| File | Language |
| ---- | -------- |
| `en_us.yml` | English (default, fallback) |
| `ru_ru.yml` | Русский |
| `tr_tr.yml` | Türkçe |
| `es_es.yml` | Español (thanks to @stan8dad2) |

Bundled files are extracted to `<plugin-data>/languages/` on startup **without overwriting** your edits.

## Selecting a language

```yaml
# mcgit.yml
language: "tr_tr"
```

Then `/mcgit reload` (or restart). Locale names are normalized (`-` → `_`), so `en-US`, `en_us`, and `EN_us` all work.

**Runtime switching:** `/mcgit lang <locale>` (permission `mcgit.lang`) does the same thing without a reload — it validates the code against `languages/*.yml`, writes `language:` back into `mcgit.yml` (or `secrets.local.yml` when that file owns the key), and swaps the message bundle immediately. Bare `/mcgit lang` shows the active language and everything available; tab-completion suggests locales live, including custom files added without a restart.

## Fallback rules

* Missing **keys** in your locale fall back to `en_us` automatically.
* A missing **file** falls back entirely to English.
* Unknown keys render as the key itself — never `null`, never a crash.

## Custom translations

Drop your own `<locale>.yml` into `languages/` (e.g. `de_de.yml`) and set `language: "de_de"`. Copy an existing file as a template — keys must match exactly, `{placeholders}` are substituted per message.

Strings use `&`-style color codes, translated per platform: `§` on Bukkit/BungeeCord, Adventure MiniMessage on Velocity.

## Console vs players

Console and stack-trace output always stays English; only player-facing messages are localized.
