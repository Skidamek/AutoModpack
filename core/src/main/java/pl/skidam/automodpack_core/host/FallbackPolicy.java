package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.Availability;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * What {@code fallback-downloads = false} keeps off this host. {@code omitted} holds every object players get from a
 * platform or that its author withdrew, {@code withdrawn} the pack paths of the latter, and {@code unverified} the
 * objects nobody could answer for because {@code unreachable} platforms did not reply.
 */
record FallbackPolicy(Set<String> omitted, Set<String> withdrawn, Set<String> unverified, List<String> unreachable) {
	private static final Logger LOGGER = LogManager.getLogger(FallbackPolicy.class);

	static final FallbackPolicy SERVE_ALL = new FallbackPolicy(Set.of(), Set.of(), Set.of(), List.of());

	static FallbackPolicy resolve(GenerationHosting hosting, PlatformSourceLookup platforms) throws IOException {
		List<PlatformSourceLookup.Query> queries = HttpExporter.platformQueries(hosting);
		if (queries.isEmpty()) return SERVE_ALL;
		PlatformSourceLookup.Availabilities answers = ask(platforms, queries);
		Set<String> omitted = new HashSet<>();
		Set<String> unverified = new HashSet<>();
		for (PlatformSourceLookup.Query query : queries) {
			Availability availability = answers.bySha1().get(query.sha1());
			if (availability == null) {
				unverified.add(query.sha1());
			} else if (availability != Availability.UNLISTED) {
				omitted.add(query.sha1());
			}
		}
		Set<String> withdrawn = new TreeSet<>();
		for (GroupManifest.Group group : hosting.catalogue().manifest().groups().values()) {
			for (Map.Entry<String, GroupManifest.GroupFile> file : group.files().entrySet()) {
				if (!ModpackContentType.needsPlatformLookup(file.getKey())) continue;
				Availability availability = answers.bySha1().get(HashUtils.normalizeSha1(file.getValue().sha1()));
				if (availability == Availability.WITHDRAWN) withdrawn.add(file.getKey());
				else if (availability == Availability.BROWSER) {
					LOGGER.warn(
							"Players will download {} in their browser: its CurseForge author does not let programs download it",
							file.getKey());
				} else if (availability == Availability.UNLISTED) {
					LOGGER.info("Not on Modrinth or CurseForge, so this host sends it: {}", file.getKey());
				}
			}
		}
		LOGGER.info(
				"fallback-downloads is false, so {} Modrinth and CurseForge files stay off this host", omitted.size());
		return new FallbackPolicy(
				omitted, withdrawn, unverified, answers.unreachable().stream().map(Enum::name).sorted().toList());
	}

	private static PlatformSourceLookup.Availabilities ask(
			PlatformSourceLookup platforms,
			List<PlatformSourceLookup.Query> queries) {
		try {
			return platforms.availability(queries);
		} catch (RuntimeException e) {
			LOGGER.warn("Modrinth and CurseForge could not be asked", e);
			return new PlatformSourceLookup.Availabilities(Map.of(), Set.of(DownloadSource.Provider.values()));
		}
	}

	Set<String> withheld() {
		Set<String> withheld = new HashSet<>(omitted);
		withheld.addAll(unverified);
		return withheld;
	}

	/** Why this pack cannot be offered whole, or null when it can. */
	String problem() {
		if (!withdrawn.isEmpty()) {
			return "their authors took these files off CurseForge, so fallback-downloads = false keeps this host from sending them. Remove or replace them: "
					+ String.join(", ", withdrawn);
		}
		if (unverified.isEmpty()) return null;
		return "fallback-downloads is false and " + String.join(" and ", unreachable)
				+ " could not be reached to check " + unverified.size() + " of this pack's files";
	}
}
