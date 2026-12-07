# Build-Log

## 2026-12-06 — test(e2e): smoke test of the whole core
**Was:** `app/src/test/java/yb/app/SmokeTest` startet den Kernel mit allen echten Modulen und der Konfig aus `tenants/dev/tenant.json` (nur DB, Port, Storage-Pfad und `leakCheck` überschrieben), echte Transkodierung. Ablauf: Registrieren und Verifizieren (Token aus dem Mail-Log), Profile mit Foto, A und B liken sich über discover (WS `discover.match` an beide), Chat in beide Richtungen mit WS `chat.message.new`, kein Klartext in einer Spalte von `chat.*`, Block mit 403 `chat.not_connected` (keine Nachricht gespeichert, kein Frame an B, Verbindung des Paares weg), Export-ZIP (`chat.json` mit eigenem Text und nie dem der Gegenseite, `auth.json` mit Handle), Konto löschen (Grabstein, Nachrichten gelöscht). Laufzeit gemessen rund 4 bis 5 s (ohne Containerstart). Der Test fand einen Fehler in `DbPorts.checkUndeclared`: die eigene Modulrolle zählte als fremde Rolle, `connections` mit Nutzern startete deshalb nicht. Behoben (eigene Rolle ausgenommen, Tests in `DbPortsSecurityTest`).
**Nachträge:** discover schickt `discover.match` nur bei einem **neuen** Match (Ziel vorher nicht in `related_ids`), `connections.match` kommt nur von den Routen von connections. `ProfileSchemaTest.TODAY()` nutzt das lokale Datum (pgjdbc setzt die Session-Zeitzone aus der JVM-Zone), sonst scheiterte der Test zwischen 00:00 und 01:00 MEZ. **Nicht gebaut:** kein Browser, kein devseed.

## 2026-12-06 — feat(chat): pages and client
**Was:** Kernel: `ctx.nav(..., NavBadge)` (Zahl hinter dem Nav-Text, nur für User, nie auf Fehlerseiten, `99+`, wirft der Badge nur WARN). chat: Übersicht und Unterhaltung mit Container, Upload, Presence und Tipp-Anzeige, abgelaufene Medien (`chat.media.expired`), Nav-Badge mit Ungelesen-Summe, `static/chat/chat.js` (WebSocket mit Backoff, Senden per fetch, Gelesen, Tippen, Ping, Presence, Upload), Texte de/en. Tests: `ChatPagesTest` 5, `WebPagesTest` +2.
**Nicht gebaut:** Live-Update des Nav-Badges, Bearbeiten/Löschen-Knöpfe an per JS angehängten Nachrichten.

## 2026-12-06 — feat(devseed): seed test users for dev
**Was:** Neues Modul `mod-devseed` (nur Mandant dev, sonst Startfehler): Job `devseed.seed` legt `seed_01`… mit verifiziertem Konto, veröffentlichtem Profil (Alter 20 bis 45, Standort im Kreis, 3 bis 6 Interessen) und generiertem Foto an, `devseed.attach_photos` setzt das Foto nach der Freigabe. Seite `/devseed` (Owner): alle Seed-User liken mich, 3 Matches mit Nachricht. Neue Seed-Ports in `ports/yb.ports.devseed` (`SeedAccounts`, `SeedProfiles`, `SeedMedia`, `SeedChat`), von auth, profile, media und chat nur im Mandanten dev registriert. Dafür gekapselt: `Accounts.insertUser`, `MediaUploads.store`, `ChatRoutes.deliver` (Routen nutzen denselben Code). `tenants/dev` aktiviert `devseed`.
**Tests:** `DevseedTest` 7, `AuthSeedTest` 3, `ProfileSeedTest` 2, `MediaSeedTest` 3, `ChatTest` +2.
**Nicht gebaut:** kein Test mit allen echten Modulen (Handoff 19 PR B), kein DSGVO-Hook (devseed speichert nichts).

## 2026-12-06 — feat(discover): deck and grid pages
**Was:** Seiten `GET /discover` (Deck mit Karte, leer, ohne Profil, Match-Hinweis), `GET /discover/grid` (Filter, höchstens 60 Kacheln), `GET/POST /discover/preferences`, Nav-Eintrag, `deck.js` (Wischen, Pfeiltasten, fetch), Texte de+en (auch `discover.interest.*`), Templates mit jte. Like antwortet ohne fetch bei `accepted` mit 303 auf `/discover?match=<id>`. Der Match-Hinweis kommt aus einem einmaligen Marker, nicht aus einem Port.
**Tests:** 13 in `DiscoverPagesTest`, 36 in `DiscoverPagesSpecTest` (Test-Autor). `DiscoverTest` erwartet das neue `Location` beim Match. Review-Fixes: ACL von `rank` in `003.sql` (mit Test), Match-Marker in Caffeine statt `is_accepted`, Limit bei den Präferenzen (Dedupe von `wants` entfällt: der Spec-Test verlangt 400 bei Doppelten), `deck.js` (`res.ok`, Tasten), Hinweis auf `/profile/edit` im leeren Zustand.
**Nicht gebaut:** Super-Likes, Boosts, Score-Modelle (nicht verlangt). Filter nach `wants` weiter offen.
**Offen:** Ohne Standort ist "leer" vom Fall "kein Standort" nicht zu unterscheiden (kein Port liefert das). Der Grid-Interessenfilter nutzt alle Interessen des Kandidaten (`rank` liefert sie seit `003.sql`).

## 2026-12-06 — feat(chat): read receipts, typing, presence
**Was:** `002.sql` (`chat.peer_flags`), `ChatLive` (WS `chat.read`, `chat.typing`, `chat.ping`, `chat.presence`, Seite `/chat/settings`), `ChatPresence` (Caffeine: 70 s online, 1 Tipp-Signal pro 2 s), `data-read-upto`, Export `settings`, Texte de/en. Tests: `ChatPresenceTest` 9.
**Nicht gebaut:** Client-JS und Oberfläche (PR C), clusterweite Presence.

## 2026-12-06 — fix(chat): review fixes
**Was:** `media.unshare` und `shares.expires_at` (Serving prüft ihn), Unshare bei "für alle löschen" und nach `UserBlocked`, `chat.mark_read` statt UPDATE-Recht auf `conversations`, Trigger für `media_id` (nur NULL), `editMinutes` (403 `chat.edit_expired`), Startfehler ohne `ContentFilter`, Bidi- und Zero-Width-Zeichen entfernt, `origin/main` gemergt. Tests: `ChatTest` 30, `ChatSpecTest` 45, `MediaUploadTest` 36.

## 2026-12-06 — feat(chat): conversations and encrypted messages
**Was:** Neues Modul `mod-chat` (`001.sql`: `conversations`, `messages`, `hidden`, `settings` mit RLS und knappen Spaltenrechten). Senden, Verlauf mit Keyset-Pagination (50), Bearbeiten, Löschen für mich und für alle, Übersicht mit Ungelesen-Zähler, WebSocket `chat.message.new|edited|deleted`, DSGVO-Hook, Wortfilter (BLOCK 422, FLAG legt `filter_hit` ohne Text an), Rate-Limit, Texte de/en. Nachrichten-Ids als uuidv7 aus Java (`Uuid7`), Text AES-GCM mit AAD `chat.messages.body_enc:<id>`. media: `005.sql` (`media.shares`, Port `media.share`), `GET /media/{id}` für Share-Betrachter, DSGVO löscht Shares als Betrachter. `chat` ist in `tenants/dev` aktiv.
**Tests:** `ChatTest` (24) mit Attrappen `StubAuth`, `StubConnections`, `StubProfile`, `StubMedia`, `StubSecurity`; `MediaUploadTest` um 3 Fälle für `share` und die Auslieferung erweitert.
**Nicht gebaut:** Gelesen-Marken, Tippen, Online (PR B), Client-JS und Upload-Button (PR C), (Entzug des Shares: im Review-Fix nachgeholt).

## 2026-12-06 — feat(discover): preferences, skips, ranking
**Was:** Neues Modul `mod-discover`: `preferences` und `skips` mit RLS (`FORCE`), `discover.rank` (INVOKER, Ausschlüsse, Score aus Interessen und gestufter Entfernung), `Discovery` (Caffeine-Cache pro Viewer, Neuprüfung beim Abholen in einer Abfrage, Präferenzen prüfen und speichern), Routen `POST /discover/like|skip/{userId}`, Rate-Limit, Job `discover.skip_cleanup`, DSGVO-Hook. In connections: Port `related_ids` (`003.sql`).
**Tests:** 23 in `DiscoverTest`, 45 in `DiscoverSpecTest` (Ranking, RLS, IDOR, Block-Orakel, Cache, DSGVO).
**Nicht gebaut:** Deck, Grid und Präferenzen-Seite (PR B), Filter nach `wants` (kein Geschlecht in profile), Port in profile für die Interessen-Slugs.

## 2026-12-06 — feat(profile): Seiten
**Was:** `/profile/edit` (Texte, Geburtsdatum, Standort, Art. 9, Interessen, Medien) mit POST-Routen, `/u/{userId}` (nur über `card`, eine 404 für alles Unsichtbare, Entfernung über den neuen Port `distance_between`, Blockieren und Melden), `002.sql` (`audio_id`, `video_id`, `distance_between`), `setMedia` prüft die Art per `media.file_info`, `static/profile/{geo,upload,report}.js` und `profile.css`, Texte de/en. media: `GET /media/budget`. Tests `ProfilePagesTest` (15), `ProfilePagesSpecTest` (26, Test-Autor), ein Test in `MediaUploadTest`. Review-Fixes: Interessen über `interests_of` (`003.sql`), Medienformular, Ersetzen löst und löscht zuerst, `redirect: 'manual'`, Block/Melden nur mit security, Kategorie-Auswahl (nur `spam`), Erfolgstext beim Melden. Ohne JS zeigt das Melden die rohe JSON-Antwort.
**Nicht gebaut:** Retro-Profilseite, Matching-Score, Geocodierung, Auswahl der Report-Kategorie, Redirect mit Fehlermeldung im Formular (ein 400 zeigt die allgemeine Fehlerseite), Zuschneiden von Fotos.

