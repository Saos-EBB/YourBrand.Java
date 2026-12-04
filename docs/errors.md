# Fehler

## 2026-12-04 — Maven findet kein javac
**Symptom:** `java -version` zeigt 25, trotzdem gibt es weder `javac` noch `javap`. `mvn -v` nennt die Runtime `/usr/lib/jvm/java-25-openjdk`.
**Ursache:** Auf Fedora ist nur `java-25-openjdk-headless` installiert, also eine JRE ohne Compiler. Maven nutzt diese JRE.
**Fix:** `sudo dnf install java-25-openjdk-devel` (am 2026-12-04 erledigt). Danach braucht es kein `JAVA_HOME` mehr.
