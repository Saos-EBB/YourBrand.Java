# Fehler

## 2026-12-05 — HTTP- und WS-Tests in der CI sporadisch rot ("header parser received no bytes", "Broken pipe")
**Symptom:** Einzelne Tests scheiterten in der CI ohne Bezug zum PR, lokal fast nie:
- Upload über dem Limit
- chunked auf einer normalen Route
- ein normaler POST mit erlaubtem `Origin`
- WebSocket-Flood

Fehlermeldungen: `IOException: HTTP/1.1 header parser received no bytes` bzw. `Broken pipe`.

**Ursache:** Der Server lehnt früh ab (413 wegen Content-Length oder chunked, 403 CSRF, WS-Close 1008), ohne den Rest zu lesen, und schließt die Verbindung. Das führt zu drei Fehlerbildern:
1. Ein Client, der in diesem Moment noch Body schreibt, bekommt ein RST statt der Antwort.
2. Der JDK-`HttpClient` nimmt für den nächsten Request evtl. die schon geschlossene Verbindung aus seinem Keep-Alive-Pool. Er wiederholt dann nur idempotente Methoden, einen POST nicht.
3. Ein WS-Client, der nach dem Close-Frame weiterschreibt, bekommt `Broken pipe` statt `onClose`.

**Fix:**
- Tests, die früh abgelehnt werden, schicken nur Header über einen rohen Socket, mit Timeout und ohne ungelesene Body-Bytes (#28).
- Der WS-Flood-Test schickt Schübe und wartet dazwischen (#28).
- Surefire setzt `jdk.httpclient.enableAllMethodRetry=true`. Damit wiederholt der Test-Client auch POSTs auf toten Pool-Verbindungen, wie es Browser tun.

Am Server-Verhalten ändert sich nichts.

## 2026-12-04 — Ein einzelner roter mvn-verify-Lauf
**Symptom:** Direkt nach dem Fix eines Kompilierfehlers in `PostgresTest` scheiterte `mvn -B verify` einmal im Modul `kernel`. Die Details wurden nicht mitgeschnitten. Danach liefen `-pl kernel` und dreimal der volle Build grün.
**Ursache:** unklar. Vermutet wird ein Timing-Problem beim ersten Start des Containers, das ist aber nicht belegt. Bei erneutem Auftreten das komplette Log sichern (`mvn -B verify > build.log`).

## 2026-12-04 — Maven findet kein javac
**Symptom:** `java -version` zeigt 25, trotzdem gibt es weder `javac` noch `javap`. `mvn -v` nennt die Runtime `/usr/lib/jvm/java-25-openjdk`.
**Ursache:** Auf Fedora ist nur `java-25-openjdk-headless` installiert, also eine JRE ohne Compiler. Maven nutzt diese JRE.
**Fix:** `sudo dnf install java-25-openjdk-devel` (am 2026-12-04 erledigt). Danach braucht es kein `JAVA_HOME` mehr.