## 2026-12-06 — feat(connections): requests, matches, removal
**Was:** Neues Modul `mod-connections`: Tabelle mit RLS, Ports `request` (prüft `from` = User der tx, Lock pro Paar, Blockprüfung, Limit 200), `is_accepted`, `remove`. Seite `/connections`, Routen request/accept/decline/withdraw/remove, WebSocket `connections.request` und `connections.match`, Abo auf `UserBlocked`, DSGVO-Hook. 18 Tests (`ConnectionsTest`, danach 30 in `ConnectionsSpecTest`) mit Attrappen für auth, security und profile.
**Nicht gebaut:** keine Gruppen, keine Notizen, keine Mail-Benachrichtigung, kein Layout-Hook für den Hinweis auf allen Seiten.
**Review-Fixes:** `UserBlocked` wird gegen security geprüft, Lock pro User fürs Limit, Abkühlzeiten (7 Tage nach Ablehnen, 24 h nach Zurückziehen) nur über DEFINER-Funktionen, `remove` nur für angenommene Verbindungen, Export und Job `connections.purge_cooldowns`, WebSocket-Fehler nach dem Commit werden nur geloggt. Tests: `ConnectionsTest` 17, `ConnectionsSpecTest` 30.

## 2026-12-06 — feat(profile): Schema, nearby, card, DSGVO
**Was:** Neues Modul `mod-profile` (`001.sql`: `profiles`, `sensitive` mit RLS und Triggern, `interests` mit 40 Einträgen, `user_interests`; Ports `card`, `nearby` (gerasterte Positionen, 5-km-Stufen), `interests_of`), `Profiles` (Schreib-API mit Prüfungen), `ProfileGdpr` (Export, Anonymisieren), Texte de/en. Art.-9-Felder verschlüsselt (AAD pro Feld und User). legal: `002.sql` und Import für `art9_orientation|religion|health` (optional), neuer Port `legal.record_own_consent(text[])`, Platzhalter in `tenants/dev/legal`, Seiten `/legal/art9_*`. `profile` ist in `tenants/dev` aktiv.
**Review-Fixes:** Raster gegen Trilateration, Standort-Limit als Trigger, kein `DELETE` für die Rolle `profile` (DSGVO anonymisiert), Viewer-Prüfung und Sperren in den Ports, 18+ per Trigger und in `card`, Radius mindestens 5, `record_own_consent` statt `record_consent`, Verschlüsselung der Art.-9-Felder.
**Tests:** `ProfileSchemaTest` und `ProfileSpecTest` laufen gegen Attrappen für auth, media und legal (`StubAuth`, `StubMedia`, `StubLegal`). Der echte Port `record_own_consent` ist in `LegalTest` abgedeckt (echtes legal, Modul wie profile).
**Nicht gebaut:** Seiten, `/u/{id}`, Standort löschen, Prüfen der Dateiart beim Hauptfoto, `distance_between`, Matching, Widerruf der Einwilligung.

## 2026-12-06 — feat(media): cleanup and notice
**Was:** Kernel: `RecurringJob.everyWithoutTx` (Handler ohne Verbindung, Test in `JobsTest`). `004.sql` (`storage_journal`), `MediaJournal` (Eintrag vor jedem `put`: Upload, Transkodierung, Löschen, DSGVO), Job `media.cleanup` (abgelaufene Chat-Medien, Journal-Waisen, hängende pending-Dateien ohne Job, `chat_daily`), DSGVO-Export mit allen Metadaten, `NOTICE.md`. Tests `MediaCleanupTest`.
**Nicht gebaut:** Verzeichnis-Listing im Storage-Port, Metriken für das Aufräumen.

## 2026-12-06 — feat(media): transcode jobs
**Was:** `Proc` (externe Programme ohne Shell, begrenzt), `MediaTranscoder` (Job `media.transcode`: prüfen, WebP/VP9+Opus/Opus, messen, Budget mit echten Werten unter dem Lock von `reserve`, Endschlüssel `media/<owner>/<id>.<ext>`, Original löschen), `MediaReviews` (Abo auf `MediaReviewed`), `MediaProcessed` in `ports` (`yb.ports.media`). Config um `photoMaxPx`, `photoQuality`, `videoBitrateKbps`, `videoMaxHeight`, `audioBitrateKbps`, `processTimeoutSeconds`, `maxParallelTranscodes`, `maxPixels`, `autoApprove` erweitert (`autoApprove` nur im Mandanten `dev`). `uses()` ist `security`. Der Start prüft, ob ffmpeg, ffprobe, vipsthumbnail und vipsheader da sind. CI installiert `libvips-tools` und `ffmpeg`. Tests: `TranscodeTest` (echte Dateien: JPEG mit GPS-EXIF aus ImageIO, VP9/Opus-WebM, Ogg, kaputte Dateien, Zeitlimit, Metadaten, HLS/concat hinter ID3, Größenlimit, Streams, fail closed; 26), `MediaTranscodeSpecTest` (15, vom Test-Autor), `ProcTest` (6), `StubSecurity` (leeres Modul, damit `uses()` auflösbar ist). Bestehende Tests nutzen `new MediaModule(Transcoder.NOOP)`.
**Review-Fixes:** Kernel: `OneTimeJob.withoutTx` (+ 2 Tests in `JobsTest`) und `TenantInfo.isModuleActive`, damit der Transcode-Job keine Verbindung hält. Ablauf mit zwei kurzen Transaktionen, Original erst nach dem Commit löschen. `-format_whitelist`, Metadaten pro Stream, bitexact, Cover nie mappen, Stream-, Pixel-, Platz- und Gesamtfrist-Grenzen, Retry statt Ablehnen bei Infrastrukturfehlern, `output_too_large`, Startfehler ohne security außerhalb von dev, `pending` mit aktivem security. `TestKernel.startFastJobs`. Nach dem Merge von security PR B: `dbUses` `security.create_case`, Fall `media_review` mit `details.kind` in tx 2; `StubSecurity` bietet `create_case` über eine Test-Migration an (auch `MediaTranscodeSpecTest` nutzt sie jetzt).
**Review-Fixes 2:** `003.sql` (`attempts`) mit `crash_loop` nach 3 Versuchen, Endschlüssel pro Lauf, `MediaProcessed` nur bei genau einer Zeile, Re-Read bei unklarem Commit. `Proc` ist überschreibbar (Test-Attrappe über `MediaModule(Proc.ProcFactory)`), `TestKernel.startFastJobs` wiederholt nach 500 ms.
**Nicht gebaut:** Aufräumen und `NOTICE.md` (PR C), Thumbnails in mehreren Größen, HEIC.

## 2026-12-06 — feat(security): Admin-Warteschlange
**Was:** Kernel: `Access.role("admin")` gilt auch für `owner` (Routen und Nav, `Access.Role.allows`), Kernel-Test. `db/security/003.sql` (`UPDATE (status)` auf `cases`). `AdminCases`: `GET /admin/cases` (offen, neueste zuerst, Filter `kind`), `GET /admin/cases/{id}` (Details, Events, Medienvorschau nach `details.kind`), `POST /admin/cases/{id}/action` (strike, ban_temp, ban_perma, approve, reject, close; `approve`/`reject` lösen `MediaReviewed` per `later` aus). Templates `admin_cases.jte` und `admin_case.jte`, Nav, Texte de und en. Tests: `AdminQueueTest` (14), `AdminQueueSpecTest` (32, Test-Autor), `KernelRoutesTest.ownerSatisfiesAdminButNotOtherRoles`, Owner-Nav in `WebPagesTest`.
**Review-Fixes:** Aktion in einer tx mit Zeilensperre (Test mit zweiter Verbindung), Strike/Sperre auch auf `decided`, doppelter Strike 409 `security.already_struck`, Labels und Filter über `page.t`, Notiz in der Ansicht auf 2000 Zeichen, Sentinel statt Sleep in den Spec-Tests. Spec-Test `closedOrDecidedCaseIs409ForEveryAction` aufgeteilt (siehe decisions).
**Nicht gebaut:** Entsperren, Einspruch (`appealed`), Paging über 100 Fälle, JS-Teilaktualisierung (normales Formular mit 303), Abonnent von `MediaReviewed` (kommt mit media).

## 2026-12-06 — feat(security): Fälle, Strikes, Sperren
**Was:** `db/security/002.sql`: `cases`, `case_events` (Trigger gegen UPDATE/DELETE/TRUNCATE), `strikes`, `bans`, Port `security.create_case` (`source` = `session_user`), interne Funktionen `add_strike` und `ban` (Owner-Schutz YB010/YB011, `auth.set_ban` und `auth.revoke_sessions` im selben tx). `dbUses` um `set_ban` und `revoke_sessions` erweitert. Config `strikes` und `categories` mit Startfehlern (`Policy`). `Moderation` (strike, ban, createCase, danach `wsHub().disconnect`). `POST /security/report` mit DB-Rate-Limit (10 pro 24 h). GDPR-Export um Meldungen, Fälle gegen den User und Sperren erweitert, Fälle bleiben beim Löschen. Texte de + en. Tests: `SecurityCasesTest` (20), `SecurityCasesSpecTest` (28, vom Test-Autor). Nach dem Review: `create_case` nur `media_review`/`filter_hit` ohne Melder für Fremde und Existenzprüfung, Lock pro User in `add_strike` und `ban`, Strike nur für Fälle gegen den User (`security.case_mismatch`), `ban` mit Fall und `until` in der Zukunft, Export mit Notiz und Strikes, unbekannte Config-Schlüssel sind Startfehler, WebSocket-Test für `disconnect`. Trigger-SQLSTATE jetzt `YB014`.
**Nicht gebaut:** Admin-Warteschlange und Aktionen (PR C), keine Entsperrung, keine Fall-Statuswechsel, `filter_hit` und `media_review` werden noch von niemandem angelegt.

