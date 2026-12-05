# Entscheidungen

## 2026-12-05 — Texte pro Modul, ohne MessageFormat
Jedes Modul bringt seine Texte selbst mit (`texts/<modul>/<sprache>.properties` im Classpath), der Kernel seine unter `texts/kernel/`. So kommen Texte mit dem Modul und gehen mit ihm, und kein zentrales Bundle muss jedes Modul kennen. Das Präfix (`<modul>.`, beim Kernel `http.`, `ws.`, `kernel.`) wird beim Start geprüft, ebenso doppelte Keys. Gelesen wird mit `Properties.load(Reader)` in UTF-8, ohne Zusatz-Lib. Ohne den Reader würde `Properties` ISO-8859-1 annehmen und Umlaute zerstören.

`MessageFormat` nehmen wir nicht: Dort ist `'` ein Escape-Zeichen, aus „Gib's {0}“ würde „Gibs {0}“ ohne Ersetzung. Das passiert in deutschen und englischen Texten ständig und fällt erst in der Oberfläche auf. Der Kernel ersetzt `{0}`, `{1}` … selbst, sonst bleibt der Text unverändert. Kein Plural, keine Zahlen- oder Datumsformate. Die kommen, wenn ein Modul sie braucht.

Die Standardsprache (`texts.default`) ist vollständig: Ein Key, der in einer anderen Sprache steht, aber dort fehlt, ist ein Startfehler. Fehlt einer Sprache etwas, gibt es beim Start **eine** Warnung pro Sprache (Anzahl und die ersten Keys), zur Laufzeit dann den Text der Standardsprache. Fehlt ein Key ganz, kommt der Key selbst zurück, mit einer Warnung pro Key. Overrides des Mandanten liegen neben der `tenant.json` in `texts/<sprache>.properties`. Sie gelten nur für Keys, die es in der Standardsprache gibt. Ein unbekannter Key wird mit Warnung ignoriert, weil er meist ein Tippfehler ist. Der `title` in problem+json und im WS-Fehler-Frame kommt jetzt aus den Texten, in der Standardsprache. `Accept-Language` kommt später. Die Texte werden vor der Migration geladen, ein Fehler darin bricht den Start ab, bevor die DB angefasst wird.

## 2026-12-05 — WebSocket: 1012 beim Shutdown, Pings gegen den Idle-Timeout
`Kernel.stop()` schließt zuerst alle WebSocket-Verbindungen mit 1012 (Service Restart) und nimmt ab da keine neuen mehr an (503 `ws.restarting`). Dann wartet es höchstens 2 s, bis die Clients den Close beantwortet haben, und stoppt erst danach HTTP. 1012 sagt dem Client: Der Server kommt gleich wieder, neu verbinden. Bei Blue-Green landet der Client so auf der neuen Instanz und bekommt dort über `rooms` seine Räume zurück. Ohne diesen Schritt würde Jetty die Verbindungen beim Stoppen ohne Close-Frame kappen, der Client sähe 1006 (getestet: genau das passiert dann).

Idle-Timeout und Pings: Jettys Idle-Timeout der WebSocket-Factory ist `ws.idleTimeoutSeconds`. Die Javalin-Doku empfiehlt `enableAutomaticPings` gegen Timeouts. Das nehmen wir **nicht**: Jeder gesendete Ping setzt Jettys Idle-Timer zurück (`SocketChannelEndPoint.flush` → `notIdle()`), eine Gegenseite ohne FIN (NAT-Timeout, zugeklappter Laptop) würde also nie geschlossen und hielte ihren Platz in `maxConnections` und `maxConnectionsPerUser`. Stattdessen pingt ein Kernel-Thread (`yb-ws-ping`) jede Verbindung im halben Idle-Timeout per `sendPing` und merkt sich pro Verbindung den letzten eingehenden Frame (Nachricht, Ping, Pong). Kam länger als der Idle-Timeout nichts, schließt er mit 1001 und pingt nicht mehr. Kommt auch keine Close-Antwort, greift Jettys Idle-Timeout. Ein lebender Client antwortet mit Pong und muss selbst keine Keepalives senden (getestet mit einem stummen Client über einen rohen Socket). Pongs zählen gegen `maxMessagesPerSecond`, deshalb ist dessen Minimum 5.

## 2026-12-05 — WebSocket-Räume: aus der DB beim Verbinden, publish nur lokal
Räume werden nie gespeichert. Beim Verbinden ruft der Kernel `rooms(user)` jedes Moduls auf, das sie selbst aus der DB ableitet, und fügt `user:<uuid>` hinzu. `join`/`leave` ändern nur die Verbindungen, die gerade offen sind. Was dauerhaft gelten soll (z. B. Mitglied eines neuen Chats), steht in der DB des Moduls und kommt beim nächsten Verbinden über `rooms` wieder.

