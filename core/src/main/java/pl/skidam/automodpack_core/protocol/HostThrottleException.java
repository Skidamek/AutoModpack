package pl.skidam.automodpack_core.protocol;

import java.io.IOException;

/**
 * A throttled host's answer (503, 429): framed and consumed, so only this take failed. Retry-After is in milliseconds
 * when the provider sent a seconds-form value, negative when it did not; the retry ladder waits it out.
 */
public class HostThrottleException extends IOException {
	private final long retryAfterMillis;

	public HostThrottleException(int status, long retryAfterMillis) {
		super("HTTP " + status + " throttled" + (retryAfterMillis > 0 ? "; Retry-After " + retryAfterMillis + " ms" : ""));
		this.retryAfterMillis = retryAfterMillis;
	}

	public long retryAfterMillis() {
		return retryAfterMillis;
	}
}
