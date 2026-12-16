package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.CandidateSource;
import pl.skidam.automodpack_core.modpack.candidate.ExcludedCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.candidate.PathRuleSet;
import pl.skidam.automodpack_core.modpack.candidate.StableSourceSnapshotter;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.platforms.PlatformSideVerdicts;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

public final class ModpackCandidateScanner {
	private static final Logger LOGGER = LogManager.getLogger(ModpackCandidateScanner.class);
	private static final String SERVER_DATA_DIRECTORY = StoragePaths.AUTOMODPACK_DIR.toString();

	private final StableSourceSnapshotter sourceSnapshotter = new StableSourceSnapshotter();
	private final PlatformSideVerdicts sideVerdicts;

	public ModpackCandidateScanner() {
		this(null);
	}

	/** The platform side stage is a collaborator, so the scanner holds it; without one it asks no platform anything. */
	public ModpackCandidateScanner(PlatformSideVerdicts sideVerdicts) {
		this.sideVerdicts = sideVerdicts;
	}

	/**
	 * The one declaration check: a set that declares no groups ships nothing, and an unnamed or undeclared entry cannot become a manifest. The executor calls it before touching disk; {@link #scan} calls it for
	 * every other caller.
	 */
	public static void validateDeclarations(ServerConfigJsons.ModpackFields modpack) throws CandidateBuildException {
		if (modpack == null || modpack.groups == null || modpack.groups.isEmpty()) {
			throw new CandidateBuildException(
					"server.toml declares no [groups.*] tables, so the pack would ship nothing; declare at least [groups.main] or run '/automodpack groups import <folder>'");
		}
		if (modpack.categories != null) {
			for (var categoryEntry : modpack.categories.entrySet()) {
				try {
					GroupManifestValidator.requireIdentifier(categoryEntry.getKey());
				} catch (IllegalArgumentException e) {
					throw new CandidateBuildException("Invalid category ID: " + categoryEntry.getKey(), e);
				}
				if (categoryEntry.getValue() == null) {
					throw new CandidateBuildException("Category '" + categoryEntry.getKey() + "' has no declaration");
				}
			}
		}
		for (var entry : modpack.groups.entrySet()) {
			try {
				GroupManifestValidator.requireIdentifier(entry.getKey());
			} catch (IllegalArgumentException e) {
				throw new CandidateBuildException("Invalid group ID: " + entry.getKey(), e);
			}
			if (entry.getValue() == null) {
				throw new CandidateBuildException("Group '" + entry.getKey() + "' has no declaration");
			}
		}
	}

