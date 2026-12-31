package pl.skidam.automodpack_core.client;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.screen.SourceAvailability;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * What Modrinth and CurseForge know about one session's files: where to download them, their project pages, and which
 * jars neither lists. One lookup serves the review and the download, and a file it never asked about answers from the
 * saved platform records.
 */
final class SourceLookup {
	private final PlatformCache cache;
	private final FetchManager.Lookups lookups;
	private volatile FetchManager running;

	SourceLookup(PlatformCache cache) {
		this(cache, FetchManager.Lookups.production());
	}

	SourceLookup(PlatformCache cache, FetchManager.Lookups lookups) {
		this.cache = cache;
		this.lookups = lookups;
	}

	/** Asks about every file {@code target}'s pack can install and waits for the answer; a lookup covering all of them is reused. */
	void lookUp(SelectedModpackTarget target) throws InterruptedException {
		List<FetchManager.FetchData> wanted = target == null || target.completeTarget().list == null ? List.of()
				: questions(target.completeTarget().list, target.document()::expectedSha512);
		if (!wanted.isEmpty()) {
			settle(wanted);
			return;
		}
		FetchManager lookup;
		synchronized (this) {
			if (running != null && running.isCancelled()) running = null;
			lookup = running;
		}
		if (lookup != null) lookup.fetch();
	}

	/**
	 * The settled lookup that covers {@code items}: the running one when it asked about all of them, a new one otherwise.
	 * Every download waits for it, so files a platform lists always come from there and their authors keep the download.
	 */
	FetchManager settledFor(Collection<ModpackContentItem> items) throws InterruptedException {
		return settledFor(items, sha1 -> null);
	}

	FetchManager settledFor(Collection<ModpackContentItem> items, Function<String, String> expectedSha512)
			throws InterruptedException {
		return settle(questions(items, expectedSha512));
	}

	private FetchManager settle(List<FetchManager.FetchData> wanted) throws InterruptedException {
		FetchManager lookup;
		synchronized (this) {
			FetchManager current = running;
			if (current == null || current.isCancelled()
					|| !wanted.stream().allMatch(item -> current.tracks(item.sha1()))) {
				if (current != null) current.cancel();
				lookup = begin(wanted);
			} else {
				lookup = current;
			}
		}
		if (lookup.totalFiles() > 0) lookup.fetch();
		return lookup;
	}

	/** Waits for a running lookup, bounded by the platforms' own HTTP timeouts. A cancelled one aborts: it is no settled miss. */
	void await() throws InterruptedException {
		FetchManager lookup = running;
		if (lookup != null && (!lookup.isComplete() || lookup.isCancelled())) lookup.fetch();
	}

	/** Stops an unfinished lookup, so a cancelled or closing session leaves no network work behind. */
	void cancel() {
		FetchManager lookup = running;
		if (lookup != null && !lookup.isComplete()) lookup.cancel();
	}

	private FetchManager begin(List<FetchManager.FetchData> wanted) {
		FetchManager lookup = new FetchManager(wanted, cache, lookups);
		lookup.fetchAsync();
		running = lookup;
		return lookup;
	}

	private static List<FetchManager.FetchData> questions(
			Collection<ModpackContentItem> items,
			Function<String, String> expectedSha512) {
		Map<String, FetchManager.FetchData> unique = new LinkedHashMap<>();
		for (var item : items) {
			if (!ModpackContentType.needsPlatformLookup(item.file) || item.sha1 == null || item.sha1.isBlank()) {
				continue;
			}
			unique.putIfAbsent(
					item.sha1,
					new FetchManager.FetchData(
							item.file, item.sha1, item.murmur, ModpackContentType.platformProjectKind(item.file),
							expectedSha512.apply(item.sha1)));
		}
		return new ArrayList<>(unique.values());
	}

	SourceAvailability availability() {
		FetchManager lookup = running;
		if (lookup == null) return new SourceAvailability(0, 0, true, false);
		return new SourceAvailability(
				lookup.totalFiles(), lookup.resolvedFiles(), lookup.isComplete(), lookup.isCancelled());
	}

	/** Platforms the lookup could not reach; empty when no lookup ran or both answered. */
	Set<DownloadSource.Provider> unreachable() {
		FetchManager lookup = running;
		return lookup == null ? Set.of() : lookup.unreachableProviders();
	}

