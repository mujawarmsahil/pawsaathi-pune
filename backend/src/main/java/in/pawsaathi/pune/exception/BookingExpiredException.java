package in.pawsaathi.pune.exception;

/**
 * Thrown when an actor tries to act on a booking whose deadline has passed. It is a 409 like any
 * ConflictException, but it is thrown only after the expiry has been written, so the service marks
 * it noRollbackFor to keep that expiry committed.
 */
public class BookingExpiredException extends ConflictException {
    public BookingExpiredException(String message) {
        super(message);
    }
}