	public ModpackCandidate scan(Request request) throws CandidateBuildException {
		Objects.requireNonNull(request);
		ServerConfigJsons.ModpackFields modpack = request.modpack();
		validateDeclarations(modpack);
		Map<String, ModpackJsons.CompleteModpackContentFields.CategoryFields> categories = modpack.categories == null
				? Map.of()
				: modpack.categories;
		Map<String, GroupRules> rulesByGroup = new LinkedHashMap<>();
		ServerSideModExclusion packExclusion = ServerSideModExclusion.orDefault(modpack.autoExcludeServerSideMods);
		for (var entry : modpack.groups.entrySet()) {
			rulesByGroup.put(entry.getKey(), compileRules(entry.getKey(), modpack, entry.getValue()));
		}

		List<ExcludedCandidate> ruleExclusions = new ArrayList<>();
		Map<String, SourcePair> sources = new TreeMap<>();
		for (var entry : modpack.groups.entrySet()) {
			String groupId = entry.getKey();
			GroupRules groupRules = rulesByGroup.get(groupId);
			Path groupDirectory = request.groupRoot().resolve(groupId).normalize();
			if (!groupDirectory.startsWith(request.groupRoot().toAbsolutePath().normalize())) {
				throw new CandidateBuildException("Group directory escapes host-modpack: " + groupId);
			}
			for (var file : walk(
					groupDirectory, logicalDirectory -> recordGroupTreeExclusion(
							groupRules, groupId, groupDirectory, logicalDirectory, ruleExclusions))
					.entrySet()) {
				// The group directory is included in full; exclude is the only way to leave content out of it.
				PathRuleSet.Decision excluded = groupRules.excluded(file.getKey());
				if (excluded.matched()) {
					ruleExclusions.add(
							new ExcludedCandidate(
									new CandidateSource(
											groupId, file.getKey(), CandidateSource.SourceKind.GROUP_DIRECTORY,
											file.getValue(), null),
									ExcludedCandidate.Reason.EXCLUDED_BY_RULE,
									"excluded by " + excluded.decisiveRule()));
					continue;
				}
				CandidateSource source = new CandidateSource(
						groupId, file.getKey(), CandidateSource.SourceKind.GROUP_DIRECTORY, file.getValue(), null);
				sources.computeIfAbsent(
						sourceKey(groupId, file.getKey()), ignored -> new SourcePair()).explicit = source;
			}
		}

		List<GroupRules> synchronizedGroups = rulesByGroup.values()
				.stream()
				.filter(rules -> !rules.fromServer().isEmpty())
				.toList();
		if (!synchronizedGroups.isEmpty()) {
			Set<String> scanRoots = new TreeSet<>();
			for (GroupRules rules : synchronizedGroups) scanRoots.addAll(rules.fromServer().safeScanRoots());
			Set<String> minimalRoots = minimalScanRoots(scanRoots);
			Map<String, List<String>> groupsByScanRoot = indexGroupsByScanRoot(minimalRoots, rulesByGroup);
			for (String scanRoot : minimalRoots) {
				Path root = (scanRoot.isEmpty() ? request.serverRoot() : request.serverRoot().resolve(scanRoot))
						.normalize();
				if (!root.startsWith(request.serverRoot())) {
					throw new CandidateBuildException("Synchronized scan root escapes server root: " + scanRoot);
				}
				List<GroupRules> rootGroups = groupsByScanRoot.get(scanRoot).stream().map(rulesByGroup::get).toList();
				Path serverRoot = request.serverRoot();
				for (var file : walk(
						root, serverRoot,
						logicalDirectory -> prunesSynced(logicalDirectory, rootGroups, serverRoot, ruleExclusions))
						.entrySet()) {
					for (String groupId : groupsByScanRoot.get(scanRoot)) {
						GroupRules groupRules = rulesByGroup.get(groupId);
						PathRuleSet.Decision included = groupRules.synced(file.getKey());
						if (!included.matched()) continue;
						PathRuleSet.Decision excluded = groupRules.excluded(file.getKey());
						if (excluded.matched()) {
							ruleExclusions.add(
									new ExcludedCandidate(
											new CandidateSource(
													groupId, file.getKey(), CandidateSource.SourceKind.SYNCED_ROOT,
													file.getValue(), included.decisiveRule()),
											ExcludedCandidate.Reason.EXCLUDED_BY_RULE,
											"excluded by " + excluded.decisiveRule()));
							continue;
						}
						CandidateSource source = new CandidateSource(
								groupId, file.getKey(), CandidateSource.SourceKind.SYNCED_ROOT, file.getValue(),
								included.decisiveRule());
						SourcePair pair = sources
								.computeIfAbsent(sourceKey(groupId, file.getKey()), ignored -> new SourcePair());
						if (pair.synced != null && !pair.synced.sourcePath().equals(source.sourcePath())) {
							throw new CandidateBuildException(
									"Multiple synchronized sources resolve to group '" + groupId + "' path '"
											+ file.getKey() + "'");
						}
						pair.synced = source;
					}
				}
			}
		}

		List<CompletableFuture<PathResult>> futures = new ArrayList<>();
		try {
			for (SourcePair pair : sources.values()) {
				futures.add(CompletableFuture.supplyAsync(() -> {
					try {
						return process(
								pair, rulesByGroup.get(pair.groupId()),
								exclusionMode(modpack.groups.get(pair.groupId()), packExclusion), request);
					} catch (CandidateBuildException e) {
						throw new CompletionException(e);
					}
				}, request.executor()));
			}
		} catch (RejectedExecutionException e) {
			CandidateBuildException submissionFailure = new CandidateBuildException(
					"Failed to submit candidate task", e);
			List<PathResult> completed = new ArrayList<>();
			CandidateBuildException taskFailure = drain(futures, completed);
			cleanup(completed, submissionFailure);
			if (taskFailure != null) submissionFailure.addSuppressed(taskFailure);
			throw submissionFailure;
		}

		List<PathResult> results = new ArrayList<>();
		CandidateBuildException taskFailure = drain(futures, results);
		if (taskFailure != null) {
			cleanup(results, taskFailure);
			throw taskFailure;
		}
		results.sort(
				Comparator.comparing(result -> result.selected == null ? result.sourceForOrdering() : result.selected));
		applyPlatformSideVerdicts(results, request);

		Map<String, Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields>> filesByGroup = new TreeMap<>();
		for (String groupId : modpack.groups.keySet()) filesByGroup.put(groupId, new TreeMap<>());
		Map<String, StagedObject> objects = new TreeMap<>();
		List<ExcludedCandidate> exclusions = new ArrayList<>(ruleExclusions);
		try {
			for (PathResult result : results) {
				exclusions.addAll(result.exclusions);
				if (result.selected == null || result.file == null) continue;
				GroupManifest.GroupFile file = result.file;
				filesByGroup.get(result.selected.groupId())
						.put(
								result.selected.logicalPath(),
								GroupManifest.publishedFile(result.selected.logicalPath(), file));
				if (result.object != null) {
					StagedObject redundant = objects.putIfAbsent(file.sha1().toLowerCase(Locale.ROOT), result.object);
					if (redundant != null) result.object.delete();
				}
			}

			ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
			fields.modpackId = request.modpackId();
			fields.modpackName = request.modpackName();
			fields.automodpackVersion = request.automodpackVersion();
			fields.loader = request.loader();
			fields.loaderVersion = request.loaderVersion();
			fields.mcVersion = request.mcVersion();
			fields.categories = new LinkedHashMap<>(categories);
			Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groupFields = new LinkedHashMap<>();
			for (var entry : modpack.groups.entrySet()) {
				ServerConfigJsons.GroupDeclaration declaration = entry.getValue();
				ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
				group.name = declaration.name;
				group.description = declaration.description;
				group.category = declaration.category;
				group.selection = declaration.selection;
				group.requires = sortedSet(declaration.requires);
				group.conflicts = sortedSet(declaration.conflicts);
				group.compatiblePlatforms = sortedSet(declaration.compatiblePlatforms);
				group.files = filesByGroup.get(entry.getKey());
				groupFields.put(entry.getKey(), group);
			}
			fields.groups = groupFields;
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> allPackFiles = new TreeMap<>();
			for (var groupFiles : filesByGroup.values()) allPackFiles.putAll(groupFiles);
			auditEditableRules(modpack.editable, allPackFiles, null);
			for (var entry : modpack.groups.entrySet()) {
				auditEditableRules(entry.getValue().editable, filesByGroup.get(entry.getKey()), entry.getKey());
			}
			GroupManifest manifest = GroupManifestValidator.validateForPublish(fields);
			return new ModpackCandidate(manifest, new TreeMap<>(objects), exclusions);
		} catch (Exception e) {
			cleanup(results, e);
			if (e instanceof CandidateBuildException candidateBuildException) throw candidateBuildException;
			throw new CandidateBuildException("Failed to construct candidate", e);
		}
	}