`publish` erreicht nur Verbindungen in dieser JVM, es gibt keinen Broker. Bei Blue-Green reicht das: Caddy schaltet alle Clients auf die neue Instanz, die alte schließt ihre Verbindungen mit 1012, die Clients verbinden sich neu, und `rooms` baut ihre Räume dort wieder auf. Zwei Instanzen gleichzeitig mit verteilten Clients gibt es nur für die Sekunden des Umschaltens. Eine Nachricht in diesem Fenster kann einen Client verpassen. Wer das nicht verträgt, lädt nach dem Neuverbinden nach (das Frontend tut das ohnehin). Ein Broker kommt erst, wenn ein Mandant mehrere Instanzen dauerhaft parallel braucht.

Datenstruktur: Raum → Verbindungen, User → Verbindungen und pro Verbindung ihre Räume, alles unter einem Lock. Wird eine Verbindung geschlossen, verlässt sie alle Räume. Ein leerer Raum wird entfernt, sonst würde die Map mit jedem jemals benutzten Raum wachsen. `publish` kopiert die Empfänger unter dem Lock und sendet außerhalb. Ein `publish`, das vor einem `leave` begonnen hat, kann den User also noch erreichen. Ein Sendefehler an eine Verbindung hält die übrigen nicht auf. `user:<uuid>` gilt ab der Anmeldung der Verbindung, die Räume der Module erst, wenn alle `rooms` fertig sind. Ein `leave`, das in dieser Zeit kommt, merkt sich die Verbindung. Der spätere Eintrag der Anfangsräume lässt diesen Raum dann aus, sonst wäre ein Rauswurf aus einem Chat wirkungslos (getestet). Der Raum-Präfix `user` ist dem Kernel vorbehalten, deshalb darf kein Modul `user` heißen. Modul-Räume haben das eigene Präfix, ein fremdes aus `rooms` wird verworfen, ein fremdes bei `publish`, `join` oder `leave` ist eine `ModuleException`.

## 2026-12-05 — WebSocket: Origin-Prüfung vor allem anderen (CSWSH)
Der Login läuft später per Session-Cookie, und der Browser schickt das Cookie bei jedem WebSocket-Upgrade mit, auch wenn eine fremde Seite die Verbindung öffnet. Die Same-Origin-Policy gilt für WebSockets nicht. Ohne Prüfung könnte also jede Seite im Namen des Users eine Verbindung öffnen und mitlesen (Cross-Site WebSocket Hijacking). Deshalb prüft `wsBeforeUpgrade` zuerst den `Origin`-Header gegen `http.allowedOrigins`, exakt als Text. Fehlt er, ist er unbekannt oder ist er nur ein Präfix, gibt es 403 `ws.origin_forbidden`. Erst danach läuft der `PrincipalResolver`, damit eine fremde Seite auch nicht erfährt, ob der User eingeloggt ist. Ein Eintrag in `http.allowedOrigins` ist `https://host[:port]` oder in Dev `http://localhost:port`, ohne Pfad, kleingeschrieben, ohne `*`, Port 1–65535 und bei https nicht `:443` (den lassen Browser im `Origin` weg, der Eintrag würde nie passen). Alles andere ist ein Startfehler. `http://localhost:port` ist auch in Produktions-Mandanten erlaubt, es gibt keinen Dev-Schalter. Wer es dort einträgt, erlaubt nur Seiten, die auf dem Rechner des Users selbst laufen. Nicht-Browser-Clients müssen einen erlaubten `Origin` mitschicken. Ohne auth-Modul gibt es keinen Principal, dann wird jedes Upgrade mit 401 abgelehnt.

## 2026-12-05 — WebSocket-Limits
`ws` in `tenant.json` ist Pflicht, Dev-Werte in Klammern:
- `maxConnections` (1000, 1–100000) und `maxConnectionsPerUser` (5, 1–100 und höchstens `maxConnections`). Geprüft vor dem Upgrade (503 `ws.too_many_connections` mit `Retry-After: 1`). Zwei gleichzeitige Upgrades können beide durch diese Prüfung kommen. Deshalb zählt erst die Anmeldung in `onConnect`, unter einem Lock. Wer dort zu viel ist, wird sofort mit 1013 (Try Again Later) geschlossen.
- `maxMessageBytes` (16384, 256–1 MiB). Setzt Jettys `maxTextMessageSize`, und Jetty schließt selbst mit 1009 (Message too big). Binary-Nachrichten haben dasselbe Limit und werden mit 1003 geschlossen, das Format ist nur JSON als Text.
- `maxMessagesPerSecond` (20, 5–1000), fester Zähler pro Verbindung und Sekunde. Pings und Pongs zählen mit, weil Javalin jeden Ping selbst beantwortet. Darüber: Close 1008 (Policy Violation). Fester Zähler statt gleitendem Fenster, weil er nur zwei Felder braucht und als Schutz gegen Flut reicht.
- `idleTimeoutSeconds` (60, 10–3600). Setzt Jettys Idle-Timeout der WebSocket-Factory.

