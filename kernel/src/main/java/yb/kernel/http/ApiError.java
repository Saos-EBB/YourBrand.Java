package yb.kernel.http;

import java.util.regex.Pattern;

/**
 * Der einzige Weg, aus einem Handler einen Fehler zu melden. Der Kernel macht daraus eine
 * {@code application/problem+json}-Antwort. Den Fehler-Body baut nie ein Modul selbst.
 */
public final class ApiError extends RuntimeException {

    static final Pattern CODE = Pattern.compile("^[a-z][a-z0-9_.]{2,60}$");

    private final int status;
    private final String code;

    /** {@code status} 400–599, {@code code} wie {@code demo.not_found} (Regex {@code ^[a-z][a-z0-9_.]{2,60}$}). */
    public ApiError(int status, String code) {
        super(code, null, false, false);
        if (status < 400 || status > 599) {
            throw new IllegalArgumentException("ApiError: Status muss zwischen 400 und 599 liegen, ist " + status);
        }
        if (code == null || !CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("ApiError: Code muss auf " + CODE.pattern() + " passen");
        }
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