	private PathResult process(SourcePair pair, GroupRules rules, ServerSideModExclusion exclusion, Request request)
			throws CandidateBuildException {
		List<ExcludedCandidate> exclusions = new ArrayList<>();
		CandidateSource candidate = pair.explicit != null ? pair.explicit : pair.synced;
		CandidateSource selected = null;
		GroupManifest.GroupFile file = null;
		StagedObject object = null;
		StableSourceSnapshotter.Snapshot snapshot = null;
		if (candidate != null) {
			snapshot = sourceSnapshotter.snapshot(
					candidate, exclusion.dropsJarMetadata(), request.stagingDirectory(), request.fileCache(),
					request.modFileCache(), request.objectStoreDirectory(), request.materializeMissingObjects());
			if (snapshot.exclusion() != null) {
				exclusions.add(excluded(candidate, snapshot.exclusion()));
			} else if (ownedByInstalledPack(candidate, snapshot, request)) {
				deleteStaged(snapshot.object(), candidate);
				exclusions.add(
						new ExcludedCandidate(
								candidate, ExcludedCandidate.Reason.INSTALLED_PACK_FILE,
								"belongs to a modpack installed on this instance"));
			} else if (snapshot.file() != null) {
				selected = candidate;
				file = snapshot.file();
				object = snapshot.object();
			}
		}
		if (selected != null && file != null) {
			PathRuleSet.Decision editable = rules.editable(selected.logicalPath());
			file = new GroupManifest.GroupFile(file.size(), editable.matched(), file.sha1(), file.murmur());
		}
		return new PathResult(
				selected, file, object, exclusions, pair.explicit != null ? pair.explicit : pair.synced,
				snapshot == null ? null : snapshot.facts(),
				file != null && HashUtils.isSha1(file.sha1()) ? HashUtils.normalizeSha1(file.sha1()) : null, exclusion);
	}