Kein Limit für ausgehende Frames: Ein langsamer Client kann Frames beim Server aufstauen, auch über `publish`. Bewusst offen, bis es einen Raum mit viel Verkehr gibt.

## 2026-12-05 — Events: emit synchron, later als ein Job mit Fan-out
`emit` ruft alle Abonnenten synchron in der laufenden tx auf derselben Verbindung auf. Wirft einer, wird die ganze tx zurückgerollt. `later` plant den Job `<auslöser>.event` mit `{type, payload}` als JSON ein, in der laufenden tx, über denselben Weg wie `jobs().schedule`. Bei Rollback gibt es also nichts. Der Job ist ein Kernel-Task ohne tx-Hülle. Er öffnet pro Abonnent nacheinander eine eigene tx unter dessen Rolle. Wirft einer, wird der ganze Job wiederholt (Retry von db-scheduler), und alle Abonnenten laufen erneut. Deshalb müssen `later`-Handler idempotent sein. Ein Job statt einem Job pro Abonnent: Der Auslöser darf per RLS nur Tasks mit dem eigenen Präfix einfügen, und ein Job pro Abonnent bräuchte Tasks mit fremdem Präfix. `<modul>.event` ist für jedes aktive Modul reserviert. Ohne Abonnenten tun `emit` und `later` nichts, damit ein fehlendes optionales Modul den Auslöser nicht bricht.

## 2026-12-05 — Event-Typen nur aus der Registrierung
Events sind Records. Der Payload wird mit Jackson ohne Default-Typing gelesen. Der Typname im Job wird nur in der Tabelle der mit `on` registrierten Typen nachgeschlagen, `Class.forName` gibt es nicht. Ein unbekannter Typ lässt den Job scheitern, ohne dass etwas gebaut wird. Das ist getestet mit einem Record, dessen Konstruktor ein Flag setzen würde.

## 2026-12-05 — Bewusste Grenze: emit-Handler laufen mit der Rolle des Auslösers (offen: Port-Grants)
Ein `emit`-Handler eines anderen Moduls läuft auf der Verbindung des Auslösers, also mit dessen Rolle, dessen vollen Rechten und dessen `app.user_id`. An seine eigenen Tabellen kommt er dort nicht, an die des Auslösers schon, lesend und schreibend. Für den Abonnenten ist das eine Rechte-Erweiterung, für den Auslöser ein Vertrauensvorschuss an fremden Code in seiner tx. Eigene `schedule`/`later` des Abonnenten in dieser tx verhindert RLS (fremdes Präfix). Regel: Ein fremder `emit`-Handler fasst die Daten des Auslösers nicht an. Eigene Daten schreibt er über `later`. **Offen:** Port-Grants. Wie fremde Module Grants auf DB-Ports (View oder `SECURITY DEFINER`-Funktion) bekommen, entscheiden wir beim ersten echten Bedarf.

## 2026-12-05 — emit mit Savepoint, Payload-Prüfung vor dem Fan-out
`emit` setzt vor dem ersten Abonnenten einen Savepoint. Wirft einer, rollt es auf ihn zurück und wirft weiter. Fängt der Auslöser die Exception, sind die Wirkungen der Abonnenten trotzdem weg. Beim Fan-out von `later` wird der Payload einmal gelesen, bevor ein Abonnent läuft. Ein fehlender, `null` oder kaputter Payload lässt den Job scheitern, ohne dass jemand etwas bekommt. Der Event-Mapper kennt `java.time` wie der Job-Serializer und ignoriert unbekannte Felder, damit wartende Events eine Änderung am Record überstehen.

## 2026-12-05 — Event-Inhalt ist nicht vertrauenswürdig (offen: Ablageort der Event-Typen)
RLS sorgt nur dafür, dass ein Modul ausschließlich `<eigenes modul>.event` einplant. Den Typ und den Inhalt bestimmt es frei, über `later` genauso wie über eine eingeschleuste Zeile. Ein Abonnent kann also Events jedes registrierten Typs von jedem Modul bekommen. Wir prüfen keinen „Besitzer“ eines Typs, weil es den im Code nicht gibt. Abonnenten behandeln den Inhalt wie einen Request. **Offen:** Ein Abonnent muss die Event-Klasse kennen, Module hängen aber nur am Kernel. Wo geteilte Event-Records liegen (Kernel, eigenes API-Artefakt pro Modul), entscheiden wir beim ersten modulübergreifenden Event.

