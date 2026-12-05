package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One observation of the update journal and everything the pending transaction already owns: its staged target, the
 * live paths it may have written, and what it still owes. Nothing here observes the live projection; that is the
 * generation diff's job.
 */
public final class PendingUpdateView {
	private final ClientStorage storage;
	private final UpdateJournal.Cursor observation;
	private boolean stagedTargetResolved;
	private ModpackJsons.ModpackContentFields stagedTarget;
	private Map<String, List<UpdatePlan.FileState>> pendingGameStates;

	private PendingUpdateView(ClientStorage storage, UpdateJournal.Cursor observation) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.observation = observation;
	}

	/** Observes the journal once; every answer this instance gives is that observation. */
	public static PendingUpdateView observe(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		return new PendingUpdateView(storage, new UpdateJournal(storage).observe());
	}

	public UpdateJournal.Cursor journal() {
		return observation;
	}

	public UpdateTransaction pending() {
		return observation == null ? null : observation.transaction();
	}

	/** Whether the pending transaction may already have written something. */
	public boolean started() {
		return observation != null && observation.started();
	}

	/** Whether the projection convergence may have begun. */
	public boolean published() {
		return observation != null && observation.published();
	}

	/** The target represented by the published projection: the staged target once writing started, else the committed one. */
	public ModpackJsons.ModpackContentFields installed(ModpackJsons.ModpackContentFields committed) throws IOException {
		if (started()) {
			ModpackJsons.ModpackContentFields staged = stagedTarget();
			if (staged != null) return staged;
		}
		return committed;
	}

	/** Resolves the staged target once; null for a timeline restore or a transaction that is not a projection mutation. */
	public ModpackJsons.ModpackContentFields stagedTarget() throws IOException {
		if (!stagedTargetResolved) {
			stagedTarget = resolveStagedTarget(pending());
			stagedTargetResolved = true;
		}
		return stagedTarget;
	}

	/** The projection rows a started transaction already published, or empty when no mutation started. */
	public Map<String, UpdatePlan.FileState> stagedProjectionFiles() throws IOException {
		UpdateTransaction pending = pending();
		if (!started() || pending == null || pending.plan().projectedFinalState() == null) return Map.of();
		Map<String, UpdatePlan.FileState> files = new LinkedHashMap<>();
		for (UpdatePlan.ProjectedFile projected : pending.plan().projectedFinalState()) {
			if (projected == null || projected.root() != UpdatePlan.Root.PROJECTION || !projected.present()) continue;
			if (!HashUtils.isSha1(projected.expectedHash()) || projected.expectedSize() < 0) throw new IOException("Pending projection file metadata is invalid");
			files.put(LogicalPath.normalize(projected.relativePath()), new UpdatePlan.FileState(projected.expectedHash(), projected.expectedSize(), true));
		}
		return Collections.unmodifiableMap(files);
	}

	/** The live states the pending transaction already owns, keyed by normalized path. */
	public Map<String, List<UpdatePlan.FileState>> pendingGameStates() throws IOException {
		if (pendingGameStates == null) pendingGameStates = readPendingGameStates(pending());
		return pendingGameStates;
	}

	/** Returns whether the observed live state is one of the states already owned by a pending transaction. */
	public boolean matchesPendingGameState(String relativePath, UpdatePlan.FileState observed) throws IOException {
		if (pending() == null || observed == null) return false;
		String relative = LogicalPath.normalize(relativePath);
		return pendingGameStates().getOrDefault(relative, List.of()).stream().anyMatch(expected -> expected.regularFile() == observed.regularFile()
				&& expected.size() == observed.size() && Objects.equals(expected.sha1(), observed.sha1()));
	}

	/** Returns pending managed live paths so a plan can observe their real filesystem state. */
	public Set<String> gamePaths() throws IOException {
		UpdateTransaction pending = pending();
		if (pending == null) return Set.of();
		try {
			TreeSet<String> paths = new TreeSet<>();
			for (UpdatePlan.ProjectedFile projected : pending.plan().projectedFinalState())
				if (projected != null && projected.root() == UpdatePlan.Root.GAME_DIR) paths.add(LogicalPath.normalize(projected.relativePath()));
			return Collections.unmodifiableSet(paths);
		} catch (RuntimeException e) {
			throw new IOException("Pending managed live paths are invalid", e);
		}
	}

	/** What the pending transaction owes once it started writing. */
	public UpdatePlanner.Owed owed() {
		UpdateTransaction pending = pending();
		if (!started() || pending == null) return UpdatePlanner.Owed.NOTHING;
		return new UpdatePlanner.Owed(pending.plan().modpackId(), published() ? List.of() : pending.plan().operations());
	}

	/** The launcher switch the pending transaction still owes, or null. */
	public LauncherVersionSwapper.Switch owedLauncherSwitch(ModpackJsons.ModpackContentFields target) {
		UpdateTransaction pending = pending();
		if (!started() || pending == null) return null;
		return pending.plan().launcherSwitch(target);
	}

	/** The same rebase over the config currently persisted, for callers that did not read it already. */
	public ClientConfigJsons.ClientConfigFieldsV3 logicalConfig(ClientConfigJsons.ClientConfigFieldsV3 current) throws IOException {
		ClientConfigJsons.ClientConfigFieldsV3 persisted = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		return logicalConfig(current, persisted);
	}

	/**
	 * Rebases the persisted settings on the pending transaction. Planned values win only while their preconditions still
	 * match, so edits made while the game stayed open cannot be reverted.
	 */
	public ClientConfigJsons.ClientConfigFieldsV3 logicalConfig(ClientConfigJsons.ClientConfigFieldsV3 current, ClientConfigJsons.ClientConfigFieldsV3 persisted) throws IOException {
		Objects.requireNonNull(current, "current config");
		Objects.requireNonNull(persisted, "persisted config");
		UpdateTransaction pending = pending();
		if (pending == null || pending.plan().plannedClientConfig() == null) return new ClientConfigJsons.ClientConfigFieldsV3(current);
		if (pending.expectedClientConfig == null) throw new IOException("Pending client configuration precondition is missing");
		return persisted.rebase(pending.expectedClientConfig, pending.plan().plannedClientConfig());
	}

	private static Map<String, List<UpdatePlan.FileState>> readPendingGameStates(UpdateTransaction pending) throws IOException {
		if (pending == null || pending.plan().projectedFinalState() == null) return Map.of();
		Map<String, List<UpdatePlan.FileState>> states = new LinkedHashMap<>();
		try {
			for (UpdatePlan.ProjectedFile projected : pending.plan().projectedFinalState()) {
				if (projected == null || projected.root() != UpdatePlan.Root.GAME_DIR) continue;
				String relative = LogicalPath.normalize(projected.relativePath());
				UpdatePlan.FileState state = projected.present()
						? new UpdatePlan.FileState(projected.expectedHash(), projected.expectedSize(), true)
						: new UpdatePlan.FileState(null, -1, false);
				states.computeIfAbsent(relative, ignored -> new ArrayList<>()).add(state);
			}
			if (pending.plan().baselineCaptures() != null) {
				for (UpdatePlan.BaselineCapture capture : pending.plan().baselineCaptures()) {
					if (capture == null || capture.root() != UpdatePlan.Root.GAME_DIR) continue;
					String relative = LogicalPath.normalize(capture.relativePath());
					UpdatePlan.FileState state = capture.absent()
							? new UpdatePlan.FileState(null, -1, false)
							: new UpdatePlan.FileState(capture.expectedHash(), capture.expectedSize(), true);
					states.computeIfAbsent(relative, ignored -> new ArrayList<>()).add(state);
				}
			}
		} catch (RuntimeException e) {
			throw new IOException("Pending managed live paths are invalid", e);
		}
		Map<String, List<UpdatePlan.FileState>> immutable = new LinkedHashMap<>();
		for (Map.Entry<String, List<UpdatePlan.FileState>> entry : states.entrySet()) immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
		return Collections.unmodifiableMap(immutable);
	}

	private ModpackJsons.ModpackContentFields resolveStagedTarget(UpdateTransaction pending) throws IOException {
		if (!isProjectionTransaction(pending) || pending.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) return null;
		if (pending.plan().packTarget().contentToken() == null) throw new IOException("Pending projection target generation is missing");
		try {
			PackDocument document = new ClientGenerationStore(storage).document(pending);
			SelectionIntent intent = pending.purpose == UpdateTransaction.Purpose.MODPACK_UPDATE ? pending.targetIntent() : pending.expectedPriorIntent();
			return SelectedModpackTarget.prepare(document, pending.expectedPriorIntent(), intent, pending.platform()).flatTarget();
		} catch (RuntimeException e) {
			throw new IOException("Staged client projection target is invalid", e);
		}
	}

	private static boolean isProjectionTransaction(UpdateTransaction transaction) {
		return transaction != null && transaction.purpose != null && transaction.plan().projectedFinalState() != null;
	}
}
