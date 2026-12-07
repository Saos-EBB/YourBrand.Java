# AGENTS.md

## Struktur

```
pom.xml                Parent: alle Versionen (Dependencies + Plugins) als Properties
ports/                 yb.ports – nur Interfaces und Records (Ports, Event-Typen, Seed-Ports unter devseed), hängt von nichts ab
kernel/                yb.kernel – Bibliothek
  Kernel               start(cfg): Module laden + starten, dann HTTP (Javalin 7, Virtual Threads), GET /health
  config/              TenantConfig (record), ConfigLoader, ConfigException
  module/              SPI: Module, ModuleContext, Ports, ModuleLoader (Startreihenfolge), ModuleException
  db/                  Migrator, Db (Pool + tx, kernelTx), ModuleDb, SqlFn, DbException
  http/                HttpServer (Security-Header, Request-Größe, Fehler-Mapping), ApiError,
                       ModuleRoutes (Routen der Module + Access), Access, Principal(Resolver), Http, RouteClass
  jobs/                Jobs (db-scheduler), OneTimeJob, RecurringJob, ModuleJobs, TxDataSource, JobSettings
  events/              Events (emit synchron, later als Job), ModuleEvents, EventHandler
  crypto/              Crypto (aus Env), FieldCrypto (AES-256-GCM, AAD Pflicht), SearchHash (HMAC-SHA256)
  gdpr/                Gdpr (Export als ZIP, Löschen als Job kernel.gdpr_delete), GdprHook, DeleteOptions
  mail/                Mail (Port), MailMessage (Header-Injection-Schutz), LogMail (nur dev), Mails (aus tenant.json)
  settings/            Settings (kernel.settings, Cache 5 s, Audit per Trigger), ModuleSettings
  web/                 Web (render), Page, WebRuntime (Startseite /, /static, Fehlerseiten), Templates (jte), StaticAssets
  texts/               Texts (Texte pro Modul und Sprache, Overrides pro Mandant, Platzhalter {0})
  ws/                  WebSockets (/ws: Origin, Principal, Limits, Nachrichten nach type, Räume), WsHandler, WsCall, WsHub
  storage/             Storage (Port), LocalDiskStorage (Pfad-Schutz, atomar, ohne Symlinks)
kernel/src/main/jte/kernel/            Templates des Kernels (layout, start, error)
kernel/src/main/resources/static/kernel/ app.js, base.css (Tokens, Shell, Bausteine), Schrift (theme.css wird erzeugt)
kernel/src/main/resources/db/kernel/   Migrationen des Kernels
kernel/src/main/resources/texts/kernel/ Texte des Kernels (http.*, ws.*), de + en
mod-demo/              yb.mod.demo – Vorlage-Modul "demo" (inkl. db/demo/001.sql)
mod-legal/             yb.mod.legal – Dokumente (terms/privacy/imprint, versioniert), Einwilligungen (nur anhängen), Seiten /legal/*
mod-auth/              yb.mod.auth – Konten: Registrierung, E-Mail-Bestätigung, Setup-Token, Login, Geräte, Sessions, PrincipalResolver, Passwort-Reset, Konto-Seite, DSGVO, Admin-Rolle, Argon2id, Leak-Prüfung
mod-security/          yb.mod.security – Blockieren (Port is_blocked, Event UserBlocked), Wortfilter (Port ContentFilter), Seite /security/blocks
mod-media/             yb.mod.media – Fotos, Audio, Video: Upload (Magic Bytes, Budget, Tageslimit), Transkodierung (vips, ffmpeg), Auslieferung mit Range, Löschen, Ports file_info und claim
mod-profile/           yb.mod.profile – Profile: Texte, Interessen, sensible Angaben mit RLS (Geburtsdatum, Standort, Art. 9), Ports card, nearby (Raster, gestufte Entfernung), interests_of. legal liefert dafür optionale Einwilligungstexte art9_orientation, art9_religion, art9_health
mod-chat/              yb.mod.chat – Chat 1:1: Unterhaltungen, verschlüsselte Nachrichten, Bearbeiten, Löschen, Seiten /chat
mod-devseed/           yb.mod.devseed – nur Mandant dev: Seed-User seed_01…, Seite /devseed (Likes, Matches, Nachrichten)
mod-connections/       yb.mod.connections – Verbindungen: Anfragen, Match bei gegenseitigem Like, Lösen, Seite /connections, Ports request, is_accepted, remove, related_ids
mod-discover/          yb.mod.discover – Entdecken: Präferenzen, Skips, Ranking (rank in der DB, Cache in Caffeine), Like und Skip, Seiten Deck, Grid, Präferenzen
app/                   yb.app – nur Main: ConfigLoader → Kernel.start; baut app.jar (Shade); Test SmokeTest = ganzer Kern mit allen Modulen (Konfig aus tenants/dev)
tenants/<slug>/tenant.json   eine Datei pro Mandant, committet, ohne Secrets
tenants/<slug>/texts/<sprache>.properties   optionale Text-Overrides des Mandanten
compose.dev.yml        Dev-Postgres 19 (Secrets aus .env)
deploy/db/init/00-roles.sh   legt yb_migrator + yb_kernel und Schema ext (cube, earthdistance) an (Dev, Tests, Server)
docs/                  build-log.md, decisions.md, errors.md
```

## Befehle

```sh
mvn -B verify                          # bauen + alle Tests (Docker ohne sudo nötig)
docker compose -f compose.dev.yml up -d   # Dev-DB
set -a; . ./.env; set +a               # DB-Passwörter in die Env
java -jar app/target/app.jar           # starten (YB_TENANT, Default tenants/dev/tenant.json)
curl localhost:7070/health
```

Lokal braucht Maven ein vollständiges JDK 25 mit `javac`. Fehlt `javac`, ist nur die JRE installiert (siehe `docs/errors.md`).

Für das Modul media (Tests und Betrieb) müssen `vipsthumbnail`, `vipsheader`, `ffmpeg` und `ffprobe` im `PATH` liegen (ffmpeg mit libvpx-vp9 und libopus): `sudo apt-get install libvips-tools ffmpeg` (Fedora: `vips-tools ffmpeg`). Die CI installiert sie vor `mvn -B verify`.

## Neues Modul anlegen

Vorlage ist `mod-demo`.

1. Maven-Modul `mod-<name>` anlegen (im Parent unter `<modules>` und `<dependencyManagement>` eintragen). Von den eigenen Modulen hängt es nur an `kernel` und `ports`.
2. `yb.kernel.module.Module` implementieren. `name()` muss auf `^[a-z][a-z0-9_]{1,30}$` passen, `kernel`, `user`, `http`, `ws`, `storage`, `ext`, `public`, `information_schema`, `postgres` und alles mit Präfix `pg_` oder `yb_` sind reserviert. Alles, was das Modul anbietet, registriert es selbst in `start(ctx)`.
3. Datei `src/main/resources/META-INF/services/yb.kernel.module.Module` mit dem voll qualifizierten Klassennamen anlegen.
4. Dependency `mod-<name>` in `app/pom.xml` eintragen.
5. Modul in `tenant.json` unter `modules` aktivieren. Den Config-Block, falls nötig, unter `config.<name>` ablegen.

Abhängigkeiten: `requires()` = muss aktiv sein, `uses()` = optional, startet vorher wenn aktiv.

### DB-Ports zwischen Modulen

Ein Modul liest fremde Daten nur über Objekte, die der Eigentümer ausdrücklich anbietet. Der Kernel vergibt die Rechte, nicht das Modul:

```java
// mod-profile: bietet an
public Set<String> dbPorts() { return Set.of("profile.nearby(uuid, integer)", "profile.public_card"); }
// mod-match: benutzt (profile steht in requires() oder uses())
public Set<String> dbUses() { return Set.of("profile.nearby(uuid, integer)"); }
```

```sql
-- db/profile/002.sql
CREATE FUNCTION nearby(p_user uuid, p_km integer) RETURNS SETOF uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$ SELECT ... $$;
REVOKE EXECUTE ON FUNCTION nearby(uuid, integer) FROM PUBLIC;
CREATE VIEW public_card WITH (security_barrier) AS SELECT ...;
```

- **Format:** Funktionen `schema.name(argtyp, …)` mit der exakten Postgres-Signatur (Typen kleingeschrieben, getrennt durch `, `, z. B. `uuid, integer`), Views `schema.name`. Alles andere ist beim Start eine `ModuleException` mit Modul und Eintrag. In `dbPorts` ist das Schema der eigene Modulname.
- **Pflicht für Funktionen in `dbPorts`:** `SECURITY DEFINER`, fester `SET search_path` und `REVOKE EXECUTE … FROM PUBLIC` (Postgres gibt PUBLIC sonst standardmäßig `EXECUTE`). **Views:** `WITH (security_barrier)`. Der Kernel prüft das bei jedem Start, ein Verstoß ist ein Startfehler.
- **`dbUses`:** Das Schema muss in `requires()` oder `uses()` stehen und der Eintrag in dessen `dbPorts`, das Objekt muss existieren. Ein Eintrag für ein inaktives `uses`-Modul wird übersprungen.
- Nach allen Migrationen vergibt der Kernel `USAGE` auf das Schema und `EXECUTE` bzw. `SELECT` auf das Objekt an die Rolle des Moduls, im selben Advisory Lock. Das Ergebnis steht in `kernel.port_grants`. Entfällt ein Eintrag, nimmt der Kernel genau dieses Recht beim nächsten Start zurück, andere Grants fasst er nie an (auch nie `USAGE` auf das eigene Schema oder `kernel`).
- **Härtung (Startfehler mit Funktionsname):** Eigentümer von Funktion und View ist `yb_migrator` (nie per Superuser anlegen). Sprache nur `sql` oder `plpgsql`, bei `plpgsql` ohne das Wort `EXECUTE` (Regex `\bexecute\b`, Fehlalarme in Kommentaren und Strings sind gewollt, kein dynamisches SQL). Ebenso verboten sind eingebaute Funktionen, die SQL-Text ausführen (`query_to_xml*`, `cursor_to_xml*`, `table_to_xml*`, `ts_stat`, `ts_rewrite`, `dblink*`). **Beides ist ein Lint, keine Sicherheitsgrenze:** Die Grenze wäre eine eingeschränkte Definer-Rolle (offen). Eine undeklarierte SECURITY-DEFINER-Funktion im freigegebenen Schema darf an niemanden außer den Owner und die eigene Modulrolle (Rolle gleichen Namens wie das Schema, für interne Funktionen des Anbieters) vergeben sein. `search_path` genau `pg_catalog, [<eigenes Schema>, ext,] pg_temp`, also `pg_catalog` zuerst, `pg_temp` zuletzt. Jede SECURITY-DEFINER-Funktion im Schema eines Anbieters, auf das der Kernel `USAGE` vergibt, darf nicht für PUBLIC ausführbar sein, auch wenn sie nicht in `dbPorts` steht.
- **Eintrag vergleichen:** `dbUses` und `dbPorts` werden über die von Postgres aufgelöste Form verglichen (`int4` = `integer`). Typen dürfen schema-qualifiziert sein (`ext.earth`). Ein nicht auflösbarer Typ ist eine `ModuleException`.
- **Regeln für Module:** Eine Migration vergibt Port-Objekte **nie selbst** an andere Module, das macht der Kernel. Views in `dbPorts` laufen mit den Rechten des Eigentümers: nur die nötigen Spalten projizieren. Die Prüfungen laufen nur beim Start, nicht danach.
- **Bekanntes Risiko:** Port-Funktionen laufen mit den Rechten von `yb_migrator`, nicht mit denen des Anbieter-Moduls (PG19 erlaubt den Eigentümerwechsel auf die Modulrolle nicht ohne Rollen-Mitgliedschaft). Gemildert durch Owner-, Sprach-, `search_path`- und PUBLIC-Prüfung und durch Code-Review der Port-Funktionen. Offene Frage: eigene Definer-Rolle pro Modul.
- **Erweiterungen:** Schema `ext` mit `cube` und `earthdistance` (legt `deploy/db/init/00-roles.sh` an, `USAGE` für alle). Module rufen **schema-qualifiziert** auf, ohne `ext` im `search_path`: `ext.earth_distance(ext.ll_to_earth(48.2, 16.37), ext.ll_to_earth(…))`. Dev-DB nach dem Update neu anlegen: `docker compose -f compose.dev.yml down -v && docker compose -f compose.dev.yml up -d`.

## Routen anlegen

Module registrieren Routen in `start(ctx)`, Javalins `Context` und `Handler` werden direkt benutzt. Aus `mod-demo`:

```java
ctx.route(HandlerType.GET, "/demo/hello", RouteClass.LIGHT, Access.PUBLIC,
        c -> c.json(Map.of("greeting", greeting)));
ctx.route(HandlerType.GET, "/demo/me", RouteClass.NORMAL, Access.USER,
        c -> c.json(Map.of("userId", Http.requirePrincipal(c).userId().toString())));
```

- Der Kernel wickelt jeden Handler ein: LoadGuard → Principal → Access → Handler → Fehler-Mapping.
- `RouteClass` (`LIGHT`, `NORMAL`, `HEAVY`) wählt das Limit gleichzeitiger Requests aus `http.limits` in `tenant.json`. Ist die Klasse voll, gibt es sofort 503 `http.overloaded` mit `Retry-After: 1`. `HEAVY` für teure Routen (Exporte, große Abfragen), `LIGHT` für billige.
- `Access.PUBLIC` prüft nichts. `Access.USER` ohne Principal ergibt 401. `Access.role("x")` ohne Principal ergibt 401, ohne die Rolle 403 (einzige Ausnahme: `Access.role("admin")` erfüllt auch die Rolle `owner`, für Routen und `ctx.nav`). `Access.GUEST` gibt es **nur für `ctx.nav`** (Eintrag sichtbar, wenn es keinen Principal gibt, z. B. "Anmelden"); für eine Route (auch `upload`) ist es eine `ModuleException` beim Start. Fehlerseiten rufen den Resolver nie auf und zeigen deshalb auch Angemeldeten die Gast-Einträge.
- Den Principal lesen: `Http.principal(c)` (Optional) oder `Http.requirePrincipal(c)` (sonst 401). Ohne `PrincipalResolver` (später Modul auth) gibt es nie einen.
- **Client-IP: immer `Http.clientIp(c)`, nie `ctx.ip()`.** Hinter dem Reverse-Proxy wäre `ctx.ip()` die Proxy-Adresse. `X-Forwarded-For` zählt nur, wenn die direkte Gegenstelle in `http.trustedProxies` steht (IPs und CIDRs, IPv4 und IPv6, optional, Default leer, Dev `[]`). Dann gewinnt der rechteste Eintrag, der kein vertrauenswürdiger Proxy ist, sind alle vertrauenswürdig, der linkeste. Ein kaputter Eintrag beendet den Lauf, es gilt der letzte vertrauenswürdige Hop. Ergebnis ist ein normalisierter Text: IPv4 dotted, IPv6 in Javas Form (`getHostAddress`: acht Gruppen, ohne führende Nullen, nicht komprimiert, z. B. `2001:db8:0:0:0:0:0:1`), IPv4-mapped als IPv4, kein DNS. Ein Eintrag mit Port (`1.2.3.4:80`) zählt als kaputt, der Lauf endet dort. Ist die direkte Gegenstelle kein Literal, kommt ihr Text unverändert zurück. Ungültige Einträge in der Config sind ein Startfehler, ebenso Prefix `/0` (würde jeden vertrauen) und IPv4-mapped mit Prefix.
- **Uploads:** `ctx.upload(path, routeClass, access, maxBytes, (c, body) -> …)` registriert eine POST-Route mit eigenem Limit (nur in `start(ctx)`). Fehlt `Content-Length` (chunked) oder ist sie größer als `maxBytes`, antwortet der Kernel mit 413 `http.too_large`, bevor der Handler läuft. `body` ist ein `InputStream`, der nach `maxBytes` Bytes mit 413 abbricht. `maxBytes` liegt zwischen 1 und 4 GiB, sonst `ModuleException` beim Start. Upload gibt es nur als POST (kein PUT/PATCH). Alle anderen Routen bleiben bei `http.maxRequestBytes`: Content-Length-Prüfung, und ein Request mit Body aber ohne Content-Length (chunked) ist dort immer 413, bevor Form- oder Multipart-Parsing läuft, egal wie groß ein Upload-Limit ist. Dasselbe gilt für Form- und Multipart-Requests ganz ohne Längenangabe (HTTP/2). Clients müssen bei Uploads also `Content-Length` senden (Browser-`fetch` mit `File`/`Blob` tut das, `curl -T -` nicht). Die Größe wird vor der Zugriffsprüfung geprüft, ein zu großer Request ohne Login bekommt also 413 statt 401. Javalins globales `maxRequestSize` ist das größte Upload-Limit. **Ein Handler darf die `RuntimeException` des Streams nicht fangen.** Fängt er sie doch, antwortet der Kernel nach dem Handler trotzdem mit 413, außer die Antwort ist schon gesendet. Was der Handler bis dahin getan hat (z. B. ein halbes `put`), bleibt. Den Stream streamen (z. B. in `ctx.storage().put`), nie ganz in den Speicher lesen.
- Routen und Resolver nur in `start(ctx)`. Ein Aufruf danach ist eine `ModuleException`.
- Startfehler: keine HTTP-Methode (z. B. `BEFORE`), Pfad ohne führendes `/`, mit `/` am Ende oder mit `//`, Methode plus Pfad doppelt, `/health` (reserviert), ein zweiter `PrincipalResolver`.

## Jobs anlegen

Jobs registriert ein Modul in `start(ctx)`, eingeplant wird in der laufenden Transaktion. Aus `mod-demo` und den Tests:

```java
record Ping(String id) {}

ctx.job(RecurringJob.every("demo.tick", Duration.ofSeconds(60), c -> LOG.info("demo.tick")));
ctx.job(new OneTimeJob<>("demo.ping", Ping.class, (data, c) -> { /* c: eigene tx, Rolle demo */ }));

ctx.db().tx(user, c -> {
    // … eigene Daten schreiben …
    ctx.jobs().schedule("demo.ping", id, new Ping(id), Instant.now());   // bei Rollback kein Job
    return null;
});
```