## 2026-12-05 — Jobs: db-scheduler 17.3.0 mit JacksonSerializer statt Java-Serialisierung
db-scheduler in der neuesten stabilen Version (17.3.0, laut Maven Central `release` und GitHub ohne Prerelease). Für Task-Daten nimmt db-scheduler standardmäßig Java-Serialisierung. Wer eine Zeile in `kernel.scheduled_tasks` schreiben kann, könnte dann beim Deserialisieren beliebigen Code ausführen. Wir nehmen deshalb den mitgelieferten `JacksonSerializer` ohne Default-Typing. Der Zieltyp kommt immer vom registrierten Task, nie aus den Daten. Task-Daten sind Records (`OneTimeJob<T extends Record>`). Der Serializer braucht `jackson-datatype-jsr310` (in db-scheduler optional), sonst keine neue Dependency. Getestet: Ein Java-Serialisierungs-Payload in `task_data` lässt den Job scheitern („Invalid UTF-8 start byte 0xac“), ohne dass `readObject` läuft.

## 2026-12-05 — kernel.scheduled_tasks mit RLS, Module dürfen SELECT und INSERT nur auf das eigene Präfix
Die Tabelle folgt der Postgres-Vorlage der Lib, `tableName("kernel.scheduled_tasks")` funktioniert. `ENABLE` und `FORCE ROW LEVEL SECURITY` sind gesetzt. `yb_kernel` betreibt den Scheduler mit `SELECT, INSERT, UPDATE, DELETE` und der Policy `USING (true)`. Für Module richten sich die Rechte nach dem, was `SchedulerClient.scheduleIfNotExists` wirklich absetzt (`JdbcTaskRepository.createIfNotExists`):
1. `select * from kernel.scheduled_tasks where task_name = ? and task_instance = ?`
2. `insert into kernel.scheduled_tasks (task_name, task_instance, task_data, execution_time, picked, version) values (…)`

Deshalb bekommen Modul-Rollen `SELECT, INSERT` (vergeben vom Migrator pro Modul), beides per Policy nur für `split_part(task_name, '.', 1) = current_user`. **Abweichung vom Handoff:** Der Handoff ging von reinem `INSERT` aus. `SELECT` ist nötig, sieht aber nur eigene Zeilen. `UPDATE` und `DELETE` gibt es nicht. Ein Modul mit SQL-Injection kann also weder fremde Jobs einplanen noch fremde lesen oder ändern. Postgres prüft `WITH CHECK` vor dem Unique-Index, ein fremdes Präfix verrät also auch nicht, ob es die Zeile gibt.

Plant eine parallele tx dieselbe id gerade ein, scheitert unser INSERT am Unique-Key, und Postgres bricht die ganze tx ab. Danach fragt db-scheduler noch einmal nach und scheitert auch daran. Deshalb setzt `schedule` vorher einen Savepoint. Bei einem Fehler rollt es auf ihn zurück und prüft selbst, ob die Zeile jetzt existiert. Wenn ja, ist das Ergebnis `false`, und die tx des Moduls läuft weiter (getestet).

## 2026-12-05 — TxDataSource: Jobs landen in der Transaktion des Moduls
Der `SchedulerClient` holt sich pro Aufruf eine Verbindung aus seiner DataSource. Die `TxDataSource` gibt die per `ScopedValue` gebundene Verbindung der laufenden `db().tx(...)` zurück. `close()` tut nichts, und `commit`, `rollback` und `setAutoCommit` sind gesperrt. Ohne laufende tx ist `schedule` ein Fehler. db-scheduler committet selbst nichts, weil die Verbindung `autoCommit=false` hat und `commitWhenAutocommitDisabled` beim Client aus ist (geprüft in `JdbcRunner.shouldManageTransaction`). Die DB-Erkennung (`AutodetectJdbcCustomization`) würde beim Bau eine Verbindung holen. Deshalb ist `PostgreSqlJdbcCustomization` fest gesetzt. `enableImmediateExecution` bleibt aus.

## 2026-12-05 — Scheduler auf dem Kernel-Pool, Handler unter der Modul-Rolle
Der Scheduler läuft auf dem Kernel-Pool (`yb_kernel`). Der Pool hat jetzt `2 + jobs.threads` Verbindungen statt fest 2: Jeder laufende Job braucht zum Abschließen eine, dazu kommen Polling und Heartbeat, und der Health-Check soll nicht darauf warten. Die Verbindungsrechnung pro Mandant wächst entsprechend um `jobs.threads`. Weil der Pool `autoCommit=false` hat, braucht der Scheduler `commitWhenAutocommitDisabled(true)`. Jeden Handler führt der Kernel in `db.tx(<modul>, null, …)` aus, also in einer eigenen tx auf dem Pool des Moduls. Abschluss und Arbeit sind damit zwei Transaktionen: Ein Job läuft mindestens einmal, im Fehlerfall auch mehrmals. Retry ist der Lib-Default (einmalige Jobs: neuer Versuch nach 5 min ohne Obergrenze und ohne wachsenden Abstand, wiederkehrende: nächster Termin). Ein dauerhaft scheiternder Job bleibt also in der Tabelle und läuft alle 5 min. Ein Maximum bauen wir erst bei Bedarf. Die Lib löscht Zeilen von Tasks, die keine laufende Instanz kennt, nach 14 Tagen (`deleteUnresolvedAfter`, Default). Ist ein Modul länger als 14 Tage nicht aktiv, sind seine offenen Jobs weg. Bei Blue-Green kennen beide Instanzen dieselben Module, das betrifft also nur Module, die wirklich abgeschaltet sind. Handler laufen mit dem `statement_timeout` des Mandanten. Polling (10 s), Retry-Intervall und `shutdownMaxWait` (10 s statt 30 min) stehen in `JobSettings`. Nur Tests setzen sie kürzer, `tenant.json` hat nur `jobs.threads` (1–64). Lebenszyklus: Module starten, dann der Scheduler, dann HTTP. `stop()`: HTTP, Scheduler, Pools. Bricht der Start ab, wird der Scheduler gestoppt.

