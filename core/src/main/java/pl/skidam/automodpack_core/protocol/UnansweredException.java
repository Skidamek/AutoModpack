package pl.skidam.automodpack_core.protocol;

import java.io.IOException;

/**
 * The lane ended before this request's response began, and not because of this request: nothing of it arrived and
 * nothing is known to be wrong with it. {@link LanePool} sends it again on another lane, so no caller ever sees this.
 */
final class UnansweredException extends IOException {
	UnansweredException(String message, Throwable cause) {
		super(message, cause);
	}
}