	/** A file the host placed in a group folder is the host's choice; only a synced file can be an installed pack's leftover. */
	private static boolean ownedByInstalledPack(
			CandidateSource candidate,
			StableSourceSnapshotter.Snapshot snapshot,
			Request request) {
		if (snapshot.file() == null || candidate.kind() != CandidateSource.SourceKind.SYNCED_ROOT) return false;
		return request.packOwnedFiles().owns(candidate.logicalPath(), snapshot.file().sha1());
	}

	private static void deleteStaged(StagedObject object, CandidateSource source) {
		if (object == null) return;
		try {
			object.delete();
		} catch (IOException e) {
			LOGGER.error("Could not delete the staged object of {}", source.logicalPath(), e);
		}
	}

	/**
	 * A publish drops the jars the platforms say clients cannot run; a preview only reports them, so what a generate would
	 * publish is read from the report instead of from a second network round that may answer differently tomorrow.
	 */
	private void applyPlatformSideVerdicts(List<PathResult> results, Request request) {
		if (sideVerdicts == null) return;
		Set<String> askable = new LinkedHashSet<>();
		for (PathResult result : results) {
			if (!result.exclusionMode.asksPlatforms()) continue;
			JarFacts facts = result.facts;
			if (result.file == null || result.normalizedSha1 == null || facts == null || !facts.mod()) continue;
			// A jar the loader would kick clients without (a Forge jar without a client-optional displayTest) stays whatever the platform says.
			if (!facts.clientMayBeAbsent()) continue;
			if (facts.environment() == ModEnvironment.CLIENT || facts.environment() == ModEnvironment.SERVER) continue;
			askable.add(result.normalizedSha1);
		}
		if (askable.isEmpty()) return;
		Map<String, String> environments = sideVerdicts.modrinthEnvironments(askable);
		Set<Integer> dropped = new TreeSet<>();
		for (int i = 0; i < results.size(); i++) {
			PathResult result = results.get(i);
			if (result.exclusionMode.dropsModrinthEnvironment(environments.get(result.normalizedSha1))) dropped.add(i);
		}
		for (boolean spared = true; spared;) {
			Set<String> required = new HashSet<>();
			for (int i = 0; i < results.size(); i++) {
				PathResult result = results.get(i);
				if (result.file != null && result.facts != null && !dropped.contains(i)) {
					required.addAll(result.facts.deps());
				}
			}
			spared = dropped.removeIf(i -> !Collections.disjoint(results.get(i).facts.ids(), required));
		}
		boolean applied = request.applyPlatformExclusions();
		for (int i : dropped) {
			PathResult result = results.get(i);
			String reason = "modrinth environment " + environments.get(result.normalizedSha1);
			List<ExcludedCandidate> exclusions = new ArrayList<>(result.exclusions);
			exclusions.add(new ExcludedCandidate(result.selected, ExcludedCandidate.Reason.SERVER_SIDE_MOD, reason));
			if (applied) {
				if (result.object != null) {
					try {
						result.object.delete();
					} catch (IOException e) {
						LOGGER.error(
								"Could not delete the staged object of the platform-excluded {}",
								result.selected.logicalPath(), e);
					}
				}
				results.set(
						i,
						new PathResult(
								null, null, null, exclusions, result.sourceForOrdering, result.facts, null,
								result.exclusionMode));
			} else {
				results.set(
						i,
						new PathResult(
								result.selected, result.file, result.object, exclusions, result.sourceForOrdering,
								result.facts, result.normalizedSha1, result.exclusionMode));
			}
		}
	}

	private static ServerSideModExclusion exclusionMode(
			ServerConfigJsons.GroupDeclaration declaration,
			ServerSideModExclusion packDefault) {
		return declaration != null && declaration.autoExcludeServerSideMods != null
				? declaration.autoExcludeServerSideMods
				: packDefault;
	}