## 2026-12-05 — LoadGuard pro RouteClass, vor Principal und Access
Pro `RouteClass` gibt es eine `Semaphore` mit der Größe aus `http.limits` (Pflichtfeld, je 1–10000). Der Kernel wickelt jede Modul-Route ein: **LoadGuard → Principal → Access → Handler → Fehler-Mapping**. Der LoadGuard ruft `tryAcquire()` ohne Warten auf. Klappt das nicht, gibt es sofort 503 `http.overloaded` mit `Retry-After: 1`. Freigegeben wird im `finally`, also auch bei Exceptions. Er kommt zuerst, damit Überlast keine Arbeit mehr im Resolver auslöst: Der wird später Sessions aus der DB lesen, und genau die soll unter Last nicht noch zusätzlich belastet werden. Ohne Warten, weil wartende Requests bei Überlast nur Speicher und Verbindungen binden. Der Client soll es nach `Retry-After` erneut versuchen. Gilt für synchrone Handler. Ein Handler mit `ctx.future()` würde die Semaphore zu früh freigeben, das gibt es bisher nicht.

## 2026-12-05 — /health ist vom LoadGuard ausgenommen
`/health` ist eine Kernel-Route und läuft nicht durch den LoadGuard. Caddy muss den Health-Check auch unter Volllast erreichen, sonst nimmt er eine ausgelastete, aber gesunde Instanz aus der Rotation und verschärft die Last auf den anderen.

## 2026-12-05 — PRs als Stack, Review-Agent vor jedem PR
Die PRs eines Handoffs werden gestapelt: Der erste hat `main` als Base, jeder weitere den Branch darunter. CC wartet nicht auf Merges, Kevin merged von unten nach oben. Werkzeug ist die Extension `github/gh-stack`. Vor jedem PR prüft ein Review-Sub-Agent mit frischem Kontext (höchstens Sonnet) den Diff gegen den Handoff. Er kennt die Überlegungen des Bauenden nicht und sieht deshalb, was fehlt oder vom Handoff abweicht. Force-Push ist nur beim Rebase des Stacks erlaubt, wenn sich ein PR darunter geändert hat. Ersetzt das Warten auf jeden Merge aus „Ein logischer Step = ein PR“, Squash-Merge bleibt.

## 2026-12-04 — Modul-Routen: Principal → Access → Handler
Module registrieren Routen über `ctx.route(method, path, routeClass, access, handler)` und benutzen Javalins `Context` und `Handler` direkt. Module starten vor HTTP: `ModuleRoutes` sammelt die Routen beim Start, prüft dabei die Regeln (Pfad mit `/`, Methode plus Pfad eindeutig, `/health` reserviert, höchstens ein `PrincipalResolver`) und hängt sie danach in Javalin ein. Pro Request läuft erst der Resolver, dessen Ergebnis als Attribut am `Context` liegt, dann der Access-Check, dann der Handler. Ohne Resolver gibt es nie einen Principal, `USER`-Routen antworten dann mit 401. Der Kernel kennt nur das Interface `Principal`, gefüllt wird es später vom Modul auth. Pfade werden als Text verglichen: `/a/{id}` und `/a/{x}` gelten nicht als doppelt. Damit der Vergleich nicht über Javalins Pfad-Toleranz umgangen wird (`POST /health/` neben `/health`, `/x/` neben `/x`), sind `/` am Ende und `//` verboten. Erlaubt sind nur HTTP-Methoden: `BEFORE`, `AFTER` oder WebSocket-Typen würden an der Access-Prüfung vorbei laufen.

