package yb.kernel.module;

/** Module passen nicht zusammen oder ein Modul ließ sich nicht starten. */
public class ModuleException extends RuntimeException {

    public ModuleException(String message) {
        super(message);
    }

    public ModuleException(String message, Throwable cause) {
        super(message, cause);
    }
}
