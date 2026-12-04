# AGENTS.md

## Struktur

```
pom.xml                Parent: alle Versionen (Dependencies + Plugins) als Properties
kernel/                yb.kernel – Bibliothek
  Kernel               start(cfg): Module laden + starten, dann HTTP (Javalin 7, Virtual Threads), GET /health
  config/              TenantConfig (record), ConfigLoader, ConfigException
  module/              SPI: Module, ModuleContext, Ports, ModuleLoader (Startreihenfolge), ModuleException
mod-demo/              yb.mod.demo – Vorlage-Modul "demo"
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

Lokal braucht Maven ein vollständiges JDK 25 mit `javac`. Fehlt `javac`, ist nur die JRE installiert (siehe `docs/errors.md`).

## Neues Modul anlegen

Vorlage ist `mod-demo`.

1. Maven-Modul `mod-<name>` anlegen (im Parent unter `<modules>` und `<dependencyManagement>` eintragen). Es hängt nur an `kernel`.
2. `yb.kernel.module.Module` implementieren. `name()` muss auf `^[a-z][a-z0-9_]{1,30}$` passen, `kernel` ist reserviert. Alles, was das Modul anbietet, registriert es selbst in `start(ctx)`.
3. Datei `src/main/resources/META-INF/services/yb.kernel.module.Module` mit dem voll qualifizierten Klassennamen anlegen.
4. Dependency `mod-<name>` in `app/pom.xml` eintragen.
5. Modul in `tenant.json` unter `modules` aktivieren. Den Config-Block, falls nötig, unter `config.<name>` ablegen.

Abhängigkeiten: `requires()` = muss aktiv sein, `uses()` = optional, startet vorher wenn aktiv.

## Regeln

- Module sprechen nur über Ports miteinander, nie direkt.
- Keine Secrets in `tenant.json`, nur in Env-Variablen.
- Versionen nur im Parent-POM. In den Modul-POMs steht nie eine `<version>`.
- Javalin-7-API gegen javalin.io prüfen, nicht aus dem Gedächtnis schreiben (`config.routes.get(...)`).
- Ein Commit pro Step (Conventional Commits), `docs/` im selben Commit mitziehen. Kein Push.