- **Präfix-Regel:** Jeder Job heißt `<modul>.<name>` (`^[a-z][a-z0-9_]*\.[a-z][a-z0-9_]{1,40}$`). Ein fremdes Präfix ist ein Startfehler, und die DB lässt es per RLS auch nicht zu.
- **`schedule` nur in `ctx.db().tx(...)`**, außerhalb ist es ein Fehler. Geplant werden nur eigene einmalige Jobs.
- `schedule` gibt `false` zurück, wenn es `<name>`/`id` schon gibt, auch wenn eine parallele tx sie gerade anlegt. Die eigene tx bleibt dabei intakt (Savepoint).
- Der Handler läuft später in einer eigenen tx unter der Rolle des Moduls, mit dem `statement_timeout` aus `db.statementTimeoutMs`. Wirft er, versucht db-scheduler es nach 5 min erneut, ohne Obergrenze. Handler deshalb idempotent schreiben und Dauerfehler selbst abfangen.
- **Job ohne tx:** `OneTimeJob.withoutTx(name, type, (data, c) -> …)`: der Handler bekommt `c = null` und hält keine Pool-Verbindung, öffnet kurze Transaktionen selbst mit `ctx.db().tx(...)`. Für lange externe Arbeit (Prozesse, Netz), sonst blockiert sie eine Verbindung. Eine Exception heißt weiterhin Retry, `schedule` geht nur in einer tx, der Handler muss idempotent sein.
- Gleichzeitig laufende Jobs: `jobs.threads` in `tenant.json` (1–64). Der Kernel-Pool hat dafür `2 + jobs.threads` Verbindungen.
- **Task-Daten sind Records** und werden als JSON gespeichert. Java-Serialisierung gibt es nicht.

## Events

```java
record OrderPlaced(String orderId) {}

ctx.events().on(OrderPlaced.class, (e, c) -> { /* … */ });          // nur in start(ctx)

ctx.db().tx(user, c -> {
    ctx.events().emit(new OrderPlaced(id));   // jetzt, gleiche tx, gleiche Verbindung
    ctx.events().later(new OrderPlaced(id));  // als Job <modul>.event, bei Rollback nichts
    return null;
});
```

- `emit`: Alle Abonnenten laufen synchron auf der Verbindung des Auslösers, also **unter dessen Rolle und mit dessen Rechten**. Ein fremder Abonnent darf dort deshalb nur das tun, was er auch im Auslöser-Modul dürfte. Eigene Daten schreibt er über `later`. Wirft ein Abonnent, sind die Wirkungen aller Abonnenten dieses `emit` zurückgerollt (Savepoint), auch wenn der Auslöser die Exception fängt. Fängt er sie nicht, rollt die ganze tx zurück.
- `later`: Jeder Abonnent läuft später in seiner eigenen tx unter seiner eigenen Rolle. Wirft einer, wird der ganze Job wiederholt, und die Abonnenten danach warten so lange. **`later`-Handler müssen idempotent sein**, sie können mehrfach laufen. Dauerfehler fängt der Handler selbst ab, sonst blockiert er die anderen.
- **Ein Event ist Eingabe des Auslösers.** Jedes Modul kann jeden registrierten Typ mit beliebigem Inhalt auslösen. Abonnenten prüfen den Inhalt wie einen Request.
- **Events sind Records** und werden als JSON gespeichert, nie per Java-Serialisierung. Aufgelöst werden nur Typen, die jemand mit `on` abonniert hat.
- Der Job-Name `<modul>.event` ist für jedes Modul reserviert. `emit` und `later` gehen nur in `ctx.db().tx(...)`. Ohne Abonnenten tun sie nichts.

## WebSocket

Ein Endpunkt `/ws` für alle Module, nur für eingeloggte User. Module registrieren Handler pro `type` und ihre Räume in `start(ctx)`. Aus `mod-demo`:

```java
ctx.ws("demo.echo", call -> call.reply("demo.echo", call.data()));
ctx.rooms(user -> Set.of("demo:all"));

// später, z. B. in einem Handler oder Job:
ctx.wsHub().publish("demo:all", "demo.news", Map.of("text", "hallo"));
```

Ein echtes Modul leitet seine Räume aus der DB ab:

```java
ctx.rooms(user -> ctx.db().tx(user, c -> /* SELECT chat_id FROM chat.members WHERE user_id = ? */ Set.of("chat:" + id)));
```

- Nachrichten sind JSON `{"type":"<modul>.<name>","data":{…}}`. `type` passt auf `^[a-z][a-z0-9_]*\.[a-z][a-z0-9_.]{1,60}$`.
- **Präfix-Regel:** Ein Modul registriert und antwortet nur mit Typen `<eigenes modul>.…`. Ein fremdes Präfix oder ein zweiter Handler für denselben Typ ist ein Startfehler.
- `WsCall`: `principal()` (nie null), `data()` (`JsonNode`, `NullNode` ohne `data`, Eingabe des Clients, also prüfen), `reply(type, Object)`.
- **Räume immer aus der DB ableiten, nie speichern.** `rooms(user)` läuft bei jeder neuen Verbindung, für jedes Modul. Nach einem Neustart (Blue-Green) verbinden sich die Clients neu und landen so wieder in ihren Räumen. Wirft `rooms`, steht die Verbindung trotzdem, nur ohne die Räume dieses Moduls (Log mit `logId`).
- **Präfix-Regel für Räume:** `<modul>:<id>` (`^[a-z][a-z0-9_]*:[A-Za-z0-9_.-]{1,100}$`). Ein Raum mit fremdem Präfix aus `rooms` wird verworfen (Warnung im Log). Der Kernel gibt jedem User `user:<uuid>`. Der Modulname `user` ist deshalb reserviert.
- `ctx.wsHub()`: `publish(room, type, data)` an eigene Räume und an `user:<uuid>`, `join`/`leave(userId, room)` nur für eigene Räume und für alle Verbindungen des Users, `disconnect(userId)` schließt alle seine Verbindungen (1000). Ein fremder Raum oder Typ ist eine `ModuleException`. **Alles wirkt nur auf Verbindungen in dieser JVM.** `join`/`leave` gelten nur bis zum nächsten Verbinden: Was bleiben soll, muss in der DB stehen, damit `rooms` es wieder liefert.
- Fehler wirft der Handler wie bei HTTP als `ApiError`. Der Client bekommt `{"type":"error","code":"…","title":"…"}`, die Verbindung bleibt offen. Jede andere Exception wird zu `ws.internal` mit `logId`, ohne Details. Kaputtes JSON gibt `ws.bad_message`, ein unbekannter Typ `ws.unknown_type`.
- Vor dem Upgrade prüft der Kernel: `Origin` steht in `http.allowedOrigins` (sonst 403), Principal vom selben `PrincipalResolver` wie bei HTTP (sonst 401), `ws.maxConnections` und `ws.maxConnectionsPerUser` (sonst 503).
- Beim Shutdown (`Kernel.stop()`) schließt der Kernel vor HTTP alle Verbindungen mit 1012 (Service Restart). Der Client verbindet sich daraufhin neu. Der Server pingt jede Verbindung im halben `ws.idleTimeoutSeconds`. Lebende Verbindungen bleiben also offen. Eine Verbindung, von der länger als der Idle-Timeout nichts kam, schließt er mit 1001.
- Pro Verbindung: mehr als `ws.maxMessageBytes` → Close 1009, mehr als `ws.maxMessagesPerSecond` → Close 1008, Binary-Nachrichten → Close 1003.

## Seiten anlegen

HTML-Seiten mit jte (`ContentType.Html`: jedes `${…}` wird maskiert, `$unsafe{…}` nie mit Model-Daten). Das Template liegt in `src/main/jte/<modul>/…` und der Pfad beginnt mit dem Modulnamen, sonst `ModuleException`:

```
@param yb.kernel.web.Page page
@param yb.mod.demo.DemoView model
<h1>${page.t("demo.title")}</h1>
```

```java
ctx.route(HandlerType.GET, "/demo", RouteClass.NORMAL, Access.PUBLIC, c -> Web.render(c, "demo/page.jte", new DemoView(null)));
ctx.nav("demo.nav", "/demo", Access.PUBLIC, 100);   // nur in start(ctx), Text-Key des Moduls
```

- **Neues Modul mit Seiten:** Templates unter `src/main/jte/<modul>/`, im Modul-POM das `jte-maven-plugin` als `<plugin>` ohne Version und ohne Konfiguration (kommt aus dem Parent). `mod-demo` ist die lebende Vorlage (`/demo`, `demo/page.jte`, `demo/greet.jte`).
- **Regeln für Templates:** Formulare immer `method="post"`, nie Zustandsänderung per GET. Kein Inline-JS, kein Inline-CSS, kein `style=`, kein `onclick` (die CSP lässt nur eigene Dateien zu). Jeder Text über `page.t(…)`, jeder Key mit Modulpräfix in `texts/<modul>/de|en.properties`. Eine Eingabe, die in der Seite zurückkommt, steht nur in `${…}`.
- **Formular mit Teilaktualisierung (aus `mod-demo`):** `action` und `data-post` zeigen auf dieselbe URL, `data-target` ist der Selektor des Bereichs, den die Antwort ersetzt. Mit JS (`X-Requested-With: fetch`) antwortet der Handler mit dem Fragment, ohne JS mit der ganzen Seite samt Ergebnis:

**Bekannte Grenzen der Vorlage:** Nach einem POST ohne JS gibt es keinen Redirect, ein Reload sendet das Formular erneut. Ein 400 ohne JS zeigt die allgemeine Fehlerseite statt des Formulars mit Meldung. Die Längenprüfung zählt Code Points, `maxlength` im Browser zählt UTF-16-Einheiten, entscheidend ist der Server.

```html
<form method="post" action="/demo/greet" data-post="/demo/greet" data-target="#demo-target">
    <input id="demo-name" name="name" maxlength="50" required value="${model.name()}">
    <button type="submit">${page.t("demo.submit")}</button>
</form>
<div id="demo-target">@if(model.name() != null)@template.demo.greet(page = page, model = model)@endif</div>
```

```java
ctx.route(HandlerType.POST, "/demo/greet", RouteClass.NORMAL, Access.PUBLIC, c -> {
    String name = …;                                    // prüfen, sonst throw new ApiError(400, "demo.name_invalid")
    Web.render(c, Negotiation.isFetch(c) ? "demo/greet.jte" : "demo/page.jte", new DemoView(name));
});
```

- `Web.render` setzt die Antwort und lässt den Status, den der Handler gesetzt hat. Der Kernel setzt die Seite in sein Layout (Navigation, Fußzeile mit `/legal/imprint` und `/legal/privacy`). Ein Request mit `X-Requested-With: fetch` (von `app.js`) bekommt nur das Fragment.
- `page.t("key", args…)` Text in der Standardsprache, `page.asset("<modul>/<datei>")` URL mit Hash, `page.nav()`, `page.tenantName()`.
- Nav-Einträge sieht nur, wer die `Access` des Eintrags erfüllt (PUBLIC immer, USER mit Principal, Rolle mit der Rolle, GUEST nur ohne Principal).
- **Nav mit Zahl:** `ctx.nav(textKey, path, access, order, NavBadge)` (`yb.kernel.web.NavBadge`, `int count(UUID user) throws Exception`). Der Kernel ruft den Badge pro gerenderter Seite einmal, nur für einen Principal und einen sichtbaren Eintrag, nie auf Fehlerseiten. Ab 1 steht `<span class="nav-badge" data-nav-badge>N</span>` hinter dem Text, ab 100 `99+`. Wirft der Badge, fehlt nur die Zahl (WARN mit Modul), die Seite rendert. Der Badge läuft auf dem Request-Thread: eine billige Abfrage. Für fetch-Fragmente (`X-Requested-With: fetch`) wird er nicht berechnet.
- **Statisch:** `src/main/resources/static/<modul>/…`, ausgeliefert unter `/static/<modul>/…`. Nur reguläre Dateien, kein Listing, `..` und Kodiertes sind 404. Mit passendem `?v=<hash>` (von `page.asset`) `immutable` für ein Jahr, sonst `no-cache`. Kernel: `app.js`, `base.css`, `theme.css` (aus `theme` in `tenant.json`, nur Hex-Farben, optional).
- **Progressive Enhancement:** Formular oder Link mit `data-post`/`data-get` und `data-target="<CSS-Selektor>"` lädt per fetch und ersetzt den Inhalt des Ziels durch das HTML der Antwort. Ohne JS geht alles als normales Formular oder Link.
- Fehler: Verlangt der Client HTML (`Accept` nennt `text/html` vor JSON, kein fetch-Marker), rendert der Kernel eine Fehlerseite mit Status, Titel und ggf. `logId`, sonst problem+json.
- Prod nutzt vorübersetzte Templates (`jte-maven-plugin`, im Modul-POM `<plugin>` ohne Version eintragen). Dev: `"http": {"devTemplates": true}` lädt `kernel/src/main/jte` und `mod-<name>/src/main/jte` aus dem Arbeitsordner (Repo-Root) neu, braucht das JDK und ist **nur im Mandanten `dev` erlaubt** (jeder andere Slug ist ein Startfehler der Config). Die übersetzten Klassen liegen in einem Temp-Ordner des Systems, den ein Shutdown-Hook rekursiv löscht.
- `/` (Startseite) und `/static/…` gehören dem Kernel und sind für Module reserviert. Die Startseite läuft wie eine Modul-Route durch den LoadGuard (LIGHT) und den Resolver. Fehlerseiten rufen den Resolver nie auf (unbekannte Pfade, 429, 503 zeigen nur die öffentliche Navigation), sie nutzen nur einen schon gesetzten Principal.
- `ctx.nav`-Pfade: `^/([A-Za-z0-9._~-]+(/[A-Za-z0-9._~-]+)*)?$`, ohne `//`, `.` und `..`.
- **Layout (Look der OG):** Dunkles Theme aus `theme` in `tenant.json` (Default `#FF5FC8` / `#141218` / `#F3EBF6`), Tokens als CSS-Variablen in `kernel/base.css` (`--accent`, `--on-accent`, Flächen, Rahmen, Radien), Schrift Plus Jakarta Sans selbst gehostet. Desktop: Seitenleiste 224 px; mobil: obere Leiste plus Tab-Leiste unten (`NavLink.tab()`), Rest im Menü. Das Icon eines Nav-Eintrags wählt `NavLink.icon()` nach Pfad-Präfix aus dem Sprite in `kernel/icon.jte` (Lucide), unbekannt ergibt ein neutrales Icon; Kurztext auf der Startseite aus `kernel.web.desc.<icon>`. `Page.authLayout()` ist für Gäste auf `/login`, `/register`, `/reset`, `/reset/confirm`, `/verify`, `/device/confirm` wahr: zentriertes Formular ohne Seitenleiste. **Bausteine statt eigener Stile:** `.btn` (primär), `.btn-sm`, `.btn-ghost`, `.btn-outline-danger`, `.round-btn`, `.icon-btn`, `.card`, `.group`, `.row`, `.chip`, `.chip-check`, `.badge`, `.avatar`; Aktionen in Listen immer klein (`.btn-sm`/`.btn-ghost`), nie gestapelte volle Buttons. Icon-only-Buttons brauchen `aria-label` aus `page.t`.

## Modul auth

Konten: Registrierung, Login, Geräte, Sessions, Principal, Passwort-Reset, Konto-Seite `/account`, Admin-Rolle. `requires()` ist `legal`, `dbUses` sind `legal.record_consent(uuid, text[])` und `legal.current_versions()`. Braucht `mail` in `tenant.json` und mindestens einen Eintrag in `http.allowedOrigins` (der erste ist die Basis der Links in Mails).

```json
"auth": { "argon2": { "memoryKiB": 19456, "iterations": 2, "parallelism": 1 },
          "leakCheck": true, "leakCheckUrl": "https://api.pwnedpasswords.com/range/", "maxParallelHashes": 4,
          "devTrustNewDevices": false }
```

