package pl.skidam.automodpack_core.platforms;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.HttpClientPool;

/** Asks one bulk platform endpoint about a whole set of hashes, in cap-sized partitions issued together on the shared network pool, a lone partition asked inline. */
final class PlatformBatches {
	private static final Logger LOGGER = LogManager.getLogger(PlatformBatches.class);

	/**
	 * Hashes per request. Neither bulk endpoint publishes a size cap: both only declare a 400 for a request they reject,
	 * so this is a tripwire far past any real pack. Packs run a few hundred mods, so one or two partitions stay well
	 * inside Modrinth's 300 requests per minute per IP. A rejected partition is logged and fails the round instead of
	 * emptying it.
	 */
	private static final int MAX_HASHES_PER_REQUEST = 256;

	private PlatformBatches() {}

	/** Every cap-sized partition answered at once. Null means the platform could not be asked: one failed partition fails the round. */
	static <E, T> List<T> ask(String platform, List<E> items, Function<List<E>, List<T>> round) {
		return ask(platform, items, MAX_HASHES_PER_REQUEST, round);
	}

	/** Same parallel partition fan-out with a caller-chosen batch size. */
	static <E, T> List<T> ask(String platform, List<E> items, int batchSize, Function<List<E>, List<T>> round) {
		if (items == null || items.isEmpty()) return List.of();

		List<List<E>> partitions = new ArrayList<>();
		for (int start = 0; start < items.size(); start += batchSize) {
			partitions.add(List.copyOf(items.subList(start, Math.min(items.size(), start + batchSize))));
		}
		List<T> hits = new ArrayList<>();
		int failed = 0;
		if (partitions.size() == 1) {
			List<T> answered = askOne(platform, partitions.get(0), round);
			if (answered != null) return answered;
			failed = 1;
		} else {
			List<CompletableFuture<List<T>>> asked = partitions.stream()
					.map(
							partition -> CompletableFuture
									.supplyAsync(() -> askOne(platform, partition, round), DownloadClient.NET_EXECUTOR))
					.toList();
			for (CompletableFuture<List<T>> answer : asked) {
				List<T> answered = answer.join();
				if (answered == null) failed++;
				else hits.addAll(answered);
			}
		}
		if (failed == 0) return hits;
		LOGGER.warn(
				"{} could not answer {} of {} batches over {} hashes; the round counts as not asked", platform, failed,
				partitions.size(), items.size());
		return null;
	}

	/** One partition on this thread; a body that throws instead of answering is a platform that could not be asked, never an empty answer. */
	private static <E, T> List<T> askOne(String platform, List<E> partition, Function<List<E>, List<T>> round) {
		try {
			return round.apply(partition);
		} catch (RuntimeException e) {
			LOGGER.warn("{} could not answer {} of them", platform, partition.size(), e);
			return null;
		}
	}

	/** A platform answer's body as JSON. Old Minecraft versions (before 1.17.1) ship a Gson without the static parser. */
	@SuppressWarnings("deprecation")
	static JsonElement json(HttpClientPool.Response response) {
		return new JsonParser().parse(new String(response.body(), StandardCharsets.UTF_8));
	}
}
