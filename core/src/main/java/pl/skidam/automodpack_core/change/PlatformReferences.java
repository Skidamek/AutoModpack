package pl.skidam.automodpack_core.change;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import pl.skidam.automodpack_core.platforms.CurseForgeAPI;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.storage.ModpackContentType;

/**
 * Resolves Modrinth and CurseForge project pages for file digests from the shared platform cache.
 *
 * <p>
 * Pages attach for the state a row writes: when any occurrence of a path carries an after-hash, only
 * after-hash pages attach, so an edited replacement jar without a platform hit never inherits the
 * original jar's badges; before-hash pages attach only to rows with no after-hash (removed/preserved).
 * </p>
 */
public final class PlatformReferences {
	private PlatformReferences() {}

	public static ChangeSet withCachedReferences(ChangeSet changes, PlatformCache cache) {
		Objects.requireNonNull(changes, "change set");
		Objects.requireNonNull(cache, "platform cache");
		Set<String> hashes = new LinkedHashSet<>();
		for (ChangeSet.Change change : changes.changes()) {
			for (ChangeSet.Occurrence occurrence : change.occurrences()) {
				if (occurrence.beforeHash() != null) hashes.add(occurrence.beforeHash());
				if (occurrence.afterHash() != null) hashes.add(occurrence.afterHash());
			}
		}
		if (hashes.isEmpty()) return changes;
		Map<String, List<String>> pagesBySha1 = cachedPagesBySha1(cache, hashes);
		if (pagesBySha1.isEmpty()) return changes;
		Map<String, List<String>> referencesByPath = new LinkedHashMap<>();
		for (ChangeSet.Change change : changes.changes()) {
			boolean writesAfterState = change.occurrences()
					.stream()
					.anyMatch(occurrence -> occurrence.afterHash() != null);
			Set<String> references = new LinkedHashSet<>();
			for (ChangeSet.Occurrence occurrence : change.occurrences()) {
				List<String> pages = pagesBySha1
						.get(writesAfterState ? occurrence.afterHash() : occurrence.beforeHash());
				if (pages != null) references.addAll(pages);
			}
			if (!references.isEmpty()) referencesByPath.put(change.logicalPath(), List.copyOf(references));
		}
		if (referencesByPath.isEmpty()) return changes;
		return changes.withReferences((location, path) -> referencesByPath.getOrDefault(path, List.of()));
	}

	/** Whether a mod or pack file has no project page yet; its platforms may only not have been asked about it. */
	public static boolean missingPages(Collection<ChangeSet> changes) {
		return !filesWithoutPage(changes).isEmpty();
	}

	/**
	 * Asks Modrinth and CurseForge about every mod and pack file without a page and caches what they answer, for
	 * {@link #withCachedReferences}. {@code murmurs} gives CurseForge's fingerprint of a sha1, or null without the bytes.
	 *
	 * @return whether both answered, so a file still without a page really has none
	 */
	public static boolean lookUpMissingPages(
			Collection<ChangeSet> changes,
			PlatformCache cache,
			UnaryOperator<String> murmurs,
			FetchManager.Lookups lookups) throws InterruptedException {
		List<FetchManager.FetchData> wanted = new ArrayList<>();
		filesWithoutPage(changes).forEach(
				(sha1, path) -> wanted.add(
						new FetchManager.FetchData(
								path, sha1, murmurs.apply(sha1), ModpackContentType.platformProjectKind(path))));
		if (wanted.isEmpty()) return true;
		FetchManager manager = new FetchManager(wanted, cache, lookups);
		manager.fetch();
		return manager.unreachableProviders().isEmpty();
	}

	/** The path of each publishable file without a page, by the hash its row writes, or removes. */
	private static Map<String, String> filesWithoutPage(Collection<ChangeSet> changes) {
		Map<String, String> files = new LinkedHashMap<>();
		for (ChangeSet set : changes) {
			for (ChangeSet.Change change : set.changes()) {
				if (!ModpackContentType.isPublishable(change.logicalPath())) continue;
				if (change.occurrences().stream().anyMatch(occurrence -> !occurrence.references().isEmpty())) continue;
				for (ChangeSet.Occurrence occurrence : change.occurrences()) {
					String sha1 = occurrence.afterHash() != null ? occurrence.afterHash() : occurrence.beforeHash();
					if (sha1 != null) files.putIfAbsent(sha1, change.logicalPath());
				}
			}
		}
		return files;
	}

	private static Map<String, List<String>> cachedPagesBySha1(PlatformCache cache, Collection<String> sha1s) {
		Map<String, List<String>> pages = new LinkedHashMap<>();
		Map<String, PlatformCache.Record> records = cache.getAll(sha1s);
		for (String sha1 : sha1s) {
			List<String> found = pagesOf(records.get(sha1));
			if (!found.isEmpty()) pages.put(sha1.toLowerCase(Locale.ROOT), found);
		}
		return pages;
	}

	private static List<String> pagesOf(PlatformCache.Record record) {
		if (record == null) return List.of();
		List<String> pages = new ArrayList<>();
		if (record.modrinth() != null && isPresent(record.modrinth().mainPageUrl())) {
			pages.add(record.modrinth().mainPageUrl());
		}
		if (record.curseforge() != null && isPresent(record.curseforge().projectPageUrl())
				&& !CurseForgeAPI.isPlaceholderProjectPage(record.curseforge().projectPageUrl())) {
			pages.add(record.curseforge().projectPageUrl());
		}
		return List.copyOf(pages);
	}

	private static boolean isPresent(String url) {
		return url != null && !url.isBlank();
	}
}