- **Argon2:** nur die OWASP-Paare memoryKiB/iterations 47104/1, 19456/2, 12288/3, 9216/4, 7168/5 mit `parallelism` 1, sonst Startfehler. `maxParallelHashes` 1 bis 64: eine Semaphore um jeden Hash, voll gibt 503 `http.overloaded`.
- **Leak-Prüfung:** HIBP-Range (k-Anonymity, `Add-Padding: true`, Timeout 2 s). Treffer ergibt 400 `auth.password_pwned`. Fehler und Timeout: **fail-open** mit WARN (ohne Passwort).
- **Routen:** `GET/POST /register` (Felder `handle`, `email`, `password`, `consent=on`, optional `setup`), `GET /verify?token=` (nur Formular), `POST /verify` (ändert den Zustand).
- **Codes:** 400 `auth.consent_required`, `auth.handle_invalid`, `auth.email_invalid`, `auth.password_invalid`, `auth.password_pwned`, `auth.setup_invalid`, `auth.token_invalid`; 409 `auth.handle_taken`; 429 `auth.rate_limited` (5 pro IP und Stunde, zählt jeden Versuch). Prüfreihenfolge: Rate-Limit, Consent, Handle, E-Mail, Passwort, Setup, Leak, Handle vergeben, E-Mail vergeben.
- **E-Mail schon vergeben:** gleiche 200-Antwort, gleiche Argon2-Kosten (Hash wird immer berechnet, wenige ms DB-Unterschied bleiben), der Inhaber bekommt "Du hast schon ein Konto" (höchstens eine Mail pro Adresse und Stunde, weitere Versuche überspringen sie still).
- **Login (`POST /login`, Felder `login` = Handle oder E-Mail, `password`):** Reihenfolge: Rate-Limit (pro IP/64 20 Versuche in 10 min, jeder Versuch zählt; pro Account 5 **falsche Passwörter** in 15 min, Schlüssel User-Id oder normalisierte Eingabe, erfolgreiche Logins zählen nicht; 429 `auth.rate_limited`). **Ein Request mit dem `yb_device`-Cookie eines bestätigten Geräts dieses Users umgeht das Account-Limit** (sonst könnte ein Fremder mit 5 Fehlversuchen den Inhaber aussperren), das IP-Limit gilt immer. Beide Limits sind pro JVM und können verdrängt werden (Caffeine, höchstens 100000 Schlüssel), User suchen (Gelöschte = unbekannt), Passwort prüfen (unbekannter User: Argon2 gegen einen Dummy-Hash mit denselben Parametern), Falsch oder unbekannt: **401 `auth.bad_credentials`** mit identischem Body. **Erst danach** 403 `auth.banned` (`banned_until > now()`, ohne Details), 403 `auth.not_verified` (plant eine neue Verify-Mail, höchstens eine pro User und Stunde), dann das Gerät. Zu lange oder fehlende Passwörter laufen durch dieselbe Prüfung und ergeben `bad_credentials`. Eine mitgeschickte alte `yb_session` wird **immer** gelöscht (auch bei Fehlern und unbestätigtem Gerät).
- **Geräte:** Cookie `yb_device` (32 Byte Zufall, in der DB nur SHA-256) gehört zu genau einem Gerät **dieses** Users. Bestätigt: direkt Session. Unbestätigt: neues Device-Token (30 min, ältere offene Tokens des Geräts verfallen), Mail mit `<origin>/device/confirm?token=…`, 200 mit `#auth-check-mail`. Kein oder fremdes Cookie: neues Gerät (`label` = User-Agent ohne Steuerzeichen, höchstens 100 Zeichen) und neues Cookie. Das Cookie eines anderen Users wird nie übernommen oder überschrieben. `POST /device/confirm` (Feld `token`; `GET` zeigt nur das Formular) bestätigt **nur**, wenn das `yb_device`-Cookie des Requests zum Gerät des Tokens passt (sonst 400 `auth.device_mismatch`, Token bleibt unbenutzt; ungültig, abgelaufen oder benutzt: 400 `auth.token_invalid`). Danach startet die Session. Unbestätigte Geräte räumt Job `auth.purge_expired` nach 7 Tagen weg (dazu abgelaufene Sessions und Tokens).
- **Sessions:** Jeder Login (und jede Bestätigung) erzeugt ein **neues** Token (gegen Session-Fixation), eine mitgeschickte alte `yb_session` wird gelöscht, ein vom Client vorgegebenes Token wird nie übernommen. `SELECT auth.start_session(user, device, token_hash, interval '30 days')` legt sie an, serialisiert pro User (Zeile in `users` gesperrt), prüft in dieser Sperre noch einmal, dass der User nicht gelöscht, nicht gesperrt und bestätigt ist (sonst SQLSTATE `YB003`/`YB001`/`YB002`, der Login macht daraus 401 `auth.bad_credentials`, 403 `auth.banned`, 403 `auth.not_verified`), löscht die anderen Sessions desselben Geräts (ein Gerät hat höchstens eine) und löscht bei mehr als 2 Geräten mit aktiven Sessions alle Sessions des Geräts mit dem ältesten `last_seen_at` (nie das aktuelle). Wurde eins abgemeldet, antwortet der Login mit 200 und `#auth-device-removed` statt 303 (kein Flash im Kernel). Sonst 303 `/`. `POST /logout` löscht die Session und das Cookie (303 `/`), das Gerät bleibt bekannt, `GET /logout` ist nur das Formular.
- **Cookies:** `yb_session` und `yb_device`: `HttpOnly; SameSite=Lax; Path=/`, `Secure` außer im Mandanten `dev`. **Außerhalb von `dev` heißen sie `__Host-yb_session` und `__Host-yb_device`** (der Browser erzwingt Secure, Path=/ und kein Domain: kein Cookie Tossing durch Subdomains), in `dev` bleiben es die einfachen Namen. `Max-Age` Session 2592000 (30 Tage), Gerät 34560000 (400 Tage, Browser-Obergrenze). Löschen: gleicher Name/Path, `Max-Age=0`. Wert 32 Byte Base64url, in der DB nur SHA-256.
- **PrincipalResolver:** eine indizierte Abfrage über Session, User und Gerät (`expires_at > now()`, nicht gelöscht, nicht gesperrt, Gerät bestätigt), **kein Cache**: Sperre oder Löschen wirkt beim nächsten Request. `last_seen_at` und `expires_at` (+30 Tage) werden höchstens alle 5 min verlängert, **nie über `created_at` + 90 Tage** (absolute Laufzeit: ältere Sessions lehnt der Resolver ab). Fällt die DB aus, wirft der Resolver und der Request endet mit 500 (fail-closed, nie anonym durchgewunken). Ergebnis `Principal(userId, Set.of(role))`.
- **Token-Seiten:** `GET /verify`, `GET /device/confirm` und alle Fehlerantworten dieser Routen tragen `Cache-Control: no-store` (die URL enthält das Token).
- **Nav:** "Anmelden" und "Registrieren" mit `Access.GUEST`, "Abmelden" mit `Access.USER`.
- **DB-Ports für das spätere Modul security** (`dbPorts`, alle Pflichten erfüllt): `auth.set_ban(uuid, timestamptz)` (NULL entsperrt, Sperre in der Zukunft löscht auch alle Sessions), `auth.revoke_sessions(uuid)`, `auth.role_of(uuid)` (NULL für unbekannt oder gelöscht). **Nur das Modul security darf diese drei Ports in `dbUses` nennen.** `security.ban` prüft vor `set_ban` den Owner-Schutz (siehe Modul security), `auth.set_ban` selbst prüft das Ziel weiterhin nicht. `set_ban` sperrt jeden User, auch den Owner, ohne Zielprüfung (eine Schutzregel dafür ist eine offene Frage für H13): jedes andere Modul mit diesem Eintrag gehört in den Review. Die Rolle `auth` darf `banned_until` nie ändern (auf `auth.users` nur Spalten-UPDATE, nie tabellenweit), `role` seit `003.sql` nur mit Trigger (siehe Admin). Seit `002.sql` hat sie auf `credentials`, `devices`, `sessions` und `tokens` nur noch Spalten-UPDATE (`secret, last_used_at`; `confirmed_at, last_seen_at`; `last_seen_at, expires_at`; `used_at`): `token_hash`, `user_id`, `device_id` ändert sie nie.
- **Seed-Port `yb.ports.devseed.SeedAccounts`** (`createVerified(handle, email, password)`, `findByHandle`): **nur im Mandanten dev registriert, nur für devseed** (Review-Regel). Verifiziertes Konto (Rolle `user`, Einwilligung wie bei der Registrierung) über den normalen Argon2-Hash, ohne Mail, Rate-Limit und Leak-Prüfung. Vorhandener Handle (ohne Groß/Klein): dessen Id, nichts ändert sich.
- **`devTrustNewDevices`:** neues Gerät gilt sofort als bestätigt (Mail entfällt). **Nur im Mandanten `dev`**, sonst Startfehler. Die Mail-Verifizierung des Kontos bleibt Pflicht. `tenants/dev/tenant.json` setzt es auf `true`: **im Dev-Betrieb läuft der Geräte-Ablauf also nicht**, zum Ausprobieren den Eintrag entfernen.
- **Passwort-Reset:** `GET/POST /reset` (Feld `email`, 5 pro IP/64 und Stunde, sonst 429). Der Request antwortet **immer** 200 mit `#auth-reset-sent` und plant nur den Job `auth.reset_request` (Adresse AES-GCM-verschlüsselt, AAD `auth.reset.payload:<id>`): Er schlägt nichts nach, bekannte und unbekannte Adressen sind nicht zu unterscheiden. Erst der Job sucht den User (nicht gelöscht), legt ein Token `reset` (30 min) an und sendet die Mail mit `<origin>/reset/confirm?token=…`, höchstens eine pro Adresse und Stunde (pro JVM, still). `GET /reset/confirm` zeigt nur das Formular (`no-store`). `POST /reset/confirm` (`token`, `password`): ungültig, abgelaufen, benutzt: 400 `auth.token_invalid`. Vor Leak-Check und Argon2 prüft eine billige Abfrage das Token, dazu 10 Requests pro IP/64 und 10 min (429). Passwortfehler lassen das Token unbenutzt. Erfolg in einer tx: neuer Hash, `verified_at` gesetzt falls leer, **alle Sessions und alle Geräte gelöscht** (jedes Gerät muss neu bestätigt werden), alle offenen Tokens des Users benutzt. 200 `#auth-reset-done`.
- **Konto (`/account`, alles `Access.USER`, `no-store` auf Seite und Export):** `GET /account` (Geräte mit `data-device`, aktuelles `data-current`, Formulare Passwort, Löschen, nur für Owner Admin). Jede Abfrage filtert nach der User-Id des Principals. `POST /account/devices/{id}/logout`: **löscht das Gerät** (Sessions per Cascade, Neubestätigung beim nächsten Login), ein fremdes oder ungültiges Gerät ergibt 404 `auth.not_found`, 303 `/account`. `POST /account/password` (`old`, `password`): falsches altes Passwort 400 `auth.bad_credentials` und zählt in einem eigenen Limit (`own:<id>`, 5 pro 15 min, danach 429), Erfolg löscht alle **anderen** Sessions und macht offene Reset-Tokens ungültig. `GET /account/export` (`HEAVY`): `GdprService.export` als `export.zip`. `POST /account/delete` (`password`, `delete_content`): Owner ergibt 400 `auth.owner_cannot_delete`, sonst `GdprService.requestDelete`, `delete_requested_at` gesetzt (Login, Reset und Session gelten ab da wie gelöscht), alle Sessions weg, Cookie geleert, 200 `#auth-deleted`. Der Hook macht den Grabstein, danach ist die E-Mail wieder frei.
- **Admin:** `POST /account/admin` (`Access.role("owner")`, `handle`, `action` = `grant`|`revoke`) setzt die Rolle `admin` bzw. `user`. Ziel unbekannt, gelöscht, Owner (und beim Vergeben: unbestätigt oder gesperrt): 400 `auth.admin_invalid`. Die Rolle wirkt sofort (der Resolver liest sie bei jedem Request). `003.sql` vergibt `UPDATE (role)` an `auth` und legt einen Trigger an, der jeden UPDATE von oder zu `owner` für Nicht-Superuser verbietet: Owner entsteht nur per INSERT mit Setup-Token, `admin` nie per INSERT. Die Trigger schützen gegen Codefehler, nicht gegen eine übernommene Modul-Rolle.
- **Job `auth.purge_expired`** (stündlich, bewusst über den Auftrag hinaus): löscht abgelaufene Sessions, Tokens (1 Tag Nachlauf) und nie bestätigte Geräte nach 7 Tagen. Ohne ihn blieben Zeilen von Usern, die nie wiederkommen, für immer, und jeder Login ohne Geräte-Cookie legt ein Gerät an.
- **Handles:** reservierte Namen stehen in `mod-auth/src/main/java/yb/mod/auth/Handles.java` (ohne Groß/Klein, dazu alles mit Präfix `deleted_`).
- **Aufräumen und Limits:** Job `auth.purge_unverified` (stündlich) löscht Konten ohne `verified_at` nach 48 h (kein Mail-Squatting). IPv6-Clients zählen im Rate-Limit pro /64. Beim Start ist es ein Fehler, wenn `maxParallelHashes * memoryKiB` mehr als den halben Heap braucht oder `mail` fehlt. Ohne `http.trustedProxies` (außer Mandant `dev`) warnt der Start. Die Rolle `auth` darf auf `auth.users` nur `verified_at`, `handle`, `email_enc`, `email_hash`, `deleted_at` ändern, `role` nur seit `003.sql` mit Trigger.
- **Tokens:** 32 Bytes SecureRandom, Base64url, in der DB nur SHA-256 der Rohbytes (nur die kanonische Schreibweise gilt). Verify 24 h, Setup 1 h, einmalig. Ohne Owner legt der Start ein Setup-Token an und loggt `…/register?setup=<token>` einmal auf WARN (Logger `yb.mod.auth.setup`). Mit gültigem Token wird der neue User `owner`, höchstens einer (partieller Unique-Index).
- **Daten:** E-Mail AES-GCM (AAD `auth.users.email_enc:<id>`) plus Such-Hash (Kontext `auth.users.email`, `strip().toLowerCase(Locale.ROOT)`). Mails über Job `auth.mail`, dessen Daten Adresse und Link verschlüsselt tragen.
- **DSGVO:** Export (Handle, E-Mail, Rolle, `created_at`, `verified_at`), Löschen als Grabstein (Handle `deleted_<letzte 8 Hex der UUID>`, E-Mail NULL, Credentials, Geräte, Sessions, Tokens weg, `deleted_at` gesetzt).

## Modul security

Blockieren, Wortfilter, Meldungen, Fälle, Strikes, Sperren und die Admin-Warteschlange. `requires()` ist `auth`, `dbUses` sind `auth.role_of(uuid)`, `auth.set_ban(uuid, timestamptz)`, `auth.revoke_sessions(uuid)`, `dbPorts` sind `security.is_blocked(uuid, uuid)` und `security.create_case(text, text, text, uuid, uuid, uuid, jsonb)`. Ports in `ports`: `ContentFilter`, `Verdict`, Events `UserBlocked` und `MediaReviewed` (letzteres löst die Admin-Warteschlange aus).

```json
"security": { "filters": [ { "name": "drohung", "mode": "block", "words": ["umbringen", "abstechen"] },
                           { "name": "spam", "mode": "flag", "words": ["gratis coins"] } ] }
```

- **Config:** `filters` optional (Default leer). `name` `^[a-z][a-z0-9_]{1,30}$` und eindeutig, `mode` `block` oder `flag`, `words` nicht leer, jedes Wort ein Text mit mindestens einem Buchstaben. Sonst Startfehler.
- **Routen** (alle `Access.USER`): `POST /security/block/{userId}`, `POST /security/unblock/{userId}`, beide antworten 303 auf `/security/blocks`. Höchstens 1000 Blocks pro User (`security.too_many_blocks`, 409; ein bestehender Block bleibt idempotent). `GET /security/blocks` zeigt nur die eigenen Blocks (neueste zuerst, `Cache-Control: no-store`). Nav-Eintrag `security.nav.blocks`.
- **Codes:** `security.not_found` (404: keine UUID, Ziel unbekannt oder gelöscht), `security.block_self` (400).
- **Port `security.is_blocked(a, b)`:** wahr, wenn einer den anderen blockiert hat (beide Richtungen). Nutzer: `dbUses` mit `security.is_blocked(uuid, uuid)` und `security` in `requires()` oder `uses()`.
- **Events:** `ctx.events().later(new UserBlocked(blocker, blocked))`, nur bei einem neuen Block. Ein zweites Blockieren, Entblocken und Entblocken ohne Block ändern nichts und lösen nichts aus. Abonnenten sind idempotent (siehe Events).
- **`ContentFilter`:** `ctx.port(ContentFilter.class).check(text)` ergibt `Verdict` `OK`, `FLAG(liste)` oder `BLOCK(liste)`. Text und Wörter werden gleich normalisiert (NFKC, `toLowerCase(Locale.ROOT)`, Leetspeak 0→o 1→i 3→e 4→a 5→s 7→t @→a), unsichtbare Zeichen (Zero-Width, Soft Hyphen) und Kombinationszeichen entfernt, häufige kyrillische und griechische Doppelgänger (а, е, о, р, с, і, η …) auf Latein abgebildet und in Tokens aus Buchstaben zerlegt, alles andere trennt. Der Aufwand ist linear in der Textlänge (Phrasen nach erstem Token indiziert). Ein Wort kann mehrere Tokens haben ("gratis coins") und trifft eine gleiche Token-Folge. Nur ganze Tokens: "ass" trifft nicht "class", "um-bringen" trifft nicht "umbringen". Eine `block`-Liste gewinnt vor jeder `flag`-Liste, bei mehreren gilt die erste in Config-Reihenfolge. `null` und leer sind `OK`.
- **DSGVO (Blocks):** Export der eigenen Blocks, Löschen entfernt Blocks mit `blocker_id = user`. Blocks, in denen der User blockiert wurde, bleiben.
- **Config (zusätzlich):** `"strikes": {"count": 3, "days": 90, "banDays": 7}` (Defaults, ganze Zahlen von 1 bis 1000 bzw. 10000) und `"categories": {"spam": "normal", "drohung": "perma"}` (Default `{"spam":"normal"}`, Name `^[a-z][a-z0-9_]{1,30}$`, Wert `normal` oder `perma`). Unbekannte Schlüssel (oben in `security` außer `filters`, `strikes`, `categories`, unter `strikes` außer `count`, `days`, `banDays`) und alles andere Ungültige sind ein Startfehler.
- **Tabellen (`002.sql`):** `cases` (`kind` report, media_review, filter_hit, admin_action; `source` = `session_user` der Funktion, die den Fall anlegt, nicht fälschbar), `case_events` (nur anhängen: Trigger verbietet UPDATE, DELETE und TRUNCATE, SQLSTATE `YB014`; `actor_id` ohne FK, sonst liefe `ON DELETE SET NULL` gegen den Trigger), `strikes`, `bans` (`until` NULL = dauerhaft). Die Rolle `security` hat nur SELECT und INSERT (`bans` zusätzlich UPDATE).
- **Port `security.create_case(kind, category, module, ref_id, subject_id, reporter_id, details)`** (SECURITY DEFINER, gibt die Fall-Id zurück): legt Fall (`status` open, `source` = Rolle des Aufrufers) und Event `created` an. Ungültige `kind`, `module` oder `details` (kein Objekt, über 16 KiB) werfen. **Nur die Rolle `security` darf `report` und `admin_action` anlegen oder einen `reporter_id` setzen:** jedes andere Modul darf nur `media_review` und `filter_hit`, mit `reporter_id` NULL (sonst Exception). Betroffener und Melder müssen existieren (`auth.role_of` nicht NULL), sonst SQLSTATE `YB011`. Das Melde-Limit zählt nur `source = 'security'`. **Nur geprüfte Module dürfen `security.create_case` in `dbUses` nennen:** der Aufrufer bestimmt `subject_id`, `reporter_id` und Inhalt, also kann er Fälle gegen beliebige User erzeugen (Spam in der Warteschlange, gefälschte Meldungen). Review pro Modul, `source` zeigt später, wer es war. `module` und `ref_id` einer Meldung sind ungeprüft (Eingabe des Melders): die Admin-Oberfläche muss sie maskieren und darf sie nicht als Link oder Pfad benutzen.
- **Intern (keine Ports, INVOKER, nur der Rolle security ausführbar):** `security.add_strike(user, case, actor, reason, perma, count, days, banDays)` und `security.ban(user, case, until, actor, reason)`. Beide nehmen zuerst einen Advisory-Lock pro User (`security.user:<uuid>`), damit parallele Strikes die Schwelle nicht unterlaufen. `ban` prüft `auth.role_of`: Owner ergibt SQLSTATE `YB010`, unbekannt oder gelöscht `YB011`, ohne Fall oder mit `until` in der Vergangenheit `YB013`, ein Fall gegen einen anderen User `YB012`. Dann upsert in `bans` (dauerhaft gewinnt immer, sonst die spätere Frist, eine kürzere Sperre verkürzt nie), Event `ban`, im selben tx `auth.set_ban(user, bis oder 'infinity')` und `auth.revoke_sessions(user)`. `add_strike` prüft den Owner schon vor dem Strike, verlangt einen Fall mit `subject_id` = User (sonst `YB012`), legt höchstens einen Strike pro User und Fall an, sperrt bei `perma` sofort dauerhaft, sonst bei `count` Strikes in `days` Tagen für `banDays`. Ungültige Config-Werte im Aufruf sind `YB015` (Serverfehler, 500).
- **`Moderation`** (paket-privat, `SecurityModule.moderation()`): `createCase`, `strike(user, case, actor, reason)` (gibt das Sperrende zurück, `Instant.MAX` = dauerhaft), `ban(user, case, untilOrNull, actor, reason)`. Eigene tx, nach dem Commit `ctx.wsHub().disconnect(user)`. Owner ergibt `ApiError(409, security.owner_protected)`, unbekannter User oder Fall `404 security.not_found`, Fall passt nicht zum User `400 security.case_mismatch`, `ban` ohne Fall oder mit `until` in der Vergangenheit `400 security.bad_request`.
- **`POST /security/report`** (`Access.USER`, Formular): `module`, `ref_id` (optional), `subject_id`, `category` (aus `categories`), `note` (optional, höchstens 1000 Code Points, ohne Steuerzeichen, landet in `details.note`). Reihenfolge: Rate-Limit (10 Meldungen pro User in 24 h, in der DB gezählt, pro User per Advisory-Lock serialisiert, 429 `security.rate_limited`), Felder (400 `security.bad_request`), `subject_id` = ich (400 `security.report_self`), Ziel unbekannt oder gelöscht (404 `security.not_found`). Erfolg 201 `{"id": "<fall>"}`. Das Limit zählt nur angelegte Meldungen.
- **DSGVO (erweitert):** Export zusätzlich eigene Meldungen (Fall-Id, Kategorie, Modul, Zeit, Notiz), Fälle gegen den User (ohne `reporter_id` und ohne `details`), Strikes gegen den User (`case_id`, `at`) und eigene Sperren. Löschen entfernt nur die Blocks, Fälle, Events, Strikes und Sperren bleiben (siehe docs/decisions.md).
- **Admin-Warteschlange** (`003.sql`: `GRANT UPDATE (status) ON cases TO security`, sonst nichts neu; alles `Access.role("admin")`, also auch Owner; Seiten `Cache-Control: no-store`; Nav `security.nav.admin`): `GET /admin/cases?kind=` (nur `open`, neueste zuerst, höchstens 100, Zeile `data-case`; ungültige `kind` 400 `security.bad_request`), `GET /admin/cases/{id}` (Felder, `details.note`, Events mit `data-event`, älteste zuerst; keine UUID oder unbekannt 404 `security.not_found`). Bei `media_review` bestimmt `details.kind` (`photo`|`audio`|`video`, setzt media beim Anlegen, security kennt media nicht) das Element `<img>`, `<audio controls>` oder `<video controls>` mit `src="/media/<ref_id>"` und `data-media`; jeder andere Wert zeigt nur Text. Alles kommt maskiert aus `${...}`.
- **`POST /admin/cases/{id}/action`** (`action`, `reason` 1 bis 1000 Code Points ohne Steuerzeichen außer Zeilenumbruch, `days` 1 bis 3650 nur bei `ban_temp`), Antwort 303 auf den Fall. Reihenfolge: Fall (404), Felder (400 `security.bad_request`), Status (409 `security.case_closed`: `approve`, `reject`, `close` brauchen `open`, Strike und Sperre gehen bei `open` und `decided`, nur `closed` blockt), Fall ohne `subject_id` bei Strike oder Sperre (400), zweiter Strike für denselben Fall und User (409 `security.already_struck`, kein Event). Alles läuft in **einer** tx mit `SELECT … FOR UPDATE` auf den Fall, ein paralleles `close` wartet oder sieht den neuen Status; `wsHub().disconnect` erst nach dem Commit. `details.note` zeigt die Detailseite höchstens 2000 Zeichen lang. `strike`, `ban_temp`, `ban_perma` rufen `Moderation` (Events schreibt SQL, Owner ergibt 409 `security.owner_protected`) und lassen den Fall offen. `approve` und `reject` nur bei `media_review` mit `ref_id` (sonst 400): Event, Status `decided`, `ctx.events().later(new MediaReviewed(ref_id, approved))` in derselben tx. `close`: Event, Status `closed`. Genau ein Event pro Aktion mit `actor_id` = Admin und `reason`.
- **Tests:** mod-security kennt mod-auth nicht, die Tests nutzen `StubAuth` (Principal aus dem Header `X-Test-User`, Migration unter `src/test/resources/db/auth`).