## 2026-12-06 — feat(media): Upload, Budget, Auslieferung
**Was:** Neues Modul `mod-media` (`requires` auth, Ports `media.file_info(uuid)` und `media.claim(uuid, uuid, text)`). `db/media/001.sql`: `media.files`, INVOKER-Funktion `media.reserve` (Advisory Lock pro Owner, Budget oder Tageslimit, INSERT). `POST /media/upload` (`ctx.upload`, HEAVY, Magic Bytes für JPEG, PNG, WebP, MP3, Ogg, M4A, MP4/MOV, WebM, HEIC verboten), `GET /media/{id}` mit Range (eigene Auslieferung, 206 für alle Arten), `POST /media/{id}/delete`. Job `media.transcode` ruft `Transcoder` (in PR A ein No-op, Dateien bleiben `pending`). GDPR-Hook (Export der Metadaten, Löschen). Texte de und en. `media` im Mandanten `dev` aktiv. Tests: `MediaSpecTest` (35, Test-Autor), `MediaUploadTest` (32, u. a. 4 parallele Uploads gegen das Budget), `MagicBytesTest` (8), `StubAuth` als Ersatz für auth.
**Review-Fixes:** Tageszähler `media.chat_daily` (`002.sql`, Löschen zählt nicht zurück), billige Vorprüfung vor `storage.put`, Chat-Dateien nur für Besitzer und Admin, `Cache-Control: private, no-store` für nicht freigegebene und ablaufende Dateien, `reserve` nicht für PUBLIC, Löschen: Zeile zuerst, Datei danach (WARN), `Content-Length <= 0` ergibt 400. `MediaSpecTest` angepasst: `ownPendingIsServedWithHeaders` erwartet `no-store`, `expiredIs410ForOwnerAndOthers` erwartet für Fremde bei Chat 404 (und 410 bei einer Profil-Datei).
**Nicht gebaut:** Aufräumen von `media/tmp`-Waisen und abgelaufenen Chat-Dateien (PR C, auch alte `chat_daily`-Zeilen), Transkodierung, Dauer-Messung, Freigabe, Seiten, `security` in `uses()` (Modul existiert nicht, der Kernel lehnt unbekannte Namen ab), Thumbnails.

## 2026-12-06 — feat(security): Blocks und Wortfilter
**Was:** `ports`: `ContentFilter`, `Verdict`, Events `UserBlocked` und `MediaReviewed`. Neues Modul `mod-security` (requires `auth`, `dbUses` `auth.role_of`): `db/security/001.sql` (`blocks`, Port `security.is_blocked`), `POST /security/block|unblock/{userId}`, `GET /security/blocks`, Nav-Eintrag, `later(UserBlocked)` nur bei neuem Block, `WordFilter` als `ContentFilter` (NFKC, Leetspeak, Token-Grenzen, Mehrwort-Phrasen, block vor flag), GDPR-Hook, Texte de und en. Aktiv im Mandanten `dev` mit einer Beispiel-Liste. Tests: `SecurityBlocksTest` (16, mit `StubAuth`), `ContentFilterTest` (14), `SecuritySpecTest` (20, vom Test-Autor, überschneidet sich bewusst). Nach den Reviews: Filter entfernt unsichtbare Zeichen und Kombinationszeichen, faltet kyrillische und griechische Doppelgänger, Phrasen-Index; Obergrenze 1000 Blocks; FK-Race beim Blockieren gibt 404; Tests warten auf leere Job-Tabelle statt fester Sekunden.
**Nicht gebaut:** Fälle, Strikes, Sperren, Melden, Admin-Warteschlange (PR B und C), `MediaReviewed` wird noch nicht ausgelöst, kein Button zum Blockieren (kommt mit dem Profil), keine Verbindung lösen (connections abonniert `UserBlocked` später).

## 2026-12-05 — docs: README nach dem Muster von YourBrand.0.1, Kurzüberblick docs/overview.md
**Was:** Die README hat jetzt CI-Badge, Stack, eine Modultabelle mit Links auf Code und Doku und eine Doku-Liste. Neu ist `docs/overview.md`, ein Überblick, den man in 5 Minuten liest: Befehle, Aufbau, Fallen und Links. Er wird bei jeder sichtbaren Änderung nachgezogen (docmode).
**Nicht gebaut:** kein Umschreiben von AGENTS.md oder decisions.md, keine englische Fassung.

## 2026-12-05 — feat(auth): Passwort-Reset, Konto-Seite, DSGVO-Export und -Löschung, Admin-Rolle
**Was:** `db/auth/003.sql` (`UPDATE (role)` für `auth`, Trigger gegen Owner-Wechsel). `GET/POST /reset` (Job `auth.reset_request`, immer gleiche Antwort), `GET/POST /reset/confirm` (alle Sessions weg, `verified_at` gesetzt), `/account` mit Geräteliste und "Gerät abmelden" (löscht das Gerät, 404 bei fremdem), Passwort ändern (andere Sessions weg), `GET /account/export` (ZIP über `GdprService`), `POST /account/delete` (Owner nicht), `POST /account/admin` (nur Owner, `admin` vergeben und entziehen). Texte de + en, Nav "Konto". Hook (Export mit Geräten, Grabstein) war schon in PR A/B. Tests: `AuthAccountTest` (28) und `AuthAccountSpecTest` (22, vom Test-Autor). Angepasst: PR-A-Test zur `role`-Sperre (Owner-Eskalation, Owner ändern, `banned_until` bleiben gesperrt), Spaltenrecht-Test in `AuthLoginTest`, `StubLegal` mit GDPR-Hook.
**Review-Fixes:** Limit pro IP und billige Token-Prüfung vor Argon2 bei `/reset/confirm`, eigenes Limit für Passwort ändern/Löschen, Admin-Ziel bestätigt und nicht gesperrt, Reset macht alle Tokens ungültig und löscht alle Geräte, Passwortänderung macht Reset-Tokens ungültig, Reset-Job ohne Giftjob und mit Freigabe des Limits, `delete_requested_at` sperrt nach der Löschanfrage, INSERT-Trigger gegen `admin`, Tests ohne `sleep` für "keine Mail".
**Nicht gebaut:** kein Reset für gesperrte Konten mit Sonderbehandlung (der Link entsperrt nichts), kein Owner-Wechsel, kein Audit der Rollenänderungen (bekannte Lücke), Mail-Limit des Resets nur pro JVM.

## 2026-12-05 — fix(auth): Review-Fixes zu Login
**Was:** Account-Limit nur für Fehlversuche, Bypass mit bestätigtem Gerät. `__Host-`-Cookies außerhalb von `dev`. Absolute Session-Laufzeit 90 Tage. `start_session` prüft User neu und löscht Sessions desselben Geräts. Alte `yb_session` fällt immer weg. `no-store` auf Token-Seiten. Tests ohne `sleep`. 002.sql direkt angepasst (unveröffentlicht).
**Nicht gebaut:** Kernel pro Testklasse teilen (Tests haben unterschiedliche Konfigurationen, Gewinn klein gegen das Risiko). `auth.users` brauchte keine neue Migration: Die Rolle hatte nie ein tabellenweites UPDATE, nur Spalten (jetzt per Test belegt).

## 2026-12-05 — feat(auth): Login, Geräte, Sessions, Principal
**Was:** Kernel: `Access.GUEST` (nur für `ctx.nav`, Route mit GUEST ist `ModuleException`, sichtbar nur ohne Principal). `mod-auth`: `db/auth/002.sql` (`tokens.device_id`, Spalten-UPDATE-Rechte, `auth.start_session`, Ports `set_ban`, `revoke_sessions`, `role_of`), `GET/POST /login`, `GET/POST /device/confirm` (nur im selben Browser), `GET/POST /logout`, `PrincipalResolver` über `yb_session` (eine Abfrage, kein Cache, Verlängerung höchstens alle 5 min), Cookies `yb_session` und `yb_device`, Dummy-Hash-Pfad für unbekannte User, Rate-Limits pro IP (/64) und Account, Mail `auth.mail.device.*`, Nav-Einträge, `devTrustNewDevices` (nur Mandant `dev`, dort an), Job `auth.purge_expired`, GDPR-Export mit Geräten. Tests: `AuthLoginTest` (29), `WebPagesTest` für GUEST.
**Nicht gebaut:** Reset, Konto-Seite, Geräteliste und "Gerät abmelden" (PR C), kein Flash-Hinweis (Seite statt Flash, siehe decisions.md), kein Cache im Resolver, keine Rolle `security` und kein Aufruf der Ports (set_ban, revoke_sessions, role_of werden nur angeboten).

## 2026-12-05 — feat(auth): Registrierung mit E-Mail-Bestätigung und Einwilligung
**Was:** Neues Modul `mod-auth` (requires `legal`). `db/auth/001.sql`: users (mit `banned_until`, nullable E-Mail + CHECK, Unique-Index auf Handle ohne Groß/Klein, partieller Unique-Index auf einen Owner), credentials, devices, sessions, tokens. `GET/POST /register`, `GET/POST /verify`, Setup-Token beim Start ohne Owner (WARN-Log einmal). Registrierung in einer tx: User, Argon2id-Credential (Password4j 1.8.4), `legal.record_consent`, Verify-Token (nur SHA-256 in der DB), Job `auth.mail`. Leak-Prüfung per HIBP-Range (java.net.http, 2 s, fail-open), Rate-Limit pro IP (Caffeine, 5/h), Semaphore `maxParallelHashes` um Argon2. GDPR-Hook (Export, Grabstein). `TenantInfo.origin()` im Kernel. Tests: `AuthRegisterTest` mit Attrappe für `legal` (mod-auth darf mod-legal nicht kennen).
**Nicht gebaut:** Login, Geräte, Sessions, Principal (PR B), Reset, Konto-Seite (PR C), Nav-Einträge, Verify-Mail erneut senden.

