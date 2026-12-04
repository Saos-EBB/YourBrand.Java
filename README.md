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
   cp .env.example .env    # dann die drei Passwörter in .env setzen
   ```
2. DB starten (legt beim ersten Start die Rollen `yb_migrator` und `yb_app` an):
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

Secrets stehen nie in `tenant.json`, nur in Env-Variablen: `YB_DB_MIGRATOR_PASSWORD` und `YB_DB_APP_PASSWORD`. Fehlt eine, bricht der Start mit Exit-Code 1 ab.