## Modul media

Fotos, Audio und Video (Upload, Budget, Transkodierung, Auslieferung, Aufräumen). `requires()` ist `auth`, `uses()` ist `security`, `dbUses` ist `security.create_case(text, text, text, uuid, uuid, uuid, jsonb)` (nur mit aktivem security), `dbPorts` sind `media.file_info(uuid)`, `media.claim(uuid, uuid, text)`, `media.share(uuid, uuid)` und `media.unshare(uuid, uuid)`. Braucht `storage` in `tenant.json` (sonst Startfehler).

```json
"media": { "maxUploadBytes": 26214400, "profileBudgetBytes": 10485760, "profileAudioMaxMs": 60000,
           "profileVideoMaxMs": 15000, "chatDailyUploads": 20, "chatRetentionDays": 7,
           "photoMaxPx": 1600, "photoQuality": 80, "videoBitrateKbps": 1500, "videoMaxHeight": 720,
           "audioBitrateKbps": 64, "processTimeoutSeconds": 60, "maxParallelTranscodes": 2,
           "maxPixels": 50000000, "autoApprove": false }
```

Alles optional (Werte oben sind die Defaults), Werte ganzzahlig und > 0, `maxUploadBytes` höchstens 4 GiB, `photoQuality` höchstens 100, sonst Startfehler. `autoApprove` ist ein Boolean und **nur im Mandanten `dev` erlaubt** (sonst Startfehler), `tenants/dev/tenant.json` setzt es auf `true`.

- **Upload:** `POST /media/upload?kind=photo|audio|video&purpose=profile|chat`, Body = rohe Datei (kein Multipart), `Content-Length` (> 0, sonst 400 `media.bad_request`) und `Origin` Pflicht, `Access.USER`, `HEAVY`. Falsche oder fehlende Parameter: 400 `media.bad_request`. Der `Content-Type` des Clients wird ignoriert, die ersten 64 Bytes bestimmen den Container (`MagicBytes`), er muss zur `kind` passen, sonst 415 `media.unsupported_type`. Erlaubt: Foto JPEG, PNG, WebP. Audio MP3, Ogg, M4A, WebM. Video MP4/MOV, WebM. **HEIC/HEIF ist nicht erlaubt** (415).
- **Ablauf:** Billige Vorprüfung (Budget bzw. Tageslimit, eine kurze Lese-tx ohne Lock: bei Verstoß sofort 413/429, nichts wird gespeichert), Original nach `media/tmp/<uuidv7>` (gestreamt, nie ganz im Speicher), dann **eine** tx: `media.reserve(...)` (maßgeblich: Advisory Lock pro Owner, dann Prüfung und INSERT; nur für die Rolle `media` ausführbar), Job `media.transcode` einplanen. Schlägt die Reservierung fehl, löscht der Handler die Datei wieder. Antwort 201 `{"id":"…","status":"pending"}`.
- **Budget (`purpose=profile`):** Summe `bytes` der eigenen `profile`-Dateien mit Status `pending` oder `approved` plus neue Bytes über `profileBudgetBytes`: 413 `media.budget_exceeded`. Die Dauer ist bis zur Transkodierung 0.
- **Tageslimit (`purpose=chat`):** mehr als `chatDailyUploads` eigene Chat-Uploads seit Mitternacht UTC: 429 `media.daily_limit`. `expires_at` = jetzt + `chatRetentionDays`. Chat zählt nicht ins Budget. Der Zähler steht in `media.chat_daily (owner_id, day, n)` (Tag in UTC) und wird von `reserve` unter dem Lock erhöht: **Löschen zählt nicht zurück**.
- **Auslieferung:** `GET /media/{id}` (`Access.USER`). Freigegebene **Profil**-Dateien sieht jeder eingeloggte User, alles andere (`pending`, `rejected` und **Chat-Dateien**, auch freigegebene) nur der Besitzer und Rollen `admin`/`owner`, dazu bei einer **freigegebenen, nicht abgelaufenen Chat-Datei** jeder, für den der Besitzer sie per `media.share` freigegeben hat (Zeile in `media.shares`, `005.sql`; abgelaufen ist für ihn 404, für den Besitzer 410). Keine UUID, unbekannt oder nicht sichtbar: **404 `media.not_found`, nie 403**. Danach `expires_at <= now()`: 410 `media.expired` (auch für den Besitzer). Header: `Content-Type` aus der DB, `Content-Disposition: inline`, `Cache-Control: private, max-age=3600` nur für freigegebene Dateien ohne `expires_at`, sonst `private, no-store`, `X-Content-Type-Options: nosniff`, `Accept-Ranges: bytes`.
- **Range:** ein Bereich (`a-b`, `a-`, `-n`) gibt 206 mit `Content-Range` für **alle** Arten (Javalins `writeSeekableStream` tut das nur für Audio/Video und läuft async, darum eigene Auslieferung). Hinter dem Ende: 416 `media.range_invalid` mit `Content-Range: bytes */<n>`. Mehrere Bereiche, andere Einheit oder kaputte Syntax: ignoriert, 200 mit allem.
- **Budget-Anzeige:** `GET /media/budget` (`Access.USER`, `LIGHT`, `no-store`): JSON `usedBytes, budgetBytes, audioMs, audioMaxMs, videoMs, videoMaxMs`, nur die eigenen `profile`-Dateien mit Status `pending` oder `approved`. Der feste Pfad ist vor `/media/{id}` registriert.
- **Löschen:** `POST /media/{id}/delete`, nur der Besitzer (sonst 404), löscht erst die Zeile (Commit, gibt das Budget frei), dann die Datei. Scheitert das Löschen der Datei, steht WARN mit der Datei-Id im Log und der Schlüssel bleibt im Journal, `media.cleanup` löscht ihn später. 204.
- **Ports** (SECURITY DEFINER): `media.file_info(uuid)` liefert `owner_id, kind, purpose, status, expires_at` (leer für unbekannt). `media.claim(file, user, purpose)` ist wahr, wenn die Datei `user` gehört, `purpose` passt, nicht `rejected` und nicht abgelaufen ist. Ein anderes Modul ruft `claim` auf, bevor es eine Datei-Id speichert. **`file_info` liefert `owner_id` und `status` für jede Id**: nur geprüfte Konsumenten (profile, chat) dürfen es in `dbUses` nennen. profile nennt es, um die Art der Datei und `approved` zu prüfen. `media.share(file, viewer)` (`005.sql`, DEFINER, nur `sql`): wahr und idempotenter Insert in `media.shares`, wenn die Datei dem User der tx gehört, `purpose = chat`, `status = approved`, nicht abgelaufen ist und `viewer` ein bestehender, nicht gelöschter, anderer User ist, sonst falsch. `shares.expires_at` ist der Ablauf der Datei (Chat-Dateien laufen immer ab, `chatRetentionDays` ab Upload, die Freigabe endet also nie später), die Auslieferung prüft ihn. `media.unshare(file, viewer)` löscht die Freigabe, nur wenn die Datei dem User der tx gehört (wahr, wenn eine Zeile weg ist). **Nur chat darf `media.share` und `media.unshare` in `dbUses` nennen** (Review-Regel): wer sie aufruft, gibt für den Besitzer (User der tx) eine Datei an einen beliebigen User frei oder entzieht sie. Die Rolle `media` hat auf `shares` nur `SELECT` und `DELETE` (Auslieferung, DSGVO), Löschen der Datei nimmt die Shares per Cascade mit, das DSGVO-Löschen auch die als Betrachter.
- **Werkzeuge:** `vipsthumbnail`, `vipsheader`, `ffmpeg`, `ffprobe` (Install-Hinweis unter „Befehle“). Fehlt eins, ist das ein Startfehler mit dem Hinweis. Sie laufen als externe Prozesse, nie in der JVM.
- **Transkodierung (Job `media.transcode`, `Transcode(fileId)`):** `MediaTranscoder.process` ist idempotent und tut nichts, wenn die Zeile fehlt, nicht `pending` ist oder der `storage_key` nicht `media/tmp/…` ist. Ablauf: Original in einen Arbeitsordner kopieren, prüfen, umwandeln, messen, Budget neu prüfen, speichern, Original löschen, `later(MediaProcessed(fileId, ownerId, ok))`.
  - **Prüfen:** Foto: Lader `jpegload`/`pngload`/`webpload`, `Breite*Höhe <= maxPixels`. Audio: `format_name` aus mp3, ogg, mov/mp4/m4a, matroska/webm, mindestens ein Audio-Stream, **kein** Video-Stream außer einem Cover (`attached_pic`). Video: `format_name` mov/mp4 oder matroska/webm und mindestens ein Video-Stream. Alles andere: `rejected`.
  - **Umwandeln:** Foto: `vipsthumbnail -s <max>x<max>>` nach `image/webp`, nur verkleinern, EXIF-Drehung angewendet, `keep=none` (kein EXIF/GPS). Video: VP9 + Opus in WebM (`video/webm`), höchstens `videoMaxHeight`, `-b:v videoBitrateKbps`, `-map_metadata -1`. Audio: Opus in Ogg (`audio/ogg`) mit `audioBitrateKbps`. `-t` ist das Restbudget (`profile`: Maximum minus die Dauer der eigenen anderen `pending`/`approved`-Dateien gleicher Art, `chat`: das Maximum), bei 0 `rejected`. Die gemessene Dauer (ffprobe auf dem Ergebnis) steht in `duration_ms`, `width`/`height` und `bytes` ebenso.
  - **Budget neu:** Unter dem Advisory Lock von `media.reserve` werden Bytes und Dauer (100 ms Toleranz) mit den echten Werten gegen das Profil-Budget geprüft, sonst `rejected`.
  - **Ablauf ohne gehaltene Verbindung:** Der Job ist ein Job ohne tx (`OneTimeJob.withoutTx`). Kurze tx 1 (lesen), dann ohne DB kopieren, prüfen, umwandeln, messen und die Endatei speichern, dann kurze tx 2 (Lock, Zeile sperren, Budget, UPDATE, Event). Das Original wird erst **nach dem Commit** gelöscht, auch beim Ablehnen.
  - **Ergebnis:** Datei unter `media/<owner>/<id>-<lauf-uuid>.<webp|webm|ogg>` (pro Lauf ein eigener Schlüssel, ein paralleler Lauf löscht nie die fertige Datei eines anderen). Status `approved` bei `autoApprove`. Sonst bleibt sie `pending`, wenn `security` aktiv ist, und tx 2 legt in **derselben tx** den Fall an: `SELECT security.create_case('media_review', NULL, 'media', <fileId>, <ownerId>, NULL, {"kind":"photo|audio|video"})` (Kategorie NULL, kein Melder, `source` ist die Rolle media). `details.kind` braucht die Admin-Oberfläche von security, um `<img>`, `<audio>` oder `<video>` zu wählen, weil security media nicht aufrufen darf (sonst Zyklus). Ohne aktives `security` ist `autoApprove=false` außerhalb von `dev` ein **Startfehler** („media braucht security für die Freigabe“), in `dev` wird mit WARN freigegeben.
  - **Härtung:** ffmpeg und ffprobe bekommen `-format_whitelist` (nur mov/mp4/m4a/3gp/3g2/mj2, matroska/webm, bei Audio ogg und mp3) und `-protocol_whitelist file`, Streams werden per Index gewählt (kein Cover), Metadaten pro Stream und Kapitel entfernt, `-fflags/-flags +bitexact`. Höchstens 8 Streams, jedes Video höchstens `maxPixels`, Arbeitsordner mit mindestens dem Dreifachen der Eingabe frei, Gesamtfrist pro Job 3 × `processTimeoutSeconds`, Ausgabe ab `maxUploadBytes` ist `output_too_large`.
  - **Giftdatei:** tx 1 zählt `media.files.attempts` hoch (`003.sql`). Ab dem vierten Versuch (`attempts > 3`) wird eine Datei, bei der ein Programm abstürzt oder nicht startet, mit `crash_loop` abgelehnt statt wiederholt. `MediaProcessed` kommt nur, wenn das UPDATE genau eine Zeile geändert hat. Scheitert die tx 2 unklar (z. B. Verbindungsabbruch beim Commit), liest der Job die Zeile neu: steht unser Schlüssel drin, bleibt die Datei, sonst wird sie gelöscht.
  - **Retry oder ablehnen:** Programm nicht startbar oder fehlt, durch ein Signal beendet (Exit 129 bis 159, z. B. OOM), zu wenig Platz, DB- oder Storage-Fehler werfen und werden wiederholt. Ein sauberes Exit ungleich 0, ein Zeitlimit und gescheiterte Prüfungen lehnen ab.
  - **Offen:** kein Speicher- oder CPU-Limit für die Kindprozesse (`prlimit` oder cgroups sind Sache des Betriebs, siehe `docs/decisions.md`).
  - **Fehler:** kaputte Datei, falscher Typ, Zeitlimit, Budget: `rejected`, Original gelöscht, `MediaProcessed(ok=false)`, WARN mit Id und Grund-Code, **kein Throw** (kein Retry-Loop). Nur DB- und Storage-I/O-Fehler werfen.
  - **Prozesse (`Proc`):** Argumentliste ohne Shell, stdin geschlossen, stdout/stderr in Dateien (höchstens 64 KiB gelesen), `processTimeoutSeconds` pro Aufruf, danach `destroyForcibly` (auch Kindprozesse), **leere Umgebung** (keine Secrets), Arbeitsordner pro Job (`yb-media-*`) wird gelöscht, höchstens `maxParallelTranscodes` Jobs gleichzeitig. Neue Aufrufe nur mit Konstanten, Config-Zahlen und Pfaden aus dem Arbeitsordner, **nie mit Eingaben von Clients**.
