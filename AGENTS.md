# AGENTS.md

## Struktur

```
pom.xml                Parent: alle Versionen (Dependencies + Plugins) als Properties
kernel/                yb.kernel – Bibliothek
  Kernel               start(TenantConfig) / stop(), Javalin 7 mit Virtual Threads, GET /health
  config/              TenantConfig (record), ConfigLoader, ConfigException
app/                   yb.app – nur Main: ConfigLoader → Kernel.start; baut app.jar (Shade)
tenants/<slug>/tenant.json   eine Datei pro Mandant, committet, ohne Secrets
docs/                  build-log.md, decisions.md, errors.md
```

## Befehle

```sh
mvn -B verify                          # bauen + alle Tests
java -jar app/target/app.jar           # starten (YB_TENANT, Default tenants/dev/tenant.json)
curl localhost:7070/health
```

Lokal braucht Maven ein vollständiges JDK 25. Wenn `mvn -v` eine JRE ohne `javac` zeigt, `JAVA_HOME` auf das JDK setzen (siehe `docs/errors.md`).

## Regeln

- Module sprechen nur über Ports miteinander, nie direkt.
- Keine Secrets in `tenant.json`, nur in Env-Variablen.
- Versionen nur im Parent-POM. In den Modul-POMs steht nie eine `<version>`.
- Javalin-7-API gegen javalin.io prüfen, nicht aus dem Gedächtnis schreiben (`config.routes.get(...)`).
- Ein Commit pro Step (Conventional Commits), `docs/` im selben Commit mitziehen. Kein Push.
