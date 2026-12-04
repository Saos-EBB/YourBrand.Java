# Entscheidungen

## 2026-12-04 — Javalin: neueste stabile 7.x, jetzt 7.3.0
Regel: neueste stabile 7.x, kein Pre-release. Geprüft auf Maven Central (`release` = 7.3.0, seit 2026-11-22) und GitHub (Release `javalin-parent-7.3.0`, `prerelease: false`). Pre-releases werden übersprungen (Beispiel: 7.2.1 war als unstabil markiert). javalin.io nennt noch 7.2.4, die Seite ist veraltet.

## 2026-12-04 — JUnit 6
Entscheidung des Users. Voraussetzung ist Java 17+. Platform und Jupiter haben eine gemeinsame Versionsnummer, ein Eintrag über `junit-bom` reicht. Aktuell 6.1.3 (6.2.0-M1 ist ein Milestone und wird nicht genommen).

## 2026-12-04 — Javalin- und Jetty-Logs auf WARN
Javalin loggt beim Start mehrere Info-Zeilen, Banner abgeschaltet. Der Handoff verlangt genau eine Start-Zeile (Tenant, Port, Version). Deshalb stehen `io.javalin` und `org.eclipse.jetty` in `logback.xml` auf WARN.

## 2026-12-04 — Jackson 2 statt Jackson 3
Javalin 7.2.4 nutzt als Default-JSON-Mapper `io.javalin.json.JavalinJackson` (Jackson 2, `com.fasterxml.jackson`), geprüft im Bytecode von `JavalinState`. `JavalinJackson3` gibt es nur optional. Deshalb `jackson-databind` 2.x, aktuell 2.23.0. Javalin 7.3.0 bringt dieselbe Version mit.

