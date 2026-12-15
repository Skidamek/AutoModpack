package pl.skidam.automodpack_core.protocol;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/** One DoH resolver transport: sends the wire query for a name to one endpoint and parses its TXT answer into an attempt. */
@FunctionalInterface
public interface DohQuery {
	CompletableFuture<DnsPinResolver.Attempt> query(
			String resolver,
			String name,
			Duration deadline,
			HttpClientPool.CancelHandle cancel);

	/** The production HTTPS DoH transport. */
	static DohQuery http() {
		return DnsPinResolver::queryHttp;
	}
}
