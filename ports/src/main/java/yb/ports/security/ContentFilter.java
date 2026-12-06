package yb.ports.security;

/** Wortfilter des Moduls security. Normalisiert Text und Listen gleich, Treffer nur auf ganze Wörter. */
public interface ContentFilter {

    /** {@code null} oder leer ergibt {@link Verdict#OK}. Eine {@code block}-Liste gewinnt vor einer {@code flag}-Liste. */
    Verdict check(String text);
}
