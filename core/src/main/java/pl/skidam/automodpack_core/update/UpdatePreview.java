package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelection;
import pl.skidam.automodpack_core.update.UpdatePlan.Conflict;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** Player-facing projection of one immutable reconciliation decision. */
public final class UpdatePreview {
	private final UpdatePlan decision;
	private final ChangeSet changeSet;
	private final GroupConsequences groupConsequences;
	private final String patchNotes;
	private final List<JournalEntry> journal;
	private final Mode mode;
	private final Map<String, String> featureNames;
	private final Set<String> mergedPaths;
	private final List<String> unownedLocalMods;
	private final Long remainingWireBytes;

	private UpdatePreview(UpdatePlan decision, GroupConsequences groupConsequences, String patchNotes,
			List<JournalEntry> journal, Mode mode, ChangeSet changeSet, Map<String, String> featureNames,
			Set<String> mergedPaths, List<String> unownedLocalMods, Long remainingWireBytes) {
		this.decision = Objects.requireNonNull(decision, "reconciliation decision");
		this.changeSet = Objects.requireNonNull(changeSet, "reconciliation consequences");
		this.groupConsequences = Objects.requireNonNull(groupConsequences, "group consequences");
		this.patchNotes = patchNotes == null ? "" : patchNotes.replace("\r\n", "\n");
		this.journal = List.copyOf(Objects.requireNonNull(journal, "journal"));
		this.mode = Objects.requireNonNull(mode, "mode");
		this.featureNames = Map.copyOf(new TreeMap<>(featureNames == null ? Map.of() : featureNames));
		this.mergedPaths = Set.copyOf(mergedPaths == null ? Set.of() : mergedPaths);
		this.unownedLocalMods = List.copyOf(unownedLocalMods == null ? List.of() : unownedLocalMods);
		this.remainingWireBytes = remainingWireBytes;
	}

	public static UpdatePreview create(
			UpdatePlan decision,
			GroupSelection selection,
			Mode mode,
			String patchNotes,
			List<JournalEntry> journal) {
		Objects.requireNonNull(decision, "reconciliation decision");
		GroupConsequences consequences = selection == null ? new GroupConsequences(Set.of(), Set.of(), Set.of())
				: new GroupConsequences(selection.selectedGroups(), uninstalledRequests(selection), Set.of());
		return new UpdatePreview(
				decision, consequences, patchNotes, journal, mode, decision.consequences(), Map.of(), Set.of(),
				List.of(), null);
	}

	/** Picks this pack will not install: groups that vanished and groups this platform cannot install. */
	private static Set<String> uninstalledRequests(GroupSelection selection) {
		Set<String> lost = new TreeSet<>(selection.staleGroups());
		lost.addAll(selection.requestedUnavailableGroups());
		return lost;
	}

	public static UpdatePreview create(UpdatePlan decision, GroupSelection selection, Mode mode) {
		return create(decision, selection, mode, "", List.of());
	}

	/** Update preview of one target advance: the journal entries published after the installed state and its newest entry's patch notes. */
	public static UpdatePreview forUpdate(
			UpdatePlan decision,
			GroupSelection selection,
			List<JournalEntry> journal,
			String installedToken) {
		List<JournalEntry> tail = journalTail(journal, installedToken);
		return create(decision, selection, Mode.UPDATE, tail.isEmpty() ? "" : tail.get(tail.size() - 1).notes(), tail);
	}

	/** The journal entries published after the installed state: after the installed token, or the whole journal when it is gone. */
	public static List<JournalEntry> journalTail(List<JournalEntry> journal, String installedToken) {
		for (int index = journal.size() - 1; index >= 0; index--) {
			if (journal.get(index).contentToken().equals(installedToken)) {
				return journal.subList(index + 1, journal.size());
			}
		}
		return journal;
	}

	/** The canonical logical consequences decided during reconciliation planning. */
	public ChangeSet changeSet() {
		return changeSet;
	}

	/** The immutable reconciliation decision this preview projects. */
	public UpdatePlan plan() {
		return decision;
	}

	/** The complete file set the decision would leave on disk, for the browser's Show all files view. */
	public ChangeSet finalContents() {
		List<ChangeSet.Change> changes = new ArrayList<>();
		for (UpdatePlan.FileEdit file : decision.files()) {
			if (file.after() == null) continue;
			String location = file.root().name();
			changes.add(
					new ChangeSet.Change(
							file.relativePath(), ChangeSet.Kind.PRESERVED,
							List.of(
									new ChangeSet.Occurrence(
											location, file.relativePath(), file.expectedSize(), null, null,
											file.expectedHash(), null, List.of(), List.of()))));
		}
		return ChangeSet.of(changes);
	}

	public GroupConsequences groupConsequences() {
		return groupConsequences;
	}

	public List<JournalEntry> journal() {
		return journal;
	}

	public Mode mode() {
		return mode;
	}

	public Map<String, String> featureNames() {
		return featureNames;
	}

	/** Logical paths shipped as partial-config merges in this preview's manifest. */
	public Set<String> mergedPaths() {
		return mergedPaths;
	}

	/** Direct mods files the plan leaves untouched, in display order: the review offers to keep or move them aside. */
	public List<String> unownedLocalMods() {
		return unownedLocalMods;
	}

	public UpdatePreview withUnownedLocalMods(List<String> paths) {
		return new UpdatePreview(
				decision, groupConsequences, patchNotes, journal, mode, changeSet, featureNames, mergedPaths,
				paths == null ? List.of() : new ArrayList<>(new TreeSet<>(paths)), remainingWireBytes);
	}