## 2026-12-05 — feat(legal): versionierte Dokumente und anhängbare Einwilligungen
**Was:** Neues Modul `mod-legal` (`legal`, requires nichts). `db/legal/001.sql`: `documents` (UNIQUE kind/lang/version, sha256), `consents` (Trigger gegen UPDATE, DELETE, TRUNCATE), `state` (Standardsprache), Ports `legal.current_versions()` und `legal.record_consent(uuid, text[])` (SECURITY DEFINER, fester `search_path`, nicht für PUBLIC). Import beim Start aus `<tenantDir>/legal/<kind>.<lang>.md` (SHA-256-Vergleich, Advisory Lock). Seiten `/legal/terms|privacy|imprint` (GET, PUBLIC, LIGHT, Text in `#legal-body`). GdprHook: Export der Einwilligungen, Löschen ist ein No-op. Texte de und en, `tenants/dev/legal/*.md` als Platzhalter, `legal` im Mandanten `dev` aktiv. Kernel: `ModuleContext.tenant()` (`TenantInfo`), öffentliches `Kernel.start(cfg, secrets, crypto, tenantDir, modules)` für Tests, Test-JAR des Kernels (`PostgresTest`) für Modul-Tests. Tests: `LegalTest` (Versionen, Pflichtdokument, dev-Platzhalter, Append-only auch für Owner und Superuser, `record_consent`, Port-Grants, Escaping).
**Nicht gebaut:** keine Aufbewahrungs- oder Löschjobs für Einwilligungen, kein Admin-UI, keine Zustimmungsseite oder Route zum Einwilligen (kommt mit auth), keine Rücknahme (Widerruf) von Einwilligungen, kein DSA-Zeug, kein Markdown, keine Dokumente in anderen Sprachen als Seite (Seite zeigt nur die Standardsprache).

## 2026-12-05 — feat(demo): Demo-Seite als Vorlage
**Was:** `mod-demo` hat `GET /demo` (Seite mit Formular, `data-post`, `data-target="#demo-target"`) und `POST /demo/greet` (Feld `name`, getrimmt, 1 bis 50 Zeichen, sonst 400 `demo.name_invalid`). Templates `demo/page.jte` und `demo/greet.jte` unter `mod-demo/src/main/jte/`, `jte-maven-plugin` im Modul-POM. Der POST rendert bei `X-Requested-With: fetch` nur das Fragment (`<p id="demo-result">`), sonst die ganze Seite mit Ergebnis, so geht es auch ohne JS. Nav-Eintrag `demo.nav` (`/demo`, PUBLIC, Order 100). Texte de und en. `DemoModuleTest` startet jetzt `WebRuntime` mit vorübersetzten Templates von Kernel und Modul. Geprüft: `app.jar` (Shade) enthält die vorübersetzten Klassen beider Module (`gg/jte/generated/precompiled/{kernel,demo}`) und liefert `/demo` und `/demo/greet` gegen eine Wegwerf-Postgres, ebenso mit `devTemplates` (Arbeitsordner Repo-Root). AGENTS.md: „Seiten anlegen“.
**Nicht gebaut:** kein CSRF-Token (der Kernel prüft Origin), keine Sprachwahl pro Request, kein JS-Test von `data-post` im Browser, keine zweite Sprache in den Templates, kein Redirect nach POST (die Antwort ist die Seite selbst).

## 2026-12-05 — fix(web): Review-Findings zu Seiten, CSRF und Resolver
**Was:** `http.devTemplates` nur im Mandanten `dev` (`ConfigLoader`). Nav-Pfad ohne `//`, `.`, `..`. `app.js`: Ziel vor `preventDefault` geprüft, nur Same-Origin, kein automatisches Wiederholen eines POST (Fehlertext per `textContent`), `formaction`/`formmethod`, urlencoded per `URLSearchParams`, Abbruch der vorigen Anfrage je Ziel. Fehlerantworten mit `Vary: Accept, X-Requested-With` und `Cache-Control: private, no-store`. Der Resolver läuft nur noch unter dem LoadGuard: `/` ist eine Kernel-Route (`ModuleRoutes.kernelRoute`, LIGHT), Fehlerseiten rufen ihn nie auf und zeigen die öffentliche Navigation. `<title>` der Fehlerseite mit Status und Titel. Theme-Asset einmal berechnet. Temp-Ordner von `devTemplates` per Shutdown-Hook rekursiv gelöscht. AGENTS.md: Clients außerhalb des Browsers brauchen `Origin`, keine Zustandsänderung per GET. Dazu die Tests des Test-Autors (`WebTest`).
**Nicht gebaut:** kein JS-Test (kein Browser im Build, `app.js` nur per Textprüfung abgesichert), kein Test für den Shutdown-Hook.

## 2026-12-05 — feat(web): jte-Seiten, Layout, statische Dateien, CSRF, CSP
**Was:** Neues Paket `yb.kernel.web`: `Web.render(ctx, "<modul>/….jte", model)` (Template-Parameter `Page page` und `<Typ> model`), `Page` (`t`, `asset`, `themeUrl`, `nav`, `tenantName`), `WebRuntime` (Engine, Startseite `/`, `/static/*`, HTML-Fehlerseiten), `StaticAssets`, `Templates` (Prod: vorübersetzt, Dev: Quellordner). Kernel-Templates `layout`, `start`, `error` unter `kernel/src/main/jte/kernel/`, `static/kernel/app.js` (fetch-Tausch per `data-get`/`data-post` + `data-target`), `base.css`, erzeugte `theme.css`. `ctx.nav(textKey, path, access, order)`. `jte` 3.2.5 und `jte-maven-plugin` im Parent. `HttpServer`: CSP auf jeder Antwort, globaler CSRF-Handler (403 `http.csrf`), HTML-Fehlerseite bei `Accept` mit `text/html` vor JSON und ohne `X-Requested-With: fetch`. `/` und `/static/*` sind für Module reserviert. `tenant.json`: `http.devTemplates` (letzte Komponente von `TenantConfig.Http`), optionales `theme` (nur Hex), im Mandanten `dev` beide gesetzt. Tests: `WebPagesTest`, `WebTemplatesTest`, `ThemeConfigTest`, `HttpServerTest` sendet Origin bei POST/DELETE.
**Nicht gebaut:** kein SPA, kein Node, kein htmx, keine Accept-Language-Auswahl (immer Standardsprache), keine Sessions, keine Seiten unter `/legal/…` (die Fußzeile verlinkt sie nur), kein Modul-Template in mod-demo (kommt mit PR E), kein ETag für statische Dateien.

## 2026-12-05 — feat(http): Client-IP hinter Proxy und Upload-Limit pro Route
**Was:** `http.trustedProxies` (optional, IPs und CIDRs, IPv4 und IPv6, `TenantConfig.Http` letzte Komponente, `null` wird zu `[]`), `ConfigLoader` prüft jeden Eintrag und nennt nur den Index. `TrustedProxies` parst Literale selbst (kein DNS). `Http.clientIp(ctx)` gibt den normalisierten Text zurück: `X-Forwarded-For` nur von einem vertrauten direkten Peer, rechtester nicht vertrauter Eintrag, kaputter Eintrag stoppt am letzten vertrauten Hop. `ctx.upload(path, routeClass, access, maxBytes, UploadHandler)`: POST, 413 `http.too_large` bei fehlender oder zu großer Content-Length, der Stream bricht nach `maxBytes` ab. `BodyLimitFilter` (Servlet-Filter) begrenzt alle anderen Routen weiter auf `http.maxRequestBytes`, auch chunked, obwohl Javalins globales Limit auf das größte Upload-Limit steigt. `ModuleRoutes` prüft Content-Length auch bei normalen Routen. Tests: `ClientIpUploadTest`, Config-Test für ungültige Proxys. AGENTS.md: Client-IP und Uploads.
**Nicht gebaut:** kein `Forwarded`-Header (RFC 7239), kein `X-Real-IP`, keine Proxy-Protocol-Unterstützung, keine Zonen (`fe80::1%eth0`), kein Multipart-Parsing, keine Konfiguration des Upload-Limits in `tenant.json`, kein PUT/PATCH-Upload.
**Nach dem Review:** chunked ohne Content-Length ist auf normalen Routen 413 (Jetty-Form/Multipart-Parsing lief am Filter vorbei), `getReader()` läuft über den begrenzten Stream, `maxBytes` 1 bis 4 GiB, Überschreiten setzt ein Flag und gibt nach dem Handler 413 auch wenn er die Exception fing, Prefix `/0` und IPv4-mapped mit Prefix in `trustedProxies` verboten, Request-Attribute mit Zufallsschlüssel, IPv6-Ausgabe dokumentiert (nicht komprimiert).

## 2026-12-05 — feat(db): vom Kernel vergebene Grants auf DB-Ports
**Was:** `Module.dbPorts()` und `dbUses()` (Default leer). `Migrator.runModules(url, secrets, List<Module>)` macht alles wie `run` und danach den Port-Schritt (`DbPorts`): Format per Regex, Schema-Regeln gegen `requires`/`uses` (inaktives `uses`-Modul wird übersprungen), Objekt muss existieren, Sicherheitsprüfung der Angebote (SECURITY DEFINER, fester `search_path`, nicht für PUBLIC ausführbar über `proacl`/`aclexplode`, Views mit `security_barrier`), `GRANT USAGE`/`EXECUTE`/`SELECT` aus aufgelöstem `regprocedure`/`regclass`. Abgleich in `kernel.port_grants` (kernel/005, RLS FORCE): nicht mehr deklarierte Rechte werden widerrufen, nie `USAGE` auf eigenes Schema oder `kernel`. `Kernel` nutzt `runModules`. `00-roles.sh` legt Schema `ext` mit `cube` und `earthdistance` an (Superuser nötig). `PostgresTest.resetDb` lässt `ext` stehen. **Die Dev-DB muss neu angelegt werden:** `docker compose -f compose.dev.yml down -v && docker compose -f compose.dev.yml up -d`. AGENTS.md hat den neuen Abschnitt „DB-Ports zwischen Modulen“.
**Nicht gebaut:** kein Port für Schreibzugriffe oder Tabellen (nur Funktionen und Views), keine Prüfung des Funktions-Owners, keine Prüfung der Funktionskörper, keine Grants für `yb_kernel`, kein Aufräumen verwaister `port_grants`-Zeilen gelöschter Rollen außer beim Abgleich.

