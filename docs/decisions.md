# Entscheidungen

## 2026-12-04 — Javalin- und Jetty-Logs auf WARN
Javalin loggt beim Start mehrere Info-Zeilen, Banner abgeschaltet. Der Handoff verlangt genau eine Start-Zeile (Tenant, Port, Version). Deshalb stehen `io.javalin` und `org.eclipse.jetty` in `logback.xml` auf WARN.

## 2026-12-04 — Jackson 2 statt Jackson 3
Javalin 7.2.4 nutzt als Default-JSON-Mapper `io.javalin.json.JavalinJackson` (Jackson 2, `com.fasterxml.jackson`), geprüft im Bytecode von `JavalinState`. `JavalinJackson3` gibt es nur optional. Deshalb `jackson-databind` 2.x, aktuell 2.23.0.

## 2026-12-04 — JUnit 5.14.x statt JUnit 6
Laut Handoff JUnit 5. Die neueste stabile 5er-Version ist 5.14.5. JUnit 6.1.x wäre verfügbar, ist aber bewusst nicht gewählt.

## 2026-12-04 — Javalin 7.2.4 statt 7.3.0
Laut Handoff Javalin 7.2.x. Die neueste 7.2er-Version ist 7.2.4. 7.3.0 ist schon erschienen.
