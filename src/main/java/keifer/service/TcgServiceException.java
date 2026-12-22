package keifer.service;

import org.springframework.http.HttpStatus;

/**
 * A price or a card that could not be looked up.
 *
 * Carries the status the caller should be told, because these fail in ways that want different
 * answers: TCGCSV being unreachable reads as a bad gateway, the catalogue still loading as service
 * unavailable, and a card that does not exist as a bad request.
 */
public class TcgServiceException extends RuntimeException {

    private final HttpStatus status;

    public TcgServiceException(HttpStatus status, String message) {
        this(status, message, null);
    }

    public TcgServiceException(HttpStatus status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }

}
