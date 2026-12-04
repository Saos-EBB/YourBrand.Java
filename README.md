# yb-java

Java-Neubau von YourBrand: ein schlanker Kernel, der pro Mandant in einer eigenen JVM läuft, Module per `ServiceLoader` lädt und jedem Modul ein eigenes Postgres-Schema mit eigener Rolle gibt.

## Voraussetzungen

- JDK 25 (ein vollständiges JDK mit `javac`, keine reine JRE)
- Maven 3.9+
- Docker, **ohne `sudo` nutzbar** (`docker ps` als normaler User). Die Tests starten Postgres 19 über Testcontainers.

## Bauen

```sh
mvn verify
```

## Starten (Dev)

1. Secrets anlegen:
   ```sh
   cp .env.example .env    # dann die Passwörter und YB_DB_MODULE_SECRET in .env setzen
   ```
2. DB starten (legt beim ersten Start die Rollen `yb_migrator` und `yb_kernel` an):
   ```sh
   docker compose -f compose.dev.yml up -d
   ```
3. Env laden und starten:
   ```sh
   set -a; . ./.env; set +a
   java -jar app/target/app.jar
   ```

## Health prüfen

```sh
curl localhost:7070/health
# {"status":"ok","tenant":"dev","version":"0.1.0-SNAPSHOT","modules":["demo"],"db":"ok"}
```

Ist die DB nicht erreichbar, antwortet `/health` mit 503 und `"db":"down"`.

## Mandant wählen: `YB_TENANT`

`YB_TENANT` enthält den Pfad zur `tenant.json` des Mandanten. Ohne die Variable gilt `tenants/dev/tenant.json`.

```sh
YB_TENANT=tenants/dev/tenant.json java -jar app/target/app.jar
```

Ist die Datei ungültig, etwa durch ein unbekanntes Feld, einen falschen Slug oder ein doppeltes Modul, beendet sich der Prozess mit Exit-Code 1 und einer Zeile auf stderr.

Secrets stehen nie in `tenant.json`, nur in Env-Variablen: `YB_DB_MIGRATOR_PASSWORD`, `YB_DB_KERNEL_PASSWORD` und `YB_DB_MODULE_SECRET` (mindestens 32 Zeichen, daraus entstehen die Passwörter der Modul-Rollen). Fehlt eine oder ist das Secret zu kurz, bricht der Start mit Exit-Code 1 ab.

Nach dem Umstieg von `yb_app` auf `yb_kernel` muss die Dev-DB neu aufgesetzt werden: `docker compose -f compose.dev.yml down -v`, dann `up -d`.
