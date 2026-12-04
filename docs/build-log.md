# Build-Log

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