## 2026-12-04 — Javalins HttpResponseException: Code aus fester Tabelle, Message nie in die Antwort
Javalins Antwort-Exceptions (`BadRequestResponse` usw., auch Javalins eigene 404, 405 und 413) werden zu problem+json. Der `code` kommt aus einer festen Tabelle nach Status: 400 `http.bad_request`, 401 `http.unauthorized`, 403 `http.forbidden`, 404 `http.not_found`, 405 `http.method_not_allowed`, 409 `http.conflict`, 413 `http.too_large`, sonst `http.status_<nnn>`. Die Message der Exception kann Nutzereingaben enthalten. Sie geht nur auf DEBUG ins Log und nie in die Antwort. Status unter 400 (Redirects usw.) bekommt nur den Status und keinen Problem-Body. Der Kernel selbst wirft für Access `ApiError`. Damit sind die `error(404/405/413)`-Handler aus dem vorigen Schritt überflüssig und entfernt: Javalin meldet diese Fälle selbst als `HttpResponseException`.

## 2026-12-04 — Fehler als application/problem+json (RFC 9457)
Alle Fehlerantworten haben ein Format: `{"type":"about:blank","title":…,"status":…,"code":…}` mit dem Content-Type `application/problem+json`. `code` ist maschinenlesbar und stabil (`^[a-z][a-z0-9_.]{2,60}$`, z. B. `demo.not_found`). Die Regex schließt auch Steuerzeichen aus. `title` ist seit Schritt 8 der Text zum `code` in der Standardsprache (ohne Text der Code selbst). Module werfen `ApiError(status, code)` und bauen nie selbst einen Fehler-Body. Javalins eigene 404, 405 und 413 landen im selben Format (`http.not_found`, `http.method_not_allowed`, `http.too_large`), siehe den Eintrag zu `HttpResponseException`. 405 gibt es nur, weil `prefer405over404` an ist (Javalin-Default: aus).

## 2026-12-04 — 500 ohne Details, mit logId
Jede unerwartete Exception wird zu 500 `http.internal` mit einer zufälligen `logId` (UUID). Stacktrace und `logId` gehen ins Log. Die Antwort enthält keinen Exception-Text, keinen Klassennamen und keinen Stacktrace. So erfährt ein Angreifer nichts über die Interna, und der Support findet den Fehler über die `logId` trotzdem.

## 2026-12-04 — Request-Größe über Javalins maxRequestSize
`http.maxRequestBytes` (1 KB bis 50 MB, Dev 1 MB) wird zu `config.http.maxRequestSize`. Javalin prüft das erst, wenn ein Handler den Body liest (`ctx.body()` usw.), und antwortet dann mit 413. Liest eine Route den Body nicht, wird er auch nicht gepuffert. Das ist ausprobiert, die Doku sagt dazu nichts. Einen eigenen Vorab-Check auf `Content-Length` gibt es deshalb nicht. Medien-Uploads bekommen später eine eigene Regel.

## 2026-12-04 — Security-Header ja, CSP bewusst noch offen
Jede Antwort, auch Fehler und `/health`, trägt `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer` und `X-Frame-Options: DENY`. Gesetzt werden sie in `before`, das für jeden Request läuft. Eine Content-Security-Policy fehlt bewusst: Sie hängt davon ab, was das Frontend lädt, und kommt deshalb mit dem Frontend.

## 2026-12-04 — Login-Rolle und Pool pro Modul statt SET ROLE
Ersetzt das Modell „yb_app + SET ROLE“. Dort war `yb_app` Mitglied aller Modul-Rollen (SET TRUE), und schon eine SQL-Injection in einem einzigen Modul reichte, um an alle Daten zu kommen:
```sql
BEGIN; SET LOCAL ROLE testa;
SELECT x FROM testa.t WHERE 1=0 UNION ALL SELECT set_config('role','testb',true); -- injiziert
SELECT x FROM testb.t;  -- liefert die Daten von testb
```
Jetzt hat jedes Modul eine eigene Login-Rolle (`LOGIN NOINHERIT`) und einen eigenen Pool. `yb_kernel` (vorher `yb_app`) hat nur `CONNECT` und dient dem Health-Check, mit einem festen Pool von 2 Verbindungen. Keine Rolle ist Mitglied einer anderen. `SET ROLE` und `set_config('role', …)` scheitern deshalb mit „permission denied“, das prüft `IsolationTest`. `yb_migrator` hat auf den Modul-Rollen nur ADMIN (wegen CREATEROLE, ab PG16), aber weder SET noch INHERIT. Fremde Daten liest ein Modul nur über Ports (View oder `SECURITY DEFINER` plus `GRANT EXECUTE`). Bestehende DBs werden nicht umgestellt, weil es noch keine Produktivdaten gibt. Die Dev-DB wird neu aufgesetzt.