- **`MediaReviewed`:** media abonniert `yb.ports.security.MediaReviewed(fileId, approved)`: `approved` setzt `pending` auf `approved`, sonst `rejected` und die Datei wird gelöscht. Nur `pending` wirkt. Eine noch nicht transkodierte Datei (`media/tmp/…`) wird nie freigegeben. **Nur das Modul security darf `MediaReviewed` auslösen** (Review-Regel): Das Abo prüft den Auslöser nicht, jedes andere Modul könnte `pending`-Dateien freigeben oder ablehnen. Eine Markierung, die nur security schreiben kann, ist eine offene Frage (`docs/decisions.md`).
- **`Transcoder`:** Schnittstelle des Jobs. `new MediaModule()` nimmt den echten `MediaTranscoder`, `new MediaModule(Transcoder.NOOP)` ist für Tests ohne externe Programme (Dateien bleiben `pending`). Tests brauchen ein Modul `security` in der Modulliste (`StubSecurity`), weil der Kernel jedes `uses()`-Modul kennen muss. Ist es im Mandanten aktiv, bietet es `security.create_case` über eine Test-Migration (`src/test/resources/db/security/001.sql`) an.
- **GDPR:** Export: Metadaten (`id, kind, purpose, status, mime, bytes, duration_ms, width, height, created_at, expires_at`, kein Storage-Key). Löschen: Zähler, alle eigenen Zeilen (auch geteilte Chat-Medien: `/media/{id}` gibt danach 404) und Dateien, idempotent. Jeder Schlüssel geht in der Hook-tx ins Journal und verlässt es nur nach erfolgreichem Löschen der Datei. **Ein fehlgeschlagenes Storage-Delete rollt die tx nicht mehr zurück:** der Journal-Eintrag bleibt, `media.cleanup` wiederholt das Löschen (Zähler `attempts`).
- **Abgelehnte Dateien halten keinen Schlüssel:** Jeder Weg zu `rejected` (Transcoder inkl. Budget, `MediaReviewed`, `media.cleanup`) setzt in derselben tx `storage_key = NULL` (nullable nur bei `rejected`, CHECK) und trägt den alten Schlüssel ins Journal. Gelöscht wird nach dem Commit, scheitert das, bleibt der Journal-Eintrag. `/media/{id}` gibt für eine Zeile ohne Schlüssel 404.
- **Storage-Journal (`004.sql`, `media.storage_journal`):** Schlüssel per CHECK `^media/[A-Za-z0-9._/-]{1,200}$` ohne `..`, Spalten `attempts` und `last_error_at` (ein fehlgeschlagenes Löschen zählt hoch, `orphans` sortiert nach `attempts, created_at`, ab 10 Versuchen bleibt der Eintrag liegen, WARN mit Anzahl). Der Storage-Port kann nicht auflisten. Darum trägt media **jeden Schlüssel vor dem `put`** in einer eigenen kurzen tx ins Journal ein (Upload-Original, fertige Datei pro Transkodierlauf) und entfernt ihn, sobald die Zeile ihn hält (in derselben tx) oder die Datei gelöscht ist. Wo eine Zeile ihren Schlüssel verliert (Transkodierung ersetzt das Original, Löschen), geht der alte Schlüssel in derselben tx ins Journal. Jede Datei steht so in `files` oder im Journal.
- **Job `media.cleanup`** (`RecurringJob.everyWithoutTx`, stündlich, kein tx, Storage-I/O nie in einer tx, jeder Schritt höchstens 500 Zeilen): (1) abgelaufene Chat-Medien (`expires_at <= now()`, nicht `pending` mit geplantem `media.transcode`): Zeile löschen (Commit), dann Datei. (2) Journal-Einträge älter als 1 Tag: steht der Schlüssel in `files`, nur den Eintrag löschen, sonst Datei löschen, dann Eintrag. (3) `pending` älter als 1 Tag mit Schlüssel `media/tmp/…` und ohne Zeile `media.transcode` in `kernel.scheduled_tasks` (die Rolle media liest per RLS ihre eigenen Zeilen): `rejected`, Original löschen, `MediaProcessed(ok=false)`. Eine transkodierte Datei, die auf die Prüfung durch security wartet (Schlüssel nicht mehr tmp), bleibt. (4) `chat_daily` älter als 2 Tage löschen. Fehler eines Schritts (Klasse im Log) stoppen die anderen nicht, am Ende wirft der Job, der nächste Lauf wiederholt es. Fehlschlagendes Löschen einer Datei lässt den Journal-Eintrag stehen.
- **Seed-Port `yb.ports.devseed.SeedMedia`** (`importPhoto(owner, png)`, `isApproved(file)`): **nur im Mandanten dev registriert, nur für devseed** (Review-Regel). `importPhoto` geht denselben Weg wie ein Upload mit `purpose=profile` (`MediaUploads.store`: Magic Bytes, Budget, Journal, `reserve`, Job `media.transcode`), höchstens 1 MiB.
- **Lizenzen:** `NOTICE.md` im Repo-Root (LGPL-Hinweise, welches ffmpeg der Betreiber installieren muss).
- **Tests:** `StubSecurity` (Attrappe von security mit `create_case`), `TranscodeTest` und `MediaTranscodeSpecTest` (echte Dateien durch vips und ffmpeg, `TestKernel.startFastJobs` mit 200 ms Polling), `ProcTest`, `MediaSpecTest`/`MediaUploadTest` mit `Transcoder.NOOP`. `mod-media` testet gegen `StubAuth` (`X-Test-User: <uuid>` macht den User aus `auth.users` zum Principal, Tabelle in `src/test/resources/db/auth/001.sql`), weil ein Modul kein anderes `mod-*` kennen darf.

## Modul profile

Profile (Schema, Ports, DSGVO, Schreib-API und Seiten). `requires()` ist `auth`, `media`, `legal`, `uses()` ist `security`, `dbUses` sind `legal.record_own_consent(text[])`, `media.claim(uuid, uuid, text)`, `media.file_info(uuid)` und `security.is_blocked(uuid, uuid)` (nur mit aktivem security), `dbPorts` sind `profile.card`, `profile.nearby(uuid, integer)`, `profile.interests_of(uuid)` und `profile.distance_between(uuid, uuid)`. Tests brauchen ein Modul `security` in der Liste (`StubSecurity`), weil der Kernel jedes `uses()`-Modul kennen muss.

- **Tabellen (`001.sql`):** `profiles` (Anzeigename 1-50, `city` höchstens 100, `bio`/`about_me` 2000, `music`/`movies` 500, `quote` 300 Code Points per CHECK; `main_photo_id` FK auf `media.files` mit `ON DELETE SET NULL`; `is_published`), `sensitive` (`birth_date`, `lat`, `lon` ungerundet, beide oder keins, `location_changed_at`, `orientation`, `religion`, `health` als **bytea**), `interests` (40 feste Einträge, `slug`, Name als Text-Key `profile.interest.<slug>`), `user_interests`. Trigger: `is_published` nur mit Geburtsdatum ab 18, ein veröffentlichtes Profil behält ein Geburtsdatum ab 18 (UPDATE auf NULL oder minderjährig scheitert), Standort-Limit (siehe unten).
- **RLS (`ENABLE` + `FORCE`):** Auf `sensitive` und `user_interests` sieht und ändert die Rolle `profile` nur Zeilen mit `user_id = kernel.current_user_id()`. Ohne `app.user_id` (Job) sieht sie nichts. Auf `profiles` ist Fremdes nur lesbar, wenn veröffentlicht, ändern nur das eigene. **Die Rolle `profile` darf `profiles` und `sensitive` nie löschen** (kein `DELETE`-Recht), `location_changed_at` und `sensitive.user_id` kann sie nicht schreiben (Spaltenrechte). `yb_migrator` (Eigentümer der Port-Funktionen) hat je eine reine Lese-Policy, sonst sähen die Ports wegen `FORCE` nichts.
- **Regeln für Module:** Daten anderer User liest man **nur über die Ports** (`card`, `nearby`, `interests_of`, `distance_between`), nie per `SELECT` auf `profile.profiles` (die Policy erlaubt veröffentlichte Zeilen, aber mit allen Textfeldern). **Einzige Ausnahme sind die eigenen Seiten von profile** (`GET /u/{id}`): Sie lesen fremde Profile über `card` JOIN `profiles`, damit Veröffentlicht, 18+, nicht gelöscht und nicht gesperrt an einer Stelle gelten. Andere Module nutzen ausschließlich die Ports. **Bekanntes Risiko:** Die Lese-Policy für `yb_migrator` auf `sensitive` gilt für jede Funktion, die `yb_migrator` besitzt: eine SECURITY-DEFINER-Funktion eines anderen Moduls darf `profile.*` nie anfassen (Review-Regel, die Kernel-Prüfung erkennt das nicht).
- **Ports:** `card` (View, `security_barrier`): `user_id, display_name, city, age, main_photo_id`, nur veröffentlichte Profile von Usern ohne `deleted_at`, ohne `delete_requested_at`, nicht gesperrt (`auth.users.banned_until`), mit Alter ab 18. `nearby(viewer, radius_km)` liefert `user_id, distance_km, age, interests smallint[]`, **nie Koordinaten**. Der Viewer muss selbst veröffentlicht, volljährig, nicht gelöscht, ohne beantragte Löschung und nicht gesperrt sein und einen Standort haben, sonst ist das Ergebnis leer. Ziele: veröffentlicht, nicht gelöscht, nicht gesperrt, Standort, Alter ab 18, Viewer ausgeschlossen, höchstens 500 Zeilen, sortiert nach Stufe und `user_id`. **Radius 5 bis 500** (die kleinste Stufe ist 5, sonst Exception). `interests_of(user)` gibt die Interessen-Ids eines veröffentlichten, nicht gesperrten Profils, sonst NULL. Die Funktionen rufen `ext.*` schema-qualifiziert und haben `search_path = pg_catalog, profile, ext, pg_temp`.
- **Raster gegen Trilateration:** `nearby` rechnet mit `profile.snap(lat, lon)`: Mittelpunkt der Rasterzelle, 0,05 Grad Breite (rund 5,6 km) mal 0,05/cos(Breite) Grad Länge, **bei Viewer und Ziel**. Darauf kommen die 5-km-Stufen (aufgerundet, mindestens 5) und der Radius filtert auf der **Stufe**. Wer den eigenen Standort verschiebt, lernt die Position eines anderen nicht feiner als eine Zelle. Restrisiko: Die Zelle (rund 5 km) ist lernbar.
- **Schreib-API** (`Profiles`, paket-privat, über `ProfileModule.profiles()`, jede Methode eine eigene tx mit dem übergebenen User, der aus dem Principal kommen muss, nie aus der Anfrage): `save`, `saveBirthDate`, `saveLocation`, `saveSensitive`, `setInterests`, `setMainPhoto`. Texte: Zeilenenden LF, strip, leer ergibt NULL, Steuerzeichen (außer LF in `bio`, `aboutMe`, `music`, `movies`) und Überlänge ergeben 400 `profile.invalid`. Weitere Codes: 400 `profile.birth_date_required`, `profile.too_young`, `profile.consent_unavailable`, `profile.photo_invalid`, 409 `profile.no_profile` (alles außer `save` braucht ein Profil), 429 `profile.location_rate_limited`.
- **Standort-Limit in der DB:** Der Trigger `guard_location` lässt eine Änderung auf einen Standort höchstens alle 10 Minuten zu (sonst SQLSTATE `YB030`, Java macht daraus 429), setzt `location_changed_at` selbst auf `now()` und ignoriert jeden mitgeschickten Wert. Leeren ist erlaubt und lässt den Zeitstempel stehen, so umgeht auch Leeren und Neusetzen das Limit nicht. Gerundet wird erst in `nearby`.
- **Art. 9:** `saveSensitive(user, field, value, consent)` mit `field` aus `orientation`, `religion`, `health` (feste Spaltenliste). Die Werte liegen **verschlüsselt** (`ctx.crypto().fields()`, AAD `profile.sensitive.<feld>:<user_id>`, Klartext höchstens 100 Code Points). `consent = true`: `legal.record_own_consent(['art9_<field>'])` (User aus der tx, nur `art9_*`) und Speichern in **einer** tx, fehlt das Dokument, 400 `profile.consent_unavailable` und nichts wird gespeichert. `consent = false` oder leerer Wert: das Feld wird auf NULL gesetzt. Einen Widerruf zeichnet niemand auf (offene Frage, siehe decisions).
- **GDPR:** Export `profile.json` mit `profile`, `sensitive` (inkl. Koordinaten, Art.-9-Felder entschlüsselt, es sind die eigenen Daten) und `interests` (Slugs). **Löschen anonymisiert:** Interessen werden gelöscht, `profiles` auf `display_name = '-'`, alles andere NULL, unveröffentlicht, `sensitive` auf lauter NULL. Die Zeilen bleiben als leere Hülle, `location_changed_at` bleibt stehen, weil sonst Löschen und Neuanlegen das 10-Minuten-Limit umgingen (Trilateration). Die Hülle verschwindet erst mit dem User (`ON DELETE CASCADE`). Der Kernel setzt in der Hook-tx `app.user_id`, die RLS blockiert den Hook also nicht. Einwilligungen bleiben in legal. Das Foto löscht media.
**Seiten (alle `Access.USER`, `Cache-Control: no-store`, Formulare `method="post"`, POST antwortet 303 auf `/profile/edit`):**

- **`GET /profile/edit`:** Formulare für Texte und `published` (`POST /profile/edit`, Felder `display_name, city, bio, about_me, music, movies, quote, published`), Geburtsdatum (`POST /profile/birth`, `birth_date`), Standort (`POST /profile/location`, `lat`, `lon`; Button `data-geo` füllt sie per `static/profile/geo.js`; die Seite zeigt nur "gespeichert ja/nein", nie die Koordinaten), Art.-9-Felder (`POST /profile/sensitive`, `field`, `value`, `consent`, je ein Formular pro Feld), Interessen (`POST /profile/interests`, Checkboxen `interest`), Medien (`POST /profile/media`, `kind` = photo|audio|video, `file_id` leer = entfernen). Upload nur mit JS (`static/profile/upload.js`: roh nach `/media/upload?kind=…&purpose=profile`, dann das Formular `data-upload-form` = `POST /profile/media`, beim Ersetzen zuerst die alte Datei lösen und bei media löschen (`POST /media/<id>/delete`), dann hochladen: scheitert der Upload, ist der Platz leer; alle `fetch`-POSTs mit `redirect: 'manual'`), ohne JS ein Hinweistext. `data-budget` füllt `upload.js` aus `GET /media/budget`. Die eigene Seite zeigt eigene Medien mit ihrem Status (auch `pending`) und die eigenen Art.-9-Werte.
- **Die User-Id kommt nur aus dem Principal.** Mitgeschickte `user_id`-/`userId`-Felder werden nie gelesen. Ungültige Zahl, Datum, UUID oder Feld ergibt 400 `profile.invalid`, Standort zu oft 429.
- **`setMedia(user, kind, fileId)`** (`photo`, `audio`, `video`): `media.claim(…, 'profile')` **und** `media.file_info(...).kind` muss zur Art passen, sonst 400 `profile.photo_invalid` (Foto) bzw. `profile.media_invalid`. `setMainPhoto` ist `setMedia("photo")`. `002.sql` legt `audio_id` und `video_id` an (`ON DELETE SET NULL`, DSGVO setzt sie NULL).
- **`GET /u/{userId}`:** Fremde Profile liest nur diese Route, und nur über `profile.card` (JOIN `profiles` für Bio usw.): veröffentlicht, 18+, nicht gelöscht, nicht gesperrt. Keine UUID, unbekannt, nicht sichtbar oder in einer Richtung blockiert (nur mit aktivem security, `security.is_blocked`): **immer dieselbe 404 `profile.not_found`**. Das eigene Profil erscheint nur, wenn es veröffentlicht ist. Gezeigt: Name, Alter, Stadt, Texte, Interessen, Hauptfoto/Audio/Video **nur bei `file_info.status = 'approved'` und passender Art**, Interessen über `profile.interests_of` (die RLS verbirgt fremde `user_interests`), Entfernung als "ca. N km" aus `profile.distance_between`. Medien zusätzlich nur mit `purpose = 'profile'` und ohne `expires_at`. **Nie** Koordinaten, Geburtsdatum oder Art.-9-Werte. Formulare "Blockieren" (`/security/block/<id>`) und "Melden" (`/security/report`, `module=profile`, `subject_id`, `category` = `spam` (`<select>` mit nur diesem Eintrag, offen), `note`) fehlen auf dem eigenen Profil und ohne aktives security. Alles kommt maskiert aus `${…}`.
- **Port `profile.distance_between(viewer, other)`** (SECURITY DEFINER): NULL, wenn `viewer` nicht `kernel.current_user_id()` ist (niemand fragt für einen anderen ab), viewer = other ist, einer von beiden nicht veröffentlicht, minderjährig, gelöscht, gesperrt oder ohne Standort ist. Sonst dieselbe 5-km-Stufe wie `nearby`. `profile` selbst bekommt in `002.sql` `EXECUTE` darauf und `SELECT` auf `card`.
- **Nav:** `profile.nav.edit` → `/profile/edit`.

- **Seed-Port `yb.ports.devseed.SeedProfiles`** (`publish(user, name, birthDate, lat, lon, interestSlugs, photoIdOrNull)`, `setPhoto(user, photo)`): **nur im Mandanten dev registriert, nur für devseed** (Review-Regel). Läuft über die normale Schreib-API `Profiles` (Prüfungen, Trigger, Standort-Limit unverändert).
- **Tests:** `mod-profile` testet gegen Attrappen `StubAuth` (Principal aus `X-Test-User`), `StubMedia` (mit `kind`, `file_info`), `StubLegal`, `StubSecurity` (Tabelle `security.blocks`, Port `is_blocked`) (Tabellen und Ports in `src/test/resources/db/<modul>/001.sql`), weil ein Modul kein anderes `mod-*` kennen darf. Der echte Port `legal.record_own_consent` wird in `mod-legal` getestet (`LegalTest`).

## Modul connections

Verbindungen: Like = Anfrage, liken sich beide, ist es ein Match (`accepted`). Chat braucht eine angenommene Verbindung. `requires()` ist `auth`, `uses()` sind `security` und `profile` (beide optional zur Laufzeit, aber im JAR müssen sie bekannt sein), `dbUses` sind `security.is_blocked(uuid, uuid)` und `profile.card` (übersprungen, wenn inaktiv), `dbPorts` sind `connections.request(uuid, uuid)`, `connections.is_accepted(uuid, uuid)`, `connections.remove(uuid, uuid)` und `connections.related_ids(uuid)`. Keine Config.

