package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.update.UpdatePlan.Conflict;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.PreservationProof;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The mutable accumulator for one planning run. Every decision immediately updates the row map, so projected state is
 * derived from the rows instead of being kept in parallel. Spellings the observation proved to name one file are that
 * one file with one decision, named by the spelling that decided it last; every other spelling is a file of its own.
 */
final class PlanningSession {
	private final Map<FileKey, FileKey> sameFiles;
	private final Map<FileKey, FileState> observed = new HashMap<>();
	private final Map<FileKey, FileKey> names = new HashMap<>();
	private final Map<FileKey, FileEdit> edits = new HashMap<>();
	private final Map<FileKey, Preserve> preservations = new HashMap<>();
	private final EnumSet<RestartReason> restartReasons = EnumSet.noneOf(RestartReason.class);
	private final List<Conflict> conflicts = new ArrayList<>();

	private record Preserve(FileKey spelling, PreservationProof proof) {}

	PlanningSession(Map<FileKey, FileState> files, Map<FileKey, FileKey> sameFiles) {
		this.sameFiles = sameFiles;
		for (FileKey key : files.keySet().stream().sorted(FileKey.ORDER).toList()) {
			if (names.putIfAbsent(file(key), key) == null) observed.put(file(key), files.get(key));
		}
	}

	private FileKey file(FileKey key) {
		return sameFiles.getOrDefault(key, key);
	}

	/** Game-directory rows by path, found under any spelling of their file. */
	<T> Function<String, T> byFile(Map<String, T> rows) {
		Map<FileKey, T> byFile = new HashMap<>();
		new TreeMap<>(rows).forEach((path, row) -> byFile.putIfAbsent(file(new FileKey(Root.GAME_DIR, path)), row));
		return path -> byFile.get(file(new FileKey(Root.GAME_DIR, path)));
	}

	FileState projected(FileKey key) {
		FileEdit edit = edits.get(file(key));
		return edit != null ? state(edit.after()) : observed.get(file(key));
	}

	boolean has(FileKey key) {
		return projected(key) != null;
	}

	boolean hasOperation(FileKey key) {
		return edits.containsKey(file(key));
	}

	Set<FileKey> projectedKeys() {
		Set<FileKey> keys = new LinkedHashSet<>();
		for (FileKey canonical : names.keySet()) {
			if (projected(canonical) != null) keys.add(names.get(canonical));
		}
		return Collections.unmodifiableSet(keys);
	}

	/** Every decision that moves bytes, projection rows included: the display projection still names a generation advance. */
	List<FileEdit> work() {
		return edits.values().stream().filter(FileEdit::hasWork).sorted(FileEdit.ORDER).toList();
	}

	List<Conflict> conflicts() {
		return conflicts;
	}

	void restart(RestartReason reason) {
		restartReasons.add(reason);
	}

	void preserve(FileKey key, PreservationProof proof) {
		preservations.put(file(key), new Preserve(key, proof));
	}

	void install(FileKey key, String hash, long size) {
		install(key, hash, size, null);
	}

	void install(FileKey key, String hash, long size, String expectedExistingHash) {
		FileKey canonical = file(key);
		FileEdit previous = edits.get(canonical);
		String expected = expectedExistingHash;
		if (expected == null && key.root() == Root.GAME_DIR) expected = expectedExistingHash(key);
		edits.put(
				canonical,
				new FileEdit(
						key.root(), key.relativePath(),
						previous != null ? previous.before() : existingContent(key, expected), new Content(hash, size),
						previous != null ? previous.beforeKnown() : knownBaseline(key, expected),
						previous == null ? null : previous.preservation(),
						previous == null ? null : previous.generatedCopy(), null));
		names.put(canonical, key);
	}