## 2026-12-04 — Modul-Passwörter per HMAC, Rotation durch Neustart
Passwort = HMAC-SHA256(`YB_DB_MODULE_SECRET`, `"yb-db-module:" + modul`), als Hex in Kleinbuchstaben. So braucht es nur ein Secret, egal wie viele Module es gibt. Hex, weil `ALTER ROLE … PASSWORD` keine Bind-Parameter kennt und das Passwort als Literal stehen muss. Mit Hex kann im Literal nichts kaputtgehen. Trotzdem wird es vor der Verwendung gegen `^[0-9a-f]{64}$` geprüft. Der Migrator setzt das Passwort bei jedem Start neu. Rotation heißt also: Secret tauschen und neu starten. Das Secret muss mindestens 32 Zeichen lang sein, sonst gibt es eine `ConfigException`, die nur die Variable nennt.

## 2026-12-04 — Regel: log_statement bleibt none
Mit `log_statement` = `ddl`/`all` landen die `ALTER ROLE … PASSWORD '…'`-Anweisungen des Migrators im Klartext im Postgres-Log. Deshalb bleibt `log_statement` auf `none` (Default). Achtung: `log_min_error_statement` steht per Default auf `error`. Scheitert ein `ALTER ROLE`, steht die Anweisung samt Passwort trotzdem im Log. In dem Fall das Secret rotieren.

## 2026-12-04 — DSGVO-Löschen später pro Modul
Weil jedes Modul nur seine eigenen Daten sieht, kann eine Löschung nicht in einer Transaktion über alle Module laufen. Sie wird später ein Job mit idempotenten Hooks pro Modul, jeder in einer eigenen Transaktion auf dem Pool des Moduls. Jetzt wird dafür nichts gebaut.

## 2026-12-04 — Verbindungsbudget
Ein Mandant braucht Module × `db.poolSizePerModule` (1–20) + 2 (Kernel-Pool) Verbindungen, bei Blue-Green während des Wechsels doppelt so viele. Das muss unter `max_connections` der DB bleiben (Default 100, abzüglich der reservierten Superuser-Slots).

