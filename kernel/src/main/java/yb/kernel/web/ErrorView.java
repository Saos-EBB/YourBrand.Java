package yb.kernel.web;

/** Model der Fehlerseite {@code kernel/error.jte}. {@code logId} ist nur bei 500 gesetzt. */
public record ErrorView(int status, String title, String logId) {
}
