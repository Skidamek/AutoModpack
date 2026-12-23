package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Offline integrity inspection and repair for the active, locally installed generation.
 * The installed generation record is the expected truth; every filesystem and CAS
 * observation is force-rehashed before it can become a repair source. A config file the pack only merges settings into
 * is the player's and has no expected bytes: it needs repair when merging the installed settings again would change it.
 */
public final class OfflineRepair {
	private static final Comparator<EditableResetCandidate> EDITABLE_ORDER = Comparator
			.comparing(EditableResetCandidate::logicalPath);
	private final ClientStorage storage;
	private final UpdateCommit.Probe probe;

	public OfflineRepair(ClientStorage storage) {
		this(storage, UpdateCommit.Probe.NONE);
	}

	/** Test seam: runs the repair transaction through a crash probe. */
	OfflineRepair(ClientStorage storage, UpdateCommit.Probe probe) {
		this.storage = Objects.requireNonNull(storage, "client storage");
		this.probe = Objects.requireNonNull(probe, "probe");
	}

	public enum Place {
		CAS, PROJECTION, LIVE, GENERATED_COPY
	}

	public enum Condition {
		MISSING, DAMAGED, UNSUPPORTED_PATH, UNEXPECTED
	}

	/** {@code pinnedModPaths} are the jars the player pinned: repair never archives or removes them. */
	public record Request(
			SelectedModpackTarget activeTarget,
			Set<String> forceCopyPaths,
			Path protectedModPath,
			Set<String> pinnedModPaths) {
		public Request {
			activeTarget = Objects.requireNonNull(activeTarget, "active target");
			TreeSet<String> normalizedForceCopyPaths = new TreeSet<>();
			for (String path : Objects.requireNonNull(forceCopyPaths, "force-copy paths")) {
				normalizedForceCopyPaths.add(LogicalPath.normalize(path));
			}
			forceCopyPaths = Set.copyOf(normalizedForceCopyPaths);
			protectedModPath = protectedModPath == null ? null : protectedModPath.toAbsolutePath().normalize();
			pinnedModPaths = Objects.requireNonNull(pinnedModPaths, "pinned mod paths")
					.stream()
					.map(LogicalPath::normalize)
					.collect(Collectors.toUnmodifiableSet());
		}
	}

	public record Finding(
			Place place,
			String logicalPath,
			String expectedHash,
			long expectedSize,
			Condition condition,
			String observedHash,
			long observedSize,
			boolean locallyRepairable) {
		public Finding {
			place = Objects.requireNonNull(place, "repair place");
			logicalPath = Objects.requireNonNull(logicalPath, "logical path");
			condition = Objects.requireNonNull(condition, "repair condition");
			if (condition == Condition.UNEXPECTED) {
				if (expectedHash != null || expectedSize != -1 || observedSize < -1) {
					throw new IllegalArgumentException("Unexpected repair finding metadata is invalid");
				}
			} else {
				expectedHash = HashUtils.normalizeSha1(expectedHash);
				if (expectedSize < 0 || observedSize < -1) {
					throw new IllegalArgumentException("Repair finding sizes are invalid");
				}
			}
			if (observedHash != null) observedHash = HashUtils.normalizeSha1(observedHash);
		}
	}

	/**
	 * A config file whose changes the player can give up. A {@code merged} one only gets the pack's own settings back, and
	 * {@code defaultHash} is the file with them in it.
	 */
	public record EditableResetCandidate(
			String logicalPath,
			boolean merged,
			String defaultHash,
			long defaultSize,
			String currentHash,
			long currentSize,
			boolean absent) {
		public EditableResetCandidate {
			logicalPath = LogicalPath.normalize(logicalPath);
			defaultHash = HashUtils.normalizeSha1(defaultHash);
			if (defaultSize < 0 || currentSize < -1) {
				throw new IllegalArgumentException("Editable reset candidate sizes are invalid");
			}
			if (currentHash != null) currentHash = HashUtils.normalizeSha1(currentHash);
			if (absent != (currentHash == null)) {
				throw new IllegalArgumentException("Editable reset candidate absence is inconsistent");
			}
		}
	}