## 2026-12-04 — Ein logischer Step = ein PR, gemerged wird nur per Squash
Jeder logische Step kommt als eigener PR (Code, Tests und Doku zusammen, Richtwert höchstens ~400 Zeilen). Kevin reviewt und merged, CC pusht nur Feature-Branches, nie `main`. Das Repo erlaubt nur Squash-Merges, der Squash-Commit trägt den PR-Titel (`squash_merge_commit_title = PR_TITLE`), und der Head-Branch wird nach dem Merge gelöscht. Warum Squash: Auf `main` steht pro Step genau ein Commit im Conventional-Format. Damit lässt sich ein Step mit einem `git revert` zurücknehmen, und `main` bleibt linear. Review-Fixes landen als Zwischen-Commits auf dem Branch, ohne dass `main` sie sieht. Deshalb ist auch kein Force-Push nötig. Merge-Commits (wie bei PR #1) und Rebase-Merges sind abgeschaltet.

## 2026-12-04 — ~~Rollenmodell: yb_app hat nichts, Module-Rollen nur per SET ROLE~~ (ersetzt, siehe „Login-Rolle und Pool pro Modul“)
Zwei Login-Rollen: `yb_migrator` (Owner der DB, CREATEROLE, NOINHERIT) und `yb_app` (NOINHERIT, nur CONNECT). Pro Modul gibt es eine NOLOGIN-Rolle und ein Schema gleichen Namens, dazu `GRANT <modul> TO yb_app WITH INHERIT FALSE, SET TRUE` (ab PG16). `yb_app` hat die Rechte eines Moduls also nur nach `SET ROLE`, und das macht ausschließlich `tx()`. Wer `tx()` vergisst, bekommt „permission denied“. `yb_migrator` darf die Rollen vergeben, weil eine CREATEROLE-Rolle ab PG16 ADMIN auf selbst angelegte Rollen bekommt. Wegen `createrole_self_grant = ''` (Default) bekommt sie aber weder INHERIT noch SET, kann die Modul-Rollen also selbst nicht annehmen. Deshalb vergeben Migrationen die Rechte per explizitem GRANT.

## 2026-12-04 — Migrationsdateien heißen nur NNN.sql
Kein Beschreibungsteil im Dateinamen, die Beschreibung steht in der ersten Kommentarzeile. Der Migrator lädt `001.sql`, `002.sql`, … per `getResourceAsStream`, bis eine Nummer fehlt. So muss er keine Ordner im Classpath oder JAR auflisten, was sich im Shade-JAR schlecht und fehleranfällig lösen lässt. Eine Lücke ist damit automatisch ein Fehler, sobald eine spätere Version schon angewendet ist.

## 2026-12-04 — Advisory-Lock beim Migrieren
Bei Blue-Green starten zwei JVMs gleichzeitig gegen dieselbe DB. Der Migrator nimmt deshalb vor dem Bootstrap `pg_advisory_lock` mit einem festen Schlüssel. Der zweite wartet, sieht danach alles als angewendet und tut nichts. Getestet mit zwei parallelen Läufen.

## 2026-12-04 — Ausnahme: kernel.current_user_id() ist für alle ausführbar
Sonst bekommt jede Rolle nur explizite Rechte. EXECUTE auf `kernel.current_user_id()` bleibt bewusst bei PUBLIC. Die Funktion liest nur die transaktionslokale Einstellung `app.user_id`, die `tx()` selbst setzt, und gibt damit nichts preis. Erreichbar ist sie trotzdem nur für Rollen mit USAGE auf `kernel`, also für die Modul-Rollen.

## 2026-12-04 — Module bekommen ModuleDb, nicht die rohe tx(module, …)
`Db.tx(module, user, fn)` bleibt im Kernel. Module bekommen über `ctx.db()` ein `ModuleDb` mit fest eingebautem eigenen Namen. Ein Modul kann so nicht versehentlich unter der Rolle eines anderen arbeiten. Die Prüfung „Modul ist aktiv“ in `tx()` sichert zusätzlich den Kernel-Pfad ab.

## 2026-12-04 — Unbekannte Namen in requires/uses sind ein Fehler
Jeder Name in `requires()` und `uses()` muss zu einem gefundenen Modul gehören. Ein JAR enthält alle Module, ein unbekannter Name ist also ein Tippfehler, und `uses` würde ihn sonst still ignorieren. Geprüft wird für alle gefundenen Module, nicht nur die aktiven. Meldung: „X nennt Y in uses, Y existiert nicht“ (für `requires` genauso).

## 2026-12-04 — Module besitzen keine Ressourcen, kein stop() am Modul
Pools, Scheduler, HTTP und WebSockets gehören dem Kernel. Module bekommen sie über den `ModuleContext`, besitzen sie aber nicht. Deshalb gibt es kein `stop()` am Modul. Ab Kernel-Schritt 3 räumt der Kernel selbst auf, in umgekehrter Startreihenfolge, auch wenn der Start mittendrin abbricht. Bis dahin wird dafür nichts gebaut.

## 2026-12-04 — Modulname = Postgres-Bezeichner
Regel: `^[a-z][a-z0-9_]{1,30}$`, `kernel` ist reserviert. Der Name wird später zugleich DB-Schema, DB-Rolle und Migrations-Ordner. Er muss also ein gültiger unquotierter Postgres-Bezeichner sein (Kleinbuchstaben, beginnt mit einem Buchstaben, unter 63 Zeichen) und darf nicht mit dem Kernel-Schema kollidieren.

## 2026-12-04 — ModuleContext ist eine Klasse, kein Interface
Es gibt genau eine Implementierung, und Module sollen sie nur benutzen, nicht implementieren. Eine finale Klasse hält die Oberfläche klein: neue Methoden (Routen, DB, Jobs) kommen später dazu, ohne dass irgendwo ein Interface mitgezogen werden muss.

## 2026-12-04 — Deterministische Topo-Sortierung
Startreihenfolge nach Kahn über `requires` + aktive `uses`. Von allen startbereiten Modulen kommt das alphabetisch erste zuerst. Damit ist die Reihenfolge bei gleicher `tenant.json` immer gleich, egal in welcher Reihenfolge `ServiceLoader` die Module liefert oder wie `modules` sortiert ist. Das macht Logs und Fehler reproduzierbar. Bei einem Zyklus nennt die Meldung nur die Module im Zyklus.

## 2026-12-04 — Javalin: neueste stabile 7.x, jetzt 7.3.0
Regel: neueste stabile 7.x, kein Pre-release. Geprüft auf Maven Central (`release` = 7.3.0, seit 2026-11-22) und GitHub (Release `javalin-parent-7.3.0`, `prerelease: false`). Pre-releases werden übersprungen (Beispiel: 7.2.1 war als unstabil markiert). javalin.io nennt noch 7.2.4, die Seite ist veraltet.

## 2026-12-04 — JUnit 6
Entscheidung des Users. Voraussetzung ist Java 17+. Platform und Jupiter haben eine gemeinsame Versionsnummer, ein Eintrag über `junit-bom` reicht. Aktuell 6.1.3 (6.2.0-M1 ist ein Milestone und wird nicht genommen).

## 2026-12-04 — Javalin- und Jetty-Logs auf WARN
Javalin loggt beim Start mehrere Info-Zeilen, Banner abgeschaltet. Der Handoff verlangt genau eine Start-Zeile (Tenant, Port, Version). Deshalb stehen `io.javalin` und `org.eclipse.jetty` in `logback.xml` auf WARN.

## 2026-12-04 — Jackson 2 statt Jackson 3
Javalin 7.2.4 nutzt als Default-JSON-Mapper `io.javalin.json.JavalinJackson` (Jackson 2, `com.fasterxml.jackson`), geprüft im Bytecode von `JavalinState`. `JavalinJackson3` gibt es nur optional. Deshalb `jackson-databind` 2.x, aktuell 2.23.0. Javalin 7.3.0 bringt dieselbe Version mit.