## 2026-12-05 — feat(ports): Modul für geteilte Ports und Event-Typen
**Was:** Neues Maven-Modul `ports` (`yb.ports`, nur `package-info`), im Parent unter `<modules>` und `<dependencyManagement>`, ohne Dependencies. Der Kernel hängt nicht daran, `mod-demo` schon (Vorlage). AGENTS.md: Struktur, „Neues Modul anlegen“ und zwei Regeln (Event-Typen und Ports nur in `ports`, kein `mod-*` sieht ein anderes). `decisions.md`: Entscheidung zum Ablageort, der offene Punkt bei den Events ist damit beantwortet. `ModuleDependencyRulesTest` im Kernel liest `ports/pom.xml` (keine Dependencies außer `test`), jede `mod-*/pom.xml` (keine Dependency auf ein anderes `mod-*`) und `kernel/pom.xml` (kein `ports`).
**Nicht gebaut:** keine Ports oder Events (kein Platzhalter), kein Maven-Enforcer, keine ArchUnit-Prüfung der Importe.

## 2026-12-05 — feat(storage): Storage-Port mit sicherer lokaler Platte
**Was:** `Storage` (`put`, `get`, `exists`, `delete`) und `LocalDiskStorage` unter `<storage.path>/<slug>/`, pro Modul gebunden (`ctx.storage()`, Keys beginnen mit `<modul>/`). Key per Whitelist, `..`, `//`, `\`, `%` und `/` am Ende abgelehnt. Kein Symlink auf dem Pfad, jede Komponente mit `NOFOLLOW_LINKS` geprüft (`get` 404, `exists` false, `put`/`delete` `IllegalArgumentException`). Verzeichnisse einzeln angelegt, nie `createDirectories`. Schreiben in `.tmp-*.part`, dann `ATOMIC_MOVE`. Zu viel → 413 `storage.too_large`, zu wenig → 400 `storage.size_mismatch`, Temp wird gelöscht. `tenant.json` hat optional `storage` (`type` nur `local`). Kernel erlaubt das Text-Präfix `storage.`, Texte in de und en. `data/` in `.gitignore`.
Nach dem Review: `copy` ohne Überlauf bei `size` nahe `Long.MAX_VALUE`, ein `read` mit 0 Bytes ist ein Fehler statt Endlosschleife. `get` gibt nur bei fehlender Datei oder Symlink am Ziel 404, alles andere (Rechte, EMFILE, EIO) ist `UncheckedIOException`. Modulnamen `http`, `ws`, `storage` reserviert. Angelegte Verzeichnisse mit `rwx------`. Tests für Randfälle (Punkt-Segmente, Root als Symlink, Verzeichnis/Datei als Ziel, parallele `put`, Config, `ctx.storage()`). `size` hat keine Obergrenze, das Modul begrenzt selbst.
**Nicht gebaut:** kein RustFS/S3, keine Medienverarbeitung, keine Metadaten (`contentType` wird geprüft, nicht gespeichert), kein Aufräumen leerer Verzeichnisse oder alter Temp-Dateien, kein Schutz vor TOCTOU (Root darf nur für die App schreibbar sein).

## 2026-12-05 — feat(mail): Mail-Port mit Log-Implementierung
**Was:** `yb.kernel.mail`: `Mail.send(MailMessage)`, `MailMessage(to, subject, textBody)` prüft Adresse (genau ein @, kein Zeilenumbruch, auch U+2028/2029/0085) und Betreff gegen Header-Injection, Meldungen ohne Wert. `LogMail` schreibt auf Logger `yb.mail.dev`. `Mails.fromConfig(slug, cfg)`: `null` ohne Block, `log` nur im Mandanten `dev`, unbekannter Typ → `ConfigException`, WARN beim Start. `tenant.json`: optionaler Block `mail {type, from}` (`TenantConfig.mail` am Ende, Konstruktor ohne `mail` bleibt), `ConfigLoader` prüft `mail.type` und `mail.from`. `Kernel.start` baut die Mail vor Migration und DB, `ctx.mail()` wirft ohne Block eine `ModuleException`. `tenants/dev/tenant.json` mit Log-Mail.
Nach dem Review: alle ISO-Steuerzeichen (außer Tab im Betreff) und U+2028/2029 verboten, Adress-Whitelist (`MailAddress`, geteilt von `ConfigLoader` und `MailMessage`) statt nur @-Prüfung, `Mails.fromConfig` prüft `from`, Test `MailConfigTest` (Steuerzeichen, Adress-Sonderzeichen, Config-Fehler, `ctx.mail()` ohne Block, Startfehler vor der DB), U+2028/2029 im Source als Escapes.
**Nicht gebaut:** kein SMTP, keine HTML- oder Anhang-Mails, keine Queue und kein Retry, keine Templates, kein Test von mir (Handoff-Tests schreibt der Test-Autor).

## 2026-12-05 — feat(gdpr): Export und idempotentes Löschen über Modul-Hooks
**Was:** `kernel/004.sql`: `kernel.gdpr_requests` (Nachweis ohne Inhalte, RLS mit `FORCE`, nur `yb_kernel`, Module bekommen nichts). `ctx.gdpr(GdprHook)` nur in `start(ctx)`, einmal pro Modul. `Gdpr` (Port, `ctx.port(Gdpr.class)`): `export(user)` ruft die Hooks in Startreihenfolge je in `tx(<modul>, user)` und baut ein ZIP (`<modul>.json`, `manifest.json`), ein werfender Hook gibt keine Bytes und keine Zeile. `requestDelete(user, opts)` legt die Zeile und den Job `kernel.gdpr_delete` in einer Kernel-tx an (neu `Db.kernelTx`, bindet die Verbindung wie `tx`). Der Job ruft die Hooks in umgekehrter Reihenfolge je in eigener Modul-tx, trägt danach `modules_done` ein (Retry überspringt fertige Module), setzt `status = 'done'` und schließt die WS-Verbindungen des Users. Kernel-Tasks: kein Modul kann `kernel.*` einplanen, weil `kernel` als Modulname reserviert ist und die Policy `split_part(task_name,'.',1) = current_user` verlangt, also keine zusätzliche Sperre nötig.
**Nach dem Review:** Der Port ist das schmale `GdprService` (`export`, `requestDelete`), `Gdpr` ist paketprivat, Hooks registriert nur der Kernel über `GdprRegistry` mit dem Modulnamen des Kontexts (vorher konnte jedes Modul über `ctx.port(Gdpr.class)` einen Hook unter fremdem Namen eintragen). `gdpr_requests.modules` hält die Module der Anfrage, der Job arbeitet genau diese Liste ab und lässt die Anfrage offen (WARN, Exception, Retry), wenn ein Modul keinen Hook mehr hat. Eine offene Löschanfrage pro User (Partial Unique Index), die zweite bekommt die Id der ersten. Fehlende Zeile im Job: WARN, Job endet. Hook-Fehler: Log und Exception ohne Originaltext und Cause, nur Modul, Anfrage, Klasse, SQLState. Start-WARN pro Modul ohne Hook, `modulesWithoutHook` im Manifest. `Db.kernelTx` setzt `statement_timeout`. `export` und `requestDelete` in einer tx sind sofort ein Fehler.
**Nicht gebaut:** keine HTTP-Route (auth), keine Aufbewahrungsfristen, kein Export als Job, kein Löschen der Nachweiszeilen, kein Hook-Ergebnis für Delete (nur Erfolg oder Exception).

## 2026-12-05 — feat(crypto): Feldverschlüsselung und Such-Hash
**Was:** `Crypto.fromEnv` liest `YB_CRYPTO_KEYS`, `YB_CRYPTO_ACTIVE`, `YB_SEARCH_KEY`. `FieldCrypto` (AES-256-GCM, AAD Pflicht, Key-ID-Byte für Rotation), `SearchHash` (HMAC-SHA256 mit context). `ctx.crypto()`, `Main` bricht ohne gültige Keys ab. `.env.example` und README mit `openssl rand -base64 32`. Tests vom Test-Autor-Sub, nur aus dem Handoff geschrieben. Nach dem Review: Such-Key gleich einem Crypto-Key ist Startfehler, Tests für Längenpräfix, Canary-Eingaben ohne Leak und ohne Cause, Key-ID 255, gleiche ID mit anderem Key, gekippte Key-ID. README schreibt Keys direkt in `.env`.
**Nicht gebaut:** kein KMS/Vault, keine Verschlüsselung bestehender Daten, kein Re-Encrypt-Job für Rotation, keine String-Helfer (`encryptString`), kein Normalisieren im `SearchHash`.

## 2026-12-05 — feat(settings): Live-Settings mit Audit
**Was:** `kernel/003.sql`: `kernel.settings` und `kernel.settings_audit` mit RLS (`FORCE`), Audit-Trigger mit `SECURITY DEFINER`-Funktion. Migrator vergibt `SELECT, INSERT, UPDATE` auf `kernel.settings`. `ctx.setting(name, type, default)`, `ctx.settings().get/set`. Caffeine-Cache 5 s. `SettingsTest`: Default ohne Zeile, `set` + `get` mit vorher gefülltem Cache, genau ein Audit-Eintrag pro `set` mit altem und neuem Wert und `by`, fremde Settings weder lesbar noch schreibbar, Audit für Module ohne jedes Recht, direktes `UPDATE` erzeugt Audit, falscher Typ in der DB → Warnung und Default, undeklarierter Name, Deklarationsregeln. Nach dem Review: `UPDATE` nur auf `(value, updated_at, updated_by)` (kein Umbenennen, kein `LOCK TABLE`), `updated_at`/`updated_by` per `BEFORE`-Trigger aus der tx, kein Audit ohne neuen Wert, Wert höchstens 64 KiB, Jackson ohne Umwandlung von Skalaren, `invalidate` im `finally`, keine Primitive. Tests dafür plus Upsert auf fremde Zeile und `yb_kernel` ohne Schreibrecht.
**Nicht gebaut:** kein Admin-UI, kein `delete` für Settings, kein Lesen des Audits durch den Kernel, keine Invalidierung über JVMs hinweg, keine generischen Typen (`List<String>` über `Class<T>` nicht ausdrückbar), kein Test für den Ablauf der 5 s (würde 5 s warten), keine Aufbewahrungsfrist für das Audit.

## 2026-12-05 — feat(texts): Texte pro Modul mit Overrides pro Mandant
**Was:** `Texts` lädt `texts/<quelle>/<sprache>.properties` für Kernel und Module, prüft Präfix, Doppelte und die Vollständigkeit der Standardsprache, wendet `tenants/<slug>/texts/` an (über das neue `Kernel.start(cfg, secrets, tenantDir)`). `get(lang, key, args…)` mit Fallback und eigenem `{n}`-Ersetzen. `tenant.json` hat `texts` als Pflichtfeld. Kernel-Texte für alle `http.*`- und `ws.*`-Codes in de und en. `title` in problem+json und im WS-Fehler-Frame aus den Texten. `ctx.texts()`. `TextsTest` und angepasste HTTP- und WS-Tests. Nach dem Review: ClassLoader pro Modul, dieselbe Datei zweimal im Classpath ist ein Startfehler, `null` als Sprache heißt Standardsprache, Platzhalter nur `{0}`–`{999}` ohne führende Null, Warnung für Override-Dateien ohne `.properties`, Test über die Vollständigkeit der Kernel-Texte.
**Nicht gebaut:** kein `Accept-Language`, kein Plural, keine Zahl- oder Datumsformate, kein Neuladen zur Laufzeit, keine Texte für `mod-demo` (es hat keine eigenen Codes), keine Übernahme alter Übersetzungen, keine Texte für dynamische Codes wie `http.status_418`.

## 2026-12-05 — feat(ws): 1012 beim Shutdown
**Was:** `Kernel.stop()` ruft vor HTTP `WebSockets.closeAll`: alle Verbindungen mit 1012, danach keine neuen (503 `ws.restarting`, bei einem Wettlauf Close 1012), höchstens 2 s Warten auf die Clients. Nach dem Review statt Javalins automatischer Pings ein eigener Ping-Thread, der stumme Verbindungen nach dem Idle-Timeout schließt (Javalins Pings hätten den Idle-Timer immer wieder zurückgesetzt). `WsShutdownTest`: `stop()` → beide Clients bekommen 1012 (ohne `closeAll` 1006), nach `closeAll` 503, stummer Client wird geschlossen. `ws.maxMessagesPerSecond` mindestens 5, weil Pongs mitzählen.
**Nicht gebaut:** kein eigenes Ping-Intervall in der Config, kein Draining laufender Handler.

## 2026-12-05 — feat(ws): Räume aus den Modulen, publish, join/leave, disconnect
**Was:** `ctx.rooms(user -> Set<String>)` wird bei jeder Verbindung für jedes Modul aufgerufen, dazu `user:<uuid>`. Fremdes Präfix → verworfen mit Warnung, Exception → Verbindung ohne diese Räume, Log mit `logId`. `ctx.wsHub()` mit `publish`, `join`, `leave`, `disconnect`. Raum-Map ohne leere Räume. Modulname `user` reserviert. `mod-demo`: `demo.echo` und `demo:all`. `WsRoomsTest` und `DemoModuleTest`. Nach dem Review: `user:<uuid>` sofort bei der Anmeldung, `leave` während `rooms` bleibt wirksam, ein Sendefehler bricht `publish` nicht ab.
**Nicht gebaut:** kein Broker, keine Persistenz von Nachrichten oder Räumen, keine Liste der Räume für Module, kein Limit für ausgehende Frames.

## 2026-12-05 — feat(ws): /ws mit Login und Origin-Prüfung
**Was:** `WebSockets` hängt `/ws` ein. `wsBeforeUpgrade` prüft Origin (403), Principal über den HTTP-Resolver (401), Verbindungs-Limits (503). `ctx.ws(type, handler)` mit Präfix-Regel, `WsCall` mit `principal()`, `data()`, `reply()`. Fehler als Frame `{"type":"error","code":…}`. Größe (1009) und Flut (1008, auch Pings) schließen die Verbindung. `tenant.json`: `http.allowedOrigins` und `ws` als Pflichtfelder. `WsTest` gegen den echten Server mit `java.net.http.WebSocket`.
**Nicht gebaut:** keine Räume (PR B), kein Graceful Close (PR C), keine Binary-Nachrichten, kein Limit für ausgehende Frames, kein LoadGuard auf `/ws`.

## 2026-12-05 — feat(events): emit synchron, later als Job
**Was:** `ctx.events()` mit `on`, `emit` (synchron, gleiche tx und Verbindung) und `later` (Job `<modul>.event` mit `{type, payload}`). Das Fan-out läuft pro Abonnent in eigener tx unter eigener Rolle. Dafür hat `Jobs` einen Kernel-Task-Typ ohne tx-Hülle (`registerKernelTask`) und `forModule`. `EventsTest`: werfender emit-Handler → kein Commit, emit auf derselben Verbindung (und unter der Rolle des Auslösers), emit außerhalb tx → Fehler, later + Rollback → nichts, later + Commit → beide Abonnenten unter eigener Rolle, einmal werfender Abonnent → Retry des ganzen Jobs, idempotente Wirkung genau einmal, unbekannter Typ → Fehler ohne Deserialisierung. Nach dem Review: Savepoint um `emit` (gefangene Exception → Wirkungen der Abonnenten weg, getestet), Payload einmal vor dem Fan-out lesen (null, fehlend, kaputt → Fehler, kein Abonnent sieht etwas, getestet), `java.time` im Event-Mapper (getestet), `later` außerhalb tx immer ein Fehler, `<modul>.event` als eigener Job-Name → „reserviert“.
**Nicht gebaut:** keine Outbox, keine Event-Tabelle, kein Messaging nach außen, keine Grants auf DB-Ports, keine Reihenfolge-Garantie über die Registrierung hinaus.

## 2026-12-05 — feat(jobs): tx-gebundene Jobs unter Modul-Rollen
**Was:** db-scheduler 17.3.0 mit `JacksonSerializer`. `kernel/002.sql` legt `kernel.scheduled_tasks` mit RLS an. Der Migrator gibt jedem Modul `SELECT, INSERT` darauf. `ctx.job(OneTimeJob|RecurringJob)` und `ctx.jobs().schedule(...)` über `TxDataSource` in der laufenden tx. Der Scheduler läuft auf dem Kernel-Pool, die Handler in `tx(<modul>)`. `tenant.json` hat neu `jobs.threads`. `mod-demo` hat `demo.tick` (60 s, loggt nur). Kernel-Pool hat `2 + jobs.threads` Verbindungen. `schedule` setzt einen Savepoint, damit ein Konflikt mit einer parallelen tx nur `false` ergibt. `JobsTest`: Commit → läuft als `testa`, Rollback → kein Job, außerhalb tx → Fehler, fremder Job → Fehler, RLS (fremdes Präfix, fremde Zeilen unsichtbar, kein UPDATE/DELETE), `task_data` ist JSON, Java-Payload scheitert ohne `readObject`, gleiche id zweimal → einmal, parallele gleiche id → zweite tx bekommt `false` und committet, zwei Scheduler → jeder von 20 Jobs genau einmal und beide haben gearbeitet, wiederkehrender Job ≥ 2×, Retry nach Exception. `JobsRegistrationTest`: Präfix, Namensmuster, doppelt, nach dem Start. `JobsStartAbortTest`: HTTP-Port belegt → kein Scheduler-Thread bleibt. Config: `jobs` fehlt, `threads` 0 und 65.
**Nicht gebaut:** keine Job-UI oder -Abfrage, kein `cancel`/`reschedule` für Module, keine Prioritäten, kein eigener Backoff, kein Retry-Maximum, kein `schedule()` während `start()` der Module.

## 2026-12-05 — fix(http): Routen nur während des Starts
**Was:** Aus dem Review von #6: `route()` oder `principalResolver()` nach dem Start wurde still ignoriert, weil Javalin dann schon läuft. Jetzt ist das eine `ModuleException`. Getestet über einen gespeicherten `ModuleContext`.
**Nicht gebaut:** kein generelles Einfrieren des `ModuleContext` (Ports usw.).

## 2026-12-05 — feat(http): LoadGuard pro Lastklasse
**Was:** `http.limits` (light/normal/heavy, je 1–10000, Pflicht) in `tenant.json`, Dev 200/50/5. `ModuleRoutes.install` legt pro `RouteClass` eine `Semaphore` an. Jeder Request auf eine Modul-Route ruft vor Resolver und Access `tryAcquire()` ohne Warten auf, sonst 503 `http.overloaded` mit `Retry-After: 1`. Freigabe im `finally`. `/health` ist ausgenommen. `LoadGuardTest` (Limit 1): zweiter paralleler Request sofort 503 und Resolver nicht aufgerufen, danach 200, Freigabe nach Exception, `/health` 200 bei allen drei Klassen voll.
**Nicht gebaut:** kein Rate-Limit pro IP oder User, kein Warten beim Acquire, keine Metriken, keine Freigabe für asynchrone Handler.

## 2026-12-04 — feat(http): Modul-Routen mit Access-Kontrolle
**Was:** `ctx.route(...)` und `ctx.principalResolver(...)` im `ModuleContext`. `ModuleRoutes` prüft beim Start und wickelt jeden Handler ein (Principal → Access → Handler). `Access` (PUBLIC/USER/role), `Principal`, `PrincipalResolver`, `Http.principal`/`requirePrincipal`, `RouteClass` (noch ohne Wirkung). Javalins `HttpResponseException` wird über eine feste Code-Tabelle zu problem+json, die Message nie in die Antwort. Die `error(…)`-Handler sind damit weg. `mod-demo` hat `GET /demo/hello` (PUBLIC) und `GET /demo/me` (USER, ohne auth 401), getestet ohne DB in `DemoModuleTest`.
**Nicht gebaut:** kein Login- oder Session-Code, keine Wirkung von `RouteClass`, keine Normalisierung von Pfadparametern beim Duplikat-Check, kein eigener Handler-Typ.

## 2026-12-04 — feat(http): problem+json, Security-Header, Request-Größe
**Was:** `HttpServer` baut Javalin jetzt an einer Stelle: Security-Header in `before`, `maxRequestSize` aus dem neuen Pflichtfeld `http.maxRequestBytes`, Fehler-Mapping auf problem+json (`ApiError`, 404/405/413 von Javalin, sonst 500 mit `logId`). Der Kernel hängt `/health` darüber ein. Dev-`tenant.json`: `poolSizePerModule` 3, `maxRequestBytes` 1 MB. Das Verhalten von Javalin 7.3.0 (Einheit und Zeitpunkt von `maxRequestSize`, 405 nur mit `prefer405over404`, `after` auch nach Exceptions) wurde per Wegwerf-Programm geprüft, weil die Doku es offen lässt.
**Nicht gebaut:** kein Vorab-Check auf `Content-Length`, keine CSP, kein CORS, kein Wrapper über Javalins Handler. `ApiError` lässt zusätzlich nur Status 400–599 zu.

## 2026-12-04 — fix(test): Logger für die Kernel-Tests
**Was:** In den Kernel-Tests fehlte ein SLF4J-Provider (Logback steckt nur in `app`). Javalin gab deshalb pro Start einen Hinweis-Block aus, und SLF4J fiel auf NOP zurück, Log-Ausgaben gingen verloren. Jetzt hängt `logback-classic` mit Scope `test` am Kernel, und `logback-test.xml` steht auf WARN. Sichtbar bleiben nur die gewollten ERROR-Zeilen der Tests mit dem kaputten Modul `broken`.
**Nicht gebaut:** kein Logging-Setup für `mod-demo`- und `app`-Tests (dort keine Warnung), keine Tests auf Log-Ausgaben.

## 2026-12-04 — feat(db)!: Login-Rolle und Pool pro Modul
**Was:** Schließt die Injection-Lücke des SET-ROLE-Modells (Details in decisions.md). Der Migrator legt pro Modul eine Login-Rolle an und setzt bei jedem Start das HMAC-Passwort aus `ModulePasswords`. `Db` öffnet nach dem Migrator einen Kernel-Pool (`yb_kernel`, fest 2) und einen Pool pro Modul (`ApplicationName=yb-<slug>-<modul>`). `tx` macht kein `SET ROLE` mehr, Abbruch und `stop()` schließen alle Pools. Die Config ist umbenannt: `YB_DB_KERNEL_PASSWORD`, neu `YB_DB_MODULE_SECRET` (≥ 32 Zeichen), `db.poolSizePerModule` (1–20). Neue Tests: Rollenwechsel und Injection scheitern, `yb_kernel` liest nichts, keine Mitgliedschaften, Migrator nur ADMIN, `ModulePasswordsTest`, alle Pools nach Modulfehler zu.
**Nicht gebaut:** keine Umstellung alter DBs, kein `CONNECTION LIMIT`, kein RLS, kein clientseitiges SCRAM-Hashing. Der Kommentar in `db/demo/001.sql` nennt noch `yb_app`, bleibt aber, weil angewendete Migrationen nicht geändert werden.

## 2026-12-04 — chore: PR-Arbeitsweise
**Was:** Ab jetzt ist ein logischer Step ein PR, und gemerged wird nur per Squash. AGENTS.md hat dazu einen Abschnitt „Arbeitsweise“ (ersetzt „kein Push“), dazu kommt ein PR-Template. Die Repo-Einstellungen sind per `gh repo edit` gesetzt: nur Squash mit dem PR-Titel als Commit-Titel, Branch wird nach dem Merge gelöscht.
**Nicht gebaut:** keine Branch-Protection, kein Auto-Merge, keine CODEOWNERS.

## 2026-12-04 — docs(db): Start mit DB, Migrationsregeln, Entscheidungen
**Was:** README: `.env`, Compose, Env laden, Docker ohne sudo. AGENTS.md: Struktur und Regeln für Migrationen und DB-Zugriff. decisions.md: Rollenmodell, Dateinamen, Advisory-Lock, Ausnahme für `current_user_id`, ModuleDb.
**Nicht gebaut:** kein Ops-Handbuch, kein Diagramm.

## 2026-12-04 — test(db): Migrator, Isolation, tx, Rollen, Kernel mit DB
**Was:** 19 neue Tests gegen `postgres:19` mit dem echten `00-roles.sh`:
- `MigratorTest`: frisch, zweiter Lauf, geänderte Datei, fehlende Datei, fehlschlagende Migration, zwei Migratoren parallel.
- `IsolationTest`: eigenes Schema lesbar, fremdes „permission denied“, `yb_app` ohne tx sieht nichts, `SET ROLE yb_migrator` scheitert.
- `TxTest`: `current_user_id`, Rollback, tx in tx, Statement-Timeout, ModuleDb-Rolle.
- `RolesTest`: `yb_app` ohne Rechte; Mitgliedschaften INHERIT FALSE, SET TRUE.
- `KernelDbTest`: Pool nach Modulfehler zu (über `pg_stat_activity`), `/health` 503 bei pausiertem Container.

52 Tests, dreimal hintereinander grün.
**Nicht gebaut:** keine Test-Helfer-Bibliothek, keine Parametrisierung.

## 2026-12-04 — feat(demo): Beispiel-Migration für mod-demo
**Was:** `db/demo/001.sql` legt `hello` an und gibt der Rolle `demo` per explizitem GRANT `SELECT, INSERT` darauf. Gegen die Dev-DB: `kernel.migrations` enthält `kernel/1` und `demo/1`. `yb_app` ohne SET ROLE bekommt „permission denied for schema demo“, mit `SET LOCAL ROLE demo` klappt das Einfügen.
**Nicht gebaut:** kein DB-Zugriff im `DemoModule`.

## 2026-12-04 — feat(kernel): DB im Startablauf und in /health
**Was:** Start: Module auflösen → migrieren → Pool öffnen → Module starten → HTTP. Scheitert etwas nach dem Pool, schließt der Kernel ihn, bevor die Exception rausgeht. `stop()` beendet erst HTTP, dann den Pool. `/health` macht `SELECT 1` mit höchstens 1 s Wartezeit und antwortet mit 200 `"db":"ok"` oder 503 `"db":"down"`. `ModuleContext.db()` liefert `ModuleDb`. `Main` liest die DB-Secrets und bricht bei Config-, Modul- oder DB-Fehler mit einer Zeile ab. HikariCP loggt erst ab WARN. Test-Basisklasse `PostgresTest` (Testcontainers, `postgres:19`, echtes `00-roles.sh`) schon hier, damit `HealthTest` und `KernelModuleTest` grün bleiben.
**Nicht gebaut:** kein Retry bei fehlender DB beim Start, kein Health-Cache, keine Trennung von Readiness und Liveness.

## 2026-12-04 — feat(db): App-Pool mit tx() und ModuleDb
**Was:** `Db` hält den HikariCP-Pool als `yb_app` (autoCommit=false, ApplicationName `yb-<slug>`). `tx(module, user, fn)` prüft, ob das Modul aktiv ist, setzt `SET LOCAL ROLE`, setzt `app.user_id` und `statement_timeout` per parametrisiertem `set_config`, bindet die Verbindung per `ScopedValue` (so wird ein tx in tx erkannt) und macht Commit bzw. bei jeder Exception Rollback. `ModuleDb` bindet den Modulnamen fest. Gegen die Dev-DB geprüft.
**Nicht gebaut:** kein `TxDataSource`, kein Read-only-tx, keine Retries, kein zweiter Pool, keine Query-Helfer.

## 2026-12-04 — feat(db): Mini-Migrator mit Rolle und Schema pro Modul
**Was:** `Migrator.run` nimmt eine Verbindung als `yb_migrator` und einen Advisory-Lock und legt `kernel.migrations` per Bootstrap an. Danach migriert er erst `db/kernel/`, dann jedes Modul: NOLOGIN-Rolle, `GRANT … TO yb_app WITH INHERIT FALSE, SET TRUE`, Schema, USAGE auf das eigene Schema und auf `kernel`, dann jede neue Datei in einer eigenen Transaktion. Er bricht ab bei abweichender Checksumme, fehlender Datei oder fehlgeschlagenem SQL. `db/kernel/001.sql` legt `kernel.current_user_id()` an. Bezeichner werden geprüft (dieselbe Regex wie für Modulnamen) und immer gequotet. Gegen die Dev-DB geprüft, der zweite Lauf ändert nichts.
**Nicht gebaut:** keine Down-Migrationen, kein Repair-Kommando, kein Dry-Run, keine Platzhalter im SQL.

## 2026-12-04 — feat(config): Pflicht-Block db und DB-Secrets aus Env
**Was:** `tenant.json` hat jetzt den Pflicht-Block `db` (url `jdbc:postgresql://`, poolSize 1–100, statementTimeoutMs 100–60000). `ConfigLoader.dbSecrets(env)` liest `YB_DB_MIGRATOR_PASSWORD` und `YB_DB_APP_PASSWORD`; die Fehlermeldung nennt nur die Variable. Der `toString()` von `DbSecrets` verbirgt die Werte, damit kein Log sie zeigt. Usernamen sind fest.
**Nicht gebaut:** keine Usernamen in der Config, keine weiteren Pool-Optionen, keine Secret-Datei.