- **Tabelle `connections.connections`:** ein Paar pro Zeile, `a_id < b_id`, `requested_by`, `status` `pending` oder `accepted`, `accepted_at`. Die Rolle `connections` hat auf `connections` nur `SELECT` und `DELETE` (RLS: nur Zeilen mit dem User der tx, `kernel.current_user_id()`) und auf `cooldowns` nur `SELECT` (RLS ebenso). Geschrieben wird nur in DEFINER-Funktionen (Eigentümer ist von RLS ausgenommen): die Ports `request`, `remove` und die internen `decline`, `withdraw`, `forget`, `purge_cooldowns` (nicht in `dbPorts`, `REVOKE` PUBLIC, `EXECUTE` nur für `connections`; `decline`, `withdraw` und `forget` prüfen den User der tx wie `request`).
- **Port `request(from, to)`** gibt `pending`, `accepted` oder `blocked` zurück. **`from` muss der User der tx sein** (SQLSTATE `YB020`), sonst könnte ein Modul mit Injection im Namen anderer anfragen. `to` gleich `from` oder NULL: `YB021`. Ziel unbekannt oder gelöscht: `YB022`. Mehr als 200 offene ausgehende Anfragen: `YB023` (die 201. neue; Wiederholungen bleiben idempotent; gezählt unter einem Lock pro Anfragendem, nach dem Lock des Paares). Abkühlzeit für diese Richtung (Tabelle `cooldowns`, `002.sql`): `YB024` (nur für neue Anfragen, eine Gegenanfrage auf eine offene Anfrage der anderen Seite bleibt möglich). Ein Advisory Lock pro Paar serialisiert gleichzeitige Likes: genau eine Zeile `accepted`. Ist `security.is_blocked` vorhanden und wahr, wird eine bestehende Zeile gelöscht und `blocked` geliefert, es entsteht keine Zeile. Gegenanfrage auf `pending` der Gegenseite: `accepted`.
- **Port `is_accepted(a, b)`:** Reihenfolge egal, NULL oder gleiche User ergeben `false`. Für chat. **`remove(a, b)`:** der User der tx muss `a` oder `b` sein (`YB020`), löscht **nur angenommene** Verbindungen (offene Anfragen gehen über `decline` und `withdraw`, sonst ließe sich die Abkühlzeit umgehen), `true` wenn eine Zeile weg ist.
- **Routen** (alle `Access.USER`, Formulare `method=post`, Antwort 303 auf `/connections`): `GET /connections` (`no-store`; Listen `data-incoming`, `data-outgoing`, `data-connected`; Name aus `profile.card`, sonst die ersten 8 Zeichen der Id; Links `/u/{id}` und `/chat/{id}`), `POST /connections/{userId}/request`, `/accept`, `/decline`, `/withdraw`, `/remove`. **IDOR:** `accept` und `decline` wirken nur auf eine `pending`-Zeile, die die **Gegenseite** angelegt hat, `withdraw` nur auf eine eigene, sonst 404 `connections.not_found`. Keine UUID: 404. Die eigene Id: 400 `connections.self`. `blocked` und `YB022`: 404 (verrät die Blockierung nicht). `YB023`: 429 `connections.too_many`, `YB024`: 429 `connections.cooldown` (keine Zeile, kein WebSocket). **Abkühlzeit:** `POST /remove` auf eine offene Anfrage ist 404. `decline` (Port `decline`) sperrt Anfragender an mich für 7 Tage, `withdraw` mich an das Ziel für 24 h (geschrieben in derselben tx wie das Löschen, RLS lässt nur Paare mit dem User der tx zu). Abgelaufene Zeilen löscht `request` beim nächsten Versuch desselben Paares und der tägliche Job `connections.purge_cooldowns`; das DSGVO-Löschen ruft `forget(user)` (DEFINER statt DELETE-Recht, damit die Rolle nie Abkühlzeiten fälschen oder löschen kann). Ist profile aktiv, verlangt `request` (nicht `accept`) eine Karte in `profile.card`, sonst 404. `accept`, `decline` und `withdraw` nehmen denselben Lock pro Paar wie `request`, sonst könnte ein paralleles `decline` ein `accept` in eine neue eigene Anfrage verwandeln.
- **WebSocket** (nach dem Commit, nur bei neuem Zustand): neue Anfrage an `user:<to>` als `connections.request` mit `{"from": "<uuid>"}`, neues Match an beide als `connections.match` mit `{"with": "<andere uuid>"}`. Wiederholungen schicken nichts. `static/connections/notify.js` zeigt den Hinweis (nur auf der Seite `/connections` geladen, siehe docs/decisions.md).
- **Event `UserBlocked`:** nur security darf es auslösen, das Abo prüft es trotzdem: ohne aktives security tut es nichts, und `security.is_blocked(blocker, blocked)` muss wahr sein, sonst (gefälscht oder schon entblockt) INFO-Log und nichts. Dann `remove(blocker, blocked)`, der Handler setzt `app.user_id` nur für diesen Aufruf. Gedacht für `later` (läuft ohne User); über `emit` (User der tx gesetzt) tut er nichts (WARN). **Die Blockierung wirkt hier asynchron:** chat muss `security.is_blocked` selbst prüfen und darf sich nicht auf das Lösen verlassen. **`is_accepted` ist nur für chat** (Review-Regel). **`related_ids(user)` ist nur für discover** (`003.sql`, Review-Regel): liefert die andere Seite aller `accepted`-Zeilen und aller `pending`-Zeilen mit `requested_by = user`, und nur wenn `user` der User der tx ist (sonst leer). Eine offene Anfrage der Gegenseite an `user` zählt nicht (discover zeigt die Person, ein Like ergibt das Match). Die Liste verrät sonst Verbindungen beliebiger User. **`profile.card` verlangt nur die Route `request`, nicht der Port:** andere Aufrufer von `request` (z. B. discover) prüfen das selbst.
- **DSGVO:** Export der eigenen Zeilen (andere Seite, Status, `requested_by_me`, Zeiten) und der Abkühlzeiten (andere Seite, `i_am_requester`, `until`), Löschen aller Zeilen mit dem User (beide Seiten).
- **Tests:** `StubAuth`, `StubSecurity` (Tabelle `security.blocks`, Port `is_blocked`), `StubProfile` (View `profile.card` über `profile.cards`), Migrationen unter `src/test/resources/db/<name>/001.sql`. Die Stubs stehen immer in der Modulliste und sind nur aktiv, wenn sie im Mandanten stehen.

## Modul discover

Entdecken: Präferenzen, Skips, Ranking und die Seiten Deck, Grid und Präferenzen. `requires()` sind `profile` und `connections`, `uses()` ist `security`, `dbUses` sind `profile.nearby(uuid, integer)`, `profile.interests_of(uuid)`, `profile.card`, `connections.request(uuid, uuid)`, `connections.related_ids(uuid)`, und `security.is_blocked(uuid, uuid)` (übersprungen, wenn security inaktiv). Keine `dbPorts`.

```json
"discover": { "weights": { "interest": 10, "distance": 1 }, "actionsPerHour": 300 }
```

- **Config:** alles optional. `weights.interest` und `weights.distance` ganzzahlig 0 bis 1000000, `actionsPerHour` 1 bis 100000. Unbekannte Schlüssel oder falsche Typen sind ein Startfehler.
- **Tabellen (`001.sql`):** `preferences` (`radius_km` 5 bis 500, Default 50, `age_min` ab 18, `age_max` bis 120, `wants text[]` höchstens 10) und `skips` (`viewer_id`, `target_id`, `skipped_at`). **RLS mit `ENABLE` und `FORCE`** auf beiden: die Rolle `discover` sieht und ändert nur Zeilen mit `user_id` bzw. `viewer_id` = `kernel.current_user_id()`. `wants` (wen man sucht) ist sensibel und wird **nur gespeichert, nicht gefiltert**, bis profile ein Geschlecht hat (docs/decisions.md). Koordinaten gibt es in diesem Modul nirgends.
- **`discover.rank(viewer, limit, w_interest, w_distance)`** (SECURITY **INVOKER**, `search_path = pg_catalog, discover, pg_temp`, nur für `discover` ausführbar): `viewer` muss der User der tx sein (`YB040`), `limit` 1 bis 200. Quelle `profile.nearby(viewer, radius)`; ausgeschlossen werden der Viewer, Skips unter 30 Tagen, `connections.related_ids`, Blockierte (nur wenn `security.is_blocked` existiert und `discover` EXECUTE darauf hat, `002.sql`) und Alter außerhalb `age_min..age_max` (ohne Zeile die Defaults 50 km, 18 bis 99). Ergebnis `user_id, distance_km, age, shared smallint[], score`: `shared` = Schnitt der Interessen-Ids, `score = cardinality(shared) * w_interest - distance_km * w_distance`, sortiert nach Score absteigend, Entfernung, Id. `distance_km` ist die gestufte Entfernung aus `nearby` (5-km-Stufen): **kein Orakel für Standorte**, weil das Modul nie Koordinaten bekommt.
- **`Discovery`** (paket-privat, `DiscoverModule.discovery()`): `next(viewer, n)` (höchstens 100) holt die Rangliste (100 Einträge) aus Caffeine (pro Viewer, 2 min, leere Listen werden nur 10 s gemerkt, `save` hebt das auf; wird eine gecachte Liste bei der Neuprüfung ganz ungültig, rankt `next` einmal frisch) und prüft beim Abholen **alle Einträge in einer Abfrage neu**: noch eine `profile.card`, kein Skip unter 30 Tagen, nicht in `related_ids`, nicht blockiert. Ungültige fliegen aus dem Cache, ein Block wirkt also sofort. `Candidate(userId, displayName, age, distanceKm, mainPhotoId, sharedInterestSlugs)`. `get`/`save(user, Preferences)`: ungültig 400 `discover.invalid`, `save` verwirft die gecachte Liste. Interessen-Ids werden über eine feste Liste (`Interests`, gleiche Reihenfolge wie in `profile/001.sql`, ein Test vergleicht sie mit dem Seed) zu Slugs, weil discover die Tabelle nicht lesen darf (offen: Port `profile.interest_slugs`).
- **Routen** (`Access.USER`, Formular-POST; ohne `X-Requested-With: fetch` 303 auf `/discover`, mit JSON): `POST /discover/like/{userId}` ruft `connections.request`, Antwort `{"result":"pending"|"accepted"}`. Bei einem **neuen** Match (`accepted`, und das Ziel war vorher nicht in `connections.related_ids(me)`; Wiederholungen schicken nichts) schickt discover nach dem Commit `discover.match` `{"with": "<andere uuid>"}` an `user:<me>` und `user:<other>` (WS, Fehler nur WARN; `connections.match` kommt nur von den Routen von connections). `POST /discover/skip/{userId}`: Upsert in `skips` (`skipped_at = now()`), `{"result":"skipped"}`. **IDOR/Orakel:** das Ziel muss in `profile.card` stehen, sonst 404 `discover.not_found`; keine UUID, unbekannt, ohne Karte und **blockiert** (beide Richtungen, bei aktivem security) sind nicht zu unterscheiden (gleicher Status und Code). Like und Skip teilen dieselbe Prüfung `visible`, bei Skip entsteht keine Zeile für ein blockiertes Ziel. **Der Viewer braucht selbst eine `profile.card`:** sonst 409 `discover.no_profile` bei Like und Skip, `next` liefert eine leere Liste (auch die Neuprüfung verlangt die Karte des Viewers). Die eigene Id: 400 `discover.self`. `YB022`/`YB021`: 404, `YB023`/`YB024` (Limit offener Anfragen, Abkühlzeit): 429 `discover.rate_limited`. Der User kommt immer aus dem Principal, nie aus dem Pfad. Rate-Limit `actionsPerHour` pro User und Stunde (Caffeine, pro JVM, zählt jeden Versuch), danach 429 `discover.rate_limited`. Like und Skip nehmen den Eintrag aus der gecachten Liste.
- **Seiten** (`Access.USER`, alle `Cache-Control: no-store`, Nav `discover.nav`; Templates unter `src/main/jte/discover/`, Modelle in `DiscoverViews`):
  - `GET /discover` (Deck): eine Karte (`data-card="<id>"`) aus `next(me, 1)` mit Foto (nur wenn gesetzt), Name, Alter, `data-distance` ("~N km"), gemeinsamen Interessen (`data-interest`, Namen `discover.interest.*`) und zwei Formularen (`action="/discover/like/<id>"` bzw. `skip`, `data-action="like"|"skip"`). Keine Koordinaten, kein Geburtsdatum. Leer: `data-empty` mit Link auf `/discover/preferences` und, als Hinweis auf einen fehlenden Standort, auf `/profile/edit`. Das Hauptfoto kann noch `pending` sein, dann ist das Bild kaputt (bewusst hingenommen). Viewer ohne `profile.card`: `data-no-profile` mit Link auf `/profile/edit` (Status 200). **Ein Viewer ohne Standort ist von "leer" nicht zu unterscheiden** (`nearby` ist dann leer), er sieht `data-empty`.
  - **Match:** `POST /discover/like/…` antwortet ohne fetch bei `accepted` mit 303 auf `/discover?match=<id>`, sonst `/discover`. `GET /discover?match=<id>` zeigt `data-match` ("Match!", Link `/u/<id>`) **nur**, wenn ein einmaliger Marker für `(me, id)` existiert: `like` legt ihn in Caffeine (10 min, pro JVM) nur bei Ergebnis `accepted` an, der erste Abruf verbraucht ihn (fremde, gefälschte, schon gesehene oder ungültige Id, offene Anfrage: nichts). **discover nutzt `connections.is_accepted` nicht** (Review-Regel: nur chat). Ein Reload der Seite zeigt den Hinweis nicht noch einmal. Mit fetch bleibt es bei JSON, `deck.js` lädt danach `/discover?match=<id>`.
  - `GET /discover/grid?age_min=&age_max=&radius=&interest=<slug>…`: Kacheln (`data-tile`, Link `/u/<id>`, höchstens 60) aus `next(me, 100)`, **die Filter sehen also nur die besten 100 der Rangliste**, Filter in Java: Alter 18 bis 99, Radius 5 bis 500 (gestufte Entfernung), `interest` aus der festen Liste, **eines der gewählten genügt** und es zählen **alle** Interessen des Kandidaten (`rank` liefert sie seit `003.sql` als Spalte `interests`, `Candidate.interestSlugs`), nicht nur die gemeinsamen. Das Deck zeigt weiter nur die gemeinsamen. Leere Felder gelten als nicht gesetzt, alles andere Ungültige (auch min > max) ist 400 `discover.invalid`. Das Grid kann nur Kandidaten zeigen, die schon im Deck wären (Präferenz-Radius und -Alter gelten zuerst).
  - `GET/POST /discover/preferences` (`radius_km`, `age_min`, `age_max`, `wants` mehrfach, leere Werte entfallen): `Discovery.save`, 303 auf die Seite, ungültig 400 `discover.invalid`. `user_id` im Body wird nie gelesen.
  - **`static/discover/deck.js`** (CSP-konform, kein `innerHTML`): Wischen per Pointer Events (80 px, überwiegend waagrecht; rechts Like, links Skip), Pfeiltasten, Absenden per `fetch` mit `X-Requested-With: fetch`, danach `GET /discover` als Fragment, `[data-deck]` wird ersetzt (DOMParser). Fehler zeigen `[data-deck-error]`. Ohne JS gehen die Formulare normal.
- **Job `discover.skip_cleanup`** (täglich): `SELECT discover.purge_skips()`, eine DEFINER-Funktion (Eigentümer `yb_migrator`, Policy `skips_owner_*` für `yb_migrator`), die nur Skips über 30 Tage löscht. Nötig, weil der Job ohne User läuft und die RLS der Rolle sonst nichts zeigt.
- **DSGVO:** Export der eigenen Präferenzen und der eigenen Skips (nicht, wer einen selbst geskippt hat). Löschen: Präferenzen und `discover.forget(user)` (DEFINER, nur für den User der tx), das Skips als Viewer **und als Ziel** entfernt (Zeilen anderer Viewer sieht die Rolle per RLS nicht). Idempotent.
- **Seiten-Tests:** `DiscoverPagesTest` (13) und `DiscoverPagesSpecTest` (36, vom Test-Autor, nicht ändern). `POST /discover/preferences` zählt ins Stundenlimit (429 `discover.rate_limited`), doppelte `wants` sind 400 (Spec-Test). **`rank` ist nur für `discover` ausführbar** (`003.sql` vergibt es neu, `DROP` nimmt die ACL mit; ein Test prüft PUBLIC und die Rolle `profile`).
- **Tests:** `StubAuth`, `StubProfile` (Tabellen `profile.cards`, `profile.near`, `profile.interests`, View `card`, Ports `nearby` und `interests_of`; `nearby` schließt den Viewer **nicht** aus), `StubConnections` (Tabellen `connections.links`, `connections.forced` für erzwungene SQLSTATEs, Ports `request`, `related_ids`), `StubSecurity` (`security.blocks`, `is_blocked`), Migrationen unter `src/test/resources/db/<name>/001.sql`.

## Modul chat

1:1-Chat, nur mit angenommener Verbindung und ohne Blockierung. `requires()` sind `connections`, `profile` und `media`, `uses()` ist `security`, `dbUses` sind `connections.is_accepted(uuid, uuid)`, `profile.card`, `media.claim(uuid, uuid, text)`, `media.file_info(uuid)`, `media.share(uuid, uuid)`, `media.unshare(uuid, uuid)`, `security.is_blocked(uuid, uuid)` und `security.create_case(text, text, text, uuid, uuid, uuid, jsonb)` (die beiden letzten nur mit aktivem security). Keine `dbPorts`. Ist security aktiv und bietet keinen `ContentFilter` an, ist das ein Startfehler. Gelesen-Marken, Tippen und Online siehe unten, Seiten und Client-JS (`static/chat/chat.js`) ebenfalls.

```json
"chat": { "maxLength": 2000, "ratePerMinute": 30, "editMinutes": 15 }
```

Alles optional, ganze Zahlen >= 1, unbekannte Schlüssel sind ein Startfehler. `maxLength` zählt Code Points, `editMinutes` ist die Frist zum Bearbeiten.

- **Tabellen (`001.sql`):** `conversations` (`a_id < b_id`, `a_read_upto`, `b_read_upto`), `messages` (`id` uuidv7 **aus Java**, `sender_id`, `body_enc`, `media_id` mit FK auf `media.files ON DELETE SET NULL`, `edited_at`, `deleted_at`; `body_enc` ist genau dann NULL, wenn `deleted_at` gesetzt ist), `hidden`, `settings`. **RLS** für die Rolle `chat`: `conversations` und `messages` nur mit dem User der tx als `a_id` oder `b_id`, Ändern einer Nachricht nur für den Absender, `hidden` und `settings` nur eigene Zeilen, Ausblenden nur für Nachrichten, die der User sieht. Rechte: `messages` UPDATE nur auf `body_enc, media_id, edited_at, deleted_at`, ein Trigger (`YB050`) erlaubt bei `media_id` nur den Wechsel auf NULL (eine fremde Datei lässt sich nie an eine Nachricht hängen). `conversations` hat für die Rolle **kein UPDATE**: Lesemarken setzt nur die interne DEFINER-Funktion `chat.mark_read(other, upto)` (nur `chat` ausführbar, kein Port): Spalte nach dem User der tx, `upto` muss eine Nachricht dieser Unterhaltung sein, die Marke geht nie zurück (PR B nutzt sie).
- **Verschlüsselung:** `body_enc = fields().encrypt(text, "chat.messages.body_enc:" + id)`. Die Id steht vor dem INSERT fest (`Uuid7`, streng monoton pro JVM, braucht die Keyset-Pagination), eine Kopie in eine andere Zeile ist nicht entschlüsselbar. Eine nicht entschlüsselbare Nachricht zeigt die Seite als `chat.unreadable` (kein 500, WARN mit Id). Keine End-zu-Ende-Verschlüsselung: der Server-Key entschlüsselt alles.
- **Routen** (alle `Access.USER`, Formular-POST, ohne `X-Requested-With: fetch` 303 auf `/chat/{otherId}`, mit fetch 200 `{"id": "<nachricht>"}`):
  - `POST /chat/{otherId}/send` (`text`, optional `media_id`). Reihenfolge: `otherId` keine UUID oder ich selbst 404 `chat.not_found`; keine angenommene Verbindung oder blockiert (beide Richtungen) **403 `chat.not_connected`**; `media_id` keine UUID 400 `chat.media_invalid`; Text (CRLF zu LF, Bidi-Steuerzeichen U+202A bis U+202E und U+2066 bis U+2069 sowie Zero-Width-Zeichen U+200B, U+200C, U+2060, U+FEFF und Soft Hyphen werden **entfernt** (U+200D bleibt für Emoji), strip, 1 bis `maxLength` Code Points, ohne Steuerzeichen außer `\n`, ohne U+2028/2029, mit `media_id` darf er leer sein) sonst 400 `chat.invalid`; Rate-Limit pro User (`ratePerMinute` pro Minute, Caffeine, pro JVM; **zählt auch Versuche, die danach abgelehnt werden**: Filter 422, Medien 400, Verbindung in der tx) 429 `chat.rate_limited`; `ContentFilter` (nur mit security) `BLOCK` 422 `chat.blocked_content`, nichts gespeichert. Dann **eine tx**: Verbindung noch einmal prüfen, Unterhaltung per Upsert, mit `media_id` `media.claim(file, me, 'chat')` **und** `file_info.status = 'approved'` **und** `media.share(file, other)` sonst 400 `chat.media_invalid`, Nachricht, bei `FLAG` `security.create_case('filter_hit', <liste>, 'chat', <nachricht>, me, NULL, {"lists":[<liste>]})` **ohne Text** (siehe docs/decisions.md).
  - `GET /chat/{otherId}?before=<uuid>` (`no-store`): ohne Verbindung oder blockiert 404 `chat.not_found`, `before` keine UUID 400. 50 Nachrichten pro Seite (Keyset `id < before`, neueste zuerst geladen, aufsteigend angezeigt), ohne die per `me` ausgeblendeten, Link `data-older="<id>"` zur nächsten Seite. Element `data-message="<id>"`, `data-mine="1"` bei eigenen, `data-at`. Gelöschte zeigen `chat.deleted`, Text nur über `${...}` (maskiert). Medien nach `file_info.kind` als `<img>`, `<audio controls>` oder `<video controls>` mit `src="/media/<id>"`.
  - `POST /chat/messages/{id}/edit` (`text`): nicht in meiner Unterhaltung 404, nicht Absender oder gelöscht 403 `chat.forbidden`, **älter als `editMinutes` (ab der Zeit der Id) 403 `chat.edit_expired`**, dann Verbindung (403 `chat.not_connected`), Länge, Rate-Limit, Filter wie beim Senden. Gleiche AAD, `edited_at`. Kein Leeren (Text mindestens 1 Zeichen). Der Text wird überschrieben, **das Original bleibt nirgends erhalten**: Moderation sieht nach einer Bearbeitung nur den neuen Text (und, solange kein Fallzugriff auf Inhalte existiert, ohnehin keinen).
  - `POST /chat/messages/{id}/delete` (`scope` = `me` oder `all`, sonst 400): nicht meine Unterhaltung 404. `me`: `hidden` (idempotent). `all`: nur der Absender (sonst 403 `chat.forbidden`), `body_enc` und `media_id` NULL, `deleted_at`; in derselben tx `media.unshare(file, other)`, außer eine andere nicht gelöschte Nachricht von mir in der Unterhaltung nutzt die Datei noch. Beides ohne Verbindungsprüfung (eigene Inhalte).
  - `GET /chat` (`no-store`): nur Unterhaltungen mit angenommener Verbindung, ohne Block und mit mindestens einer nicht ausgeblendeten Nachricht, neueste zuerst (höchstens 200). Zeile `data-conversation="<userId>"`, Name aus `profile.card` (sonst `chat.deleted_user`), letzte Nachricht auf 80 Code Points gekürzt, `data-unread` (Nachrichten der Gegenseite nach meiner Lesemarke, höchstens 100, ohne gelöschte und ausgeblendete). Nav `chat.nav`.