	private static GroupRules compileRules(
			String groupId,
			ServerConfigJsons.ModpackFields modpack,
			ServerConfigJsons.GroupDeclaration declaration) throws CandidateBuildException {
		List<String> fromServer = declaration.fromServer == null ? List.of() : List.copyOf(declaration.fromServer);
		List<String> exclude = mergeRules(modpack.exclude, declaration.exclude);
		PathRuleSet fromServerRules = compileRuleSet(fromServer, groupId, "from-server");
		PathRuleSet excludeRules = compileRuleSet(exclude, groupId, "exclude");
		PathRuleSet editableRules = compileRuleSet(
				mergeRules(modpack.editable, declaration.editable), groupId, "editable");
		return new GroupRules(
				groupId, fromServerRules, excludeRules, editableRules, RulePaths.of(fromServer), RulePaths.of(exclude));
	}

	private static List<String> mergeRules(Set<String> packRules, Set<String> groupRules) {
		List<String> merged = new ArrayList<>();
		if (packRules != null) merged.addAll(packRules);
		if (groupRules != null) merged.addAll(groupRules);
		return merged;
	}

	/** Warns about editable rules that match no pack files, and about rules matching active mods, which load from the standard mods folder instead of the projection. */
	private static void auditEditableRules(
			Iterable<String> rules,
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files,
			String groupId) {
		if (rules == null) return;
		String prefix = groupId == null ? "pack-wide " : "";
		String suffix = groupId == null ? "" : " in group '" + groupId + "'";
		for (String rule : rules) {
			if (rule == null || rule.startsWith("!")) continue;
			PathRuleSet matcher = new PathRuleSet(List.of(rule));
			boolean matched = false;
			long matchedMods = 0;
			for (String path : files.keySet()) {
				if (matcher.matches(path)) {
					matched = true;
					if (ModpackPathPolicy.isActiveMod(path)) matchedMods++;
				}
			}
			if (!matched) {
				LOGGER.warn("{}editable rule '{}'{} matched no pack files", prefix, rule, suffix);
			} else if (matchedMods > 0) {
				LOGGER.warn(
						"{}editable rule '{}'{} matches {} active mod(s), which will load from the standard mods folder instead of the modpack projection. Not recommended: such mods need a restart to update and fall outside in-place mod management. Use this only for mods that break when loaded in place.",
						prefix, rule, suffix, matchedMods);
			}
		}
	}

	private static PathRuleSet compileRuleSet(Collection<String> rules, String groupId, String name)
			throws CandidateBuildException {
		try {
			return new PathRuleSet(rules);
		} catch (IllegalArgumentException e) {
			throw new CandidateBuildException("Invalid " + name + " rules for group '" + groupId + "'", e);
		}
	}

	private static CandidateBuildException drain(
			List<CompletableFuture<PathResult>> futures,
			List<PathResult> results) {
		CandidateBuildException taskFailure = null;
		for (CompletableFuture<PathResult> future : futures) {
			try {
				results.add(future.join());
			} catch (CompletionException e) {
				Throwable cause = e.getCause();
				CandidateBuildException failure = cause instanceof CandidateBuildException candidateBuildException
						? candidateBuildException
						: new CandidateBuildException("Candidate task failed", cause);
				if (taskFailure == null) taskFailure = failure;
				else taskFailure.addSuppressed(failure);
			}
		}
		return taskFailure;
	}

	private static ExcludedCandidate excluded(CandidateSource source, StableSourceSnapshotter.Exclusion exclusion) {
		return new ExcludedCandidate(source, exclusion.reason(), exclusion.message());
	}

	private static void cleanup(List<PathResult> results, Exception failure) {
		for (PathResult result : results) {
			if (result.object == null) continue;
			try {
				result.object.delete();
			} catch (IOException e) {
				failure.addSuppressed(e);
			}
		}
	}

	private static Set<String> minimalScanRoots(Set<String> roots) {
		TreeSet<String> minimal = new TreeSet<>();
		for (String root : roots) {
			if (root.isEmpty()) return Set.of("");
			boolean covered = minimal.stream()
					.anyMatch(existing -> root.equals(existing) || root.startsWith(existing + "/"));
			if (!covered) {
				minimal.removeIf(existing -> existing.startsWith(root + "/"));
				minimal.add(root);
			}
		}
		return minimal;
	}

