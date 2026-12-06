package yb.ports.security;

/** Ergebnis von {@link ContentFilter#check}: {@code list} ist der Name der treffenden Liste, bei {@code OK} null. */
public record Verdict(Kind kind, String list) {

    public enum Kind { OK, FLAG, BLOCK }

    public static final Verdict OK = new Verdict(Kind.OK, null);
}