	/** The project pages of every file {@code target}'s pack can install, by its path. */
	ChangeSet.ReferenceProvider pagesOf(SelectedModpackTarget target) {
		FetchManager lookup = running;
		if (lookup == null || target == null) return (location, path) -> List.of();
		Map<String, String> hashes = new HashMap<>();
		for (var item : target.completeTarget().list) {
			if (item.sha1 != null && !item.sha1.isBlank()) hashes.putIfAbsent(item.file, item.sha1);
		}
		return (location, path) -> {
			String sha1 = hashes.get(path);
			return sha1 == null ? List.of() : lookup.mainPageUrlsFor(sha1);
		};
	}

	/** The project pages of every file {@code prepared} changes; a file it deletes keeps the page of the one that goes. */
	ChangeSet.ReferenceProvider pagesOf(ApplyPlan.PlannedUpdate prepared) {
		FetchManager lookup = running;
		if (lookup == null) return (location, path) -> List.of();
		Map<FileKey, List<String>> pages = new HashMap<>();
		for (FileEdit edit : prepared.plan().files()) {
			if (!edit.hasWork() || edit.landed()) continue;
			FileKey file = new FileKey(edit.root(), edit.relativePath());
			String sha1 = edit.expectedHash();
			if (edit.after() == null) {
				FileState original = prepared.originalFiles().get(file);
				sha1 = original == null ? null : original.sha1();
			}
			List<String> urls = sha1 == null ? List.of() : lookup.mainPageUrlsFor(sha1);
			if (!urls.isEmpty()) pages.put(file, urls);
		}
		return (location, path) -> {
			try {
				return pages.getOrDefault(new FileKey(Root.valueOf(location), path), List.of());
			} catch (IllegalArgumentException e) {
				return List.of();
			}
		};
	}

	/** The selected jars no platform lists, downloadable or not; empty while the lookup has not settled. */
	List<String> unlistedJars(SelectedModpackTarget target) {
		FetchManager lookup = running;
		if (target == null || target.flatTarget().list == null
				|| lookup != null && (!lookup.isComplete() || lookup.isCancelled())) {
			return List.of();
		}
		return unlisted(target.flatTarget().list, item -> item.file, item -> item.sha1);
	}

	/** How many jars {@code plan} would write that no platform lists. The generated bundle only repacks jars of the pack, so it is none. */
	int unlistedJars(UpdatePlan plan) {
		return unlisted(
				plan.files()
						.stream()
						.filter(
								edit -> edit.after() != null && edit.hasWork() && !edit.landed()
										&& !edit.generatedCopy())
						.toList(),
				FileEdit::relativePath, FileEdit::expectedHash).size();
	}

	private <T> List<String> unlisted(Collection<T> rows, Function<T, String> path, Function<T, String> sha1) {
		List<T> jars = rows.stream().filter(row -> JarUtils.hasJarExtension(path.apply(row))).toList();
		Set<String> hashes = new LinkedHashSet<>();
		for (T jar : jars) {
			if (sha1.apply(jar) != null && !sha1.apply(jar).isBlank()) hashes.add(sha1.apply(jar));
		}
		Map<String, PlatformCache.Record> records = hashes.isEmpty() ? Map.of() : cache.getAll(hashes);
		FetchManager lookup = running;
		List<String> unlisted = new ArrayList<>();
		for (T jar : jars) {
			String hash = sha1.apply(jar);
			boolean known = hashes.contains(hash);
			PlatformCache.Record record = known ? records.get(hash.toLowerCase(Locale.ROOT)) : null;
			boolean tracked = known && lookup != null && lookup.tracks(hash);
			boolean modrinthListed = tracked ? lookup.listedOn(hash, DownloadSource.Provider.MODRINTH)
					: record != null && record.modrinth() != null;
			boolean curseForgeListed = tracked ? lookup.listedOn(hash, DownloadSource.Provider.CURSEFORGE)
					: record != null && record.curseforge() != null;
			if (!modrinthListed && !curseForgeListed) unlisted.add(path.apply(jar));
		}
		return List.copyOf(unlisted);
	}

	/** The project each of these files belongs to, from the saved records; a file without one is left out. */
	Map<String, String> projectsOf(Set<String> hashes) {
		Map<String, String> projects = new HashMap<>();
		cache.getAll(hashes).forEach((hash, record) -> {
			String page = record.modrinth() == null ? null : record.modrinth().mainPageUrl();
			if (page == null || page.isBlank()) {
				page = record.curseforge() == null ? null : record.curseforge().projectPageUrl();
			}
			if (page != null && !page.isBlank()) projects.put(hash, page);
		});
		return projects;
	}
}
