package asteroidbreaker;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * One log line per request: method, path, status, duration. Nothing else is written: no query string, headers,
 * body, token or address. Every request also gets an id, which is in the X-Request-Id header and in the log lines
 * (and the error body) of an unexpected failure.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RequestLog extends OncePerRequestFilter {
    static final String MDC_KEY = "requestId";
    private static final Logger log = LoggerFactory.getLogger(RequestLog.class);
    private final Metrics metrics;

    RequestLog(Metrics metrics) {
        this.metrics = metrics;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String id = Crypto.randomHex(6);
        MDC.put(MDC_KEY, id);
        response.setHeader("X-Request-Id", id);
        long started = System.nanoTime();
        boolean failed = true;
        try {
            chain.doFilter(request, response);
            failed = false;
        } finally {
            long nanos = System.nanoTime() - started;
            int status = failed ? 500 : response.getStatus();
            metrics.request(status, nanos);
            log.info("request method={} path={} status={} ms={}", request.getMethod(), safePath(request.getRequestURI()), status,
                String.format(Locale.ROOT, "%.1f", nanos / 1e6));
            MDC.remove(MDC_KEY);
        }
    }

    /** The path as sent (still percent-encoded), cut short, with anything unusual replaced so it cannot forge a log line. */
    static String safePath(String uri) {
        if (uri == null) return "-";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < uri.length() && i < 120; i++) {
            char c = uri.charAt(i);
            boolean plain = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "/-_.~%".indexOf(c) >= 0;
            out.append(plain ? c : '?');
        }
        return out.toString();
    }
}
