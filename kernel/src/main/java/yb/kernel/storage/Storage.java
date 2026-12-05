package yb.kernel.storage;

import java.io.InputStream;

/**
 * Ablage für Dateien (Blobs), gebunden an ein Modul: Der Key beginnt immer mit dem Modulnamen.
 * Key-Regel: {@code ^[a-z][a-z0-9_]*}{@code /[A-Za-z0-9._/-]{1,200}$}, ohne {@code ..}, ohne {@code //}, nicht mit
 * {@code /} am Ende. Ein ungültiger Key ist eine {@link IllegalArgumentException}.
 */
public interface Storage {

    /**
     * Schreibt genau {@code size} Bytes aus {@code in} unter {@code key}, ersetzt einen vorhandenen Inhalt atomar.
     * Der Aufrufer schließt {@code in} selbst. Liefert der Stream mehr als {@code size} Bytes, gibt es
     * {@code ApiError(413, "storage.too_large")}, weniger {@code ApiError(400, "storage.size_mismatch")}. In beiden
     * Fällen bleibt nichts zurück. {@code contentType} darf nicht leer sein, wird aber nicht gespeichert, solange
     * die Implementierung keine Metadaten kennt (lokale Platte).
     */
    void put(String key, InputStream in, long size, String contentType);

    /** Öffnet den Inhalt. Der Aufrufer schließt den Stream. Fehlt der Key: {@code ApiError(404, "storage.not_found")}. */
    InputStream get(String key);

    boolean exists(String key);

    /** Löscht den Key. Fehlt er, passiert nichts (idempotent). */
    void delete(String key);
}