	private static Map<String, List<String>> indexGroupsByScanRoot(
			Set<String> scanRoots,
			Map<String, GroupRules> rulesByGroup) {
		Map<String, List<String>> result = new TreeMap<>();
		for (String scanRoot : scanRoots) {
			List<String> groups = new ArrayList<>();
			for (var entry : rulesByGroup.entrySet()) {
				Set<String> groupRoots = entry.getValue().fromServer().safeScanRoots();
				if (groupRoots.stream()
						.anyMatch(
								groupRoot -> groupRoot.isEmpty() || scanRoot.isEmpty() || scanRoot.equals(groupRoot)
										|| scanRoot.startsWith(groupRoot + "/")
										|| groupRoot.startsWith(scanRoot + "/"))) {
					groups.add(entry.getKey());
				}
			}
			result.put(scanRoot, List.copyOf(groups));
		}
		return Map.copyOf(result);
	}

	/**
	 * Decides whether every file beneath a logical directory is certainly dropped, so visiting it cannot change the
	 * candidate.
	 */
	@FunctionalInterface
	private interface SubtreePruner {
		boolean prunes(String logicalDirectory);
	}

	/**
	 * A synced walk visits a directory only while some group listening to this scan root could still take a file from
	 * beneath it. AutoModpack's own server tree is never pack content, and the group folders inside it are reached by the
	 * group directory walk instead, so the sync walk skips that whole tree outright. A tree the exclude rules cover is
	 * reported once, in place of the per-file reports enumerating it would have produced.
	 */
	private static boolean prunesSynced(
			String logicalDirectory,
			List<GroupRules> groups,
			Path serverRoot,
			List<ExcludedCandidate> exclusions) {
		if (logicalDirectory.equals(SERVER_DATA_DIRECTORY)) return true;
		for (GroupRules rules : groups) {
			if (rules.couldIncludeBelow(logicalDirectory)) return false;
		}
		for (GroupRules rules : groups) {
			String rule = rules.syncedExcludedTreeRule(logicalDirectory);
			if (rule == null) continue;
			exclusions.add(
					new ExcludedCandidate(
							new CandidateSource(
									rules.groupId(), logicalDirectory, CandidateSource.SourceKind.SYNCED_ROOT,
									serverRoot.resolve(logicalDirectory), rule),
							ExcludedCandidate.Reason.EXCLUDED_BY_RULE, "excluded by " + rule));
		}
		return true;
	}

	/** Records one exclusion for a whole pruned group directory and reports whether the walk should skip it. */
	private static boolean recordGroupTreeExclusion(
			GroupRules rules,
			String groupId,
			Path groupDirectory,
			String logicalDirectory,
			List<ExcludedCandidate> exclusions) {
		String rule = rules.excludedTreeRule(logicalDirectory);
		if (rule == null) return false;
		exclusions.add(
				new ExcludedCandidate(
						new CandidateSource(
								groupId, logicalDirectory, CandidateSource.SourceKind.GROUP_DIRECTORY,
								groupDirectory.resolve(logicalDirectory), rule),
						ExcludedCandidate.Reason.EXCLUDED_BY_RULE, "excluded by " + rule));
		return true;
	}

	private static NavigableMap<String, Path> walk(Path root, SubtreePruner pruner) throws CandidateBuildException {
		return walk(root, root, pruner);
	}