	/**
	 * A physical delete names the bytes it removes. A path absent before this plan (missing, or a tombstone) is already at
	 * its destination and gets no operation; a present one without a known hash keeps its baseline-less delete, which
	 * the commit's validation refuses loudly.
	 */
	void delete(FileKey key, String expectedHash) {
		FileKey canonical = file(key);
		String expected = expectedHash != null ? expectedHash : expectedExistingHash(key);
		if (expected == null && key.root() != Root.PROJECTION && absentBefore(key)) {
			edits.remove(canonical);
			if (!observed.containsKey(canonical)) names.remove(canonical);
			return;
		}
		FileEdit previous = edits.get(canonical);
		edits.put(
				canonical,
				new FileEdit(
						key.root(), key.relativePath(),
						previous != null ? previous.before() : existingContent(key, expected), null,
						previous != null ? previous.beforeKnown() : knownBaseline(key, expected),
						previous == null ? null : previous.preservation(),
						previous == null ? null : previous.generatedCopy(), null));
		names.put(canonical, key);
	}

	/** A baseline is known absent only when the observation really held nothing there; an unhashable present file is unknown. */
	private boolean knownBaseline(FileKey key, String expected) {
		return expected != null || absentBefore(key);
	}

	/** Marks the plan row for one generated copy; a copy already at its destination still enters the generated-copy index. */
	void generated(FileKey key, String hash, long size) {
		FileKey canonical = file(key);
		FileEdit edit = edits.get(canonical);
		if (edit != null) {
			edits.put(canonical, edit.generated());
			return;
		}
		FileState state = observed.get(canonical);
		if (state == null || !UpdatePlanner.matches(state, hash, size)) return;
		edits.put(
				canonical,
				new FileEdit(
						key.root(), key.relativePath(), new Content(hash, state.size()), new Content(hash, size),
						Boolean.TRUE, null, Boolean.TRUE, null));
		names.put(canonical, key);
	}

	private boolean absentBefore(FileKey key) {
		FileState existing = observed.get(file(key));
		return existing == null || !existing.regularFile();
	}

	private String expectedExistingHash(FileKey key) {
		FileEdit previous = edits.get(file(key));
		if (previous != null) return previous.expectedExistingHash();
		FileState existing = observed.get(file(key));
		return existing != null && existing.regularFile() ? existing.sha1() : null;
	}

	private Content existingContent(FileKey key, String hash) {
		if (hash == null) return null;
		FileState state = observed.get(file(key));
		return new Content(
				hash,
				state != null && state.regularFile() && UpdatePlanner.hashesEqual(state.sha1(), hash) ? state.size()
						: -1);
	}

	/** The canonical plan: one row per file, the review consequences derived from the work rows, and the sorted relations. */
	UpdatePlan finalState(
			String modpackId,
			PackTarget packTarget,
			ClientConfigFieldsV3 plannedClientConfig,
			Map<FileKey, FileState> originalFiles,
			Map<String, ModpackContentItem> targetItems,
			OwnershipLedger ledger,
			boolean removal,
			Function<String, InstanceTree.TrackedFile> priorGameDir) {
		List<FileEdit> rows = names.entrySet()
				.stream()
				.sorted(Comparator.comparing(Map.Entry::getValue, FileKey.ORDER))
				.map(entry -> {
					FileKey key = entry.getValue();
					FileEdit decision = edits.get(entry.getKey());
					Content before = decision != null ? decision.before()
							: existingContent(entry.getKey(), observedHash(entry.getKey()));
					Preserve preserve = preservations.get(entry.getKey());
					PreservationProof proof = preserve != null && preserve.spelling().equals(key) ? preserve.proof()
							: null;
					return new FileEdit(
							key.root(), key.relativePath(), before, content(projected(entry.getKey())),
							decision == null || decision.beforeKnown(), proof,
							decision != null && decision.generatedCopy(), null);
				})
				.toList();
		return new UpdatePlan(
				modpackId, packTarget, rows, plannedClientConfig, restartReasons,
				conflicts.stream().sorted(Comparator.comparing(Conflict::conflictId)).toList(), consequences(
						work(), originalFiles, targetItems, ledger, restartReasons, removal, priorGameDir, this::file));
	}

	private String observedHash(FileKey key) {
		FileState state = observed.get(key);
		return state != null && state.regularFile() ? state.sha1() : null;
	}

	private static FileState state(Content content) {
		return content == null ? null : new FileState(content.sha1(), content.size(), true);
	}

	private static Content content(FileState state) {
		return state == null || !state.regularFile() ? null : new Content(state.sha1(), state.size());
	}

