package yb.kernel.http;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Begrenzt den Request-Body jedes Requests auf {@code http.maxRequestBytes}, auch wenn Javalins globales
 * {@code maxRequestSize} wegen einer Upload-Route größer ist, und auch bei chunked. Upload-Routen heben das Limit
 * für ihren Request an ({@link Limit#max}). Legt außerdem die vertrauenswürdigen Proxys für {@link Http#clientIp} ab.
 */
final class BodyLimitFilter implements Filter {

    /** Zufällige Schlüssel, damit ein Modul die Attribute nicht per {@code ctx.attribute(...)} überschreiben kann. */
    static final String LIMIT = "yb.bodyLimit." + UUID.randomUUID();
    static final String PROXIES = "yb.trustedProxies." + UUID.randomUUID();

    /** Zähler und Grenze eines Requests. Ein Request läuft in einem Thread, kein Locking nötig. */
    static final class Limit {
        long max;
        long read;
        /** Gesetzt, sobald mehr gelesen wurde als erlaubt. Ein Handler kann das Abbrechen nicht verschlucken. */
        boolean exceeded;

        Limit(long max) {
            this.max = max;
        }
    }

    private final long maxRequestBytes;
    private final TrustedProxies proxies;

    BodyLimitFilter(long maxRequestBytes, TrustedProxies proxies) {
        this.maxRequestBytes = maxRequestBytes;
        this.proxies = proxies;
    }

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain) throws IOException, ServletException {
        if (!(req instanceof HttpServletRequest http)) {
            chain.doFilter(req, res);
            return;
        }
        Limit limit = new Limit(maxRequestBytes);
        http.setAttribute(LIMIT, limit);
        http.setAttribute(PROXIES, proxies);
        chain.doFilter(new HttpServletRequestWrapper(http) {
            private ServletInputStream stream;

            @Override
            public ServletInputStream getInputStream() throws IOException {
                if (stream == null) {
                    stream = new Limited(super.getInputStream(), limit);
                }
                return stream;
            }

            @Override
            public BufferedReader getReader() throws IOException {
                Charset cs = StandardCharsets.UTF_8;
                try {
                    String enc = getCharacterEncoding();
                    if (enc != null) {
                        cs = Charset.forName(enc);
                    }
                } catch (IllegalArgumentException e) {
                    // unbekannte Kodierung: UTF-8
                }
                return new BufferedReader(new InputStreamReader(getInputStream(), cs));
            }
        }, res);
    }

    static final class Limited extends ServletInputStream {
        private final ServletInputStream in;
        private final Limit limit;

        Limited(ServletInputStream in, Limit limit) {
            this.in = in;
            this.limit = limit;
        }

        private void count(long n) {
            limit.read += n;
            if (limit.read > limit.max) {
                limit.exceeded = true;
                throw new ApiError(413, "http.too_large");
            }
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        @Override
        public boolean isFinished() {
            return in.isFinished();
        }

        @Override
        public boolean isReady() {
            return in.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            in.setReadListener(listener);
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }
}
