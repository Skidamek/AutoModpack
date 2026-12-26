package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.util.Locale;

/** A status answer that settles one request. Both download engines build it from {@link #of}, the one status table. */
public final class HttpStatusException extends IOException {
	public enum Verdict {
		/** 404, 410: the source does not serve this object or document. */
		MISSING,
		/** 401: the credential was refused. */
		UNAUTHORIZED,
		/** 416 to a ranged request, or a 2xx whose Content-Range does not start at the stored partial: delete that partial and restart. */
		STALE_RANGE,
		/** 429, 503: the source asked to wait; retry on the same lane after Retry-After. */
		THROTTLED,
		/** Every other status: worth another attempt on a fresh lane. */
		TRANSIENT;

		/** Retrying the same source cannot change the answer. */
		public boolean finalForSource() {
			return this == MISSING || this == UNAUTHORIZED || this == STALE_RANGE;
		}
	}

	private final int status;
	private final Verdict verdict;
	private final long retryAfterMillis;
	private final boolean secretWithheld;

	private HttpStatusException(int status, Verdict verdict, long retryAfterMillis, String message,
			boolean secretWithheld) {
		super(message);
		this.status = status;
		this.verdict = verdict;
		this.retryAfterMillis = retryAfterMillis;
		this.secretWithheld = secretWithheld;
	}

	/** The status table. {@code rangeSent}: the request carried a Range header. {@code retryAfterMillis}: negative when the answer had none. */
	public static HttpStatusException of(int status, boolean rangeSent, long retryAfterMillis) {
		Verdict verdict = switch (status) {
			case 401 -> Verdict.UNAUTHORIZED;
			case 404, 410 -> Verdict.MISSING;
			case 416 -> rangeSent ? Verdict.STALE_RANGE : Verdict.TRANSIENT;
			case 429, 503 -> Verdict.THROTTLED;
			default -> Verdict.TRANSIENT;
		};
		long wait = verdict == Verdict.THROTTLED ? retryAfterMillis : -1;
		return new HttpStatusException(
				status, verdict, wait, "HTTP " + status + " (" + verdict.name().toLowerCase(Locale.ROOT) + ")"
						+ (wait > 0 ? "; Retry-After " + wait + " ms" : ""),
				false);
	}

	/**
	 * A 401 to a request sent without the session's download secret, because the lane could not bind to the origin's
	 * identity: the server requires a secret AutoModpack will only send to a verified server.
	 */
	public static HttpStatusException secretWithheld() {
		return new HttpStatusException(
				401, Verdict.UNAUTHORIZED, -1,
				"The server requires the download secret, but AutoModpack did not send it because this connection's TLS certificate is not trusted for the server and the signed head does not name it",
				true);
	}

	/** A 2xx answer that does not resume at the stored partial's end. */
	public static HttpStatusException staleResume(int status) {
		return new HttpStatusException(
				status, Verdict.STALE_RANGE, -1, "HTTP " + status + " does not resume at the stored partial", false);
	}

	/** The verdict of {@code error} itself, or null when it is not a status answer. */
	public static Verdict verdictOf(Throwable error) {
		return error instanceof HttpStatusException status ? status.verdict : null;
	}

	/** Whether the server turned down the download secret it was sent, or missed one it never issued. */
	public boolean isRefused() {
		return verdict == Verdict.UNAUTHORIZED && !secretWithheld;
	}

	/** Whether this is the 401 of {@link #secretWithheld()}: the player's client refused to send the secret, not the server. */
	public boolean isSecretWithheld() {
		return secretWithheld;
	}

	public int status() {
		return status;
	}

	public Verdict verdict() {
		return verdict;
	}

	/** Milliseconds to wait before the retry; negative unless the verdict is THROTTLED and the source sent a value. */
	public long retryAfterMillis() {
		return retryAfterMillis;
	}
}