	private static ChangeSet consequences(
			List<FileEdit> operations,
			Map<FileKey, FileState> originalFiles,
			Map<String, ModpackContentItem> targetFiles,
			OwnershipLedger ledger,
			Set<RestartReason> restartReasons,
			boolean removal,
			Function<String, InstanceTree.TrackedFile> priorGameDir,
			UnaryOperator<FileKey> file) {
		Set<FileKey> operated = operations.stream()
				.map(operation -> file.apply(new FileKey(operation.root(), operation.relativePath())))
				.collect(Collectors.toSet());
		List<ChangeSet.Change> changes = new ArrayList<>();
		for (FileEdit operation : operations) {
			FileKey key = new FileKey(operation.root(), operation.relativePath());
			FileState before = originalFiles.get(key);
			ModpackContentItem after = targetFiles.get(operation.relativePath());
			OwnershipLedger.Entry ownership = ledger.entries().get(operation.relativePath());
			boolean deleted = operation.after() == null;
			ChangeSet.Kind kind;
			if (deleted) {
				kind = ChangeSet.Kind.REMOVED;
			} else if (before == null || !before.regularFile()) {
				kind = ChangeSet.Kind.ADDED;
			} else {
				kind = ChangeSet.Kind.MODIFIED;
			}
			String beforeHash = before == null || !HashUtils.isSha1(before.sha1()) ? null : before.sha1();
			String afterHash = deleted ? null : operation.expectedHash();
			String contentKind = after == null ? null : ModpackContentType.kindForPath(after.file);
			List<String> featureIds = ownership == null ? List.of() : List.copyOf(ownership.historicalGroupIds());
			long size;
			if (deleted) {
				size = before == null ? 0 : Math.max(0, before.size());
			} else {
				size = operation.expectedSize();
			}
			Long beforeSize = kind != ChangeSet.Kind.REMOVED && before != null && before.regularFile()
					? Math.max(0, before.size())
					: null;
			changes.add(
					new ChangeSet.Change(
							operation.relativePath(), kind,
							List.of(
									new ChangeSet.Occurrence(
											operation.root().name(), operation.relativePath(), size, beforeSize,
											beforeHash, afterHash, contentKind, featureIds, List.of()))));
		}
		Set<String> targetPaths = targetFiles.keySet();
		for (OwnershipLedger.Entry ledgerEntry : ledger.entries().values()) {
			if (!removal && targetPaths.contains(ledgerEntry.logicalPath())) continue;
			Optional<FileKey> optionalKey = UpdatePlanner.managedCleanupKey(ledgerEntry.logicalPath());
			if (optionalKey.isEmpty()) continue;
			FileKey key = optionalKey.get();
			FileState current = originalFiles.get(key);
			if (current == null || operated.contains(file.apply(key))) continue;
			if (removal && UpdatePlanner.matches(current, priorGameDir.apply(ledgerEntry.logicalPath()))) continue;
			ChangeSet.Kind kind;
			if (!current.regularFile()) {
				kind = ChangeSet.Kind.UNSAFE;
			} else if (!HashUtils.isSha1(current.sha1()) || current.size() < 0) {
				kind = ChangeSet.Kind.PRESERVED_UNAVAILABLE;
			} else if (!UpdatePlanner.owned(ledgerEntry, current.sha1(), current.size())) {
				kind = ChangeSet.Kind.PRESERVED_CHANGED;
			} else {
				kind = removal ? ChangeSet.Kind.PRESERVED_UNAVAILABLE : ChangeSet.Kind.PRESERVED_OUTSIDE;
			}
			String beforeHash = HashUtils.isSha1(current.sha1()) ? current.sha1() : null;
			changes.add(
					new ChangeSet.Change(
							key.relativePath(), kind,
							List.of(
									new ChangeSet.Occurrence(
											key.root().name(), key.relativePath(), Math.max(0, current.size()), null,
											beforeHash, null, null, List.copyOf(ledgerEntry.historicalGroupIds()),
											List.of()))));
		}
		List<ChangeSet.Effect> effects = restartReasons.stream()
				.map(reason -> ChangeSet.Effect.restart(reason.name()))
				.toList();
		return ChangeSet.of(changes, effects);
	}
}
