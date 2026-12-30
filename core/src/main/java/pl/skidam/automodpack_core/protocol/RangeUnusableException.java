package pl.skidam.automodpack_core.protocol;

import java.io.IOException;

/**
 * The host answered a ranged request with something no slice can be written from: the whole object, or a range cut from
 * a compressed representation. Asking it for another range cannot change that, while a whole download still works.
 */
public class RangeUnusableException extends IOException {
	private RangeUnusableException(String message) {
		super(message);
	}

	/** A 200 to a ranged request, which RFC 9110 §14.2 allows any server to send. */
	public static RangeUnusableException ignored(String path) {
		return new RangeUnusableException("The server ignores Range requests; it answered the full body for " + path);
	}

	/** A range of the coded bytes (RFC 9110 §14.1.2), although the request accepted only identity. */
	public static RangeUnusableException coded(String path, String coding) {
		return new RangeUnusableException(
				"The range of " + path + " is coded " + coding + ", so its offsets count compressed bytes");
	}
}