## 2026-12-04 — chore(db): Dev-DB per Compose mit Rollen-Skript
**Was:** `compose.dev.yml` mit `postgres:19`, nur an 127.0.0.1:5432 gebunden, DB `yb`, benanntes Volume. Secrets kommen aus `.env`, committet ist nur `.env.example`. `deploy/db/init/00-roles.sh` legt `yb_migrator` (LOGIN CREATEROLE NOINHERIT) und `yb_app` (LOGIN NOINHERIT) an, macht `yb_migrator` zum Owner der DB und entzieht PUBLIC alles. Passwörter gehen nur als psql-Variablen rein.
**Nicht gebaut:** kein App-Container in Compose, kein Healthcheck, kein pgAdmin.

## 2026-12-04 — fix(module): unbekannte Namen in requires/uses
**Was:** `resolve` bricht ab, wenn `requires` oder `uses` eines gefundenen Moduls einen Namen enthält, den kein Modul trägt. Bisher wurde ein Tippfehler in `uses` still ignoriert. Dazu zwei Tests.
**Nicht gebaut:** keine „meintest du …“-Vorschläge.

## 2026-12-04 — docs(module): Ressourcen gehören dem Kernel
**Was:** Entscheidung festgehalten: kein `stop()` am Modul, der Kernel räumt ab Schritt 3 in umgekehrter Reihenfolge auf.
**Nicht gebaut:** kein Aufräum-Code (kommt ab Schritt 3).

