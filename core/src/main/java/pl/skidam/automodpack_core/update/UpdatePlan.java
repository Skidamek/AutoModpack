package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Immutable prepared reconciliation decision. A class, not a record: the Gson shipped in Minecraft 1.18 cannot
 * deserialize records, and this object is the durable plan on {@link UpdateTransaction}.
 *
 * <p>
 * Every physical file the plan decides or observed is one {@link FileEdit}: its before and after content, whether the
 * bytes were preserved, and whether the row is a generated copy. Work, the final projection, baseline captures, and
 * the generated-copy index are derived from those rows instead of being separate spellings of the same file.
 */
public final class UpdatePlan {
	private static final String LAUNCHER_SWITCH = "launcher.switch";

	private String modpackId;
	private String contentToken;
	private String policySha1;
	private String ledgerDigest;
	private List<FileEdit> files;
	private Set<RestartReason> restartReasons;
	private List<Conflict> conflicts;
	private ChangeSet consequences;
	private transient PackTarget packTarget;

	public UpdatePlan() {}

	public UpdatePlan(String modpackId, PackTarget packTarget, List<FileEdit> files, Set<RestartReason> restartReasons,
			List<Conflict> conflicts, ChangeSet consequences) {
		this.packTarget = Objects.requireNonNull(packTarget, "packTarget");
		if (modpackId != null && !modpackId.equals(packTarget.modpackId())) {
			throw new IllegalArgumentException("Plan and pack target modpack IDs disagree");
		}
		this.modpackId = packTarget.modpackId();
		this.contentToken = packTarget.contentToken();
		this.policySha1 = packTarget.policySha1();
		this.ledgerDigest = packTarget.ledgerDigest();
		initCommon(files, restartReasons, conflicts, consequences);
	}

	private UpdatePlan(String modpackId, List<FileEdit> files, Set<RestartReason> restartReasons,
			ChangeSet consequences) {
		this.modpackId = modpackId == null || modpackId.isBlank() ? "" : ModpackId.requireValid(modpackId);
		this.contentToken = "";
		this.policySha1 = "";
		this.ledgerDigest = "";
		initCommon(files, restartReasons, List.of(), consequences);
	}

	public static UpdatePlan forTimelineRestore(
			String activeModpackId,
			List<FileEdit> files,
			Set<RestartReason> restartReasons,
			ChangeSet consequences) {
		return new UpdatePlan(activeModpackId, files, restartReasons, consequences);
	}

	private void initCommon(
			List<FileEdit> files,
			Set<RestartReason> restartReasons,
			List<Conflict> conflicts,
			ChangeSet consequences) {
		if (files == null || conflicts == null) throw new IllegalArgumentException("Update plan fields are incomplete");
		List<FileEdit> validated = new ArrayList<>(files.size());
		for (FileEdit file : files) validated.add(Objects.requireNonNull(file, "file edit").validated());
		this.files = List.copyOf(validated);
		this.restartReasons = stableSet(restartReasons);
		this.conflicts = List.copyOf(conflicts);
		this.consequences = Objects.requireNonNull(consequences, "reconciliation consequences").validated();
	}

	public UpdatePlan validated() {
		if (hasPackTarget()) {
			return new UpdatePlan(
					modpackId, new PackTarget(modpackId, contentToken, policySha1, ledgerDigest), files, restartReasons,
					conflicts, consequences);
		}
		return new UpdatePlan(modpackId, files, restartReasons, consequences);
	}

	boolean hasPackTarget() {
		return contentToken != null && !contentToken.isEmpty();
	}

	public String modpackId() {
		return modpackId == null ? "" : modpackId;
	}

	public PackTarget packTarget() {
		if (!hasPackTarget()) return null;
		if (packTarget == null) packTarget = new PackTarget(modpackId, contentToken, policySha1, ledgerDigest);
		return packTarget;
	}

	/** Every file the plan observed or decided, in final-state order. */
	public List<FileEdit> files() {
		return files;
	}

	/** The work still owed: non-projection rows whose before and after differ. */
	public List<FileEdit> operations() {
		return files.stream()
				.filter(file -> file.root() != Root.PROJECTION && file.hasWork() && !file.landed())
				.sorted(FileEdit.ORDER)
				.toList();
	}

	/** Whether this plan moves any bytes at all, including a projection-only generation advance. */
	public boolean hasWork() {
		return files.stream().anyMatch(FileEdit::hasWork);
	}

	/** The logical paths this plan writes or removes. */
	public Set<String> changedPaths() {
		Set<String> paths = new LinkedHashSet<>();
		for (FileEdit file : files) {
			if (file.hasWork() && file.relativePath() != null && !file.relativePath().isBlank()) {
				paths.add(file.relativePath());
			}
		}
		return paths;
	}

