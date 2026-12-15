package pl.skidam.automodpack_core.launchers;

/**
 * Whether a launcher meta server knows a component version, and the session seam every planning path consults. A
 * directory memoizes definitive answers, coalesces concurrent lookups of one key, and never caches an outage as a
 * permanent miss so recovery works on the next attempt.
 */
@FunctionalInterface
public interface LauncherVersionDirectory {
	sealed interface Availability permits Known, Unknown, Unavailable {}

	/** The meta server serves this component version. */
	record Known() implements Availability {}

	/** The meta server definitively does not serve this component version. */
	record Unknown() implements Availability {}

	/** The meta server could not answer (timeout, outage, cancellation); fail closed and retry later. */
	record Unavailable() implements Availability {}

	Known KNOWN = new Known();
	Unknown UNKNOWN = new Unknown();
	Unavailable UNAVAILABLE = new Unavailable();

	Availability lookup(String componentUid, String version);

	/** Aborts in-flight lookups for a cancelled or closed session. */
	default void cancel() {}
}
