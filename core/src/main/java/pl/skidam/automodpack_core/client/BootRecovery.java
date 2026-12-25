package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Path;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.InGameSession;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.StateRecorder;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdateTransaction;

/**
 * The client boot ordering: load the config, settle the last session's in-game writes, recover the pending update
 * transaction, end a visit the last session left open, and import a bootstrap install, in that order, once, before any update work runs. Preload is its thin
 * loader adapter; the deferred-transaction policy itself lives in {@link UpdateRecovery}.
 */
public final class BootRecovery {
	private static final Logger LOGGER = LogManager.getLogger(BootRecovery.class);

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;
	private final PreloadProgress progress;
	private boolean trustedBootstrapApply;
	private boolean bootAsIs;

	public BootRecovery(ClientStorage storage, ModpackLoaderService modpackLoader, PreloadProgress progress) {
		this.progress = progress;
		this.storage = storage;
		this.modpackLoader = modpackLoader;
	}

	/** What the boot phase needs to decide how the launch proceeds. */
	public record BootDecision(boolean trustedBootstrapApply, boolean bootAsIs) {}

	public BootDecision recover() throws IOException {
		long startTime = System.currentTimeMillis();
		ClientConfigFieldsV3 config = TomlConfigs
				.readOrCreate(storage.clientConfigFile(), ClientConfigFieldsV3.class, ClientConfigFieldsV3::new);
		if (config == null) throw new RuntimeException("Failed to load config!");
		storage.clientConfig().adopt(config);
		LOGGER.info("Loaded config! took {}ms", System.currentTimeMillis() - startTime);

		// Before the replay: a stale launched copy the game wrote back must not read as an edit.
		InGameSession.settle(storage);
		recoverPendingTransaction();
		// What packs merged is only known for sure once the pending transaction recorded it.
		InGameSession.settle(storage);
		if (!bootAsIs) PackVisits.endAtLaunch(storage, modpackLoader, progress);
		relaunchIfScannedProjectionMoved();
		recordOwnMods();
		BootstrapInstaller.importIfPresent(storage, storage.clientConfig().current()).ifPresent(receipt -> {
			storage.clientConfig().adopt(receipt.clientConfig());
			trustedBootstrapApply = receipt.installsModpack();
		});
		return new BootDecision(trustedBootstrapApply, bootAsIs);
	}

	/**
	 * The pointer is fine but its generation content is gone (data root deleted, moved, or not mounted), so the pack
	 * cannot load this boot. Clear only the active pointer from the shared state document and save that pointer alone
	 * as evidence next to it, so selections, relay consents, pending installs, and overlays stay
	 * untouched. Continue without the modpack; joining the server again reinstalls it, and the planner repairs the
	 * stale instance files as drifted live state.
	 */
	static void forgetUnresolvableModpack(ClientStorage storage, MissingGenerationContentException e)
			throws IOException {
		Path evidence = storage.retireActivePointerForEvidence();
		if (evidence == null) {
			LOGGER.warn(
					"The installed modpack's records are missing from the shared data root: it was deleted, moved, or the drive is not mounted. Starting without the modpack; join the server again to reinstall it.",
					e);
			return;
		}
		LOGGER.warn(
				"The installed modpack's records are missing from the shared data root: it was deleted, moved, or the drive is not mounted. Starting without the modpack; join the server again to reinstall it. Only the old active pointer was cleared from the state file and saved next to it as {}.",
				evidence.getFileName(), e);
	}

	/**
	 * A directory-scanning loader takes {@code active/mods} before preload. When recovery then changed that tree, those
	 * mods cannot load in this process: loaders only discover jars at preload. Relaunch into the settled tree. The guard
	 * is the tree already relaunched into, so the same tree does not loop; a later different tree relaunches again
	 * ({@link ProjectionAvailability#mustRelaunch}). A pending transaction never relaunches: the next boot finishes it.
	 */
	private void relaunchIfScannedProjectionMoved() {
		if (ProjectionAvailability.mustRelaunch(storage)) new ReLauncher(UpdateType.UPDATE).restart(true);
	}

