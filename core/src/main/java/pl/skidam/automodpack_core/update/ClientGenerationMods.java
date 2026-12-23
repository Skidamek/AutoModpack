package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.update.ClientGenerationDiff.normalize;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.loader.GeneratedBundle;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientGenerationDiff.ModCensus;
import pl.skidam.automodpack_core.update.ClientGenerationDiff.ObjectCensus;
import pl.skidam.automodpack_core.update.ClientGenerationDiff.Result;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The target-jar half of an observation ({@link ClientGenerationDiff}), filled once acquisition made the target's bytes
 * available: which jars need live copies, and which nested jars must be copied out.
 */
public final class ClientGenerationMods {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationMods.class);
	// Receipt, 482 ATM10 jars inspected with a warm file cache: Linux 12 cpus 1 worker 880-1080 ms, 2 workers 460-480 ms,
	// 4 workers 280-320 ms, 8 workers 270-280 ms, 12 workers ~330 ms; Windows 11 NTFS 6 cpus 1 worker 2.2-3.5 s, 4 workers
	// 0.66-0.69 s, 8 workers 0.65-0.73 s. Past eight only contention grows.
	private static final int MAX_INSPECT_WORKERS = 8;

	private ClientGenerationMods() {}

	public static Result afterAcquisition(ClientStorage storage, Result observed, ModpackLoaderService loader)
			throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		Objects.requireNonNull(loader, "loader");
		FileCache cache = storage.identity().files;
		if (observed.target() == null) return observed;
		Set<String> unresolved = observed.objects().unresolved();
		Set<String> verified = new TreeSet<>();
		for (String hash : unresolved) {
			var item = observed.objects().items().get(normalize(hash));
			if (item != null && FileIntegrity.matchesNamed(storage.objectFile(hash), item.size, hash, cache)) {
				verified.add(hash);
			}
		}
		if (verified.size() != unresolved.size()) {
			throw new IOException(
					"Verified selected-target objects are still missing after acquisition: "
							+ (unresolved.size() - verified.size()));
		}
		ObjectCensus objects = observed.objects().verified(verified);
		ActiveModInspection activeMods = inspectActiveMods(storage, observed.targetItems(), objects, loader);
		List<UpdatePlanner.NestedCandidate> nestedCandidates = inspectNestedCopies(
				storage, activeMods.targetMods(), activeMods.packRoots(), observed.mods().standardRoots(),
				observed.previousCopies(), activeMods.forceCopyServices(), loader, observed.owed());
		ModCensus mods = new ModCensus(
				activeMods.forceCopyServices(), activeMods.targetMods(), observed.mods().standardRoots(),
				observed.mods().standardMods(), nestedCandidates);
		return observed.toBuilder().objects(objects).mods(mods).build();
	}

	private record ActiveModInspection(
			Set<String> forceCopyServices,
			List<UpdatePlan.ModInfo> targetMods,
			List<NestedConflicts.PackRoot> packRoots) {}

	private record ActiveModEntry(
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			String relative,
			Path source,
			JarFacts cached) {}

	private static ActiveModInspection inspectActiveMods(
			ClientStorage storage,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			ObjectCensus objects,
			ModpackLoaderService loader) throws InterruptedIOException {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		Set<String> requiredServices = loader.forceCopyServices();
		boolean checkServices = requiredServices != null && !requiredServices.isEmpty();
		boolean collectPackRoots = loader.discoversNestedConflicts();
		List<ActiveModEntry> entries = new ArrayList<>();
		for (var item : targetItems.values()
				.stream()
				.filter(value -> ModpackPathPolicy.isActiveCanonicalMod(LogicalPath.normalize(value.file)))
				.sorted(Comparator.comparing(value -> value.file))
				.toList()) {
			String hash = normalize(item.sha1);
			if (!objects.present().contains(hash)) continue;
			Path source = storage.objectFile(item.sha1);
			entries.add(
					new ActiveModEntry(
							item, LogicalPath.normalize(item.file), source,
							modCache.getCachedFactsOrNull(item.sha1, source)));
		}
		List<ActiveModEntry> missed = entries.stream().filter(entry -> entry.cached() == null).toList();
		Map<String, JarFacts> inspectedMisses = new HashMap<>();
		if (!missed.isEmpty()) {
			List<JarFacts> inspected = BoundedFanOut.map(
					"AutoModpackModInspect", Math.min(MAX_INSPECT_WORKERS, Runtime.getRuntime().availableProcessors()),
					missed, entry -> {
						try {
							return modCache.inspect(entry.source(), entry.item().sha1, cache);
						} catch (IOException e) {
							LOGGER.error("Failed to inspect mod metadata for path: {}", entry.source(), e);
							return null;
						}
					});
			for (int i = 0; i < missed.size(); i++) {
				if (inspected.get(i) != null) inspectedMisses.put(missed.get(i).relative(), inspected.get(i));
			}
		}
		Set<String> forceCopyPaths = new TreeSet<>();
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		List<NestedConflicts.PackRoot> packRoots = new ArrayList<>();
		for (ActiveModEntry entry : entries) {
			JarFacts inspection = entry.cached() != null ? entry.cached() : inspectedMisses.get(entry.relative());
			if (inspection == null) continue;
			if (checkServices && inspection.providesAny(requiredServices)) forceCopyPaths.add(entry.relative());
			if (!inspection.hasMetadata()) continue;
			mods.add(
					new UpdatePlan.ModInfo(
							entry.relative(), entry.item().sha1, entry.item().size, inspection.version(),
							inspection.ids(), inspection.deps()));
			if (collectPackRoots && !ModpackPathPolicy.isSelfMod(inspection.ids())) {
				packRoots.add(new NestedConflicts.PackRoot(entry.relative(), inspection));
			}
		}
		return new ActiveModInspection(Set.copyOf(forceCopyPaths), mods, packRoots);
	}

	private static List<UpdatePlanner.NestedCandidate> inspectNestedCopies(
			ClientStorage storage,
			List<UpdatePlan.ModInfo> targetMods,
			List<NestedConflicts.PackRoot> packRoots,
			List<NestedConflicts.StandardRoot> standardRoots,
			List<UpdatePlan.NestedCopy> previousCopies,
			Set<String> forceCopyPaths,
			ModpackLoaderService loader,
			OwedFiles owed) throws IOException {
		FileCache cache = storage.identity().files;
		if (!loader.discoversNestedConflicts()) return List.of();
		Set<String> packRootIds = new HashSet<>();
		for (UpdatePlan.ModInfo mod : targetMods) {
			if (!ModpackPathPolicy.isSelfMod(mod.ids())) packRootIds.addAll(mod.ids());
		}
		List<GeneratedBundle.Item> items = new ArrayList<>();
		Set<NestedConflicts.Collider> colliders = new LinkedHashSet<>();
		Set<String> previouslyCopiedPaths = previousCopies.stream()
				.map(UpdatePlan.NestedCopy::relativePath)
				.collect(Collectors.toSet());
		for (NestedConflicts.Candidate candidate : NestedConflicts
				.detect(packRoots, standardRoots, packRootIds, previouslyCopiedPaths, forceCopyPaths)) {
			JarUtils.validateStreamedJar(candidate.source().open());
			items.add(new GeneratedBundle.Item(candidate.entryName(), candidate.source()));
			colliders.addAll(candidate.colliders());
		}
		if (items.isEmpty()) return List.of();
		Path staging = Files.createTempFile(storage.stagingDirectory(), "bundle-", ".jar");
		String hash;
		long size;
		try {
			var digest = HashUtils.newSha1Digest();
			try (var out = new DigestOutputStream(Files.newOutputStream(staging), digest)) {
				GeneratedBundle.generate(items, out);
			}
			hash = HexFormat.of().formatHex(digest.digest());
			size = Files.size(staging);
			Path storeFile = storage.objectFile(hash);
			ClientObjectStore.leaseForPlan(storage, Set.of(hash));
			if (!FileIntegrity.matchesNamed(storeFile, size, hash, cache)) {
				VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request.of(
								staging, storeFile, size, hash, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
								.cache(cache));
			}
		} finally {
			Files.deleteIfExists(staging);
		}
		String relativePath = ModpackPathPolicy.generatedBundlePath();
		Path liveBundle = owed.file(UpdatePlan.Root.GAME_DIR, relativePath);
		if (liveBundle != null && Files.exists(liveBundle, LinkOption.NOFOLLOW_LINKS)
				&& !isGeneratedBundle(liveBundle, relativePath, hash, previousCopies, cache)) {
			LOGGER.warn(
					"A foreign file occupies the reserved generated-bundle path {}; this plan installs no generated dependency copies",
					relativePath);
			return List.of();
		}
		return List
				.of(new UpdatePlanner.NestedCandidate(new UpdatePlan.NestedCopy(relativePath, hash, size), colliders));
	}

	private static boolean isGeneratedBundle(
			Path liveBundle,
			String relativePath,
			String bundleHash,
			List<UpdatePlan.NestedCopy> previousCopies,
			FileCache cache) throws IOException {
		if (!Files.isRegularFile(liveBundle, LinkOption.NOFOLLOW_LINKS)) return false;
		String observed = cache.getOrComputeHash(liveBundle);
		if (observed.equalsIgnoreCase(bundleHash)) return true;
		for (UpdatePlan.NestedCopy previous : previousCopies) {
			if (previous.relativePath().equalsIgnoreCase(relativePath) && previous.sha1().equalsIgnoreCase(observed)) {
				return true;
			}
		}
		return false;
	}
}
