[🇬🇧 English](README.md) · 🇩🇪 Deutsch

[![CI](https://github.com/Saos-EBB/YourBrand.Java/actions/workflows/ci.yml/badge.svg)](https://github.com/Saos-EBB/YourBrand.Java/actions/workflows/ci.yml)

# YourBrand.Java

Eine modulare, mandantenfähige Community-Plattform in Java 25: Ein schlanker Kernel startet pro Mandant eine eigene JVM, lädt Module per `ServiceLoader` und gibt jedem Modul ein eigenes Postgres-Schema mit eigener DB-Rolle. Das ist der Java-Neubau meiner TypeScript-Plattform [YourBrand](https://github.com/Saos-EBB/YourBrand.TS), gebaut, um dasselbe Produkt in einer zweiten Sprache und mit strengerer Architektur zu zeigen.

## In vier Zeilen

- **Warum:** Ich wollte dieselbe Plattform in Java bauen, um zu zeigen, dass ich nicht auf eine Sprache festgelegt bin, und die Module hart trennen: Jedes Modul bekommt eine eigene DB-Rolle und ein eigenes Schema.
- **Was ich gebaut habe:** Einen Kernel (HTTP, DB-Rollen und Migrationen, Jobs, Events, WebSocket, Seiten, Texte, Settings, DSGVO, Mail, Storage, Feldverschlüsselung) und zehn Module darauf: legal, auth, security, media, profile, connections, discover, chat, devseed, dazu eine demo-Vorlage. Ein Mandant wählt Module, Texte und Theme in einer einzigen `tenant.json`.
- **Die harte Stelle:** Flackernde CI. HTTP- und WebSocket-Tests scheiterten sporadisch („header parser received no bytes", „Broken pipe"), lokal fast nie. Ursache: Der Server lehnt früh ab (413, 403, WS-Close), ohne den Body zu lesen, und schließt die Verbindung. Daraus entstehen ein RST für einen Client, der noch schreibt, eine tote Keep-Alive-Verbindung, die der JDK-`HttpClient` wiederverwendet (er wiederholt nur idempotente Methoden), und Schreiben nach dem Close-Frame. Ich habe die Tests repariert (Raw-Socket nur mit Headern, getakteter WS-Flood, Retry für POST auf toten Pool-Verbindungen) und das Server-Verhalten nicht angefasst. Beschreibung in [`docs/errors.md`](docs/errors.md).
- **Als Nächstes:** Sobald myWebLib fertig ist, baue ich damit drei vollständige Clients und lasse den YourBrand-Lasttest gegen sie laufen, um Rate und Performance abzustimmen. Außerdem offen: Presence und Rate-Limits clusterweit (beides gilt heute pro JVM) und die offenen Punkte aus [`docs/decisions.md`](docs/decisions.md) (zum Beispiel der Zugriff von Moderation auf markierte Chat-Inhalte).

Gebaut mit Claude Code als Helfer. Ich entscheide, prüfe und teste.

## Funktionen

- **Modul-Isolation in der Datenbank:** Jedes Modul hat eigenes Schema und eigene DB-Rolle mit knappen Spaltenrechten; sensible Tabellen nutzen Row-Level-Security. Ein Architektur-Test (`ModuleDependencyRulesTest`) lässt den Build scheitern, wenn ein `mod-*` ein anderes kennt. Module reden nur über Interfaces in `ports/`.
- **Mandanten per Konfig:** eine JVM pro Mandant, Modulliste, Texte (de/en), Theme und Limits in `tenants/<slug>/tenant.json`; eine ungültige Datei stoppt den Start mit Exit-Code 1.
- **Sicherheitsgrundlagen:** CSRF-Prüfung über `Origin`, CSP, Body-Limit pro Route, Rate-Limits, Client-IP hinter Proxy, keine Zustandsänderung per GET, Secrets nur aus Env-Variablen (ein Startfehler nennt die Variable, nie den Wert).
- **Feldverschlüsselung** (AES-GCM mit Key-Rotation, an die Zeile gebundene AAD) und ein Such-Hash mit eigenem Key; sensible Profilangaben liegen mit Einwilligung verschlüsselt.
- **DSGVO:** Export und idempotentes Löschen über Hooks, die jedes Modul registriert.
- **Module:** Registrierung mit Mail-Bestätigung und Gerätebestätigung, Sessions, Passwort-Reset; Blockieren, Wortfilter, Meldungen, Fälle, Strikes und Admin-Warteschlange; Foto-, Audio- und Video-Upload mit Magic-Byte-Prüfung und Transkodierung (WebP, VP9/Opus, ohne Metadaten); Profile mit gestufter Entfernung auf einem Raster (nie Koordinaten); Entdecken (Präferenzen, Skips, Ranking, Wisch-Deck, Grid); Verbindungen und Matches; 1:1-Chat mit verschlüsselten Nachrichten, Lesebestätigung, Tippen und Online-Status über WebSocket.
- **Tests:** Unit- und Integrationstests gegen echtes Postgres über Testcontainers; ein End-to-End-Smoke-Test startet den ganzen Kern mit allen echten Modulen.

## Tech-Stack

Java 25 · Maven (Multi-Modul) · Javalin 7 (Jetty 12, Virtual Threads) · jte-Templates · PostgreSQL 19 · HikariCP · db-scheduler · Testcontainers · GitHub Actions

## Architektur

    app  (Main: tenant.json laden, Kernel starten)
     └─ kernel  (HTTP, DB-Rollen + Migrationen, Jobs, Events, WS, Seiten, DSGVO, Mail, Storage, Crypto)
         └─ mod-*  (legal, auth, security, media, profile, connections, discover, chat, devseed, demo)
              ↕ nur über Interfaces in ports/
         └─ je Modul ein Postgres-Schema + eine Rolle

## Schnellstart

Voraussetzungen: JDK 25 (volles JDK mit `javac`), Maven 3.9+, Docker ohne `sudo` nutzbar (die Tests starten Postgres über Testcontainers), `libvips-tools` und `ffmpeg` für das Modul media.

```sh
mvn -B verify                              # bauen + alle Tests
cp .env.example .env                       # dann Passwörter und Keys setzen
docker compose -f compose.dev.yml up -d    # Dev-Datenbank
set -a; . ./.env; set +a
java -jar app/target/app.jar               # Mandant aus YB_TENANT, Default tenants/dev/tenant.json
curl localhost:7070/health
```

Die Keys erzeugt `openssl rand -base64 32` (ein Aufruf pro Key, direkt in `.env` schreiben). Der Mandant `dev` hat Seed-User mit bekanntem Passwort und loggt Mail-Tokens: nie als echte Umgebung verwenden. Schritt für Schritt zum Durchklicken: [`docs/testen.md`](docs/testen.md).

## Bekannte Grenzen

Das Modul media ruft `ffmpeg` als eigenen Prozess auf; gängige Distributions-Builds (auch der auf der Entwicklungsmaschine) sind GPL-Builds, und ob die VP9-Patentlizenz für kommerziellen Betrieb reicht, ist noch offen; Details in [`NOTICE.md`](NOTICE.md).

## Dokumentation

[Übersicht](docs/overview.md) · [Entscheidungen](docs/decisions.md) · [Build-Log](docs/build-log.md) · [Fehler](docs/errors.md) · [AGENTS.md](AGENTS.md) (Regeln für Mitwirkende und Coding-Agenten). Die Doku ist auf Deutsch.

## Im Vergleich zu YourBrand (TypeScript)

Dasselbe Produkt, eine andere Wette. Die TypeScript-Version ist ein Next.js-Frontend mit NestJS-Backend. Diese hier rendert serverseitig (jte), läuft mit einer JVM pro Mandant und erzwingt Modulgrenzen in der Datenbank und in einem Architektur-Test beim Build statt per Konvention. Die Oberfläche wurde nach Screenshots des Next.js-Originals nachgebaut.

## Lizenz

Alle Rechte vorbehalten. Der Code ist öffentlich, damit man ihn lesen und prüfen kann; es wird keine Erlaubnis erteilt, ihn zu nutzen, zu kopieren, zu ändern oder weiterzugeben. Siehe [`LICENSE`](LICENSE). Drittkomponenten behalten ihre eigenen Lizenzen ([`NOTICE.md`](NOTICE.md)).
