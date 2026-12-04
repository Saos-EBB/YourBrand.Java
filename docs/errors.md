# Fehler

## 2026-12-04 — Maven findet kein javac
**Symptom:** `java -version` zeigt 25, trotzdem gibt es weder `javac` noch `javap`. `mvn -v` nennt die Runtime `/usr/lib/jvm/java-25-openjdk`.
**Ursache:** Auf Fedora ist nur `java-25-openjdk-headless` installiert, also eine JRE ohne Compiler. Maven nutzt diese JRE.
**Fix:** Für den Build `JAVA_HOME=~/.local/opt/jdk-25.0.5.1+2` setzen. Dauerhaft: `java-25-openjdk-devel` installieren oder `JAVA_HOME` in der Shell-Konfiguration setzen.