	public record Prepared(
			String modpackId,
			String contentToken,
			String selectionDigest,
			Request request,
			List<Finding> findings,
			List<EditableResetCandidate> editableResetCandidates,
			List<String> unownedModPaths,
			List<String> ledgerTombstonePaths,
			long directlyHashedFileCount,
			long directlyHashedBytes) {
		public Prepared {
			Objects.requireNonNull(modpackId, "modpack ID");
			contentToken = HashUtils.normalizeSha1(contentToken);
			selectionDigest = HashUtils.normalizeSha1(selectionDigest);
			request = Objects.requireNonNull(request, "repair request");
			findings = List.copyOf(findings);
			editableResetCandidates = List.copyOf(editableResetCandidates);
			unownedModPaths = List.copyOf(unownedModPaths);
			ledgerTombstonePaths = List.copyOf(ledgerTombstonePaths);
			if (directlyHashedFileCount < 0 || directlyHashedBytes < 0) {
				throw new IllegalArgumentException("Direct hash receipt is invalid");
			}
		}

		public boolean healthy() {
			return findings.isEmpty();
		}

		public boolean requiresUpdate() {
			return findings.stream().anyMatch(finding -> !finding.locallyRepairable());
		}
	}

	public record Receipt(
			Prepared before,
			Prepared after,
			long repairedCasObjects,
			long repairedMaterializedFiles,
			long resetEditableFiles,
			long archivedUnownedMods) {
		public Receipt {
			before = Objects.requireNonNull(before, "repair input");
			after = Objects.requireNonNull(after, "repair result");
			if (repairedCasObjects < 0 || repairedMaterializedFiles < 0 || resetEditableFiles < 0
					|| archivedUnownedMods < 0) {
				throw new IllegalArgumentException("Repair receipt values are invalid");
			}
		}

		public boolean complete() {
			return after.healthy();
		}
	}

	/** Performs a read-only, cache-bypassing inspection. */
	public Prepared inspect(Request request) throws IOException {
		return analyze(request).prepared();
	}

	/** Repairs every locally repairable non-editable finding and returns a fresh direct-hash receipt. */
	public Receipt apply(Prepared prepared) throws IOException {
		return apply(prepared, Set.of(), Set.of());
	}

	/** Applies local repairs plus the exact editable resets and unowned-mod cleanup selected by the player. */
	public Receipt apply(Prepared prepared, Set<String> editableResetPaths, Set<String> unownedModPaths)
			throws IOException {
		return storage.apply(() -> applyLocked(prepared, editableResetPaths, unownedModPaths));
	}

	private Receipt applyLocked(Prepared prepared, Set<String> editableResetPaths, Set<String> unownedModPaths)
			throws IOException {
		Objects.requireNonNull(prepared, "prepared repair");
		Set<String> requestedEditableResets = normalizedSelection(editableResetPaths);
		Set<String> requestedUnownedMods = normalizedSelection(unownedModPaths);
		Request request = prepared.request();
		Analysis current = analyze(request);
		requireSamePinnedIdentity(prepared, current.prepared());
		requireSelections(current.prepared(), requestedEditableResets, requestedUnownedMods);
		RepairWork work = buildRepair(current, requestedEditableResets, requestedUnownedMods);
		if (!work.rows().isEmpty()) commitRepair(current, work.rows(), work.merges());
		if (!work.clearedOverlays().isEmpty()) {
			storage.applyOverlayRows(current.prepared().modpackId(), List.of(), work.clearedOverlays());
		}
		Prepared after = analyze(request).prepared();
		requireSamePinnedIdentity(prepared, after);
		return new Receipt(
				current.prepared(), after, work.repairedCasObjects(), work.repairedMaterializedFiles(),
				work.resetEditableFiles(), work.archivedUnownedMods());
	}