	private void recordOwnMods() {
		try {
			StateRecorder.recordModsFolder(storage);
		} catch (IOException e) {
			// The game runs on what is in the folder either way, and the next launch or apply records it.
			LOGGER.error("The mods folder changed, but the timeline could not record it", e);
		}
	}

	private void recoverPendingTransaction() throws IOException {
		// The canonical reader asides unusable content as *.corrupt- evidence and returns null; physical read trouble propagates and crashes loudly.
		UpdateJournal journal = new UpdateJournal(storage);
		UpdateJournal.Cursor pending = journal.read();
		if (pending == null) {
			UpdateRecovery.clearDeferredGuard(storage);
			storage.settleLegacyDirectories();
			return;
		}
		UpdateTransaction transaction = pending.transaction();

		LOGGER.info(
				"Recovering pending update transaction {} (purpose {}, phase {})", transaction.transactionId,
				transaction.purpose, pending.phase());

		UpdateCommit commits = new UpdateCommit(storage);
		Settled settled;
		try {
			settled = settlePending(commits.run(new UpdateCommit.Recover()), transaction, commits);
		} catch (UpdateDeferredException e) {
			// The deferred restart owns this transaction now: ReLauncher exits the process in every preload path, so
			// reaching this arm means that contract broke.
			throw e;
		} catch (IOException | RuntimeException e) {
			// Only a finished apply untangles a started one: it stays owed, every boot rolls it forward again without a
			// restart, and the next sync plans on top of it, which also retires a journal no replay can ever finish.
			PreloadErrors.error(
					LOGGER,
					"The pending update {} failed part-way and stays owed; booting what is installed until a replay or the next sync finishes it",
					transaction.transactionId, e);
			nameUnscannedChanges(commits);
			return;
		}
		// The replay settled and retired its journal, so a failure from here on has nothing left to finish: it crashes with its cause.
		if (settled != null) completeRecovery(settled);
	}

	private record Settled(UpdateCommit.Outcome outcome, UpdateTransaction transaction) {}

	/** Retries a blocked replay until it settles; null when the boot goes on as installed. */
	private Settled settlePending(UpdateCommit.Outcome outcome, UpdateTransaction original, UpdateCommit commits)
			throws IOException {
		if (outcome.settled()) return new Settled(outcome, original);
		UpdateRecovery.RecoveryAttempt attempt = UpdateRecovery
				.blockedRecovery(storage, original, outcome, () -> commits.run(new UpdateCommit.Recover()));
		if (attempt.bootAsIs()) {
			bootAsIs = true;
			nameUnscannedChanges(commits);
			return null;
		}
		if (attempt.outcome() instanceof UpdateCommit.Deferred blocked) {
			new ReLauncher(UpdateType.UPDATE, null, PreloadText.deferred(blocked.held())).restart(true);
			throw blocked.exception();
		}
		return new Settled(attempt.outcome(), original);
	}

	private void completeRecovery(Settled settled) throws IOException {
		UpdateCommit.Outcome outcome = settled.outcome();
		UpdateTransaction deferred = settled.transaction();
		UpdateRecovery.clearDeferredGuard(storage);
		LOGGER.info("Recovered update transaction {}", deferred.transactionId);
		// The journal is retired, so this relaunch into what the loader should have scanned cannot repeat.
		if (outcome instanceof UpdateCommit.Applied applied && applied.scannedFilesChanged()) {
			LOGGER.info("The recovered update changed files this boot already scanned; restarting");
			new ReLauncher(UpdateType.UPDATE).restart(true);
		}
	}

	/**
	 * A boot that goes on without relaunching after a replay changed what its loader already scanned, so that a replay
	 * that never finishes cannot loop the game: this session runs without those changes, and the log says which.
	 */
	private static void nameUnscannedChanges(UpdateCommit commits) {
		if (!commits.scannedChanges().isEmpty()) {
			LOGGER.warn(
					"This session runs on what the loader scanned before the replay changed it; the next launch loads: {}",
					String.join(", ", commits.scannedChanges()));
		}
	}
}