- **Seed-Port `yb.ports.devseed.SeedChat`** (`send(from, to, text)`): **nur im Mandanten dev registriert, nur für devseed** (Review-Regel). Derselbe Sendeweg wie `POST /chat/{id}/send` (`ChatRoutes.deliver`: Verbindung, Text, Rate-Limit, Filter, Verschlüsselung, WebSocket).
- **WebSocket** (nach dem Commit, Fehler nur WARN, an `user:<me>` und `user:<other>`): `chat.message.new` mit `{id, from, to, text, mediaId, mediaKind, at}`, `chat.message.edited` mit `{id, from, to, text}`, `chat.message.deleted` mit `{id, from, to}`. **Der Text im Frame ist reiner Text, kein HTML** (nur für beide Beteiligten, nicht maskiert): Der Client muss ihn mit `textContent` setzen, nie mit `innerHTML`. Löschen "für mich" sendet nichts.
- **Medien:** Die Gegenseite sieht die Datei über `media.share` (nur freigegebene, nicht abgelaufene Chat-Dateien des Absenders). Die Seite zeigt das Medium auch dann, wenn die Freigabe fehlt oder entzogen ist (der Abruf ist dann 404, das Element bleibt leer). Löscht der Absender die Nachricht für alle, entzieht chat die Freigabe (s. o.). chat handelt dabei als Besitzer der Datei (`app.user_id` auf den Besitzer gesetzt, wie connections beim Lösen), geprüft gegen `is_blocked`. Nach `UserBlocked` (Event `later`, nur wenn `security.is_blocked` die Blockierung bestätigt, ohne User in der tx) entzieht chat alle Dateien, die einer der beiden dem anderen freigegeben hat, jeweils unter `app.user_id` des Besitzers. Ein entfernte Verbindung entzieht nichts: dort begrenzt nur der Ablauf der Freigabe (höchstens `chatRetentionDays` ab Upload).
- **DSGVO:** Export: eigene Nachrichten (`id`, `to`, `at` aus der uuidv7, `text` im Klartext, `media_id`, `edited_at`, `deleted_at`), nie der Text der Gegenseite. Löschen: mit `deleteOwnContent` werden die eigenen Nachrichten geleert wie "für alle löschen", sonst bleiben sie stehen. Immer: eigene `hidden` und `settings`. Idempotent. Unterhaltungen bleiben (nur User-Ids).
- **Gelesen, Tippen, Online (`002.sql`, `ChatLive`, `ChatPresence`):** Schalter pro User in `chat.settings` (`read_receipts`, `typing`, `online`, ohne Zeile alles an), Seite `GET/POST /chat/settings` (`USER`, `no-store`, drei Checkboxen, fehlendes Feld = aus, 303 zurück, Link von `/chat`). Fremde Schalter liest die Rolle nur über die interne DEFINER-Funktion `chat.peer_flags(other)` (`003.sql`, kein Port, nur `chat` ausführbar, immer eine Zeile, ohne `settings`-Zeile alles an; **ohne Unterhaltung als Voraussetzung**: Schutz ist, dass jeder Aufrufer vorher `connected()` prüft). WebSocket-Typen (alle prüfen die Verbindung wie `send`: angenommen, ohne Block): `chat.read` `{other, upto}` (nicht verbunden: Error `chat.not_connected`, `upto` keine UUID: `chat.invalid`) ruft `chat.mark_read`, und nur wenn die eigene Marke wirklich weiterrückt **und** beide `read_receipts` an haben, geht nach dem Commit `chat.read` `{by, upto}` an `user:<other>`. `chat.typing` `{to}`: nur bei eigenem `typing` an und verbunden, an `user:<to>` als `chat.typing` `{from}`, höchstens 1 pro 2 s pro Absender (Caffeine, pro JVM; läuft das Fenster noch, wird ohne DB verworfen), alles andere wird still verworfen (ein abgelehntes Signal verbraucht das Limit nicht). `chat.ping` merkt den User 70 s als online (Caffeine, pro JVM). `chat.presence` `{ids}` (höchstens 100, sonst `chat.invalid`; 1 Abfrage pro 3 s pro User, mehr bekommt still `{online: []}`) antwortet `chat.presence` `{online: [...]}`: nur verbundene, gepingte Ids, deren `online` **und** das eigene `online` an ist (Auge um Auge: wer aus hat, bekommt immer `[]`), ohne Duplikate, Reihenfolge der Eingabe, Unbekannte fallen still raus. Erst nach `isOnline` fragt eine einzige Abfrage Verbindung, Block und Schalter ab. `GET /chat/{otherId}`: `data-read-upto="<uuid>"` am `<ul id="chat-messages">` ist die Lesemarke der Gegenseite, nur wenn beide `read_receipts` an haben. Export enthält `settings`. Test-Hook: `ChatModule.presence()` (paket-privat) mit `forget(user)` (TTL abgelaufen), `resetTyping(user)` und `resetPresence(user)`.
- **Seiten und Client (PR C):** `GET /chat` mit Link `/chat/settings`, je Zeile `href="/chat/<id>"`, `data-unread` (nur > 0) und `data-presence="<id>"`. `GET /chat/{otherId}`: Container `data-chat="<other>"` mit `data-me` und den JS-Texten als `data-text-*` (`deleted`, `typing`, `uploaded`, `not_approved`, `unsupported`, `failed`, `uploading`, `too_large`, `unsupported_type`, `rate_limited`), Formular `POST /chat/<other>/send` (funktioniert ohne JS), Hidden `#chat-media-id`, Upload `input[data-chat-upload]` mit `[data-upload-status]` (ohne JS `<noscript>`), `[data-typing]`, `[data-presence]`. Ein abgelaufenes oder unbekanntes Medium (`file_info.expires_at <= now()` oder keine Zeile) zeigt `<span data-media-expired>` mit `chat.media.expired`. Nav `chat.nav` mit Badge: Summe der ungelesenen Nachrichten (gleiche Regeln wie `data-unread`, eine mengenbasierte Abfrage über höchstens 200 Unterhaltungen, höchstens 100, kein Cache).
- **`static/chat/chat.js`:** nur `textContent` und DOM-Knoten (kein `innerHTML`, `eval`, Inline-Handler; ein Test greppt das). WebSocket `/ws`, Reconnect mit Backoff 1 s, 2 s, 4 s … höchstens 30 s plus 0-1 s Zufall, zurück auf 1 s erst nach 10 s offen oder der ersten Nachricht (auch nach Close 1008/1009). `chat.ping` alle 30 s, `chat.presence` beim Öffnen und alle 60 s für alle `[data-presence]` (setzt `data-online="1"` und den Text). Auf der Unterhaltung: `chat.message.new|edited|deleted` (Duplikate nach Id ignoriert; `chat.message.new` trägt `mediaKind` = `photo|audio|video` aus `file_info`, der Client baut genau ein Element nach dieser Whitelist), Senden per fetch (`X-Requested-With: fetch`, `redirect: 'manual'`; Netzfehler fällt auf das normale Formular zurück), `chat.read` (sichtbar, höchstens 1 pro s), `chat.typing` (höchstens 1 pro 2 s, eingehend 3 s "tippt …"), eingehendes `chat.read` setzt `data-read-upto`, Upload roh nach `/media/upload?kind=…&purpose=chat` (Antwort-Id in `#chat-media-id`). Eigene Bearbeiten/Löschen-Formulare erscheinen bei per JS angehängten Nachrichten erst nach dem Neuladen.
- **Tests:** `ChatPagesTest` (Seiten, Badge, JS-Prüfung), `WebPagesTest` (Kernel, Badge). `ChatTest` (RLS, IDOR, AAD, XSS, Rate-Limit, Filter, Paginierung, WebSocket, DSGVO) gegen die Attrappen `StubAuth`, `StubConnections` (Tabelle `connections.accepted`), `StubProfile` (`profile.cards`), `StubMedia` (`media.files`, `media.shares`, Ports `claim`, `file_info`, `share`) und `StubSecurity` (`security.blocks`, `security.cases`, `ContentFilter` mit "verboten" = BLOCK und "werbung" = FLAG). Die Tabellen stehen in der ersten Zeile der jeweiligen Test-Migration.

## Modul devseed

Testdaten für den Mandanten **dev**: Seed-User und eine Dev-Seite. `requires()` sind `auth`, `profile`, `media`, `uses()` sind `connections`, `discover`, `chat`, `dbUses` ist `connections.request(uuid, uuid)` (übersprungen, wenn inaktiv). Keine `dbPorts`, keine Tabellen, kein DSGVO-Hook (speichert nichts Eigenes).

```json
"devseed": { "users": 30, "center": [48.2082, 16.3738], "radiusKm": 30 }
```

- **Config:** alles optional. `users` 1 bis 200, `center` `[Breite, Länge]`, `radiusKm` 1 bis 500. **`password` in der Config ist ein Startfehler**, ebenso jeder unbekannte Schlüssel. Das Passwort steht nur in der Env `YB_DEVSEED_PASSWORD` (12 bis 128 Zeichen, sonst Startfehler), es wird nie geloggt und steht nicht in Job-Daten.
- **Nur dev:** Jeder andere Slug ist ein Startfehler von devseed, vor jeder Wirkung. Die Seed-Ports der anderen Module (`SeedAccounts`, `SeedProfiles`, `SeedMedia`, `SeedChat` in `ports/yb.ports.devseed`) sind **nur im Mandanten dev** registriert, dort gibt es sie nicht. Kein SQL von devseed in fremde Schemas, nur der DB-Port `connections.request`.
- **Seed:** Wiederkehrender Job `devseed.seed` (stündlich, ohne tx; `schedule` geht beim Start noch nicht). Fertig ist ein User, wenn `SeedProfiles.isPublished` gilt und er ein Foto hat. Sonst holt jeder Lauf (auch der stündliche) Fehlendes nach: Konto, Veröffentlichen, Foto (`SeedMedia.findProfilePhoto` verhindert doppelte Fotos) und plant `attach_photos` neu. Die Entscheidung "Seed-Ports erlaubt" steht in `TenantInfo.seedPortsAllowed()` (nur Slug `dev`) für alle fünf Module. Ohne Env-Passwort: INFO beim Start, der Job wird gar nicht registriert (sonst verbrauchte ein Lauf ohne Passwort den Termin). Pro User (Zufall aus `Random(42 + Index)`, also deterministisch): Handle `seed_NN`, E-Mail `seed_NN@seed.invalid`, Name aus fester Liste, Alter 20 bis 45, Standort gleichverteilt im Kreis, 3 bis 6 der 40 Interessen, Foto als Java2D-PNG 400x400 mit Initialen über `SeedMedia.importPhoto`. Danach plant der Job `devseed.attach_photos` (pro User und Versuch, ohne tx) das Setzen des Fotos: erst wenn media es `approved` hat (Abstand wächst von 1 s bis 15 s, höchstens 40 Versuche, dann WARN).
- **`GET /devseed`** (`Access.role("owner")`, `no-store`, Nav `devseed.nav`): zeigt "N von M Seed-Usern". `POST /devseed/like-me`: jeder Seed-User ruft `connections.request(seed, owner)` in seiner eigenen tx (Anfragender = User der tx), 303 auf `/devseed`. Danach gibt ein Like des Owners sofort ein Match. `POST /devseed/matches`: `seed_01` bis `seed_03` matchen mit dem Owner (je `request` in beide Richtungen), bei aktivem chat schickt jeder eine Nachricht (nur wenn die Verbindung noch nicht angenommen war, ein zweiter Klick schickt keine). Ohne connections 404 `devseed.no_connections`. Fehler einzelner Anfragen (Limit, Abkühlzeit) sind nur WARN und zählen nicht in der Log-Zeile. **`like-me` und `matches` laufen nicht über die Routen von connections**, sondern rufen den DB-Port `request` direkt: kein WebSocket-Hinweis und keine Prüfung der Karte (nur dev). **Restrisiko:** Ein Mandant außer `dev` darf den Slug `dev` nie benutzen (Seed-Ports, bekanntes Seed-Passwort, `LogMail`).
- **Tests:** `DevseedTest` mit Attrappen (`Stubs`: auth, media, profile, connections mit Tabelle `links` und Port `request`, discover, chat). Je Modul ein Test für den Seed-Port (`AuthSeedTest`, `ProfileSeedTest`, `MediaSeedTest`, zwei Fälle in `ChatTest`, auch "außerhalb von dev nicht angeboten"; bei auth entfällt das, dort startet ein anderer Mandant ohnehin nicht, `mail: log` ist nur dev erlaubt).

## Rechtliches (Modul legal)

Dokumente liegen in `tenants/<slug>/legal/<kind>.<lang>.md` (das ist `ctx.tenant().moduleDir()` des Moduls: jedes Modul sieht nur `tenants/<slug>/<modulname>/`, nie den ganzen Mandanten-Ordner) (`terms`, `privacy`, `imprint`, je Sprache aus `texts.languages`). Beim Start legt `legal` bei geändertem SHA-256 des normalisierten Textes (ohne BOM, LF, gestrippt) eine neue Version an. Ein Symlink oder Ordner als Dokument ist ein Startfehler. Tests starten den Kernel mit Mandanten-Ordner über `yb.kernel.TestKernel.start(cfg, secrets, crypto, tenantDir, modules)` (Test-JAR des Kernels). Ohne `terms` und `privacy` in der Standardsprache startet es nicht (Mandant `dev`: Platzhalter). `imprint` darf fehlen (Seite 404). Seiten `/legal/terms|privacy|imprint` zeigen Text, Version und Datum. Dazu gibt es drei **optionale** Arten für Einwilligungen in sensible Profilangaben (Art. 9 DSGVO): `art9_orientation`, `art9_religion`, `art9_health` (`tenants/<slug>/legal/art9_<feld>.<lang>.md`, `002.sql` erweitert die CHECKs, Seiten `/legal/art9_<feld>`). Fehlt das Dokument, wirft `record_consent`, und das Feld ist in profile nicht speicherbar. `tenants/dev` enthält Platzhalter.

Für auth (Registrierung) bietet `legal` zwei DB-Ports (dazu `record_own_consent` für profile, siehe unten). Wer sie nutzt: `requires()` oder `uses()` mit `legal` und in `dbUses()`:

```java
Set.of("legal.current_versions()", "legal.record_consent(uuid, text[])")
// in der tx des Registrierens, unter der Rolle des Aufrufers:
// SELECT legal.record_consent(?, ?)   -- (userId, Array ['terms','privacy'])
```

- `record_consent` trägt für jede `kind` die aktuelle Version der Standardsprache ein, in der tx des Aufrufers. Unbekannte `kind`, `kind` ohne Dokument, NULL-User oder leere Liste werfen, dann wird nichts geschrieben.
- `current_versions()` liefert `(kind, version)` der Standardsprache, z. B. um zu prüfen, ob ein User zustimmen muss.
- **Nur auth darf `legal.record_consent` in `dbUses` nennen.** Die Funktion schreibt eine Einwilligung für jede beliebige User-UUID. Jedes andere Modul mit diesem Eintrag könnte Einwilligungen fälschen, das gehört in den Review.
- **`legal.record_own_consent(text[])` ist nur für profile (Art.-9-Arten).** Der Port nimmt den User aus `kernel.current_user_id()` (NULL ist ein Fehler) und akzeptiert nur Arten `art9_*` (sonst Exception, nichts wird geschrieben), sonst verhält er sich wie `record_consent`. Jedes andere Modul mit diesem Eintrag gehört in den Review. Die Rolle `legal` selbst hat auf `consents` nur `SELECT`.
- `legal.consents` hat `document_id` (das Dokument, dem zugestimmt wurde) und ist nur zum Anhängen und bleibt bei der DSGVO-Löschung stehen (Nachweis, Art. 7 Abs. 1).

## Texte

Jedes Modul liefert `src/main/resources/texts/<modul>/<sprache>.properties` (UTF-8), für jede Sprache aus `texts.languages` in `tenant.json`:

```properties
# texts/chat/de.properties
chat.send=Senden
chat.greeting=Hallo {0}, du hast {1} neue Nachrichten. Gib's ihnen!
```

```java
String text = ctx.texts().get("de", "chat.greeting", name, count);
```