	/** One durable REPAIR transaction: the pinned generation, the plan's exact rows, and the current player choices. */
	private void commitRepair(Analysis current, List<UpdatePlan.FileEdit> rows, ClientMergeResolver.Resolution merges)
			throws IOException {
		SelectedModpackTarget target = current.prepared().request().activeTarget();
		UpdatePlan plan = new UpdatePlan(
				current.prepared().modpackId(), target.packTarget(), rows, Set.of(), List.of(), ChangeSet.empty());
		PlannedAgainst plannedAgainst = new PlannedAgainst(
				PlanInputs.of(storage.clientConfig().current()), target.document().ownershipLedger().toFields());
		String overlayDigest = storage.overlayDigest(target.manifest().modpackId());
		UpdateTransaction transaction = UpdateTransaction.createRepair(plan, target, overlayDigest, plannedAgainst);
		transaction.setMergeReceiptChanges(merges.receiptPuts(), merges.receiptRemovals());
		new UpdateCommit(storage, probe).run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null))
				.requireApplied();
	}

	private RepairWork buildRepair(Analysis current, Set<String> editableResetPaths, Set<String> unownedModPaths)
			throws IOException {
		FileCache fileCache = storage.identity().files;
		long repairedCas = healCasObjects(current);
		List<UpdatePlan.FileEdit> rows = new ArrayList<>();
		long repairedFiles = 0;
		for (Expected expected : current.expected()
				.values()
				.stream()
				.filter(value -> value.place() != Place.CAS)
				.sorted(Expected.ORDER)
				.toList()) {
			Observation observation = current.observations().get(expected.path());
			if (matches(observation, expected.content()) || observation != null && observation.unsupported()) continue;
			if (!FileIntegrity.matchesNamed(
					storage.objectFile(expected.content().sha1()), expected.content().size(), expected.content().sha1(),
					fileCache)) {
				continue;
			}
			rows.add(
					new UpdatePlan.FileEdit(
							rootOf(expected.place()), expected.logicalPath(), before(observation),
							content(expected.content()), Boolean.TRUE, null, null, null));
			repairedFiles++;
		}
		ClientMergeResolver.Resolution merges = mergesOwed(current.prepared().request(), editableResetPaths::contains);
		long resets = 0;
		Map<Path, Observation> observations = new HashMap<>(current.observations());
		for (var edit : merges.edits().entrySet()) {
			if (!isRepairable(edit.getValue())) continue;
			Path live = storage.gamePath(edit.getKey()).toAbsolutePath().normalize();
			Observation observation = observe(live, storage.gameDirectory(), observations, new HashMap<>());
			if (observation != null && observation.unsupported()) continue;
			ClientObjectStore.storeObject(storage, edit.getValue().sha1(), edit.getValue().content());
			boolean reset = editableResetPaths.contains(edit.getKey());
			rows.add(
					new UpdatePlan.FileEdit(
							Root.GAME_DIR, edit.getKey(), before(observation),
							content(edit.getValue().sha1(), edit.getValue().size()), Boolean.TRUE,
							reset ? UpdatePlan.PreservationProof.PLAYER_CONSENT : null, null, null));
			if (reset) resets++;
			else repairedFiles++;
		}
		for (String extraPath : current.extraProjectionPaths()) {
			Path target = storage.activePath(extraPath).normalize();
			Observation observation = current.observations().get(target);
			if (observation == null || observation.unsupported()) continue;
			rows.add(
					new UpdatePlan.FileEdit(
							Root.PROJECTION, extraPath, before(observation), null, Boolean.TRUE, null, null, null));
			repairedFiles++;
		}
		Set<ClientOverlaySnapshot.Key> clearedOverlays = new TreeSet<>(ClientOverlaySnapshot.Key.ORDER);
		ClientOverlaySnapshot overlay = storage.overlaySnapshot(current.prepared().modpackId());
		Map<String, EditableResetCandidate> editable = current.prepared()
				.editableResetCandidates()
				.stream()
				.collect(Collectors.toMap(EditableResetCandidate::logicalPath, candidate -> candidate));
		for (String path : editableResetPaths.stream().sorted().toList()) {
			EditableResetCandidate candidate = editable.get(path);
			if (candidate == null) throw new IOException("Editable reset selection is stale: " + path);
			if (candidate.merged()) continue;
			if (!FileIntegrity.matchesNamed(
					storage.objectFile(candidate.defaultHash()), candidate.defaultSize(), candidate.defaultHash(),
					fileCache)) {
				continue;
			}
			rows.add(
					new UpdatePlan.FileEdit(
							Root.GAME_DIR, candidate.logicalPath(), before(candidate),
							content(candidate.defaultHash(), candidate.defaultSize()), Boolean.TRUE,
							UpdatePlan.PreservationProof.PLAYER_CONSENT, null, null));
			collectOverlayRemoval(
					overlay, clearedOverlays, candidate.logicalPath(), candidate.defaultHash(),
					candidate.defaultSize());
			resets++;
		}
		for (var item : current.prepared().request().activeTarget().flatTarget().list) {
			if (item == null || !item.editable || item.merge || item.file == null || item.sha1 == null) continue;
			String logicalPath = LogicalPath.normalize(item.file);
			if (editable.containsKey(logicalPath)) continue;
			collectOverlayRemoval(overlay, clearedOverlays, logicalPath, item.sha1, item.size);
		}
		long archived = 0;
		TreeSet<String> unowned = new TreeSet<>(unownedModPaths);
		unowned.addAll(current.prepared().ledgerTombstonePaths());
		for (String path : unowned) {
			Path source = storage.gamePath(path);
			if (source.toAbsolutePath().normalize().equals(current.prepared().request().protectedModPath())) {
				throw new IOException("The running AutoModpack JAR cannot be archived");
			}
			Observation observation = current.observations().get(source.toAbsolutePath().normalize());
			if (observation == null || observation.unsupported()) {
				if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) continue;
				throw new IOException("Unowned mod selection is stale: " + path);
			}
			RecoveredFiles.keepFile(storage, source, path, observation.hash(), observation.size());
			rows.add(
					new UpdatePlan.FileEdit(
							Root.GAME_DIR, path, before(observation), null, Boolean.TRUE,
							UpdatePlan.PreservationProof.PLAYER_CONSENT, null, null));
			archived++;
		}
		rows.sort(
				Comparator.comparingInt((UpdatePlan.FileEdit file) -> file.root().ordinal())
						.thenComparing(UpdatePlan.FileEdit::relativePath));
		return new RepairWork(
				List.copyOf(rows), merges, repairedCas, repairedFiles, resets, archived, Set.copyOf(clearedOverlays));
	}

	private static void collectOverlayRemoval(
			ClientOverlaySnapshot overlay,
			Set<ClientOverlaySnapshot.Key> removals,
			String logicalPath,
			String baseSha1,
			long baseSize) {
		ClientOverlaySnapshot.Key exact = ClientOverlaySnapshot.Key.of(logicalPath, baseSha1, baseSize);
		if (overlay.rows().containsKey(exact)) removals.add(exact);
		ClientOverlaySnapshot.Key legacy = ClientOverlaySnapshot.Key.of(logicalPath, "", -1);
		if (overlay.rows().containsKey(legacy)) removals.add(legacy);
	}

	/** Rebuilds a corrupt CAS object from any other path the analysis hash-proved as the same bytes. */
	private long healCasObjects(Analysis current) throws IOException {
		FileCache fileCache = storage.identity().files;
		long repaired = 0;
		for (Expected expected : current.expected()
				.values()
				.stream()
				.filter(value -> value.place() == Place.CAS)
				.sorted(Expected.ORDER)
				.toList()) {
			Observation observation = current.observations().get(expected.path());
			if (matches(observation, expected.content()) || observation != null && observation.unsupported()) continue;
			List<Path> candidates = new ArrayList<>();
			for (Path candidate : current.sources().getOrDefault(expected.content(), List.of())) {
				if (candidate.equals(expected.path()) || Files.isSymbolicLink(candidate)
						|| !Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
					continue;
				}
				candidates.add(candidate);
			}
			if (candidates.isEmpty()) continue;
			Path object = storage.objectFile(expected.content().sha1()).normalize();
			FileTrees.requireNoSymbolicLinkDescendants(
					storage.objectsDirectory(), expected.path(), "Repair object path");
			ClientObjectStore.Acquisition acquisition = ClientObjectStore.acquireVerified(
					object, expected.content().sha1(), expected.content().size(), candidates, fileCache,
					ClientObjectStore.CorruptObjectPolicy.KEEP);
			if (acquisition.evictionFailure() != null) throw acquisition.evictionFailure();
			if (acquisition.outcome() == ClientObjectStore.Acquisition.Outcome.COPIED) repaired++;
		}
		return repaired;
	}

	private static Root rootOf(Place place) {
		return place == Place.PROJECTION ? Root.PROJECTION : Root.GAME_DIR;
	}

	private static UpdatePlan.Content before(Observation observation) {
		return observation == null || observation.unsupported() ? null
				: new UpdatePlan.Content(observation.hash(), observation.size());
	}

	private static UpdatePlan.Content before(EditableResetCandidate candidate) {
		return candidate.absent() ? null : new UpdatePlan.Content(candidate.currentHash(), candidate.currentSize());
	}

	private static UpdatePlan.Content content(ContentRef content) {
		return new UpdatePlan.Content(content.sha1(), content.size());
	}

	private static UpdatePlan.Content content(String sha1, long size) {
		return new UpdatePlan.Content(sha1, size);
	}

	private static Set<String> normalizedSelection(Set<String> paths) {
		TreeSet<String> normalized = new TreeSet<>();
		for (String path : Objects.requireNonNull(paths, "repair selection")) {
			normalized.add(LogicalPath.normalize(path));
		}
		return Set.copyOf(normalized);
	}

	/** What merging the installed settings again would change, with those in {@code reset} files put back everywhere. */
	private ClientMergeResolver.Resolution mergesOwed(Request request, Predicate<String> reset) throws IOException {
		var target = request.activeTarget().flatTarget();
		return ClientMergeResolver
				.resolve(storage, target, ClientMergeResolver.mergedItems(target).keySet()::contains, reset);
	}

	/** An edit without content waits for a damaged merge file, which is a finding of its own. */
	private static boolean isRepairable(ClientMergeResolver.ResolvedEdit edit) {
		return edit.action() == ClientMergeResolver.Action.INSTALL && edit.content() != null;
	}

	private static void requireSelections(Prepared prepared, Set<String> editable, Set<String> unowned)
			throws IOException {
		Set<String> editableCandidates = prepared.editableResetCandidates()
				.stream()
				.map(EditableResetCandidate::logicalPath)
				.collect(Collectors.toSet());
		if (!editableCandidates.containsAll(editable)) {
			throw new IOException("Editable reset selection contains a stale path");
		}
		if (!Set.copyOf(prepared.unownedModPaths()).containsAll(unowned)) {
			throw new IOException("Unowned-mod selection contains a stale path");
		}
	}

	private Analysis analyze(Request request) throws IOException {
		Objects.requireNonNull(request, "repair request");
		assertPinned(request);
		Map<Path, Expected> expected = new LinkedHashMap<>();
		Map<Path, Observation> observations = new HashMap<>();
		Map<Object, Observation> observationsByFileKey = new HashMap<>();
		Map<String, EditableResetCandidate> editable = new TreeMap<>();
		String modpackId = request.activeTarget().manifest().modpackId();
		String contentToken = request.activeTarget().packTarget().contentToken();

		ClientOverlaySnapshot overlay = storage.overlaySnapshot(modpackId);
		Path projectionRoot = storage.activeDirectory();
		for (var item : request.activeTarget().flatTarget().list.stream()
				.sorted(Comparator.comparing(value -> LogicalPath.normalize(value.file)))
				.toList()) {
			String logicalPath = LogicalPath.normalize(item.file);
			ContentRef content = new ContentRef(item.sha1, item.size);
			addExpected(
					expected,
					new Expected(
							Place.CAS, logicalPath, storage.objectsDirectory(),
							storage.objectFile(content.sha1()).normalize(), content));
			addExpected(
					expected,
					new Expected(
							Place.PROJECTION, logicalPath, projectionRoot,
							projectionRoot.resolve(logicalPath).normalize(), content));

			if (item.merge) {
				for (var source : item.effectiveMergeSources()) {
					addExpected(
							expected,
							new Expected(
									Place.CAS, logicalPath, storage.objectsDirectory(),
									storage.objectFile(source.sha1).normalize(),
									new ContentRef(source.sha1, source.size)));
				}
				continue;
			}
			Path livePath = storage.gamePath(logicalPath);
			if (item.editable) {
				Observation live = observe(livePath, storage.gameDirectory(), observations, observationsByFileKey);
				if (!matches(live, content)) {
					if (live != null && live.unsupported()) {
						addExpected(
								expected,
								new Expected(Place.LIVE, logicalPath, storage.gameDirectory(), livePath, content));
					} else {
						editable.put(
								logicalPath,
								new EditableResetCandidate(
										logicalPath, false, content.sha1(), content.size(),
										live == null ? null : live.hash(), live == null ? -1 : live.size(),
										live == null));
					}
				}
				UpdatePlan.FileState kept = overlay.intent(logicalPath, item.sha1, item.size);
				if (kept != null && kept.regularFile()) {
					addExpected(
							expected,
							new Expected(
									Place.CAS, logicalPath, storage.objectsDirectory(),
									storage.objectFile(kept.sha1()).normalize(),
									new ContentRef(kept.sha1(), kept.size())));
				}
			} else
				if (!ModpackPathPolicy.isActiveCanonicalMod(logicalPath)
						|| request.forceCopyPaths().contains(logicalPath)) {
							addExpected(
									expected,
									new Expected(Place.LIVE, logicalPath, storage.gameDirectory(), livePath, content));
						}
		}

		String selectionDigest = UpdateTransaction.digest(request.activeTarget().selection().intent());
		UpdatePlan.NestedCopy generated = storage.activeBundle();
		if (generated != null) {
			String logicalPath = ModpackPathPolicy.generatedBundlePath();
			ContentRef content = new ContentRef(generated.sha1(), generated.size());
			addExpected(
					expected,
					new Expected(
							Place.CAS, logicalPath, storage.objectsDirectory(),
							storage.objectFile(content.sha1()).normalize(), content));
			Path live = storage.gamePath(logicalPath);
			addExpected(
					expected, new Expected(Place.GENERATED_COPY, logicalPath, storage.gameDirectory(), live, content));
		}

		Set<String> ownedLiveMods = new TreeSet<>();
		for (Expected value : expected.values()) {
			if ((value.place() == Place.LIVE || value.place() == Place.GENERATED_COPY)
					&& ModpackPathPolicy.isModPath(value.logicalPath())) {
				ownedLiveMods.add(value.logicalPath());
			}
		}
		// Editable mod files keep a live copy in the game directory; until the player removes one, that copy belongs to the pack, not to the unowned-mod archive.
		for (var item : request.activeTarget().flatTarget().list) {
			String editablePath = LogicalPath.normalize(item.file);
			UpdatePlan.FileState kept = item.editable ? overlay.intent(editablePath, item.sha1, item.size) : null;
			if (item.editable && (kept == null || kept.regularFile())
					&& ModpackPathPolicy.isActiveCanonicalMod(editablePath)) {
				ownedLiveMods.add(editablePath);
			}
		}
		List<String> unownedMods = inspectMods(
				request.protectedModPath(), ownedLiveMods, observations, observationsByFileKey).stream()
				.filter(path -> !request.pinnedModPaths().contains(path))
				.toList();
		List<String> tombstoned = inspectTombstones(request.activeTarget(), observations, observationsByFileKey);
		Set<String> expectedProjectionKeys = new HashSet<>();
		for (Expected value : expected.values()) {
			if (value.place() == Place.PROJECTION) expectedProjectionKeys.add(PathFold.key(value.logicalPath()));
			observe(value.path(), value.root(), observations, observationsByFileKey);
		}
		List<String> extraProjectionPaths = inspectExtraProjectionFiles(
				projectionRoot, expectedProjectionKeys, observations, observationsByFileKey);

		// Twins recorded under both paths share one Observation, so the distinct view is the honest source list and
		// direct-hash receipt: one entry per file actually hashed, not one per path that saw the hash.
		List<Observation> hashed = observations.values()
				.stream()
				.filter(observation -> !observation.unsupported())
				.distinct()
				.toList();
		Map<ContentRef, List<Path>> sources = new HashMap<>();
		for (Observation observation : hashed) {
			sources.computeIfAbsent(
					new ContentRef(observation.hash(), observation.size()), ignoredContent -> new ArrayList<>())
					.add(observation.path());
		}
		for (List<Path> paths : sources.values()) paths.sort(Comparator.comparing(Path::toString));
		List<Finding> findings = new ArrayList<>();
		for (Expected value : expected.values()) {
			Observation observation = observations.get(value.path());
			if (matches(observation, value.content())) continue;
			Condition condition;
			if (observation == null) {
				condition = Condition.MISSING;
			} else if (observation.unsupported()) {
				condition = Condition.UNSUPPORTED_PATH;
			} else {
				condition = Condition.DAMAGED;
			}
			boolean repairable = condition != Condition.UNSUPPORTED_PATH
					&& sources.getOrDefault(value.content(), List.of())
							.stream()
							.anyMatch(path -> !path.equals(value.path()));
			findings.add(
					new Finding(
							value.place(), value.logicalPath(), value.content().sha1(), value.content().size(),
							condition, observation == null || observation.unsupported() ? null : observation.hash(),
							observation == null || observation.unsupported() ? -1 : observation.size(), repairable));
		}
		Map<String, ClientMergeResolver.ResolvedEdit> owed = mergesOwed(request, path -> false).edits();
		for (var edit : owed.entrySet()) {
			if (!isRepairable(edit.getValue())) continue;
			Observation observation = observe(
					storage.gamePath(edit.getKey()), storage.gameDirectory(), observations, observationsByFileKey);
			boolean unsupported = observation != null && observation.unsupported();
			Condition condition = observation == null ? Condition.MISSING : Condition.DAMAGED;
			findings.add(
					new Finding(
							Place.LIVE, edit.getKey(), edit.getValue().sha1(), edit.getValue().size(),
							unsupported ? Condition.UNSUPPORTED_PATH : condition,
							observation == null ? null : observation.hash(),
							observation == null ? -1 : observation.size(), !unsupported));
		}
		for (var edit : mergesOwed(request, path -> true).edits().entrySet()) {
			ClientMergeResolver.ResolvedEdit reset = edit.getValue();
			if (!isRepairable(reset) || reset.sha1().equals(owed.get(edit.getKey()).sha1())) continue;
			Observation observation = observe(
					storage.gamePath(edit.getKey()), storage.gameDirectory(), observations, observationsByFileKey);
			if (observation == null || observation.unsupported()) continue;
			editable.put(
					edit.getKey(),
					new EditableResetCandidate(
							edit.getKey(), true, reset.sha1(), reset.size(), observation.hash(), observation.size(),
							false));
		}
		for (String extraPath : extraProjectionPaths) {
			Observation observation = observations.get(projectionRoot.resolve(extraPath).normalize());
			if (observation == null) continue;
			findings.add(
					new Finding(
							Place.PROJECTION, extraPath, null, -1, Condition.UNEXPECTED,
							observation.unsupported() ? null : observation.hash(),
							observation.unsupported() ? -1 : observation.size(), !observation.unsupported()));
		}
		List<EditableResetCandidate> editableCandidates = editable.values().stream().sorted(EDITABLE_ORDER).toList();
		long bytes = 0;
		for (Observation observation : hashed) bytes = Math.addExact(bytes, observation.size());
		Prepared prepared = new Prepared(
				modpackId, contentToken, selectionDigest, request, findings, editableCandidates, unownedMods,
				tombstoned, hashed.size(), bytes);
		return new Analysis(
				prepared, Map.copyOf(expected), Map.copyOf(observations), immutableSources(sources),
				extraProjectionPaths);
	}

	private List<String> inspectExtraProjectionFiles(
			Path projectionRoot,
			Set<String> expectedProjectionKeys,
			Map<Path, Observation> observations,
			Map<Object, Observation> observationsByFileKey) throws IOException {
		if (!Files.isDirectory(projectionRoot, LinkOption.NOFOLLOW_LINKS)) return List.of();
		List<String> extras = new ArrayList<>();
		FileCache.walkTree(projectionRoot, new FileCache.TreeVisitor() {
			@Override
			public void regularFile(Path file, FileCache.StatSnapshot snapshot) throws IOException {
				String logicalPath = LogicalPath.normalize(projectionRoot.relativize(file).toString());
				if (expectedProjectionKeys.contains(PathFold.key(logicalPath))) return;
				observe(file.toAbsolutePath().normalize(), projectionRoot, observations, observationsByFileKey);
				extras.add(logicalPath);
			}
		});
		extras.sort(String::compareTo);
		return List.copyOf(extras);
	}

	/**
	 * Repair applies every tombstone of the active pack, as a first install does: a file the pack once shipped there, byte
	 * for byte, that it no longer ships. Active mods stay with the unowned-mod archive, whose keep choice is the player's.
	 */
	private List<String> inspectTombstones(
			SelectedModpackTarget target,
			Map<Path, Observation> observations,
			Map<Object, Observation> observationsByFileKey) throws IOException {
		List<String> shipped = target.flatTarget().list.stream().map(item -> item.file).toList();
		List<String> tombstoned = new ArrayList<>();
		for (OwnershipLedger.Entry entry : target.document().ownershipLedger().tombstonesSince(null, shipped)) {
			String logicalPath = entry.logicalPath();
			if (ModpackPathPolicy.isActiveCanonicalMod(logicalPath)
					|| UpdatePlanner.managedCleanupKey(logicalPath).isEmpty()) {
				continue;
			}
			Path path = storage.gamePath(logicalPath);
			if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
			Observation observation = observe(
					path.toAbsolutePath().normalize(), storage.gameDirectory(), observations, observationsByFileKey);
			if (observation != null && !observation.unsupported()
					&& entry.historicalHashes().contains(new ContentRef(observation.hash(), observation.size()))) {
				tombstoned.add(logicalPath);
			}
		}
		return List.copyOf(tombstoned);
	}

	private List<String> inspectMods(
			Path protectedModPath,
			Set<String> ownedLiveMods,
			Map<Path, Observation> observations,
			Map<Object, Observation> observationsByFileKey) throws IOException {
		Path root = storage.modsDirectory();
		if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
		FileTrees.requirePlayerDirectory(root, "Mods path");
		List<String> unowned = new ArrayList<>();
		try (Stream<Path> paths = Files.list(root)) {
			for (Path path : paths.sorted().toList()) {
				if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(path)) {
					continue;
				}
				Path normalized = path.toAbsolutePath().normalize();
				String logicalPath = LogicalPath.normalize(storage.gameDirectory().relativize(normalized).toString());
				observe(normalized, storage.gameDirectory(), observations, observationsByFileKey);
				if (!ownedLiveMods.contains(logicalPath) && !normalized.equals(protectedModPath)) {
					unowned.add(logicalPath);
				}
			}
		}
		return List.copyOf(unowned);
	}

	private Observation observe(
			Path path,
			Path root,
			Map<Path, Observation> observations,
			Map<Object, Observation> observationsByFileKey) throws IOException {
		FileCache fileCache = storage.identity().files;
		Path normalized = path.toAbsolutePath().normalize();
		if (observations.containsKey(normalized)) return observations.get(normalized);
		boolean playerRoot = root.toAbsolutePath().normalize().equals(storage.gameDirectory());
		if (!FileTrees.hasNoSymbolicLinkDescendants(
				root, normalized, playerRoot ? FileTrees.RootTrust.PLAYER_CONFIGURED : FileTrees.RootTrust.MANAGED,
				playerRoot ? storage.playerRedirects() : Set.of())) {
			Observation unsupported = new Observation(normalized, null, -1, true);
			observations.put(normalized, unsupported);
			return unsupported;
		}
		if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(normalized) || !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
			Observation unsupported = new Observation(normalized, null, -1, true);
			observations.put(normalized, unsupported);
			return unsupported;
		}
		// The repair distrusts persisted hashes, but the projection is a hardlink twin of the CAS object on most
		// systems: the same bytes read twice. One fresh hash per distinct file this run is still a full check.
		// The twin's observation must also be recorded under this path, or the findings pass reads the path as missing.
		Object fileKey = fileKey(normalized);
		if (fileKey != null) {
			Observation seen = observationsByFileKey.get(fileKey);
			if (seen != null) {
				observations.put(normalized, seen);
				return seen;
			}
		}
		Observation observation = new Observation(
				normalized, fileCache.hash(normalized), Files.size(normalized), false, fileKey);
		observations.put(normalized, observation);
		if (fileKey != null) observationsByFileKey.put(fileKey, observation);
		return observation;
	}

	private static Object fileKey(Path file) throws IOException {
		// The same stat the cache trusts: on Windows the native read supplies the file key that hardlink twins share.
		return FileCache.statSnapshot(file).fileKey();
	}

	private void assertPinned(Request request) throws IOException {
		UpdateCommit.requireNoTransactionPending(storage, "Cannot repair while an update transaction is active");
		String modpackId = request.activeTarget().manifest().modpackId();
		String contentToken = request.activeTarget().packTarget().contentToken();
		ActivePointerView state = storage.activePointer();
		if (state == null || !modpackId.equals(state.modpackId()) || !contentToken.equals(state.contentToken())) {
			throw new IOException("Repair target is no longer the active installed generation");
		}
		SelectedModpackTarget active = new ClientGenerationStore(storage)
				.readActiveTarget(request.activeTarget().platform())
				.orElse(null);
		if (active == null) throw new IOException("Active client target is unavailable");
		if (!active.document().equals(request.activeTarget().document())
				|| !active.selection().intent().equals(request.activeTarget().selection().intent())) {
			throw new IOException("Repair selection changed after preparation");
		}
	}

	private static void requireSamePinnedIdentity(Prepared expected, Prepared actual) throws IOException {
		if (!expected.modpackId().equals(actual.modpackId()) || !expected.contentToken().equals(actual.contentToken())
				|| !expected.selectionDigest().equals(actual.selectionDigest())) {
			throw new IOException("Active repair identity changed after preparation");
		}
	}

	private static void addExpected(Map<Path, Expected> expected, Expected candidate) throws IOException {
		Expected previous = expected.putIfAbsent(candidate.path(), candidate);
		if (previous != null && !previous.content().equals(candidate.content())) {
			throw new IOException("Repair graph expects conflicting content at " + candidate.path());
		}
	}

	private static boolean matches(Observation observation, ContentRef content) {
		return observation != null && !observation.unsupported() && observation.size() == content.size()
				&& observation.hash().equals(content.sha1());
	}

	private static Map<ContentRef, List<Path>> immutableSources(Map<ContentRef, List<Path>> values) {
		Map<ContentRef, List<Path>> result = new HashMap<>();
		values.forEach((content, paths) -> result.put(content, List.copyOf(paths)));
		return Map.copyOf(result);
	}

	private record Expected(Place place, String logicalPath, Path root, Path path, ContentRef content) {
		private static final Comparator<Expected> ORDER = Comparator
				.comparing((Expected value) -> value.place().ordinal())
				.thenComparing(Expected::logicalPath);
		private Expected {
			logicalPath = LogicalPath.normalize(logicalPath);
			root = root.toAbsolutePath().normalize();
			path = path.toAbsolutePath().normalize();
			if (!path.startsWith(root)) throw new IllegalArgumentException("Expected repair path escaped its root");
		}
	}

	private record Observation(Path path, String hash, long size, boolean unsupported, Object fileKey) {
		private Observation(Path path, String hash, long size, boolean unsupported) {
			this(path, hash, size, unsupported, null);
		}
	}

	private record Analysis(
			Prepared prepared,
			Map<Path, Expected> expected,
			Map<Path, Observation> observations,
			Map<ContentRef, List<Path>> sources,
			List<String> extraProjectionPaths) {}

	private record RepairWork(
			List<UpdatePlan.FileEdit> rows,
			ClientMergeResolver.Resolution merges,
			long repairedCasObjects,
			long repairedMaterializedFiles,
			long resetEditableFiles,
			long archivedUnownedMods,
			Set<ClientOverlaySnapshot.Key> clearedOverlays) {}
}
