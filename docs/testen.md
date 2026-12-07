# Zum Antesten: alles einmal durchklicken

Schritt für Schritt vom leeren Rechner bis zum Löschen des eigenen Kontos. Grundlage ist der Mandant `dev` ([`tenants/dev/tenant.json`](../tenants/dev/tenant.json)). Der Slug `dev` gilt nur für lokale Tests: Dort loggt `LogMail` Tokens, `devseed` legt User mit bekanntem Passwort an und Geräte gelten sofort als bestätigt.

## 1. Werkzeuge installieren (Fedora)

media ruft `vipsthumbnail`, `vipsheader`, `ffmpeg` und `ffprobe` als Prozesse auf. Ohne sie startet der Kernel nicht.

```sh
sudo dnf install vips-tools ffmpeg-free
ffmpeg -encoders 2>/dev/null | grep -E 'libvpx-vp9|libopus'    # beide Zeilen müssen kommen
```

Fehlt eine der beiden Zeilen (VP9 oder Opus), fehlen sie im Fedora-Paket. Dann RPM Fusion einbinden und `ffmpeg` von dort nehmen (`sudo dnf swap ffmpeg-free ffmpeg --allowerasing`). Anleitung: https://rpmfusion.org/Configuration. Lizenzhinweise: [`NOTICE.md`](../NOTICE.md).

