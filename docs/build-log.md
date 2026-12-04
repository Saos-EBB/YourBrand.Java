# Build-Log

## 2026-12-04 — chore(build): Maven-Parent mit kernel und app
**Was:** Multi-Modul, damit der Compiler die Modulgrenzen erzwingt. `app` baut per Shade `app.jar` mit `ServicesResourceTransformer` (für ServiceLoader später) und Manifest `Main-Class` + `Implementation-Version`.
**Nicht gebaut:** keine `ports`-/`mod-*`-Module, kein Enforcer-/Versions-Plugin, keine Profile.

## 2026-12-04 — chore(repo): Repo-Basis
**Was:** git init, `.gitignore` (Java, Maven, IntelliJ, VS Code, Emacs, `.env`), `.editorconfig`.
**Nicht gebaut:** keine Lizenz, kein `.gitattributes`.
