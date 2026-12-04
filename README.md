# yb-java

Java-Neubau von YourBrand: ein schlanker Kernel, der pro Mandant in einer eigenen JVM läuft und später Module per `ServiceLoader` lädt.

## Voraussetzungen

- JDK 25 (ein vollständiges JDK mit `javac`, keine reine JRE)
- Maven 3.9+

## Bauen

```sh
mvn verify
```

## Starten

```sh
java -jar app/target/app.jar
```

## Health prüfen

```sh
curl localhost:7070/health
# {"status":"ok","tenant":"dev","version":"0.1.0-SNAPSHOT"}
```

## Mandant wählen: `YB_TENANT`

`YB_TENANT` enthält den Pfad zur `tenant.json` des Mandanten. Ohne die Variable gilt `tenants/dev/tenant.json`.

```sh
YB_TENANT=tenants/dev/tenant.json java -jar app/target/app.jar
```

Ist die Datei ungültig, etwa durch ein unbekanntes Feld, einen falschen Slug oder ein doppeltes Modul, beendet sich der Prozess mit Exit-Code 1 und einer Zeile auf stderr.

Secrets stehen nie in `tenant.json`, nur in Env-Variablen.
