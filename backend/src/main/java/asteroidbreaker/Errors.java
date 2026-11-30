package asteroidbreaker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Every error leaves as {"error": "...", "code": "..."}; Spring's own error body never reaches the client. */
@RestControllerAdvice
class Errors {
    private static final Logger log = LoggerFactory.getLogger(Errors.class);
    private final Metrics metrics;

    Errors(Metrics metrics) {
        this.metrics = metrics;
    }

    /** An error the routes report on purpose. */
    static final class Failure extends RuntimeException {
        final int status;
        final String code;
        /** Seconds for a Retry-After header; 0 sends none (a 503 always gets one, see retryable). */
        final int retryAfter;

        Failure(int status, String message) {
            this(status, message, null, 0);
        }

        Failure(int status, String message, String code) {
            this(status, message, code, 0);
        }

        Failure(int status, String message, String code, int retryAfter) {
            super(message, null, false, false);
            this.status = status;
            this.code = code;
            this.retryAfter = retryAfter;
        }
    }

    @ExceptionHandler(Failure.class)
    ResponseEntity<String> failure(Failure e) {
        var body = Json.obj("error", e.getMessage());
        if (e.code != null) body.put("code", e.code);
        ResponseEntity<String> response = retryable(Json.entity(e.status, body), e.status);
        if (e.retryAfter <= 0 || e.status == 503) return response;
        return ResponseEntity.status(e.status).headers(response.getHeaders()).header("Retry-After", String.valueOf(e.retryAfter)).body(response.getBody());
    }

    /** Express answers a known path with the wrong method as an unknown route. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<String> wrongMethod() {
        return Json.entity(404, Json.obj("error", "Not found."));
    }

    /** The database did not answer in time or refused the connection: a short, honest 503 instead of a hung request. */
    @ExceptionHandler({CannotCreateTransactionException.class, DataAccessResourceFailureException.class, TransientDataAccessException.class})
    ResponseEntity<String> databaseUnavailable(Exception e) {
        metrics.error();
        log.warn("Database unavailable: {}", e.getClass().getSimpleName());
        return retryable(Json.entity(503, Json.obj("error", "The database is not available right now. Try again shortly.", "code", "db_unavailable")), 503);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<String> other(Exception e) {
        if (e instanceof ErrorResponse response) {
            int status = response.getStatusCode().value();
            HttpStatus known = HttpStatus.resolve(status);
            return Json.entity(status, Json.obj("error", status == 404 ? "Not found." : known == null ? "Request failed." : known.getReasonPhrase()));
        }
        metrics.error();
        String requestId = MDC.get(RequestLog.MDC_KEY);
        log.error("Request failed.", e);
        return Json.entity(500, Json.obj("error", "Internal server error.", "requestId", requestId));
    }

    private static ResponseEntity<String> retryable(ResponseEntity<String> response, int status) {
        if (status != 503) return response;
        return ResponseEntity.status(status).headers(response.getHeaders()).header("Retry-After", "5").body(response.getBody());
    }
}