## 2026-12-04 — docs(module): Modul-Anleitung und Entscheidungen
**Was:** In AGENTS.md: Struktur nachgezogen, neuer Abschnitt „Neues Modul anlegen“. In decisions.md: Namensregel, ModuleContext als Klasse, deterministische Sortierung.
**Nicht gebaut:** kein Modul-Generator, keine Doku zu Port-Konventionen (kommt mit dem ersten echten Port).

## 2026-12-04 — test(module): Loader, Ports und Kernel-Start
**Was:** `ModuleLoaderTest` mit 11 Regeln (der Zyklus-Test prüft auch, dass ein Modul hinter dem Zyklus nicht genannt wird), `PortsTest` (4) und `KernelModuleTest` (ein werfendes Modul bricht ab, `/health` listet die Module in Startreihenfolge).
**Nicht gebaut:** keine gemeinsame Test-Fixture, jede Testklasse hat ihr eigenes kleines Record.

## 2026-12-04 — feat(demo): Modul mod-demo als Vorlage
**Was:** `DemoModule` (Name `demo`) hängt nur an `kernel`, ist über `META-INF/services` registriert, liest `greeting` (Default „hallo“) und loggt eine Zeile. Im dev-Tenant aktiv mit „servus“. Im JAR liefert `/health` `"modules":["demo"]`, damit ist der ServicesResourceTransformer belegt.
**Nicht gebaut:** kein Port im Demo-Modul, keine Tests im Modul.