	private static NavigableMap<String, Path> walk(Path root, Path logicalRoot, SubtreePruner pruner)
			throws CandidateBuildException {
		TreeMap<String, Path> files = new TreeMap<>();
		if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return files;
		Path normalizedRoot = root.toAbsolutePath().normalize();
		Path normalizedLogicalRoot = logicalRoot.toAbsolutePath().normalize();
		if (!normalizedRoot.startsWith(normalizedLogicalRoot)) {
			throw new CandidateBuildException("Source root escapes logical root: " + normalizedRoot);
		}
		try {
			Files.walkFileTree(
					normalizedRoot, EnumSet.noneOf(FileVisitOption.class), Integer.MAX_VALUE,
					new SimpleFileVisitor<>() {
						@Override
						public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
							Path normalizedDirectory = directory.toAbsolutePath().normalize();
							if (normalizedDirectory.equals(normalizedRoot)) return FileVisitResult.CONTINUE;
							// A junction is reported as an ordinary directory while opening it still follows the target, so the walk
							// must never descend into one. A symbolic link to a directory arrives here as a file on some providers
							// and as a directory on others, so both callbacks check.
							if (attributes.isSymbolicLink() || FileTrees.isRedirectingLink(directory)) {
								return FileVisitResult.SKIP_SUBTREE;
							}
							String logicalDirectory = LogicalPath
									.normalize(normalizedLogicalRoot.relativize(normalizedDirectory).toString());
							return pruner.prunes(logicalDirectory) ? FileVisitResult.SKIP_SUBTREE
									: FileVisitResult.CONTINUE;
						}

						@Override
						public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
							// Without FOLLOW_LINKS a symbolic link arrives as a file; reading it would take bytes from outside
							// the source root, so it is never a candidate.
							if (attributes.isSymbolicLink()) return FileVisitResult.CONTINUE;
							String logicalPath = LogicalPath.normalize(
									normalizedLogicalRoot.relativize(file.toAbsolutePath().normalize()).toString());
							files.put(logicalPath, file);
							return FileVisitResult.CONTINUE;
						}

						@Override
						public FileVisitResult visitFileFailed(Path file, IOException exception) throws IOException {
							throw exception;
						}
					});
			return files;
		} catch (IOException | RuntimeException e) {
			throw new CandidateBuildException("Failed to walk source root " + normalizedRoot, e);
		}
	}

	private static Set<String> sortedSet(Set<String> values) {
		return values == null ? Set.of() : new LinkedHashSet<>(new TreeSet<>(values));
	}

	private record GroupRules(
			String groupId,
			PathRuleSet fromServer,
			PathRuleSet exclude,
			PathRuleSet editableRules,
			RulePaths fromServerPaths,
			RulePaths excludePaths) {
		private PathRuleSet.Decision synced(String path) {
			return fromServer.evaluate(path);
		}

		private PathRuleSet.Decision excluded(String path) {
			return exclude.evaluate(path);
		}

		private PathRuleSet.Decision editable(String path) {
			return editableRules.evaluate(path);
		}

		/** The exclude rule that closes a whole tree, or null when some descendant survives the negated rules. */
		private String excludedTreeRule(String logicalDirectory) {
			return excludePaths.coversEveryPathBelow(logicalDirectory) ? excludePaths.coveringRule(logicalDirectory)
					: null;
		}

		/** The rule reporting a whole synced tree as excluded, or null when the group would have reported nothing there. */
		private String syncedExcludedTreeRule(String logicalDirectory) {
			if (!fromServerPaths.couldMatchBelow(logicalDirectory)
					|| fromServerPaths.vetoesEveryPathBelow(logicalDirectory)) {
				return null;
			}
			return excludedTreeRule(logicalDirectory);
		}

		/** Whether the synced walk might still find a file for this group beneath the logical directory. */
		private boolean couldIncludeBelow(String logicalDirectory) {
			return fromServerPaths.couldMatchBelow(logicalDirectory)
					&& !fromServerPaths.vetoesEveryPathBelow(logicalDirectory)
					&& !excludePaths.coversEveryPathBelow(logicalDirectory);
		}
	}

	/**
	 * A rule set reduced to the two questions a subtree decision needs: can a positive rule still match below a
	 * directory, and do the negated rules leave any descendant unmatched. Every answer errs toward "a rule may still
	 * match", because skipping a directory that holds a shipped file would silently change the pack, while a wrong
	 * answer in the other direction only costs a deeper walk.
	 */
	private record RulePaths(List<String> positive, List<String> negative) {
		private static RulePaths of(Collection<String> rules) {
			Set<String> positive = new TreeSet<>();
			Set<String> negative = new TreeSet<>();
			if (rules != null) {
				for (String raw : rules) {
					boolean negated = raw.startsWith("!");
					(negated ? negative : positive).add(canonical(negated ? raw.substring(1) : raw));
				}
			}
			return new RulePaths(List.copyOf(positive), List.copyOf(negative));
		}

		/** The same canonical shape {@link PathRuleSet} compiles, so both speak about the same globs. */
		private static String canonical(String pattern) {
			String normalized = pattern.replace('\\', '/');
			while (normalized.startsWith("/")) normalized = normalized.substring(1);
			while (normalized.contains("**/**")) normalized = normalized.replace("**/**", "**");
			return normalized;
		}

		private boolean couldMatchBelow(String logicalDirectory) {
			String[] directory = components(logicalDirectory);
			return positive.stream().anyMatch(pattern -> globCouldMatchBelow(pattern, directory));
		}

		private boolean vetoesEveryPathBelow(String logicalDirectory) {
			String[] directory = components(logicalDirectory);
			return negative.stream().anyMatch(pattern -> globCoversEveryPathBelow(pattern, directory));
		}

		/** The first positive rule that matches every path beneath the directory, or null when none does. */
		private String coveringRule(String logicalDirectory) {
			String[] directory = components(logicalDirectory);
			for (String pattern : positive) {
				if (globCoversEveryPathBelow(pattern, directory)) return pattern;
			}
			return null;
		}

		/** Whether every descendant path is matched by a positive rule and no negated rule spares one of them. */
		private boolean coversEveryPathBelow(String logicalDirectory) {
			if (coveringRule(logicalDirectory) == null) return false;
			String[] directory = components(logicalDirectory);
			return negative.stream().noneMatch(pattern -> globCouldMatchBelow(pattern, directory));
		}
	}

	private static String[] components(String logicalDirectory) {
		return logicalDirectory.split("/", -1);
	}

	/**
	 * Whether this glob can match any path strictly beneath {@code directory}. It over-approximates: any glob syntax
	 * that does not fit the segment model (braces and character classes, which may contain a separator) answers yes, and
	 * any {@code **} may span as many segments as it likes.
	 */
	private static boolean globCouldMatchBelow(String pattern, String[] directory) {
		if (pattern.indexOf('{') >= 0 || pattern.indexOf('[') >= 0) return true;
		String[] segments = pattern.split("/", -1);
		int literal = 0;
		while (literal < segments.length && !segments[literal].isEmpty() && !hasGlob(segments[literal])) literal++;
		if (literal > 0) {
			int shared = 0;
			while (shared < literal && shared < directory.length && segments[shared].equals(directory[shared])) {
				shared++;
			}
			if (shared < literal && shared < directory.length) return false;
			// A rule that lives deeper than the directory can match inside it; one that merely starts here is decided below.
			if (shared < literal) return true;
		}
		if (String.join("/", Arrays.copyOfRange(segments, literal, segments.length)).contains("**")) return true;
		// Each remaining segment consumes exactly one path component, so a deeper path needs more segments than the directory has.
		return segments.length >= directory.length + 1;
	}

	/** Whether this glob matches every path strictly beneath {@code directory}; only a whole-subtree wildcard promises that. */
	private static boolean globCoversEveryPathBelow(String pattern, String[] directory) {
		if (pattern.equals("**")) return true;
		if (!pattern.endsWith("/**")) return false;
		String root = pattern.substring(0, pattern.length() - 3);
		if (root.isEmpty() || hasGlob(root)) return false;
		String[] rootSegments = root.split("/", -1);
		if (rootSegments.length > directory.length) return false;
		for (int index = 0; index < rootSegments.length; index++) {
			if (rootSegments[index].isEmpty() || !rootSegments[index].equals(directory[index])) return false;
		}
		return true;
	}

	private static boolean hasGlob(String component) {
		return component.indexOf('*') >= 0 || component.indexOf('?') >= 0 || component.indexOf('[') >= 0
				|| component.indexOf('{') >= 0;
	}

	private static String sourceKey(String groupId, String logicalPath) {
		return groupId + '\0' + logicalPath;
	}

	private static final class SourcePair {
		private CandidateSource explicit;
		private CandidateSource synced;

		private String groupId() {
			return explicit != null ? explicit.groupId() : synced.groupId();
		}
	}

	private record PathResult(
			CandidateSource selected,
			GroupManifest.GroupFile file,
			StagedObject object,
			List<ExcludedCandidate> exclusions,
			CandidateSource sourceForOrdering,
			JarFacts facts,
			String normalizedSha1,
			ServerSideModExclusion exclusionMode) {}

	public record Request(
			String modpackId,
			String modpackName,
			String automodpackVersion,
			String loader,
			String loaderVersion,
			String mcVersion,
			Path serverRoot,
			Path groupRoot,
			ServerConfigJsons.ModpackFields modpack,
			boolean applyPlatformExclusions,
			Path stagingDirectory,
			Executor executor,
			Path objectStoreDirectory,
			FileCache fileCache,
			ModFileCache modFileCache,
			boolean materializeMissingObjects,
			PackOwnedFiles packOwnedFiles) {
		public Request {
			if (packOwnedFiles == null) packOwnedFiles = PackOwnedFiles.NONE;
			serverRoot = serverRoot.toAbsolutePath().normalize();
			groupRoot = groupRoot.toAbsolutePath().normalize();
			stagingDirectory = stagingDirectory.toAbsolutePath().normalize();
			if (objectStoreDirectory != null) objectStoreDirectory = objectStoreDirectory.toAbsolutePath().normalize();
			Objects.requireNonNull(executor);
		}
	}
}