	/** Whether a live mod service may carry this plan into the running game: it changes pack mods and nothing forces a relaunch. */
	public boolean changesModsLive() {
		for (RestartReason reason : restartReasons) {
			if (reason.blocksHotLoad()) return false;
		}
		return files.stream()
				.anyMatch(
						file -> file.root() == Root.PROJECTION && file.hasWork()
								&& ModpackPathPolicy.isModPath(file.relativePath()));
	}

	/** This plan over other rows; everything it decided about the pack stays. */
	UpdatePlan withFiles(List<FileEdit> replacement) {
		if (!hasPackTarget()) return new UpdatePlan(modpackId, replacement, restartReasons, consequences);
		return new UpdatePlan(modpackId, packTarget(), replacement, restartReasons, conflicts, consequences);
	}

	/** The plan without the overlay rows an rc.7 journal still names: they are the player's and no apply writes them. */
	UpdatePlan withoutLegacyOverlayRows() {
		if (files.stream().noneMatch(file -> file.root() == Root.OVERLAY)) return this;
		return withFiles(files.stream().filter(file -> file.root() != Root.OVERLAY).toList());
	}

	/**
	 * Marks exactly the rows a stage completed as landed and leaves every other row untouched, so a row whose stage has
	 * not run yet stays owed: a replay never writes its own before-state back over a player's edit and never restages a
	 * finished projection.
	 */
	UpdatePlan withCompletedRows(List<FileEdit> completed) {
		Set<FileKey> done = completed.stream().map(FileEdit::key).collect(Collectors.toSet());
		List<FileEdit> kept = new ArrayList<>(files.size());
		for (FileEdit file : files) kept.add(done.contains(file.key()) ? file.done() : file);
		if (!hasPackTarget()) return withFiles(kept);
		Set<String> owedGamePaths = kept.stream()
				.filter(file -> file.root() == Root.GAME_DIR && file.hasWork() && !file.landed())
				.map(file -> LogicalPath.normalize(file.relativePath()))
				.collect(Collectors.toSet());
		List<Conflict> owedConflicts = conflicts.stream()
				.filter(conflict -> owedGamePaths.contains(conflict.sourcePath()))
				.toList();
		return new UpdatePlan(modpackId, packTarget(), kept, restartReasons, owedConflicts, consequences);
	}

	public Set<RestartReason> restartReasons() {
		return restartReasons;
	}

	public List<Conflict> conflicts() {
		return conflicts;
	}

	public List<NestedCopy> generatedCopies() {
		return files.stream()
				.filter(file -> file.generatedCopy() && file.after() != null)
				.map(file -> new NestedCopy(file.relativePath(), file.after().sha1(), file.after().size()))
				.sorted(Comparator.comparing(NestedCopy::relativePath))
				.toList();
	}

	public ChangeSet consequences() {
		return consequences;
	}

	/** Whether a rebuilt plan still means the same approved outcome: target generation, destination files, and generated copies. */
	public boolean sameOutcome(UpdatePlan candidate) {
		Objects.requireNonNull(candidate, "candidate plan");
		return modpackId().equals(candidate.modpackId()) && Objects.equals(packTarget(), candidate.packTarget())
				&& sameDestinations(candidate) && generatedCopies().equals(candidate.generatedCopies());
	}

	/**
	 * Compares the approved destinations: every projection row and every game-directory row touched by either plan must
	 * land on the exact same state, while untouched no-work game-directory rows (such as an editable config the game
	 * edited between plan and replan) do not invalidate an unrelated outcome.
	 */
	private boolean sameDestinations(UpdatePlan candidate) {
		Map<FileKey, FileEdit> ours = destinationByKey();
		Map<FileKey, FileEdit> theirs = candidate.destinationByKey();
		Set<FileKey> keys = new LinkedHashSet<>(ours.keySet());
		keys.addAll(theirs.keySet());
		for (FileKey key : keys) {
			FileEdit first = ours.get(key);
			FileEdit second = theirs.get(key);
			if (key.root() == Root.GAME_DIR && (first == null || !first.hasWork())
					&& (second == null || !second.hasWork())) {
				continue;
			}
			if (first == null || second == null) return false;
			if (!Objects.equals(first.after(), second.after()) || first.generatedCopy() != second.generatedCopy()) {
				return false;
			}
		}
		return true;
	}

