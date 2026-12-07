[![CI](https://github.com/Saos-EBB/YourBrand.Java/actions/workflows/ci.yml/badge.svg)](https://github.com/Saos-EBB/YourBrand.Java/actions/workflows/ci.yml)

# yb-java

Java-Neubau von YourBrand: ein schlanker Kernel, der pro Mandant in einer eigenen JVM läuft, Module per `ServiceLoader` lädt und jedem Modul ein eigenes Postgres-Schema mit eigener Rolle gibt. Jeder Mandant wählt Module, Texte und Theme in seiner [`tenant.json`](tenants/dev/tenant.json).

**Stack:** Java 25 · Maven · Javalin 7 (Jetty 12, Virtual Threads) · jte · Postgres 19 · HikariCP · db-scheduler · Testcontainers

**Kurzüberblick in 5 Minuten:** [docs/overview.md](docs/overview.md)

## Module

| Modul | Was es macht | Code | Doku |
|---|---|---|---|
| `ports` | nur Interfaces und Records (Ports, Event-Typen) | [`ports/`](ports/) | [AGENTS.md → Struktur](AGENTS.md#struktur) |
| `kernel` | Start, HTTP, DB-Rollen und Migrationen, Jobs, Events, WebSocket, Seiten, Texte, Settings, DSGVO, Mail, Storage, Crypto | [`kernel/`](kernel/src/main/java/yb/kernel/) | [AGENTS.md](AGENTS.md#neues-modul-anlegen) |
| `demo` | Vorlage für neue Module (Route, Seite, Job, WebSocket) | [`mod-demo/`](mod-demo/) | [AGENTS.md → Seiten anlegen](AGENTS.md#seiten-anlegen) |
| `legal` | AGB, Datenschutz, Impressum versioniert, Einwilligungen nur anhängen | [`mod-legal/`](mod-legal/) | [AGENTS.md → Rechtliches](AGENTS.md#rechtliches-modul-legal) |
| `auth` | Registrierung, Mail-Bestätigung, Login, Geräte, Sessions, Passwort-Reset, Konto-Seite (Export, Löschen), Admin-Rolle | [`mod-auth/`](mod-auth/) | [AGENTS.md → Modul auth](AGENTS.md#modul-auth) |
| `security` | Blockieren, Wortfilter, Meldungen, Fälle, Strikes, Sperren, Admin-Warteschlange | [`mod-security/`](mod-security/) | [AGENTS.md → Modul security](AGENTS.md#modul-security) |
| `connections` | Verbindungen: Anfrage, Match bei gegenseitigem Like, Lösen, Seite `/connections` (Ports `request`, `is_accepted`, `remove`, `related_ids`) | [`mod-connections/`](mod-connections/) | [AGENTS.md → Modul connections](AGENTS.md#modul-connections) |
| `media` | Fotos, Audio, Video: Upload mit Magic Bytes, Budget, Transkodierung (WebP, VP9/Opus ohne Metadaten), Auslieferung mit Range, stündliches Aufräumen, DSGVO | [`mod-media/`](mod-media/) | [AGENTS.md → Modul media](AGENTS.md#modul-media) |
| `profile` | Profile: Texte, Interessen, sensible Angaben mit RLS (Geburtsdatum, Standort, verschlüsselte Art.-9-Felder `art9_orientation`, `art9_religion`, `art9_health`), Seiten `/profile/edit` und `/u/{id}`, Ports card, nearby, interests_of, distance_between | [`mod-profile/`](mod-profile/) | [AGENTS.md → Modul profile](AGENTS.md#modul-profile) |
| `discover` | Entdecken: Präferenzen, Skips, Ranking nach Interessen und Entfernung, Like und Skip, Deck (Wischen), Grid, Präferenzen-Seite | [`mod-discover/`](mod-discover/) | [AGENTS.md → Modul discover](AGENTS.md#modul-discover) |
| `chat` | 1:1-Chat nur mit Verbindung und ohne Block: verschlüsselte Nachrichten (AES-GCM, AAD mit Id), Bearbeiten, Löschen, Wortfilter, Gelesen/Tippen/Online (WebSocket, Schalter `/chat/settings`), Seiten `/chat` mit Client-JS und Nav-Badge | [`mod-chat/`](mod-chat/) | [AGENTS.md → Modul chat](AGENTS.md#modul-chat) |
| `devseed` | nur Mandant dev: Seed-User `seed_01`… mit Profil und Foto, Seite `/devseed` (alle liken mich, 3 Matches mit Nachricht) | [`mod-devseed/`](mod-devseed/) | [AGENTS.md → Modul devseed](AGENTS.md#modul-devseed) |
| `app` | nur `Main`: Config laden, Kernel starten, baut `app.jar` | [`Main.java`](app/src/main/java/yb/app/Main.java) | – |

Aktiv ist ein Modul, wenn es in `modules` der `tenant.json` steht.

## Dokumentation

- [docs/overview.md](docs/overview.md) — Kurzüberblick mit Fallen und Links
- [docs/testen.md](docs/testen.md) — Schritt für Schritt alles lokal durchklicken (Seed, Match, Chat, Admin)
- [AGENTS.md](AGENTS.md) — Regeln und Anleitungen für Module (Routen, Jobs, DB-Ports, Seiten …)
- [docs/decisions.md](docs/decisions.md) — Entscheidungen mit Begründung
- [docs/build-log.md](docs/build-log.md) — was wann gebaut wurde und was bewusst nicht
- [docs/errors.md](docs/errors.md) — Fehler, die mehr als einen Versuch gekostet haben

## Voraussetzungen

- JDK 25 (ein vollständiges JDK mit `javac`, keine reine JRE)
- Maven 3.9+
- `libvips-tools` (`vipsthumbnail`, `vipsheader`) und `ffmpeg` (mit `ffprobe`, libvpx-vp9, libopus) für das Modul media, z. B. `sudo apt-get install libvips-tools ffmpeg`. Ohne sie startet media nicht. Lizenzhinweise (LGPL, welches ffmpeg-Build) in [`NOTICE.md`](NOTICE.md).
- Docker, **ohne `sudo` nutzbar** (`docker ps` als normaler User). Die Tests starten Postgres 19 über Testcontainers.

## Bauen

```sh
mvn verify
```

## Starten (Dev)

1. Secrets anlegen:
   ```sh
   cp .env.example .env    # dann die Passwörter und YB_DB_MODULE_SECRET in .env setzen
   ```
   Die beiden Keys erzeugt `openssl rand -base64 32`, je Key ein eigener Aufruf. Direkt in `.env` schreiben, nicht im Terminal ausgeben (die Platzhalter-Zeilen vorher löschen):
   ```sh
   echo "YB_CRYPTO_KEYS=1:$(openssl rand -base64 32)" >> .env
   echo "YB_SEARCH_KEY=$(openssl rand -base64 32)" >> .env
   ```
2. DB starten (legt beim ersten Start die Rollen `yb_migrator` und `yb_kernel` an):
   ```sh
   docker compose -f compose.dev.yml up -d
   ```
3. Env laden und starten:
   ```sh
   set -a; . ./.env; set +a
   java -jar app/target/app.jar
   ```

## Health prüfen

```sh
curl localhost:7070/health
# {"status":"ok","tenant":"dev","version":"0.1.0-SNAPSHOT","modules":["demo","legal","auth","security"],"db":"ok"}
```

Ist die DB nicht erreichbar, antwortet `/health` mit 503 und `"db":"down"`.

## Mandant wählen: `YB_TENANT`

`YB_TENANT` enthält den Pfad zur `tenant.json` des Mandanten. Ohne die Variable gilt `tenants/dev/tenant.json`.

```sh
YB_TENANT=tenants/dev/tenant.json java -jar app/target/app.jar
```

Ist die Datei ungültig, etwa durch ein unbekanntes Feld, einen falschen Slug oder ein doppeltes Modul, beendet sich der Prozess mit Exit-Code 1 und einer Zeile auf stderr.

Secrets stehen nie in `tenant.json`, nur in Env-Variablen: `YB_DB_MIGRATOR_PASSWORD`, `YB_DB_KERNEL_PASSWORD` und `YB_DB_MODULE_SECRET` (mindestens 32 Zeichen, daraus entstehen die Passwörter der Modul-Rollen), `YB_CRYPTO_KEYS`, `YB_CRYPTO_ACTIVE` und `YB_SEARCH_KEY`. Fehlt eine oder ist ein Wert falsch (zu kurz, kein base64, Key nicht 32 Bytes), bricht der Start mit Exit-Code 1 ab. Die Meldung nennt die Variable, nie den Wert.

Key-Rotation: neuen Key mit neuer ID an `YB_CRYPTO_KEYS` anhängen (`1:…,2:…`) und `YB_CRYPTO_ACTIVE=2` setzen. Neue Daten bekommen Key 2, alte bleiben mit Key 1 lesbar. Einen alten Key erst entfernen, wenn keine Daten mehr damit verschlüsselt sind. `YB_SEARCH_KEY` lässt sich nicht rotieren, ohne alle Such-Hashes neu zu berechnen.

Nach dem Umstieg von `yb_app` auf `yb_kernel` muss die Dev-DB neu aufgesetzt werden: `docker compose -f compose.dev.yml down -v`, dann `up -d`.

## Lizenz

Copyright (c) 2026 Kevin Schaberl. Alle Rechte vorbehalten. Der Code ist öffentlich lesbar, aber nicht frei verwendbar, siehe [`LICENSE`](LICENSE). Drittkomponenten behalten ihre eigenen Lizenzen ([`NOTICE.md`](NOTICE.md)).
