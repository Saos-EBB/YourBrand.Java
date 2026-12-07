# yb-java — Übersicht
> Java-Neubau von YourBrand: ein Kernel pro Mandant in einer eigenen JVM. Er lädt Module, und jedes Modul bekommt ein eigenes Postgres-Schema mit eigener DB-Rolle. Diese Seite ist für Menschen, die sich schnell zurechtfinden wollen. Details stehen in den verlinkten Dateien.

## Loslegen
```sh
mvn -B verify                              # bauen + alle Tests (Docker ohne sudo, JDK 25 mit javac)
docker compose -f compose.dev.yml up -d    # Dev-DB (Postgres 19)
set -a; . ./.env; set +a                   # Secrets in die Env
java -jar app/target/app.jar               # Mandant aus YB_TENANT, Default tenants/dev/tenant.json
curl localhost:7070/health
```
Vor dem ersten Start `.env` anlegen und die Keys erzeugen, siehe [README → Starten](../README.md#starten-dev).

## Aufbau
| Teil | Was es macht | Details |
|---|---|---|
| [`ports/`](../ports/) | Nur Interfaces und Records, über die Module miteinander reden | [AGENTS.md → Regeln](../AGENTS.md#regeln) |
| [`kernel/`](../kernel/src/main/java/yb/kernel/) | Start, HTTP und Seiten, DB-Rollen, Migrationen, Jobs, Events, WebSocket, DSGVO, Mail, Storage, Crypto | [AGENTS.md → Struktur](../AGENTS.md#struktur) |
| [`mod-demo/`](../mod-demo/) | Vorlage für neue Module | [AGENTS.md → Neues Modul anlegen](../AGENTS.md#neues-modul-anlegen) |
| [`mod-legal/`](../mod-legal/) | Versionierte Rechtstexte und Einwilligungen, die nur angehängt werden | [AGENTS.md → Rechtliches](../AGENTS.md#rechtliches-modul-legal) |
| [`mod-auth/`](../mod-auth/) | Registrierung, Login, Geräte, Sessions, Principal, Reset, Konto-Seite `/account` | [AGENTS.md → Modul auth](../AGENTS.md#modul-auth) |
| [`mod-security/`](../mod-security/) | Blockieren (Port `is_blocked`), Wortfilter (`ContentFilter`), Meldungen, Fälle, Strikes, Sperren, Admin-Warteschlange (Port `create_case`) | [AGENTS.md → Modul security](../AGENTS.md#modul-security) |
| [`mod-connections/`](../mod-connections/) | Verbindungen: Anfrage, Match bei gegenseitigem Like, Lösen, Seite `/connections` (Ports `request`, `is_accepted`, `remove`, `related_ids`) | [AGENTS.md → Modul connections](../AGENTS.md#modul-connections) |
| [`mod-media/`](../mod-media/) | Fotos, Audio, Video hochladen (Budget, Tageslimit), per vips/ffmpeg umwandeln (ohne Metadaten) und ausliefern, räumt Abgelaufenes und Waisen auf (Storage-Journal) | [AGENTS.md → Modul media](../AGENTS.md#modul-media) |
| [`mod-profile/`](../mod-profile/) | Profile mit sensiblen Angaben (RLS, Art.-9-Felder `art9_*` verschlüsselt mit Einwilligung über legal), Interessen; Seiten `/profile/edit` und `/u/{id}`; Ports `card`, `nearby` (Raster, gestufte Entfernung, nie Koordinaten), `interests_of`, `distance_between` | [AGENTS.md → Modul profile](../AGENTS.md#modul-profile) |
| [`mod-discover/`](../mod-discover/) | Entdecken: Präferenzen, Skips, Ranking (`discover.rank`, Cache, Neuprüfung beim Abholen), Like und Skip, Seiten Deck (Wischen), Grid, Präferenzen | [AGENTS.md → Modul discover](../AGENTS.md#modul-discover) |
| [`mod-chat/`](../mod-chat/) | 1:1-Chat: Unterhaltungen und verschlüsselte Nachrichten (nur mit Verbindung, ohne Block), Bearbeiten, Löschen, Wortfilter, Rate-Limit, Gelesen/Tippen/Online (Auge um Auge), Seiten `/chat` mit Client-JS (WebSocket, Upload) und Ungelesen-Zahl in der Nav (`ctx.nav` mit `NavBadge`); Chat-Medien über `media.share` | [AGENTS.md → Modul chat](../AGENTS.md#modul-chat) |
| [`mod-devseed/`](../mod-devseed/) | Nur Mandant dev: Seed-User mit Profil und Foto (Passwort aus Env `YB_DEVSEED_PASSWORD`), Seite `/devseed` für Likes, Matches und Nachrichten; nutzt Seed-Ports der anderen Module, die es nur in dev gibt | [AGENTS.md → Modul devseed](../AGENTS.md#modul-devseed) |
| [`app/`](../app/src/main/java/yb/app/Main.java) | Nur `Main`, baut `app.jar` | – |
| [`tenants/<slug>/`](../tenants/dev/) | Eine `tenant.json` pro Mandant (ohne Secrets), dazu Texte und Rechtstexte | [README → Mandant wählen](../README.md#mandant-wählen-yb_tenant) |
| [`deploy/db/init/`](../deploy/db/init/00-roles.sh) | Legt die DB-Rollen und das Schema `ext` an | [AGENTS.md → Migrationen](../AGENTS.md#migrationen-und-db-zugriff) |

## ⚠ Besonderheiten
- **Maven braucht `javac`.** Eine reine JRE reicht nicht → [errors.md](errors.md)
- **Die Tests starten Postgres per Testcontainers.** Docker muss ohne `sudo` laufen → [README](../README.md#voraussetzungen)
- **Eine angewendete Migration nie ändern**, sonst startet der Kernel nicht (Checksumme). Stattdessen eine neue Datei anlegen → [AGENTS.md](../AGENTS.md#migrationen-und-db-zugriff)
- **Jeder POST, PUT, PATCH und DELETE braucht einen `Origin` aus `allowedOrigins`**, sonst gibt es 403 `http.csrf`. Bei curl mitsenden → [AGENTS.md → Regeln](../AGENTS.md#regeln)
- **Keine Zustandsänderung per GET**, auch nicht bei Links aus Mails. `/verify` und `/device/confirm` zeigen nur ein Formular → [decisions.md](decisions.md)
- **Ein Modul kennt kein anderes `mod-*`**, das prüft ein Architektur-Test. Fremde Daten gibt es nur über DB-Ports, deshalb testet auth gegen [`StubLegal`](../mod-auth/src/test/java/yb/mod/auth/StubLegal.java) → [AGENTS.md → DB-Ports](../AGENTS.md#db-ports-zwischen-modulen)
- **Manches geht nur im Mandanten `dev`:** `LogMail` (schreibt Tokens ins Log), `devTemplates` und `devTrustNewDevices`. Den Slug `dev` deshalb nie für eine echte Umgebung verwenden → [AGENTS.md → Mail](../AGENTS.md#mail)
- **In Dev läuft die Gerätebestätigung nicht**, weil `devTrustNewDevices: true` gesetzt ist. Zum Ausprobieren in [`tenant.json`](../tenants/dev/tenant.json) entfernen.
- **Der erste Owner** registriert sich über die Setup-URL, die der Start einmal auf WARN loggt (`/register?setup=…`) → [AGENTS.md → Modul auth](../AGENTS.md#modul-auth)
- **Client-IP immer über `Http.clientIp(c)`**, nie `ctx.ip()`. Hinter einem Proxy braucht es `trustedProxies` → [AGENTS.md → Routen](../AGENTS.md#routen-anlegen)
- **Rate-Limits gelten pro JVM** und sind nicht über mehrere Instanzen geteilt → [decisions.md](decisions.md)
- **Die auth-Tests sind langsam**, weil jeder Login einen echten Argon2-Hash rechnet.
- **Nach Änderungen an Rollen oder `ext`** die Dev-DB neu aufsetzen: `docker compose -f compose.dev.yml down -v && … up -d`

## Wo steht was
- Alles lokal durchklicken (Seed, Match, Chat, Admin) → [testen.md](testen.md)
- Regeln und Anleitungen für Module → [AGENTS.md](../AGENTS.md)
- Entscheidungen mit Begründung → [decisions.md](decisions.md)
- Was gebaut wurde und was bewusst nicht → [build-log.md](build-log.md)
- Bekannte Fehler und ihre Ursachen → [errors.md](errors.md)
- Setup, Secrets, Key-Rotation → [README](../README.md)
- Lizenz (alle Rechte vorbehalten, Code nur lesbar) → [LICENSE](../LICENSE)
