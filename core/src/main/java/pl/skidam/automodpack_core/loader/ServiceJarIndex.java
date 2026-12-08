package pl.skidam.automodpack_core.loader;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Per-jar early-service facts, derived once per jar from a single zip read and cached for the JVM's
 * life (jar content is immutable for the run) - shared by every loader generation's {@code
 * EarlyServiceLayer}, which passes in its own known and replayed service sets. Without this each
 * layer re-derived the same booleans and impl lists from its own archive read, ~10 reads per
 * early-service jar per boot. The service scan is scoped to the services the running loader version
 * actually handles, so a legacy or removed SPI that loader version never runs cannot make an
 * otherwise hostable jar look unhostable.
 *
 * <p>
 * Reads the central directory through {@link ZipFile} instead of an NIO {@code ZipFileSystem}: cold
 * boot opens these jars before any mod runs, and zipfs builds a per-jar inode tree we never need.
 */
public final class ServiceJarIndex {
	private static final Logger LOGGER = LogManager.getLogger(ServiceJarIndex.class);

	private ServiceJarIndex() {}

	/**
	 * What one jar read answered: the known services the jar declares, the impl class names of the
	 * services the calling generation replays, and the caller's own extra facts. A jar that could not
	 * be opened answers empty with a {@code null} extra - callers treat that as their falsy default.
	 */
	public record Facts<T>(Set<String> services, Map<String, List<String>> serviceImpls, T extra) {

		/** The impl class names of a replayed service, or empty when the jar does not declare it. */
		public List<String> implsOf(String serviceFile) {
			return serviceImpls.getOrDefault(serviceFile, List.of());
		}
	}

	/** Reads generation-specific facts (a standalone-mod probe, say) from the same open archive. */
	@FunctionalInterface
	public interface ExtraFacts<T> {
		T read(ZipFile zip) throws IOException;
	}

	private static final Map<Path, Facts<?>> FACTS = new ConcurrentHashMap<>();
	private static final Facts<Void> EMPTY_FACTS = new Facts<>(Set.of(), Map.of(), null);

	/**
	 * Seeds a jar known from {@link ModFileCache} to ship zero loader services so {@link #facts} never opens its zip
	 * on boot. Jars that do declare services are still opened on demand to read their implementation class names.
	 */
	public static void seedKnownServices(Path jar, Set<String> services) {
		if (jar != null && services != null && services.isEmpty()) FACTS.putIfAbsent(canonical(jar), EMPTY_FACTS);
	}

	public static Facts<Void> facts(Path jar, Set<String> knownServices, List<String> replayedServices) {
		return facts(jar, knownServices, replayedServices, zip -> null);
	}

	@SuppressWarnings("unchecked")
	public static <T> Facts<T> facts(
			Path jar,
			Set<String> knownServices,
			List<String> replayedServices,
			ExtraFacts<T> extraFacts) {
		// One generation runs per JVM, so every caller passes the same sets and the shared cache stays coherent.
		return (Facts<T>) FACTS
				.computeIfAbsent(canonical(jar), path -> inspect(path, knownServices, replayedServices, extraFacts));
	}

	public static Path canonical(Path jar) {
		return jar.toAbsolutePath().normalize();
	}

	private static <T> Facts<T> inspect(
			Path jar,
			Set<String> knownServices,
			List<String> replayedServices,
			ExtraFacts<T> extraFacts) {
		Set<String> services = Set.of();
		Map<String, List<String>> impls = new HashMap<>();
		T extra = null;
		try (ZipFile zip = new ZipFile(jar.toFile(), StandardCharsets.UTF_8)) {
			services = FileInspection.getServices(zip, knownServices);
			if (!services.isEmpty()) {
				for (String service : replayedServices) {
					if (zip.getEntry(FileInspection.entryName(service)) != null) {
						impls.put(service, readImplementations(zip, service));
					}
				}
				extra = extraFacts.read(zip);
			}
		} catch (Exception e) {
			LOGGER.warn("[AutoModpack] Could not inspect {}; not handling it in place", jar.getFileName(), e);
		}
		return new Facts<>(services, Map.copyOf(impls), extra);
	}

	/** Reads standard Java service-provider declarations from the open archive. */
	private static List<String> readImplementations(ZipFile zip, String serviceFile) {
		ZipEntry entry = zip.getEntry(FileInspection.entryName(serviceFile));
		if (entry == null) return List.of();
		List<String> implementations = new ArrayList<>();
		try (BufferedReader reader = new BufferedReader(
				new InputStreamReader(zip.getInputStream(entry), StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				int comment = line.indexOf('#');
				if (comment >= 0) line = line.substring(0, comment);
				line = line.trim();
				if (!line.isEmpty()) implementations.add(line);
			}
		} catch (Exception e) {
			LOGGER.error("[AutoModpack] Failed to read {}", serviceFile, e);
		}
		return List.copyOf(implementations);
	}
}