- **Key-Präfix:** Jeder Key beginnt mit dem eigenen Modulnamen (`chat.`), sonst Startfehler. Der Kernel vergibt `http.`, `ws.` und `kernel.`. Derselbe Key aus zwei Quellen ist ein Startfehler.
- **Kein `MessageFormat`:** Platzhalter `{0}`, `{1}` … ersetzt der Kernel selbst. Apostrophe bleiben, wie sie sind. Ein Platzhalter ohne Argument bleibt stehen, ohne `args` kommt der Text unverändert.
- Sprachen sind zwei Kleinbuchstaben (`de`, `en`), keine Regionen wie `en-GB`. Jede Datei liegt genau einmal im Classpath, sonst Startfehler. Das Modul liest seine Texte über seinen eigenen ClassLoader.
- Fehlt ein Key in einer Sprache, kommt der Text der Standardsprache (`texts.default`). Fehlt er auch dort, kommt der Key selbst, mit einer Warnung pro Key. Ein Key, der in einer Sprache steht, aber nicht in der Standardsprache, ist ein Startfehler. Fehlende Keys pro Sprache gibt es beim Start als eine Warnung pro Sprache.
- Overrides pro Mandant: `tenants/<slug>/texts/<sprache>.properties` (neben der `tenant.json`) überschreibt einzelne Keys. Ein Override für einen Key, den es in der Standardsprache nicht gibt, wird ignoriert, mit Warnung (Tippfehler).
- Der `title` in problem+json und im WS-Fehler-Frame ist der Text zum `code` in der Standardsprache. Für eigene `ApiError`-Codes also einen Text anlegen, sonst ist der `title` der Code.

## Settings

Live änderbare Einstellungen eines Moduls, in `kernel.settings` (pro Modul und Name eine Zeile, Wert als JSON). Deklariert wird in `start(ctx)`:

```java
ctx.setting("max_upload_mb", Integer.class, 10);

int max = ctx.settings().get("max_upload_mb");        // DB-Wert oder Default, 5 s gecacht
ctx.settings().set("max_upload_mb", 20, adminUserId);  // eigene tx, Audit per Trigger
```

- Name: `^[a-z][a-z0-9_.]{1,60}$`, je Modul einmal. Typ: alles, was Jackson (de)serialisieren kann, als Wrapper (`Integer`, nicht `int`), **unveränderlich** (alle Leser teilen sich ein Objekt). Default nicht null. Höchstens 64 KiB.
- `get` liest über den Kernel-Pool, deshalb geht es auch innerhalb von `db().tx(...)`. Ein undeklarierter Name ist eine `ModuleException`. Passt der Wert in der DB nicht zum Typ, gibt es eine Warnung und den Default.
- `set` öffnet eine **eigene** tx des Moduls, also nicht innerhalb von `db().tx(...)` aufrufen (tx in tx). Danach sieht dieselbe JVM den neuen Wert sofort, eine andere nach höchstens 5 s.
- Jede Änderung, auch ein direktes `UPDATE` des Moduls, landet per Trigger in `kernel.settings_audit` (`old`, `new`, `by` = User der ändernden tx). Module haben darauf keine Rechte und können `module` und `key` nicht ändern.

## DSGVO

Jedes Modul registriert in `start(ctx)` einen `GdprHook`. Er sagt dem Kernel, wie die Daten eines Users exportiert und gelöscht werden:

```java
ctx.gdpr(new GdprHook() {
    @Override
    public JsonNode export(UUID user, Connection c) throws SQLException {
        // alle Zeilen des Users als JSON, z. B. SELECT … WHERE user_id = ? über c
    }

    @Override
    public void delete(UUID user, DeleteOptions opts, Connection c) throws SQLException {
        // eigene Zeilen löschen oder anonymisieren, idempotent
    }
});
```

- **Pflicht für jedes Modul, das Userdaten speichert.**
- `gdpr(...)` nur in `start(ctx)`, höchstens einmal pro Modul.
- `export`: läuft in `tx(<modul>, user)` unter der Rolle des Moduls, in Startreihenfolge. Ergebnis ist ein ZIP mit `<modul>.json` pro Modul und `manifest.json`. Wirft ein Hook, gibt es keinen Export.
- `delete`: **muss idempotent sein** (zweiter Aufruf: kein Fehler, keine Wirkung). Läuft als Job `kernel.gdpr_delete` in umgekehrter Startreihenfolge, jedes Modul in einer eigenen tx unter seiner Rolle. Nach jedem Modul trägt der Kernel es in `modules_done` ein. Ein Retry überspringt erledigte Module. Danach schließt der Kernel die WebSocket-Verbindungen des Users.
- `DeleteOptions.deleteOwnContent` (Default `true`) sagt, ob eigene Inhalte, die der User für andere geschrieben hat (z. B. Nachrichten), mitgelöscht oder nur entkoppelt werden.
- `kernel.gdpr_requests` ist der Nachweis (wann, was, welche Module), ohne personenbezogene Inhalte. Nur `yb_kernel` hat Rechte darauf.
- Den Port `GdprService` (`ctx.port(GdprService.class)`, nur `export(user)` und `requestDelete(user, opts)`) ruft nur das Modul auth auf, und zwar nach eigener Autorisierung. Beide gehen nicht innerhalb einer tx. Der Export entsteht komplett im Speicher. `manifest.json` nennt auch `modulesWithoutHook`, beim Start warnt der Kernel einmal pro Modul ohne Hook.
- `requestDelete` merkt sich in `gdpr_requests.modules` die Module mit Hook (in Löschreihenfolge). Der Job arbeitet genau diese Liste ab. Fehlt später ein Hook, bleibt die Anfrage `pending` (WARN, Retry). Pro User gibt es höchstens eine offene Löschanfrage, eine zweite liefert deren Id.
- Fehler eines Hooks landen nur als Modul, Anfrage, Exception-Klasse und SQLState im Log. Text und Cause der Originalexception werden verworfen, sie könnten Userdaten enthalten.

## Mail

Versand über `ctx.mail()`. Verschickt wird aus einem Job, nie direkt im Request:

```java
record Invite(String to, String lang) {}

ctx.job(new OneTimeJob<>("chat.invite_mail", Invite.class, (data, c) ->
        ctx.mail().send(new MailMessage(data.to(),
                ctx.texts().get(data.lang(), "chat.invite.subject"),
                ctx.texts().get(data.lang(), "chat.invite.body")))));
```

- **Mails nur aus Jobs senden** (`events().later` bzw. `jobs().schedule`), nie direkt im Request. So hängt die Mail an einer erfolgreichen tx, und ein Versandfehler blockiert keine Aktion, der Job wird wiederholt.
- `MailMessage` prüft im Konstruktor: `to` (und `from` in der Config) passt auf eine Whitelist (lokaler Teil `[A-Za-z0-9._%+-]+`, genau ein `@`, Domain `[A-Za-z0-9.-]+` ohne Punkt am Rand), also kein Komma, Semikolon, `<>`, Anführungszeichen, Klammern und kein Steuerzeichen oder Leerzeichen. `subject` hat kein ISO-Steuerzeichen (CR, LF, NUL, VT, FF, DEL, C1 mit U+0085) außer Tab und kein U+2028/U+2029, sonst Header-Injection. Verletzt eine Prüfung, ist es eine `IllegalArgumentException`. Der `textBody` darf Zeilenumbrüche enthalten.
- Config in `tenant.json`: `"mail": { "type": "log", "from": "noreply@localhost" }`. Der Block ist optional, `from` muss eine gültige Adresse sein. Bisher gibt es nur `log`, `smtp` kommt später. Ein unbekannter Typ ist ein Startfehler.
- `log` schreibt Mails nur ins Log (Logger `yb.mail.dev`) und warnt beim Start. **Nur im Mandanten `dev` erlaubt**, in jedem anderen ist es ein Startfehler, bevor etwas migriert wird.
- Ohne `mail`-Block wirft `ctx.mail()` eine `ModuleException`.
- **`LogMail` schreibt den ganzen Body ins Log**, also auch Tokens und Links (Passwort-Reset, Einladung). Der Slug `dev` darf deshalb nie für eine echte Umgebung benutzt werden.

## Storage

Dateien über `ctx.storage()`. Die Instanz gehört zum Modul, Keys beginnen mit dem Modulnamen:

```java
ctx.storage().put("chat/" + chatId + "/" + fileId, in, size, "image/png");

try (InputStream in = ctx.storage().get("chat/" + chatId + "/" + fileId)) {
    // …
}
ctx.storage().delete("chat/" + chatId + "/" + fileId);
```

- **Keys `<modul>/…`**, Regex `^[a-z][a-z0-9_]*/[A-Za-z0-9._/-]{1,200}$`. Abgelehnt werden `..`, `//`, ein `/` am Ende sowie Segmente `.` und `.tmp-*`. Ein fremdes Präfix geht nicht.
- **Keys selbst bauen.** Client-Eingaben nie ungeprüft in den Key übernehmen. Ein ungültiger Key ist eine `IllegalArgumentException` und landet ohne Behandlung als 500.
- **Die Größe begrenzt das Modul.** `size` vorher gegen eine sinnvolle Grenze prüfen, etwa `http.maxRequestBytes`. Der Storage selbst hat keine Obergrenze.
- **Atomar:** `put` schreibt in eine Temp-Datei `.tmp-*.part`, fsync, dann `ATOMIC_MOVE`. Eine bestehende Datei wird so atomar ersetzt. Bei Größenfehler oder I/O-Fehler bleibt das Ziel unverändert, die Temp-Datei wird gelöscht. Nach einem Absturz können Temp-Reste bleiben, aufgeräumt wird nicht.
- **Symlinks werden nie verfolgt.** `get` liefert dann 404, `exists` gibt `false`, `put` und `delete` werfen `IllegalArgumentException`. `delete` entfernt nie einen Link. Ein symbolisch verlinkter Root wird beim Anlegen einmal aufgelöst.
- **Fehlercodes:** `get` wirft bei fehlender Datei oder Symlink `storage.not_found` (404). Zu große Daten geben `storage.too_large` (413), eine nicht passende Größe `storage.size_mismatch` (400). Berechtigungs- und I/O-Fehler sind `UncheckedIOException`.
- Config in `tenant.json`, optional: `"storage": { "type": "local", "path": "data/storage" }`. Dateien liegen unter `<path>/<slug>/`, `data/` steht in `.gitignore`. Ohne Block wirft `ctx.storage()` eine `ModuleException`.
- **Root nur für die App schreibbar.** Zwischen Prüfung und Zugriff bleibt ein Restrisiko (TOCTOU), das reines Java nicht schließt. Verzeichnisse entstehen mit 0700. Leere Elternverzeichnisse bleiben nach `delete` stehen.

## Crypto

Feldverschlüsselung und Such-Hash über `ctx.crypto()`. Keys kommen aus `YB_CRYPTO_KEYS`, `YB_CRYPTO_ACTIVE` und `YB_SEARCH_KEY` (siehe README).

```java
byte[] body = ctx.crypto().fields().encrypt(text.getBytes(UTF_8), "chat.message.body:" + id);   // → bytea
String back = new String(ctx.crypto().fields().decrypt(body, "chat.message.body:" + id), UTF_8);

byte[] h = ctx.crypto().search().hash("auth.user.email", email.strip().toLowerCase(Locale.ROOT)); // → bytea, Index
```

- **AAD immer mit Ort und ID:** `"<modul>.<tabelle>.<spalte>:" + id`. So lässt sich ein Ciphertext nicht in eine andere Zeile oder Spalte kopieren. Falsche AAD, ein verändertes Byte oder ein unbekannter Key sind eine `CryptoException`.
- **Suchfelder immer über `SearchHash`, nie Klartext indizieren.** Normalisieren macht der Aufrufer, beim Schreiben und beim Suchen gleich. Der `context` geht mit in den Hash.
- Format `[keyId 1 Byte][nonce 12][ciphertext+tag]`. Verschlüsselt wird mit dem aktiven Key, entschlüsselt mit dem Key aus dem ersten Byte.
- Keys stehen nie in `toString`, Logs oder Exception-Messages. Klartext auch nicht.

## Migrationen und DB-Zugriff

**Rollenmodell:** `yb_migrator` legt Schemas und Rollen an, `yb_kernel` dient dem Health-Check und betreibt den Job-Scheduler: Er hat `CONNECT`, `USAGE` auf Schema `kernel`, volle Rechte auf `kernel.scheduled_tasks`, `SELECT` auf `kernel.settings` und `SELECT, INSERT, UPDATE` auf `kernel.gdpr_requests`, sonst nichts. Auf `kernel.gdpr_requests` hat kein Modul Rechte. Jedes Modul hat eine eigene Login-Rolle gleichen Namens (Passwort per HMAC aus `YB_DB_MODULE_SECRET`) und einen eigenen Pool. Keine dieser Rollen ist Mitglied einer anderen, ein `SET ROLE` ist also nirgends möglich. Fremde Objekte bekommt ein Modul nur über `dbUses` (siehe „DB-Ports zwischen Modulen“), der Kernel vergibt sie nach den Migrationen und führt sie in `kernel.port_grants` (nur `yb_migrator` hat Rechte darauf). Das Schema `ext` (cube, earthdistance) ist für alle lesbar.

- Dateien: `src/main/resources/db/<modul>/001.sql`, `002.sql`, … **ohne Lücken**. Der Migrator hört bei der ersten fehlenden Nummer auf.
- Die erste Zeile ist ein Kommentar mit der Beschreibung: `-- legt Tabelle x an`.
- Eine angewendete Datei **nie ändern**, sondern eine neue anlegen. Weicht die Checksumme ab, startet der Kernel nicht.
- Jede Migration läuft mit `search_path` auf das eigene Schema. Tabellen gehören `yb_migrator`.
- Jeder Zugriff wird per explizitem `GRANT … TO <modul>` an die Modul-Rolle vergeben, sonst hat das Modul keinen.
- Vom Kernel bekommt jede Modul-Rolle nur `USAGE` auf Schema `kernel`, `SELECT, INSERT` auf `kernel.scheduled_tasks` und `SELECT, INSERT` und `UPDATE (value, updated_at, updated_by)` auf `kernel.settings`. In beiden Tabellen lässt RLS nur die eigenen Zeilen zu. Auf `kernel.settings_audit` hat kein Modul Rechte. `kernel.current_user_id()` ist für alle ausführbar.
- Daten nur über `ctx.db().tx(user, c -> …)`. Das läuft auf dem Pool des Moduls und setzt `app.user_id` (lesbar über `kernel.current_user_id()`). Ein tx in einem tx ist ein Fehler.

## Regeln

- **CSRF:** Jeder POST, PUT, PATCH und DELETE (auch Modul-APIs und Uploads) braucht einen `Origin` aus `http.allowedOrigins`. Fehlt `Origin` oder ist er `null` (Chromium schickt bei `Referrer-Policy: no-referrer` für Formulare `Origin: null`), genügt `Sec-Fetch-Site: same-origin`, sonst 403 `http.csrf`. Der Kernel prüft das global. **Clients außerhalb des Browsers (curl, Apps) müssen bei jedem schreibenden Request einen passenden `Origin` mitsenden**, sonst 403. Session-Cookies (Modul auth) müssen `SameSite=Lax` oder strenger sein. **Keine Zustandsänderung über GET**, denn GET wird nicht geprüft.
- **CSP:** Jede Antwort trägt eine strenge `Content-Security-Policy` (`default-src 'self'`, `script-src 'self'`, `style-src 'self'`, …). Also kein Inline-JS, kein `style=` und kein Inline-`<style>` in Templates, Farben über CSS-Variablen.
- Jede Route braucht eine explizite `Access`-Angabe, es gibt keinen Default.
- Fehler aus Handlern immer als `throw new ApiError(status, "modul.grund")`, nie selbst einen Fehler-Body bauen. Der Kernel macht daraus `application/problem+json`.
- Module sprechen nur über Ports miteinander, nie direkt.
- Event-Typen und Port-Interfaces liegen nur in `ports`.
- Ein Modul sieht kein anderes `mod-*` (keine Maven-Dependency auf ein anderes `mod-*`).
- Ein Modul liest fremde Daten nur über Ports (eine View oder eine Funktion mit `SECURITY DEFINER` plus gezieltem `GRANT EXECUTE`), nie über Rollen-Mitgliedschaften.
- Keine Secrets in `tenant.json`, nur in Env-Variablen.
- Versionen nur im Parent-POM. In den Modul-POMs steht nie eine `<version>`.
- Javalin-7-API gegen javalin.io prüfen, nicht aus dem Gedächtnis schreiben (`config.routes.get(...)`).
- Commits im Conventional-Commit-Format, `docs/` im selben Commit mitziehen.

## Arbeitsweise

- **Ein logischer Step = ein PR, die PRs eines Handoffs bilden einen Stack.** Der erste PR hat `main` als Base, jeder weitere den Branch des PRs darunter. Kevin reviewt und merged von unten nach oben. CC merged nie selbst und pusht nie auf `main`.
- **Nicht auf Merges warten.** Der nächste Step baut auf dem Branch des vorigen auf. Gestoppt wird erst am Ende des Handoffs, mit den PR-Links in Merge-Reihenfolge.
- Ein logischer Step ist fachlich abgeschlossen und allein grün, also Code plus Tests plus Doku dazu. Reine Test- oder Doku-Steps gehören in den PR des zugehörigen Codes.
- Richtwert: höchstens ~400 geänderte Zeilen. Ausnahme: Der PR lässt sich nicht teilen, ohne dass etwas rot wird. Das steht dann im PR.
- Ablauf pro Step:
  1. Erster Step: `git switch main && git pull`. Weitere Steps: vom Branch des vorigen Steps abzweigen.
  2. Branch `<typ>/<kurz>` anlegen
  3. Commits im Conventional-Commit-Format
  4. `mvn -B verify` grün
  5. **Review vor dem PR:** ein Sub-Agent mit frischem Kontext (höchstens Sonnet) prüft den Diff gegen den Handoff. Findings fixen, als neue Commits.
  6. `git push -u origin HEAD`
  7. `gh pr create --base <Branch darunter>`, Titel im Conventional-Format (er wird der Squash-Commit). Danach den Stack verlinken: `gh stack` (Extension `github/gh-stack`). Geht das nicht: manuell gestapelt, die Base ist der Branch darunter.
  8. Nächster Step
- Wird ein PR unten im Stack geändert (Review-Fix), werden die Branches darüber neu darauf gesetzt (`gh stack rebase`). **Force-Push nur bei diesem Stack-Rebase**, sonst nie. Review-Fixes kommen als neue Commits.
- Sub-Agents zum Bauen nur für wirklich unabhängige Teile, je in einem eigenen Worktree. Abhängige Steps baut CC selbst nacheinander.
- Nach dem Merge: `main` pullen, gemergte Branches löschen.
- Neue Dependencies: neueste stabile Version, Versionen nur im Parent-POM.
- Wenn ein Step scheitert: stoppen und melden.