	/** The approved destinations that remain, never leftover absent rows from already-applied deletes. */
	private Map<FileKey, FileEdit> destinationByKey() {
		Map<FileKey, FileEdit> byKey = new LinkedHashMap<>();
		for (FileEdit file : files) {
			if (file.after() != null) byKey.put(file.key(), file);
		}
		return byKey;
	}

	public UpdatePlan withRestartReason(RestartReason reason) {
		LinkedHashSet<RestartReason> reasons = new LinkedHashSet<>(restartReasons);
		if (!reasons.add(Objects.requireNonNull(reason, "restart reason"))) return this;
		ChangeSet updated = consequences.withEffects(List.of(ChangeSet.Effect.restart(reason.name())));
		if (!hasPackTarget()) return new UpdatePlan(modpackId, files, reasons, updated);
		return new UpdatePlan(modpackId, packTarget(), files, reasons, conflicts, updated);
	}

	public UpdatePlan withRestartReasons(Collection<RestartReason> reasons) {
		return reasons.stream().reduce(this, UpdatePlan::withRestartReason, (first, second) -> second);
	}

	public UpdatePlan withLauncherSwitch(LauncherVersionSwapper.Switch launcherSwitch) {
		if (launcherSwitch == null) return this;
		UpdatePlan plan = withRestartReasons(launcherSwitch.axes().stream().map(RestartReason::of).toList());
		ChangeSet updated = plan.consequences
				.withEffects(List.of(new ChangeSet.Effect(LAUNCHER_SWITCH, launcherSwitch.versions().encode())));
		if (!hasPackTarget()) return new UpdatePlan(modpackId, files, plan.restartReasons, updated);
		return new UpdatePlan(modpackId, packTarget(), files, plan.restartReasons, conflicts, updated);
	}

	/** The launcher versions this plan switches, or null. */
	public LauncherVersionSwapper.Switch launcherSwitch() {
		EnumSet<LauncherVersionSwapper.Axis> axes = EnumSet.noneOf(LauncherVersionSwapper.Axis.class);
		for (RestartReason reason : restartReasons) {
			if (reason.axis != null) axes.add(reason.axis);
		}
		if (axes.isEmpty()) return null;
		LauncherVersionSwapper.Versions recorded = null;
		for (ChangeSet.Effect effect : consequences == null ? List.<ChangeSet.Effect>of() : consequences.effects()) {
			if (LAUNCHER_SWITCH.equals(effect.category())) {
				recorded = LauncherVersionSwapper.Versions.decode(effect.value());
			}
		}
		return recorded == null ? null : new LauncherVersionSwapper.Switch(axes, recorded);
	}

	private static <T> Set<T> stableSet(Set<T> values) {
		if (values == null || values.isEmpty()) return Set.of();
		return Collections.unmodifiableSet(new LinkedHashSet<>(values));
	}

	public enum Root {
		PROJECTION,
		/**
		 * Only parsed: rc.7 plans and timeline snapshots name overlay rows, and their hashes cover them. A journal drops
		 * these rows as it is read, and nothing writes them. Goes with the next journal and timeline schema version.
		 */
		OVERLAY,
		GAME_DIR
	}

	public enum OperationType {
		INSTALL_OBJECT, DELETE
	}

	/**
	 * Why an applied plan mentions a relaunch. {@link #blocksHotLoad()} is the preload half of
	 * {@link RestartPolicy}: the loader version and the vanilla {@code mods/} tree this boot cannot
	 * re-scan. Selection reasons only narrate the run. In-game demand also looks at changed paths, so a
	 * projection-only mod update with no reason here is still {@link RestartDemand#REQUIRED} in-game.
	 */
	public enum RestartReason {
		REMOVED_LOCAL_MODS(true, true),
		CORRECTED_FILE_LOCATIONS(true, true),
		FIXED_NESTED_MODS(true, true),
		REMOVED_DUPLICATE_MODS(true, true),
		REMOVED_STANDARD_MODS(true, true),
		CHANGED_LOADER_VERSION(true, false, LauncherVersionSwapper.Axis.LOADER_VERSION),
		CHANGED_LOADER_TYPE(true, false, LauncherVersionSwapper.Axis.LOADER_TYPE),
		CHANGED_GAME_VERSION(true, false, LauncherVersionSwapper.Axis.GAME_VERSION),
		MANUAL_VERSION_SWITCH(true, false),
		CHANGED_GROUP_SELECTION(false, false),
		SELECTED_MODPACK(false, false);

		private final boolean blocksHotLoad;
		private final boolean standardModsMutation;
		/** The launcher axis this reason switches, or null when it is no launcher switch. */
		private final LauncherVersionSwapper.Axis axis;