	public UpdatePreview withNewGroups(Set<String> newGroups) {
		GroupConsequences updated = new GroupConsequences(
				groupConsequences.resolvedGroups(), groupConsequences.staleGroups(), newGroups);
		return new UpdatePreview(
				decision, updated, patchNotes, journal, mode, changeSet, featureNames, mergedPaths, unownedLocalMods,
				remainingWireBytes);
	}

	/** Adds presentation names (unnamed groups present their id) without reclassifying any planned disposition. */
	public UpdatePreview withFeatureManifest(GroupManifest manifest) {
		Objects.requireNonNull(manifest, "feature manifest");
		Map<String, String> names = new TreeMap<>();
		Map<String, List<String>> ownersByPath = new TreeMap<>();
		manifest.groups().forEach((groupId, group) -> {
			names.put(groupId, manifest.displayName(groupId));
			group.files()
					.keySet()
					.forEach(path -> ownersByPath.computeIfAbsent(path, ignored -> new ArrayList<>()).add(groupId));
		});
		List<ChangeSet.Change> changes = new ArrayList<>(changeSet.changes().size());
		for (ChangeSet.Change change : changeSet.changes()) {
			List<String> owners = ownersByPath.get(change.logicalPath());
			if (owners == null) {
				changes.add(change);
				continue;
			}
			changes.add(
					new ChangeSet.Change(
							change.logicalPath(), change.kind(),
							change.occurrences()
									.stream()
									.map(
											occurrence -> new ChangeSet.Occurrence(
													occurrence.location(), occurrence.logicalPath(), occurrence.size(),
													occurrence.beforeSize(), occurrence.beforeHash(),
													occurrence.afterHash(), occurrence.contentKind(), owners,
													occurrence.references()))
									.toList()));
		}
		return new UpdatePreview(
				decision, groupConsequences, patchNotes, journal, mode, ChangeSet.of(changes, changeSet.effects()),
				names, manifest.mergedPaths(), unownedLocalMods, remainingWireBytes);
	}

	public UpdatePreview withReferences(ChangeSet.ReferenceProvider provider) {
		return new UpdatePreview(
				decision, groupConsequences, patchNotes, journal, mode, changeSet.withReferences(provider),
				featureNames, mergedPaths, unownedLocalMods, remainingWireBytes);
	}

	/** Re-labels the presentation mode without changing any planned disposition. */
	public UpdatePreview withMode(Mode mode) {
		return new UpdatePreview(
				decision, groupConsequences, patchNotes, journal, mode, changeSet, featureNames, mergedPaths,
				unownedLocalMods, remainingWireBytes);
	}

	/** Remaining wire bytes for this preview, after CAS hits and finished staging slices. */
	public UpdatePreview withRemainingWireBytes(long bytes) {
		if (bytes < 0) throw new IllegalArgumentException("Remaining wire bytes cannot be negative");
		return new UpdatePreview(
				decision, groupConsequences, patchNotes, journal, mode, changeSet, featureNames, mergedPaths,
				unownedLocalMods, bytes);
	}

	public long addedBytes() {
		return bytesOf(ChangeSet.Kind.ADDED);
	}

	public long changedBytes() {
		return bytesOf(ChangeSet.Kind.MODIFIED);
	}

	public long uncachedAcquisitionBytes() {
		if (remainingWireBytes != null) return remainingWireBytes;
		return decision.files()
				.stream()
				.filter(
						file -> file.root() == Root.PROJECTION && file.after() != null && file.hasWork()
								&& !file.landed())
				.mapToLong(file -> file.after().size())
				.sum();
	}

	public String latestPatchNotes() {
		return patchNotes;
	}

	public Set<RestartReason> restartReasons() {
		return decision.restartReasons();
	}

	/** In-game restart demand for this preview. Preload never shows this screen. */
	public RestartDemand restartDemand() {
		List<String> paths = new ArrayList<>();
		boolean reloadsOptions = reloadsOptions();
		for (ChangeSet.Change change : changeSet.changes()) {
			if (change.kind() == ChangeSet.Kind.ADDED || change.kind() == ChangeSet.Kind.MODIFIED
					|| change.kind() == ChangeSet.Kind.REMOVED) {
				if (reloadsOptions && OptionsReload.isOptionsPath(change.logicalPath())) continue;
				paths.add(change.logicalPath());
			}
		}
		return RestartPolicy.inGame(decision.restartReasons(), paths);
	}

	private boolean reloadsOptions() {
		for (FileEdit file : decision.files()) {
			if (file.root() == Root.GAME_DIR && OptionsReload.isOptionsPath(file.relativePath()) && file.hasWork()
					&& file.after() != null) {
				return true;
			}
		}
		return false;
	}

	public List<Conflict> conflicts() {
		return decision.conflicts();
	}

	private long bytesOf(ChangeSet.Kind kind) {
		return changeSet.changes()
				.stream()
				.filter(change -> change.kind() == kind)
				.mapToLong(
						change -> change.occurrences().stream().mapToLong(ChangeSet.Occurrence::size).max().orElse(0))
				.sum();
	}

	public record GroupConsequences(Set<String> resolvedGroups, Set<String> staleGroups, Set<String> newGroups) {
		public GroupConsequences {
			resolvedGroups = immutable(resolvedGroups);
			staleGroups = immutable(staleGroups);
			newGroups = immutable(newGroups);
		}

		private static Set<String> immutable(Set<String> values) {
			return Set.copyOf(new TreeSet<>(values == null ? Set.of() : values));
		}
	}

	public enum Mode {
		UPDATE, DEACTIVATION, REMOVAL, ROLLBACK
	}
}
