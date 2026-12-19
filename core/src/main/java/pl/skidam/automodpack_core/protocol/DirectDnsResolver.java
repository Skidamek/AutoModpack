package pl.skidam.automodpack_core.protocol;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import pl.skidam.automodpack_core.net.IpLiteral;
import pl.skidam.automodpack_core.utils.Threads;

/**
 * Direct-hostname resolution outside the shared transfer pool. IP literals bypass DNS; concurrent lookups for one
 * host share one resolver task on a dedicated daemon executor. Java 17 cannot interrupt getaddrinfo, so deadline
 * expiry abandons the resolver task instead of pretending to cancel it. Resolution is single-shot because the JVM
 * caches negative DNS answers for 10 s by default, so short in-process retries only hit the negative cache.
 */
final class DirectDnsResolver {
	private static final ConcurrentHashMap<String, CompletableFuture<InetAddress>> IN_FLIGHT = new ConcurrentHashMap<>();
	private static final ExecutorService RESOLVER = Executors.newCachedThreadPool(Threads.daemon("automodpack-dns-%d"));

	private DirectDnsResolver() {}

	static CompletableFuture<InetAddress> resolve(String host, Deadline deadline) {
		byte[] literal = IpLiteral.parse(host);
		if (literal != null) {
			try {
				return CompletableFuture.completedFuture(InetAddress.getByAddress(literal));
			} catch (UnknownHostException impossible) {
				return CompletableFuture.failedFuture(impossible);
			}
		}
		if (deadline.expired()) {
			return CompletableFuture
					.failedFuture(NetworkTimeoutException.expired(NetworkTimeoutException.Phase.DNS, host, deadline));
		}
		CompletableFuture<InetAddress> lookup = IN_FLIGHT.computeIfAbsent(host, key -> {
			CompletableFuture<InetAddress> created = new CompletableFuture<>();
			RESOLVER.execute(() -> {
				try {
					created.complete(InetAddress.getByName(key));
				} catch (Throwable failure) {
					created.completeExceptionally(failure);
				} finally {
					IN_FLIGHT.remove(key, created);
				}
			});
			return created;
		});
		return NetworkDeadlines.within(lookup, deadline, NetworkTimeoutException.Phase.DNS, host, null);
	}
}