		RestartReason(boolean blocksHotLoad, boolean standardModsMutation) {
			this(blocksHotLoad, standardModsMutation, null);
		}

		RestartReason(boolean blocksHotLoad, boolean standardModsMutation, LauncherVersionSwapper.Axis axis) {
			this.blocksHotLoad = blocksHotLoad;
			this.standardModsMutation = standardModsMutation;
			this.axis = axis;
		}

		static RestartReason of(LauncherVersionSwapper.Axis axis) {
			for (RestartReason reason : values()) {
				if (reason.axis == axis) return reason;
			}
			throw new IllegalArgumentException("No restart reason switches " + axis);
		}

		/** True when preload cannot absorb this change in the same boot. */
		public boolean blocksHotLoad() {
			return blocksHotLoad;
		}

		/** True when this reason only reflects a standard {@code mods/} file mutation that a pre-discovery loader can absorb in-place. */
		public boolean isStandardModsMutation() {
			return standardModsMutation;
		}
	}

	public enum PreservationProof {
		ACTIVE_LEDGER, SERVER_LEDGER, PLAYER_CONSENT
	}

	/** A persisted content identity; {@code null} where a side of a {@link FileEdit} is absent. */
	public static final class Content {
		private String sha1;
		private long size;

		public Content() {}

		public Content(String sha1, long size) {
			this.sha1 = sha1;
			this.size = size;
		}

		public String sha1() {
			return sha1;
		}

		public long size() {
			return size;
		}

