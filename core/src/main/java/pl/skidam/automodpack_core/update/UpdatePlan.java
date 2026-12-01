package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Immutable prepared reconciliation decision. A class, not a record: the Gson shipped in Minecraft 1.18 cannot
 * deserialize records, and this object is the durable plan on {@link UpdateTransaction}.
 */
public final class UpdatePlan {
	private static final String LAUNCHER_SWITCH = "launcher.switch";

	private String modpackId;
	private String contentToken;
	private String policySha1;
	private String ledgerDigest;
	private List<Operation> operations;
	private List<ProjectedFile> projectedFinalState;
	private ClientConfigJsons.ClientConfigFieldsV3 plannedClientConfig;
	private Set<RestartReason> restartReasons;
	private List<Preservation> preservations;
	private List<BaselineCapture> baselineCaptures;
	private List<Conflict> conflicts;
	private List<NestedCopy> generatedCopies;
	private ChangeSet consequences;
	private transient PackTarget packTarget;

	public UpdatePlan() {}

	public UpdatePlan(String modpackId, PackTarget packTarget, List<Operation> operations, List<ProjectedFile> projectedFinalState,
			ClientConfigJsons.ClientConfigFieldsV3 plannedClientConfig, Set<RestartReason> restartReasons, List<Preservation> preservations,
			List<BaselineCapture> baselineCaptures, List<Conflict> conflicts, List<NestedCopy> generatedCopies, ChangeSet consequences) {
		this.packTarget = Objects.requireNonNull(packTarget, "packTarget");
		if (modpackId != null && !modpackId.equals(packTarget.modpackId())) throw new IllegalArgumentException("Plan and pack target modpack IDs disagree");
		this.modpackId = packTarget.modpackId();
		this.contentToken = packTarget.contentToken();
		this.policySha1 = packTarget.policySha1();
		this.ledgerDigest = packTarget.ledgerDigest();
		initCommon(operations, projectedFinalState, plannedClientConfig, restartReasons, preservations, baselineCaptures, conflicts, generatedCopies, consequences);
	}

	private UpdatePlan(String modpackId, List<Operation> operations, List<ProjectedFile> projectedFinalState, Set<RestartReason> restartReasons, ChangeSet consequences) {
		this.modpackId = modpackId == null || modpackId.isBlank() ? "" : ModpackId.requireValid(modpackId);
		this.contentToken = "";
		this.policySha1 = "";
		this.ledgerDigest = "";
		initCommon(operations, projectedFinalState, null, restartReasons, List.of(), List.of(), List.of(), List.of(), consequences);
	}

	public static UpdatePlan forTimelineRestore(String activeModpackId, List<Operation> operations, List<ProjectedFile> projectedFinalState, Set<RestartReason> restartReasons,
			ChangeSet consequences) {
		return new UpdatePlan(activeModpackId, operations, projectedFinalState, restartReasons, consequences);
	}

	private void initCommon(List<Operation> operations, List<ProjectedFile> projectedFinalState, ClientConfigJsons.ClientConfigFieldsV3 plannedClientConfig,
			Set<RestartReason> restartReasons, List<Preservation> preservations, List<BaselineCapture> baselineCaptures, List<Conflict> conflicts,
			List<NestedCopy> generatedCopies, ChangeSet consequences) {
		if (operations == null || projectedFinalState == null || preservations == null || baselineCaptures == null || conflicts == null || generatedCopies == null)
			throw new IllegalArgumentException("Update plan fields are incomplete");
		this.operations = List.copyOf(operations);
		this.projectedFinalState = List.copyOf(projectedFinalState);
		this.plannedClientConfig = plannedClientConfig;
		this.restartReasons = stableSet(restartReasons);
		this.preservations = List.copyOf(preservations);
		this.baselineCaptures = List.copyOf(baselineCaptures);
		this.conflicts = List.copyOf(conflicts);
		List<NestedCopy> copies = new ArrayList<>();
		for (NestedCopy copy : generatedCopies) copies.add(Objects.requireNonNull(copy, "generated copy").validated());
		this.generatedCopies = List.copyOf(copies);
		this.consequences = Objects.requireNonNull(consequences, "reconciliation consequences").validated();
	}