## 2026-12-04 — feat(kernel): Module beim Start laden
**Was:** `Kernel.start(cfg)` → `start(cfg, ServiceLoader)`: resolve, Ports-Registry, Module in Reihenfolge starten, erst dann HTTP. Ein Fehler in `start` bricht ab, die Meldung nennt das Modul, der Stacktrace geht ins Log. Start-Zeile und `/health` zeigen die Module in Startreihenfolge. `Main` behandelt `ModuleException` wie `ConfigException`.
**Nicht gebaut:** keine gemeinsame Basis-Exception (ein zweites `catch` reicht), kein Stoppen schon gestarteter Module bei einem Fehler (es gibt kein `stop()` am Modul).

## 2026-12-04 — feat(module): ModuleLoader.resolve
**Was:** Reine Logik ohne ServiceLoader. Prüft Namen (Postgres-Bezeichner, `kernel` reserviert, keine Duplikate), aktiv ↔ gefunden und `requires`. Danach Kahn-Sortierung über `requires` + aktive `uses`, bei Gleichstand alphabetisch. Bei einem Zyklus nennt die Meldung nur die Module im Zyklus, nicht die dahinter.
**Nicht gebaut:** keine Graph-Klasse, keine Prüfung von `uses` auf unbekannte Namen, kein Caching.

## 2026-12-04 — feat(module): Modul-SPI mit Ports
**Was:** `Module` (name, requires, uses, start), `ModuleContext` als finale Klasse (eigener Config-Block, nie null; provide/port/optionalPort), `Ports` als Registry mit genau einem Anbieter pro Port und `ModuleException`.
**Nicht gebaut:** keine Routen/DB/Jobs im Context, kein `stop()` am Modul, keine Port-Metadaten.

## 2026-12-04 — chore(deps): Javalin 7.3.0, JUnit 6.1.3
**Was:** Javalin nach der Regel „neueste stabile 7.x“, JUnit 6 nach Entscheidung des Users. Build, 7 Tests und Smoke-Test mit `/health` sind grün.
**Nicht gebaut:** keine weiteren Updates nebenbei.

## 2026-12-04 — docs: JDK-Fix nachgetragen
**Was:** `java-25-openjdk-devel` ist installiert, der Build läuft ohne `JAVA_HOME`. `errors.md` und `AGENTS.md` angepasst.
**Nicht gebaut:** —

## 2026-12-04 — docs: README, AGENTS.md, errors.md
**Was:** README für Menschen, AGENTS.md mit Struktur, Befehlen und Regeln, `errors.md` mit dem JRE-statt-JDK-Problem.
**Nicht gebaut:** kein `architecture.md` (der Handoff will `decisions.md`, die Struktur steht in AGENTS.md), kein CONTRIBUTING, kein Changelog.

## 2026-12-04 — chore(ci): GitHub-Actions-Build
**Was:** Bei jedem Push und PR: Checkout, Temurin 25, Maven-Cache, `mvn -B verify`.
**Nicht gebaut:** keine Matrix, keine Artefakte, kein Release-Job.

## 2026-12-04 — test(kernel): ConfigLoader- und Health-Tests
**Was:** 6 Fälle für `ConfigLoader` (gültig, Slug, unbekanntes Feld, doppeltes Modul, config-Key ohne Modul, fehlende Datei). `HealthTest` startet den Kernel auf Port 0 und prüft `/health` per `java.net.http.HttpClient`.
**Nicht gebaut:** kein AssertJ, keine Test-Helper, keine Tests für Port und Name (nicht verlangt).

## 2026-12-04 — feat(kernel): Kernel-Start mit /health
**Was:** `Kernel.start/stop` auf Javalin 7 (Virtual Threads, `config.routes`), `GET /health` mit Tenant und Version aus dem Manifest. `Main` beendet sich bei `ConfigException` mit Exit-Code 1 und einer Zeile. Logs von Javalin und Jetty erst ab WARN, damit beim Start genau eine Info-Zeile kommt.
**Nicht gebaut:** kein Shutdown-Hook, kein Request-Logging, kein Exception-Handler, kein Lifecycle-Interface.

## 2026-12-04 — feat(config): tenant.json laden und prüfen
**Was:** `TenantConfig`-Record + `ConfigLoader.load(Path)`, Pfad aus `YB_TENANT` (Default `tenants/dev/tenant.json`). Unbekannte Felder sind explizit ein Fehler. Jeder Fehler wird zu einer `ConfigException` mit Feld und Grund.
**Nicht gebaut:** kein Env-Merge in die Config, kein JSON-Schema, kein Loader-Interface, keine Defaults für fehlende Felder.

## 2026-12-04 — chore(build): Maven-Parent mit kernel und app
**Was:** Multi-Modul, damit der Compiler die Modulgrenzen erzwingt. `app` baut per Shade `app.jar` mit `ServicesResourceTransformer` (für ServiceLoader später) und Manifest `Main-Class` + `Implementation-Version`.
**Nicht gebaut:** keine `ports`-/`mod-*`-Module, kein Enforcer-/Versions-Plugin, keine Profile.

## 2026-12-04 — chore(repo): Repo-Basis
**Was:** git init, `.gitignore` (Java, Maven, IntelliJ, VS Code, Emacs, `.env`), `.editorconfig`.
**Nicht gebaut:** keine Lizenz, kein `.gitattributes`.

## 2026-12-07 — fix(http): Origin null wie fehlender Origin
Beim ersten Test im Browser (Brave) war jedes Formular 403 `http.csrf`: `Referrer-Policy: no-referrer` lässt Chromium `Origin: null` senden. Fix in `HttpServer.csrf`, Test `WebPagesTest.originNullCountsAsMissing`.

## 2026-12-07 — feat(web): Look der OG
Drei Runden Umbau nach Screenshots der Original-UI (`~/YourBrand`, Next.js): Runde 1 Tokens, Schrift, Shell (Seitenleiste, Tab-Leiste), Bausteine, Startseite; Runde 2 Chat und Discover; Runde 3 Auth (zentriert), Verbindungen, Konto, Profil, Admin, Rest. Bewertung gegen die OG pro Seite von 1/10 auf 7–8/10. Nur Templates, CSS, JS-Markup und `Page`/Nav-Helfer, keine Routen, Felder oder Rechte geändert. Theme-Defaults jetzt dunkel. Lizenztexte unter `LICENSES/`.