Außerdem nötig: JDK 25 mit `javac`, Maven 3.9+, Docker ohne `sudo` (siehe [README](../README.md#voraussetzungen)).

## 2. `.env` ergänzen

Gibt es noch keine `.env`: `cp .env.example .env` und die Passwörter setzen. Neu dazugekommen sind diese Variablen. Die Werte direkt in die Datei schreiben, nie im Terminal ausgeben:

| Variable | Zweck | Erzeugen |
|---|---|---|
| `YB_CRYPTO_KEYS` | Feldverschlüsselung, Format `<id>:<base64>` | `echo "YB_CRYPTO_KEYS=1:$(openssl rand -base64 32)" >> .env` |
| `YB_CRYPTO_ACTIVE` | ID des Keys, mit dem neu verschlüsselt wird | `echo "YB_CRYPTO_ACTIVE=1" >> .env` |
| `YB_SEARCH_KEY` | Such-Hash (muss ein anderer Key sein als in `YB_CRYPTO_KEYS`) | `echo "YB_SEARCH_KEY=$(openssl rand -base64 32)" >> .env` |
| `YB_DEVSEED_PASSWORD` | Passwort aller Seed-User, 12 bis 128 Zeichen | `echo "YB_DEVSEED_PASSWORD=$(openssl rand -base64 18)" >> .env` |

Vorher die Platzhalter-Zeilen aus `.env.example` (`change-me…`) in der `.env` löschen, sonst gewinnt die letzte oder der Start bricht ab. Das Seed-Passwort brauchst du in Schritt 10: Mit `grep YB_DEVSEED_PASSWORD .env` nachsehen. `.env` wird nie committet.

## 3. Dev-DB neu aufsetzen

```sh
docker compose -f compose.dev.yml down -v && docker compose -f compose.dev.yml up -d
```

`-v` löscht die alten Daten (nötig nach Rollen- oder Schema-Änderungen).

## 4. Mandant `dev` prüfen

`tenants/dev/tenant.json` ist schon committet und enthält alle Module: `demo`, `legal`, `auth`, `security`, `media`, `profile`, `connections`, `discover`, `chat`, `devseed`. Dev-Werte: `devTrustNewDevices: true`, `media.autoApprove: true`, `mail: log`, Storage unter `data/storage`.

**Anpassen: `config.devseed.center`.** Der Wert `[48.2082, 16.3738]` (Wien, `[Breite, Länge]`) ist nur ein Platzhalter. Die Seed-User liegen zufällig im Umkreis `radiusKm` (30) um diesen Punkt. Setze ihn auf deine Gegend, sonst ist dein Standort (Schritt 7) zu weit weg und `/discover` bleibt leer. Danach gilt: Standort im Profil muss innerhalb des Präferenz-Radius (Default 50 km) liegen. Hinweis: Der Seed läuft nur, wenn noch keine fertigen `seed_*`-User da sind. Ändert man `center` später, die DB neu aufsetzen (Schritt 3).

## 5. Bauen und starten

```sh
mvn -B verify -DskipTests      # oder ohne -DskipTests, dauert dann länger
set -a; . ./.env; set +a
java -jar app/target/app.jar
curl localhost:7070/health     # in einem zweiten Terminal
```

Beim ersten Start migriert der Kernel alle Schemas und der Seed legt im Hintergrund die User an (Log `yb.mod.devseed`, "Seed-User neu oder vervollständigt"). Die Fotos brauchen ein paar Sekunden, bis media sie transkodiert hat.

## 6. Owner anlegen und Mail bestätigen

1. Im Log (Logger `yb.mod.auth.setup`, Level WARN) steht einmal eine URL der Form `…/register?setup=<token>`. Öffne sie im Browser (`http://localhost:7070/register?setup=…`). Das Token gilt 1 Stunde und einmalig. Den ersten Owner gibt es nur so.
2. Handle, E-Mail (beliebig, z. B. `kevin@example.com`), Passwort und Einwilligung eintragen, absenden.
3. Die Bestätigungsmail steht im Log (Logger `yb.mail.dev`, Zeile "Mail von … an …") mit einem Link `…/verify?token=…`. Öffnen, im Formular bestätigen.
4. Anmelden unter `/login` (Handle oder E-Mail). Weil `devTrustNewDevices` gilt, gibt es keine Geräte-Mail.

Tipp: `java -jar app/target/app.jar 2>&1 | tee /tmp/yb.log` und `grep -E 'setup=|verify\?token' /tmp/yb.log`.

## 7. Profil, Foto, Standort

`/profile/edit`:

1. Geburtsdatum (mindestens 18), Name, Stadt, Texte.
2. Standort: Button "Standort bestimmen" (Browser fragt) oder `lat`/`lon` von Hand eintragen, nahe `center` aus Schritt 4. Die Seite zeigt später nur "gespeichert", nie die Koordinaten.
3. Interessen anklicken.
4. Foto hochladen (JPEG, PNG oder WebP, kein HEIC). Mit `autoApprove: true` ist es nach der Transkodierung (wenige Sekunden) freigegeben, vorher `pending`.
5. "Veröffentlicht" anhaken und speichern.

## 8. Seed-User dich liken lassen

`/devseed` (nur Owner, Nav-Eintrag) zeigt "N von M Seed-Usern". Ist N = M nicht erreicht, kurz warten und neu laden (Fotos fehlen noch).

- **Alle liken mich** (`POST /devseed/like-me`): Jeder Seed-User schickt dir eine Anfrage. Dein Like auf jeden von ihnen gibt danach sofort ein Match.
- **Matches mit Nachricht** (`POST /devseed/matches`): `seed_01` bis `seed_03` sind sofort mit dir verbunden und haben dir eine Nachricht geschickt.

## 9. Entdecken, Match, Chat

1. `/discover`: Karte nach rechts wischen (oder Pfeil rechts, Button "Like"), nach links = Skip. Alternativ `/discover/grid` (Kacheln mit Filtern) und `/discover/preferences` (Radius, Alter).
2. Bei gegenseitigem Like erscheint "Match!" (der Server schickt zusätzlich das WebSocket-Event `discover.match` an beide, eine Seite zeigt es noch nicht an). Die Verbindungen stehen unter `/connections`.
3. `/chat` listet die Unterhaltungen, `/chat/<id>` öffnet eine. Schreiben, bearbeiten (15 min), löschen (für mich oder für alle), Foto oder Audio mitschicken (Upload mit `purpose=chat`).

## 10. Zweiter Browser: live chatten

Privates Fenster (oder zweiter Browser) öffnen, `http://localhost:7070/login`, Handle `seed_01` (bis `seed_30`) und das Passwort aus `YB_DEVSEED_PASSWORD`. Dann in beiden Fenstern `/chat/<id des anderen>` offen halten. Zu prüfen:

- Nachrichten kommen sofort an (WebSocket `chat.message.new`), auch bearbeiten und löschen.
- "schreibt…" erscheint, Online-Punkt und Gelesen-Marke erscheinen, wenn beide es in `/chat/settings` an haben. Mit einem Schalter aus verschwindet die Anzeige für beide Seiten.
- Die Id des anderen steht in der Adresszeile von `/u/<id>` bzw. `/connections`.

## 11. Blockieren, melden, Admin-Warteschlange, Medienfreigabe

1. **Blockieren:** Auf `/u/<id>` des Seed-Users "Blockieren" (`POST /security/block/<id>`, Liste unter `/security/blocks`). Danach gibt die Chat-Seite 404 und Senden 403, die Verbindung wird gelöst. Wieder entblocken auf `/security/blocks`.
2. **Melden:** Auf `/u/<id>` "Melden" (Kategorie `spam`, Notiz). Das legt einen Fall an.
3. **Wortfilter:** Im Chat "gratis coins" schreiben: Die Nachricht geht durch, ein Fall `filter_hit` landet in der Warteschlange (Liste `beispiel`, Modus `flag`).
4. **Medienfreigabe:** In `tenants/dev/tenant.json` bei `media` `"autoApprove": true` auf `false` setzen (oder den Eintrag entfernen), App stoppen (Strg+C), neu bauen (`mvn -B verify -DskipTests`) und starten wie in Schritt 5. Dann ein neues Profilfoto hochladen: Es bleibt `pending` (auf `/profile/edit` mit Status), und security legt einen Fall `media_review` an.
5. **Admin:** `/admin/cases` (nur Rolle admin oder owner) zeigt offene Fälle, `/admin/cases/<id>` die Details mit Vorschau des Fotos. "approve" gibt es nur bei `media_review`: Nach dem Freigeben ist das Foto sichtbar (`/profile/edit` neu laden). Dort auch `strike`, `ban_temp`, `close` ausprobieren. Den Owner selbst kann man nicht sperren (409).

## 12. Export und Konto löschen

`/account`:

1. **Export:** `GET /account/export` lädt `export.zip` mit einer JSON-Datei pro Modul und `manifest.json`. Prüfen, dass deine Nachrichten im Klartext drinstehen, die der Gegenseite nicht.
2. **Löschen:** Passwort eingeben, absenden. Als Owner kommt `auth.owner_cannot_delete`. Zum Testen darum mit einem normalen Konto probieren: zweites Konto registrieren (`/register`, Mail-Link aus dem Log) und dort löschen. Danach ist der Handle `deleted_<hex>`, die E-Mail wieder frei, Nachrichten stehen als "gelöscht" (mit "Eigene Inhalte löschen").

## Was noch fehlt

- WebAuthn (Passkeys)
- SMTP-Versand (nur `log` in dev)
- RustFS/S3 als Storage (nur lokale Platte)
- Sprachwahl über `Accept-Language`
- Identitäts-Bann (Sperre über Konto hinaus)
- safeguard
- Retro-Profil
- Metrics