	public UpdatePlan validated() {
		if (hasPackTarget())
			return new UpdatePlan(modpackId, new PackTarget(modpackId, contentToken, policySha1, ledgerDigest), operations, projectedFinalState, plannedClientConfig, restartReasons,
					preservations, baselineCaptures, conflicts, generatedCopies, consequences);
		return new UpdatePlan(modpackId, operations, projectedFinalState, restartReasons, consequences);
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

	public List<Operation> operations() {
		return operations;
	}

	public List<ProjectedFile> projectedFinalState() {
		return projectedFinalState;
	}

	public ClientConfigJsons.ClientConfigFieldsV3 plannedClientConfig() {
		return plannedClientConfig;
	}

	UpdatePlan withOperations(List<Operation> remaining) {
		if (!hasPackTarget()) return new UpdatePlan(modpackId, remaining, projectedFinalState, restartReasons, consequences);
		Set<String> owedGamePaths = remaining.stream().filter(operation -> operation.root() == Root.GAME_DIR)
				.map(operation -> LogicalPath.normalize(operation.relativePath())).collect(Collectors.toSet());
		List<Conflict> owedConflicts = conflicts().stream().filter(conflict -> owedGamePaths.contains(conflict.sourcePath())).toList();
		List<Preservation> owedPreservations = preservations().stream()
				.filter(preservation -> preservation.proof() != PreservationProof.PLAYER_CONSENT || owedGamePaths.contains(LogicalPath.normalize(preservation.relativePath())))
				.toList();
		return new UpdatePlan(modpackId, packTarget(), remaining, projectedFinalState, plannedClientConfig, restartReasons(), owedPreservations, baselineCaptures(),
				owedConflicts, generatedCopies(), consequences());
	}

	public Set<RestartReason> restartReasons() {
		return restartReasons;
	}

	public List<Preservation> preservations() {
		return preservations;
	}

	public List<BaselineCapture> baselineCaptures() {
		return baselineCaptures;
	}

	public List<Conflict> conflicts() {
		return conflicts;
	}

	public List<NestedCopy> generatedCopies() {
		return generatedCopies;
	}

	public ChangeSet consequences() {
		return consequences;
	}

	public UpdatePlan withRestartReason(RestartReason reason) {
		LinkedHashSet<RestartReason> reasons = new LinkedHashSet<>(restartReasons);
		if (!reasons.add(Objects.requireNonNull(reason, "restart reason"))) return this;
		ChangeSet updated = consequences.withEffects(List.of(ChangeSet.Effect.restart(reason.name())));
		if (!hasPackTarget()) return new UpdatePlan(modpackId, operations, projectedFinalState, reasons, updated);
		return new UpdatePlan(modpackId, packTarget(), operations, projectedFinalState, plannedClientConfig, reasons, preservations, baselineCaptures, conflicts, generatedCopies, updated);
	}

	public UpdatePlan withRestartReasons(Collection<RestartReason> reasons) {
		UpdatePlan plan = this;
		for (RestartReason reason : reasons) plan = plan.withRestartReason(reason);
		return plan;
	}

	public UpdatePlan withLauncherSwitch(LauncherVersionSwapper.Switch launcherSwitch) {
		UpdatePlan plan = withRestartReasons(launcherSwitch.axes().stream().map(RestartReason::of).toList());
		ChangeSet updated = plan.consequences.withEffects(List.of(new ChangeSet.Effect(LAUNCHER_SWITCH, launcherSwitch.versions().encode())));
		if (!hasPackTarget()) return new UpdatePlan(modpackId, operations, projectedFinalState, plan.restartReasons, updated);
		return new UpdatePlan(modpackId, packTarget(), operations, projectedFinalState, plannedClientConfig, plan.restartReasons, preservations, baselineCaptures, conflicts, generatedCopies, updated);
	}

	public LauncherVersionSwapper.Switch launcherSwitch(ModpackJsons.ModpackContentFields target) {
		EnumSet<LauncherVersionSwapper.Axis> axes = EnumSet.noneOf(LauncherVersionSwapper.Axis.class);
		for (RestartReason reason : restartReasons) if (reason.axis != null) axes.add(reason.axis);
		if (axes.isEmpty()) return null;
		LauncherVersionSwapper.Versions recorded = null;
		for (ChangeSet.Effect effect : consequences == null ? List.<ChangeSet.Effect>of() : consequences.effects())
			if (LAUNCHER_SWITCH.equals(effect.category())) recorded = LauncherVersionSwapper.Versions.decode(effect.value());
		LauncherVersionSwapper.Versions versions = recorded != null ? recorded : target == null ? null : LauncherVersionSwapper.Versions.advertisedBy(target);
		return versions == null ? null : new LauncherVersionSwapper.Switch(axes, versions);
	}

	private static <T> Set<T> stableSet(Set<T> values) {
		if (values == null || values.isEmpty()) return Set.of();
		return Collections.unmodifiableSet(new LinkedHashSet<>(values));
	}

	public enum Root {
		PROJECTION,
		OVERLAY,
		GAME_DIR
	}

	public enum OperationType {
		INSTALL_OBJECT,
		DELETE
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
			for (RestartReason reason : values()) if (reason.axis == axis) return reason;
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
		ACTIVE_LEDGER,
		SERVER_LEDGER,
		PLAYER_CONSENT
	}

	/* These entries are persisted in UpdateTransaction; old Minecraft Gson can read classes but not record fields. */
	public static final class Preservation {
		private Root root;
		private String relativePath;
		private String expectedHash;
		private long expectedSize;
		private PreservationProof proof;

		public Preservation() {}

		public Preservation(Root root, String relativePath, String expectedHash, long expectedSize, PreservationProof proof) {
			this.root = root;
			this.relativePath = relativePath;
			this.expectedHash = expectedHash;
			this.expectedSize = expectedSize;
			this.proof = proof;
		}

		public Preservation(Root root, String relativePath, String expectedHash, long expectedSize) {
			this(root, relativePath, expectedHash, expectedSize, PreservationProof.ACTIVE_LEDGER);
		}

		public Root root() {
			return root;
		}

		public String relativePath() {
			return relativePath;
		}

		public String expectedHash() {
			return expectedHash;
		}

		public long expectedSize() {
			return expectedSize;
		}

		public PreservationProof proof() {
			return proof;
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof Preservation other)) return false;
			return expectedSize == other.expectedSize && root == other.root && Objects.equals(relativePath, other.relativePath)
					&& Objects.equals(expectedHash, other.expectedHash) && proof == other.proof;
		}