		/** Whether this content is the same bytes, treating a negative size on either side as unknown rather than unequal. */
		public boolean matches(Content other) {
			if (other == null) return false;
			return (size < 0 || other.size < 0 || size == other.size) && Objects.equals(sha1, other.sha1);
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof Content other)) return false;
			return size == other.size && Objects.equals(sha1, other.sha1);
		}

		@Override
		public int hashCode() {
			return Objects.hash(sha1, size);
		}
	}

	/** One relation between the player's standard-directory file and the pack's copy of it. */
	public static final class Conflict {
		private String modpackId;
		private String conflictId;
		private Set<String> modIds;
		private String sourcePath;
		private String targetPath;

		public Conflict() {}

		public Conflict(String modpackId, String conflictId, Set<String> modIds, String sourcePath, String targetPath) {
			this.modpackId = modpackId;
			this.conflictId = conflictId;
			this.modIds = modIds;
			this.sourcePath = sourcePath;
			this.targetPath = targetPath;
			validate();
		}

		public void validate() {
			ModpackId.requireValid(modpackId);
			if (!HashUtils.isCanonicalSha1(conflictId)) throw new IllegalArgumentException("Invalid conflict ID");
			LinkedHashSet<String> normalizedIds = new LinkedHashSet<>();
			if (modIds != null) {
				for (String modId : modIds) {
					if (modId == null || modId.isBlank()) {
						throw new IllegalArgumentException("Conflict mod ID is missing");
					}
					normalizedIds.add(modId.toLowerCase(Locale.ROOT));
				}
			}
			if (normalizedIds.isEmpty()) throw new IllegalArgumentException("Conflict has no mod IDs");
			modIds = Collections.unmodifiableSet(new TreeSet<>(normalizedIds));
			sourcePath = LogicalPath.requireCanonical(sourcePath);
			targetPath = LogicalPath.requireCanonical(targetPath);
		}

		public String conflictId() {
			return conflictId;
		}

		public String sourcePath() {
			return sourcePath;
		}

		public String targetPath() {
			return targetPath;
		}
	}

	/** One row per physical file: what must be there before, what must be there after, and why the bytes survive. */
	public static final class FileEdit {
		public static final Comparator<FileEdit> ORDER = Comparator.comparing((FileEdit file) -> file.after() == null)
				.thenComparingInt(file -> file.root().ordinal())
				.thenComparing(FileEdit::relativePath);
		private Root root;
		/** Only parsed: an rc.7 overlay row's pack, kept so that journal's plan digest still verifies. */
		private String overlayPackId;
		private String relativePath;
		private Content before;
		private Content after;
		private Boolean beforeKnown;
		private PreservationProof preservation;
		private Boolean generatedCopy;
		private Boolean landed;

		public FileEdit() {}

		public FileEdit(Root root, String relativePath, Content before, Content after) {
			this(root, "", relativePath, before, after, null, null, null, null);
		}

		public FileEdit(Root root, String relativePath, Content before, Content after, Boolean beforeKnown,
				PreservationProof preservation, Boolean generatedCopy, Boolean landed) {
			this(root, "", relativePath, before, after, beforeKnown, preservation, generatedCopy, landed);
		}

		private FileEdit(Root root, String overlayPackId, String relativePath, Content before, Content after,
				Boolean beforeKnown, PreservationProof preservation, Boolean generatedCopy, Boolean landed) {
			this.root = root;
			this.overlayPackId = overlayPackId == null || overlayPackId.isEmpty() ? null : overlayPackId;
			this.relativePath = relativePath;
			this.before = before;
			this.after = after;
			this.beforeKnown = Boolean.FALSE.equals(beforeKnown) ? Boolean.FALSE : null;
			this.preservation = preservation;
			this.generatedCopy = Boolean.TRUE.equals(generatedCopy) ? Boolean.TRUE : null;
			this.landed = Boolean.TRUE.equals(landed) ? Boolean.TRUE : null;
		}

		public FileEdit validated() {
			return new FileEdit(
					root, overlayPackId, relativePath, before, after, beforeKnown, preservation, generatedCopy, landed);
		}

		public Root root() {
			return root;
		}

		public String relativePath() {
			return relativePath;
		}

		public Content before() {
			return before;
		}

		public Content after() {
			return after;
		}

		public boolean beforeKnown() {
			return !Boolean.FALSE.equals(beforeKnown);
		}

		public PreservationProof preservation() {
			return preservation;
		}

		public boolean generatedCopy() {
			return Boolean.TRUE.equals(generatedCopy);
		}

		public boolean landed() {
			return Boolean.TRUE.equals(landed);
		}

		public FileKey key() {
			return new FileKey(root, relativePath);
		}

		public boolean hasWork() {
			if (!beforeKnown()) return true;
			if (after == null) return before != null;
			return before == null || !after.matches(before);
		}

		public String expectedHash() {
			return after == null ? null : after.sha1();
		}

		public long expectedSize() {
			return after == null ? -1 : after.size();
		}

		public String expectedExistingHash() {
			return before == null ? null : before.sha1();
		}

		public OperationType operation() {
			return after != null ? OperationType.INSTALL_OBJECT : OperationType.DELETE;
		}

		/**
		 * Marks a row as landed without dropping its preservation proof: a replay reads that proof to clear the player's
		 * consent tombstones and to keep the durable metadata describing why the bytes survived.
		 */
		public FileEdit done() {
			if (!hasWork() || landed()) return this;
			return new FileEdit(
					root, overlayPackId, relativePath, before, after, beforeKnown, preservation, generatedCopy,
					Boolean.TRUE);
		}

		/** The same decision over other bytes on the disk. */
		FileEdit startingFrom(Content present) {
			return new FileEdit(
					root, overlayPackId, relativePath, present, after, Boolean.TRUE, preservation, generatedCopy, null);
		}

		/** This row as still to write, whatever an older journal recorded about it. */
		FileEdit owed() {
			return new FileEdit(
					root, overlayPackId, relativePath, before, after, beforeKnown, preservation, generatedCopy, null);
		}

		public FileEdit generated() {
			return new FileEdit(
					root, overlayPackId, relativePath, before, after, beforeKnown, preservation, Boolean.TRUE, landed);
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof FileEdit other)) return false;
			return root == other.root && Objects.equals(relativePath, other.relativePath)
					&& Objects.equals(after, other.after);
		}

		@Override
		public int hashCode() {
			return Objects.hash(root, relativePath, after);
		}
	}

	public record FileKey(Root root, String relativePath) {
		public static final Comparator<FileKey> ORDER = Comparator.comparing((FileKey key) -> key.root().ordinal())
				.thenComparing(FileKey::relativePath);
	}

	public record FileState(String sha1, long size, boolean regularFile) {}

	public record ModInfo(
			String relativePath,
			String sha1,
			long size,
			String version,
			Set<String> ids,
			Set<String> dependencies) {
		public ModInfo {
			ids = normalizedSet(ids);
			dependencies = normalizedSet(dependencies);
		}
	}

	/** A generated bundle's identity, independent of the plan row it becomes. */
	public record NestedCopy(String relativePath, String sha1, long size) {
		public NestedCopy {
			relativePath = LogicalPath.requireCanonical(relativePath);
			if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Nested-copy SHA-1 is invalid");
			sha1 = HashUtils.normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Nested-copy size is invalid");
		}
	}

	private static Set<String> normalizedSet(Set<String> values) {
		LinkedHashSet<String> normalized = new LinkedHashSet<>();
		if (values != null) {
			for (String value : values) {
				if (value != null && !value.isBlank()) normalized.add(value.toLowerCase(Locale.ROOT));
			}
		}
		return Collections.unmodifiableSet(normalized);
	}
}