		@Override
		public int hashCode() {
			return Objects.hash(root, relativePath, expectedHash, expectedSize, proof);
		}

		@Override
		public String toString() {
			return "Preservation[root=" + root + ", relativePath=" + relativePath + ", expectedHash=" + expectedHash + ", expectedSize=" + expectedSize + ", proof=" + proof + "]";
		}
	}

	public static final class BaselineCapture {
		private Root root;
		private String relativePath;
		private String expectedHash;
		private long expectedSize;
		private boolean absent;

		public BaselineCapture() {}

		public BaselineCapture(Root root, String relativePath, String expectedHash, long expectedSize, boolean absent) {
			this.root = root;
			this.relativePath = relativePath;
			this.expectedHash = expectedHash;
			this.expectedSize = expectedSize;
			this.absent = absent;
		}

		public Root root() {
			return root;
		}

		public String relativePath() {
			return relativePath;
		}

		public String expectedHash() {
			return expectedHash;
		}

		public long expectedSize() {
			return expectedSize;
		}

		public boolean absent() {
			return absent;
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof BaselineCapture other)) return false;
			return expectedSize == other.expectedSize && absent == other.absent && root == other.root && Objects.equals(relativePath, other.relativePath)
					&& Objects.equals(expectedHash, other.expectedHash);
		}

		@Override
		public int hashCode() {
			return Objects.hash(root, relativePath, expectedHash, expectedSize, absent);
		}

		@Override
		public String toString() {
			return "BaselineCapture[root=" + root + ", relativePath=" + relativePath + ", expectedHash=" + expectedHash + ", expectedSize=" + expectedSize + ", absent=" + absent + "]";
		}
	}

	public enum ConflictAction {
		PRESERVE_LOCAL,
		REMOVE_OWNED
	}

	public static final class Conflict {
		private String modpackId;
		private String conflictId;
		private Set<String> modIds;
		private String sourcePath;
		private String sourceHash;
		private long sourceSize;
		private String targetPath;
		private String targetHash;
		private long targetSize;
		private ConflictAction action;

		public Conflict() {}

		public Conflict(String modpackId, String conflictId, Set<String> modIds, String sourcePath, String sourceHash, long sourceSize,
				String targetPath, String targetHash, long targetSize, ConflictAction action) {
			this.modpackId = modpackId;
			this.conflictId = conflictId;
			this.modIds = modIds;
			this.sourcePath = sourcePath;
			this.sourceHash = sourceHash;
			this.sourceSize = sourceSize;
			this.targetPath = targetPath;
			this.targetHash = targetHash;
			this.targetSize = targetSize;
			this.action = action;
			validate();
		}

		public void validate() {
			ModpackId.requireValid(modpackId);
			if (!HashUtils.isCanonicalSha1(conflictId)) throw new IllegalArgumentException("Invalid conflict ID");
			TreeSet<String> normalizedIds = new TreeSet<>();
			if (modIds != null) for (String modId : modIds) {
				if (modId == null || modId.isBlank()) throw new IllegalArgumentException("Conflict mod ID is missing");
				normalizedIds.add(modId.toLowerCase(Locale.ROOT));
			}
			if (normalizedIds.isEmpty()) throw new IllegalArgumentException("Conflict has no mod IDs");
			modIds = Collections.unmodifiableSet(new LinkedHashSet<>(normalizedIds));
			sourcePath = LogicalPath.requireCanonical(sourcePath);
			targetPath = LogicalPath.requireCanonical(targetPath);
			if (!HashUtils.isSha1(sourceHash) || sourceSize < 0)
				throw new IllegalArgumentException("Conflict source content is invalid");
			if (!HashUtils.isSha1(targetHash) || targetSize < 0)
				throw new IllegalArgumentException("Conflict target content is invalid");
			action = Objects.requireNonNull(action, "conflict action");
		}

		public String modpackId() {
			return modpackId;
		}

		public String conflictId() {
			return conflictId;
		}

		public Set<String> modIds() {
			return modIds;
		}

		public String sourcePath() {
			return sourcePath;
		}

		public String sourceHash() {
			return sourceHash;
		}

		public long sourceSize() {
			return sourceSize;
		}

		public String targetPath() {
			return targetPath;
		}

		public String targetHash() {
			return targetHash;
		}

		public long targetSize() {
			return targetSize;
		}

		public ConflictAction action() {
			return action;
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof Conflict other)) return false;
			return sourceSize == other.sourceSize && targetSize == other.targetSize && Objects.equals(modpackId, other.modpackId)
					&& Objects.equals(conflictId, other.conflictId) && Objects.equals(modIds, other.modIds) && Objects.equals(sourcePath, other.sourcePath)
					&& Objects.equals(sourceHash, other.sourceHash) && Objects.equals(targetPath, other.targetPath) && Objects.equals(targetHash, other.targetHash)
					&& action == other.action;
		}

		@Override
		public int hashCode() {
			return Objects.hash(modpackId, conflictId, modIds, sourcePath, sourceHash, sourceSize, targetPath, targetHash, targetSize, action);
		}

		@Override
		public String toString() {
			return "Conflict[modpackId=" + modpackId + ", conflictId=" + conflictId + ", modIds=" + modIds + ", sourcePath=" + sourcePath + ", sourceHash=" + sourceHash
					+ ", sourceSize=" + sourceSize + ", targetPath=" + targetPath + ", targetHash=" + targetHash + ", targetSize=" + targetSize + ", action=" + action + "]";
		}
	}

	public static final class Operation {
		public static final Comparator<Operation> ORDER = Comparator.comparing((Operation operation) -> operation.operation().ordinal())
				.thenComparing(operation -> operation.root().ordinal()).thenComparing(Operation::overlayPackId).thenComparing(Operation::relativePath);
		private Root root;
		private String overlayPackId;
		private String relativePath;
		private OperationType operation;
		private String expectedObjectHash;
		private long expectedSize;
		private String expectedExistingHash;

		public Operation() {}

		public Operation(Root root, String relativePath, OperationType operation, String expectedObjectHash, long expectedSize, String expectedExistingHash) {
			this(root, "", relativePath, operation, expectedObjectHash, expectedSize, expectedExistingHash);
		}

		public Operation(Root root, String overlayPackId, String relativePath, OperationType operation, String expectedObjectHash, long expectedSize, String expectedExistingHash) {
			this.root = root;
			this.overlayPackId = overlayPackId == null || overlayPackId.isEmpty() ? null : overlayPackId;
			this.relativePath = relativePath;
			this.operation = operation;
			this.expectedObjectHash = expectedObjectHash;
			this.expectedSize = expectedSize;
			this.expectedExistingHash = expectedExistingHash;
		}

		public Root root() {
			return root;
		}

		public String overlayPackId() {
			return overlayPackId == null ? "" : overlayPackId;
		}

		public String relativePath() {
			return relativePath;
		}

		public OperationType operation() {
			return operation;
		}

		public String expectedObjectHash() {
			return expectedObjectHash;
		}

		public long expectedSize() {
			return expectedSize;
		}

		public String expectedExistingHash() {
			return expectedExistingHash;
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof Operation other)) return false;
			return expectedSize == other.expectedSize && root == other.root && Objects.equals(overlayPackId(), other.overlayPackId())
					&& Objects.equals(relativePath, other.relativePath) && operation == other.operation
					&& Objects.equals(expectedObjectHash, other.expectedObjectHash) && Objects.equals(expectedExistingHash, other.expectedExistingHash);
		}

		@Override
		public int hashCode() {
			return Objects.hash(root, overlayPackId(), relativePath, operation, expectedObjectHash, expectedSize, expectedExistingHash);
		}

		@Override
		public String toString() {
			return "Operation[root=" + root + ", overlayPackId=" + overlayPackId() + ", relativePath=" + relativePath + ", operation=" + operation + ", expectedObjectHash=" + expectedObjectHash
					+ ", expectedSize=" + expectedSize + ", expectedExistingHash=" + expectedExistingHash + "]";
		}
	}

	public static final class ProjectedFile {
		private Root root;
		private String overlayPackId;
		private String relativePath;
		private boolean present;
		private String expectedHash;
		private long expectedSize;

		public ProjectedFile() {}

		public ProjectedFile(Root root, String relativePath, boolean present, String expectedHash, long expectedSize) {
			this(root, "", relativePath, present, expectedHash, expectedSize);
		}

		public ProjectedFile(Root root, String overlayPackId, String relativePath, boolean present, String expectedHash, long expectedSize) {
			this.root = root;
			this.overlayPackId = overlayPackId == null || overlayPackId.isEmpty() ? null : overlayPackId;
			this.relativePath = relativePath;
			this.present = present;
			this.expectedHash = expectedHash;
			this.expectedSize = expectedSize;
		}

		public Root root() {
			return root;
		}

		public String overlayPackId() {
			return overlayPackId == null ? "" : overlayPackId;
		}

		public String relativePath() {
			return relativePath;
		}

		public boolean present() {
			return present;
		}

		public String expectedHash() {
			return expectedHash;
		}

		public long expectedSize() {
			return expectedSize;
		}

		@Override
		public boolean equals(Object object) {
			if (this == object) return true;
			if (!(object instanceof ProjectedFile other)) return false;
			return present == other.present && expectedSize == other.expectedSize && root == other.root && Objects.equals(overlayPackId(), other.overlayPackId())
					&& Objects.equals(relativePath, other.relativePath) && Objects.equals(expectedHash, other.expectedHash);
		}

		@Override
		public int hashCode() {
			return Objects.hash(root, overlayPackId(), relativePath, present, expectedHash, expectedSize);
		}

		@Override
		public String toString() {
			return "ProjectedFile[root=" + root + ", overlayPackId=" + overlayPackId() + ", relativePath=" + relativePath + ", present=" + present + ", expectedHash=" + expectedHash
					+ ", expectedSize=" + expectedSize + "]";
		}
	}

	public record FileKey(Root root, String relativePath) {
		public static final Comparator<FileKey> ORDER = Comparator.comparing((FileKey key) -> key.root().ordinal()).thenComparing(FileKey::relativePath);
	}

	public record FileState(String sha1, long size, boolean regularFile) {}

	public record ModInfo(String relativePath, String sha1, long size, String version, Set<String> ids, Set<String> dependencies) {
		public ModInfo {
			ids = normalizedSet(ids);
			dependencies = normalizedSet(dependencies);
		}
	}

	public static final class NestedCopy {
		private String relativePath;
		private String sha1;
		private long size;

		public NestedCopy() {}

		public NestedCopy(String relativePath, String sha1, long size) {
			this.relativePath = LogicalPath.requireCanonical(relativePath);
			if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Nested-copy SHA-1 is invalid");
			this.sha1 = HashUtils.normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Nested-copy size is invalid");
			this.size = size;
		}

		public NestedCopy validated() {
			return new NestedCopy(relativePath, sha1, size);
		}

		public String relativePath() {
			return relativePath;
		}

		public String sha1() {
			return sha1;
		}

		public long size() {
			return size;
		}
	}

	private static Set<String> normalizedSet(Set<String> values) {
		LinkedHashSet<String> normalized = new LinkedHashSet<>();
		if (values != null) for (String value : values) if (value != null && !value.isBlank()) normalized.add(value.toLowerCase(Locale.ROOT));
		return Collections.unmodifiableSet(normalized);
	}
}
