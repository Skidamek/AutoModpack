package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Comparator;
import java.util.Objects;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.BootstrapInstaller;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.GeneratedCopyState;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.ProjectionMarker;
import pl.skidam.automodpack_core.update.PublicationSweep;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlanner;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The client boot ordering: load the config, recover the offline repair, recover the pending update transaction,
 * rebuild the generated-copy record the active generation needs, and import a bootstrap install - in that order, once,
 * before any update work runs. Preload is its thin loader adapter; the deferred-transaction policy itself lives in
 * {@link UpdateRecovery}.
 */
public final class BootRecovery {
	private static final Logger LOGGER = LogManager.getLogger(BootRecovery.class);

	private final ClientStorage storage;
	private final ModpackLoaderService modpackLoader;
	private boolean trustedBootstrapApply;
	private boolean bootAsIs;

	public BootRecovery(ClientStorage storage, ModpackLoaderService modpackLoader) {
		this.storage = storage;
		this.modpackLoader = modpackLoader;
	}

	/** What the boot phase needs to decide how the launch proceeds. */
	public record BootDecision(boolean trustedBootstrapApply, boolean bootAsIs) {}

	public BootDecision recover() throws IOException {
		loadClientConfig();
		recoverPendingRepair();
		recoverPendingTransaction();
		settleProjection();
		relaunchIfScannedProjectionMoved();
		rebuildGeneratedCopies();
		importBootstrap();
		return new BootDecision(trustedBootstrapApply, bootAsIs);
	}

	/**
	 * The pointer is fine but its generation content is gone (data root deleted, moved, or not mounted), so the pack
	 * cannot load this boot. Retire the pointer as evidence and continue without the modpack; joining the server again
	 * reinstalls it, and the planner repairs the stale instance files as drifted live state.
	 */
	static void forgetUnresolvableModpack(ClientStorage storage, MissingGenerationContentException e) throws IOException {
		DurableFiles.setAside(storage.stateFile(), "Client active state", e);
		LOGGER.warn(
				"The installed modpack's records are missing from the shared data root: it was deleted, moved, or the drive is not mounted. Starting without the modpack; join the server again to reinstall it. The old pointer was saved aside next to the state file as evidence.",
				e);
	}

	/**
	 * P4 of {@link ProjectionMarker}: whatever recovery achieved, this boot never runs on owed projection work. A journal
	 * that still owes it - held paths after the restart budget, a failed replay, a helper that has not finished - keeps
	 * its PROJECTED phase and is rolled forward by a later run, while this boot gets the complete projection the
	 * convergence started from, restored from CAS. A restore that cannot finish leaves the state converging, and every
	 * loader gate then refuses the projection for this boot instead of loading a mixed one.
	 */
	private void settleProjection() {
		try {
			boolean owed;
			try {
				owed = ProjectionMarker.owed(storage);
			} catch (IOException physical) {
				// The writer's read records it and, once it has persisted across a boot, repairs it (P8).
				owed = true;
			}
			if (!owed) return;
			LOGGER.warn("The pending update still owes projection work; booting the complete projection it started from");
			if (!PublicationSweep.restoreFallback(storage)) PreloadErrors.error(LOGGER, "The projection could not be restored; this boot runs without the modpack projection");
		} catch (IOException | RuntimeException e) {
			PreloadErrors.error(LOGGER, "The projection could not be restored; this boot runs without the modpack projection", e);
		}
	}

	/**
	 * A directory-scanning loader takes {@code active/mods} before preload. When recovery then settles a different
	 * tree, those mods cannot load in this process: loaders only discover jars at preload. Relaunch into the settled
	 * tree. The guard is the tree already relaunched into, so the same tree does not loop; a later different tree
	 * relaunches again ({@link ProjectionAvailability#mustRelaunch}).
	 */
	private void relaunchIfScannedProjectionMoved() {
		if (ProjectionAvailability.mustRelaunch(storage)) new ReLauncher(UpdateType.UPDATE).restart(true);
	}

	private void loadClientConfig() {
		long startTime = System.currentTimeMillis();
		ClientConfigJsons.ClientConfigFieldsV3 document = TomlConfigs.readOrCreate(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		if (document == null) throw new RuntimeException("Failed to load config!");
		storage.clientConfig().adopt(document);
		LOGGER.info("Loaded config! took {}ms", System.currentTimeMillis() - startTime);
	}

	private void recoverPendingRepair() throws IOException {
		if (!Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS)) return;
		try {
			new ClientOfflineRepair(storage, modpackLoader).recover()
					.ifPresent(receipt -> LOGGER.info("Recovered offline repair for {} (complete: {})", receipt.before().modpackId(), receipt.complete()));
		} catch (IOException | RuntimeException e) {
			// The journal can name state that no longer exists (its generation was checked out, an editable
			// file changed). An unresumable repair must not boot-loop the game; the aside is the receipt and
			// the repair can be re-run from the installed-pack screens.
			DurableFiles.setAside(storage.repairJournalFile(), "Offline repair journal", e);
		}
	}

	private void recoverPendingTransaction() throws IOException {
		if (!Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS)) {
			UpdateRecovery.clearDeferredGuard(storage);
			PublicationSweep.sweepUnpinnedDirectories(storage);
			return;
		}

		// The canonical reader asides unusable content as *.corrupt- evidence and returns null; physical read trouble propagates and crashes loudly.
		UpdateJournal journal = new UpdateJournal(storage);
		UpdateJournal.Cursor pending = journal.read();
		if (pending == null) {
			UpdateRecovery.clearDeferredGuard(storage);
			PublicationSweep.sweepUnpinnedDirectories(storage);
			return;
		}
		UpdateTransaction transaction = pending.transaction();

		LOGGER.info("Recovering pending update transaction {} (purpose {}, phase {})", transaction.transactionId, transaction.purpose, pending.phase());

		UpdateCommit commits = new UpdateCommit(storage);
		try {
			UpdateCommit.Outcome outcome = commits.run(new UpdateCommit.Recover(failure -> rebuildPending(failure.transaction())));
			finishPendingRecovery(outcome, transaction, commits);
		} catch (UpdateDeferredException e) {
			// The deferred restart owns this transaction now: ReLauncher exits the process in every preload path, so
			// reaching this arm means that contract broke. Rethrow rather than let the quarantine below undo a
			// handoff the deferred path intentionally kept.
			throw e;
		} catch (IOException | RuntimeException e) {
			UpdateJournal.Cursor failed = journal.read();
			if (failed != null && failed.started()) {
				// Only a finished apply untangles a started one: it stays owed, every boot rolls it forward again without a
				// restart, and the next sync plans on top of it, which also retires a journal no replay can ever finish.
				PreloadErrors.error(LOGGER, "The pending update {} failed part-way and stays owed; booting what is installed until a replay or the next sync finishes it", failed.transaction().transactionId, e);
				nameUnscannedChanges(commits);
				return;
			}
			// A detached helper from a deferred restart may still be retrying; the aside makes its next attempt see nothing pending, so the race converges.
			DurableFiles.setAside(storage.transactionFile(), "Persisted update transaction", e);
			PublicationSweep.sweepUnpinnedDirectories(storage);
		}
	}

	/**
	 * The generated-copy record of the active generation, rebuilt from what is installed. It runs after the pending
	 * transaction is settled, because a replayed apply writes the record itself and a still-owed one leaves the last
	 * committed generation as the truth.
	 */
	private void rebuildGeneratedCopies() throws IOException {
		GeneratedCopyState.rebuildActive(storage);
	}

	/** The boot rebuild policy: a pending transaction is rebuilt from what the player now wants; a rebuild failure is terminal, never a crash. */
	private UpdateCommit.Built rebuildPending(UpdateTransaction pending) throws IOException {
		try {
			return switch (pending.purpose) {
				case MODPACK_UPDATE -> rebuildUpdate(pending);
				case MODPACK_REMOVAL, MODPACK_DEACTIVATION -> rebuildRemoval(pending);
				case TIMELINE_RESTORE -> UpdateCommit.Built.of(StateHistory.buildRestoreTransaction(storage, pending.restoreSeq));
			};
		} catch (UpdateReplanRequiredException e) {
			throw e;
		} catch (Exception e) {
			throw new UpdateReplanRequiredException(null, "Pending update could not be replanned", e);
		}
	}

	private UpdateCommit.Built rebuildUpdate(UpdateTransaction pending) throws Exception {
		SelectedModpackTarget target = targetFor(pending);
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache modCache = ModFileCache.open(storage.modCacheFile())) {
			ApplyPlan plans = new ApplyPlan(storage, modpackLoader, Environment.current().loader(), null);
			ApplyPlan.Observation observed = plans.observe(target, ExistingMods.NONE, false, false, cache, modCache);
			UpdatePlan raw = UpdatePlanner.plan(observed.result().plannerInput(observed.result().plannedConfig(), ExistingMods.NONE));
			if (!pending.plan().sameOutcome(raw)) throw new UpdateReplanRequiredException(null, "Mutable inputs changed the pending update outcome; a new review is required");
			plans.preparePlanObjects(observed.plan().plan(), target.flatTarget(), cache);
			// The rebuilt transaction must keep the pending one's state-history story, or a resumed rollback lands mislabeled.
			UpdateTransaction transaction = UpdateTransaction.create(observed.plan().plan(), target, observed.plan().overlayDigest(), observed.plan().plannedAgainst());
			transaction.stateKind = pending.stateKind;
			return new UpdateCommit.Built(transaction, target);
		}
	}

	private UpdateCommit.Built rebuildRemoval(UpdateTransaction pending) throws Exception {
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			ApplyPlan plans = new ApplyPlan(storage, modpackLoader, Environment.current().loader(), null);
			ApplyPlan.Removal preparation = plans.prepareRemoval(cache);
			boolean remove = pending.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL;
			UpdateTransaction transaction = ApplyPlan.transactionOf(preparation, remove, storage.overlayDigest(preparation.installed().modpackId));
			if (!pending.plan().sameOutcome(preparation.plan())) throw new UpdateReplanRequiredException(null, "Mutable inputs changed the pending removal outcome; a new review is required");
			return UpdateCommit.Built.of(transaction);
		}
	}

	private SelectedModpackTarget targetFor(UpdateTransaction pending) throws IOException {
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackDocument pendingDocument = generations.document(pending);
		PackDocument record = newer(pendingDocument, newest(generations, pending.plan().modpackId()));
		SelectionIntent desired = storage.selections().get(record.manifest().modpackId()).orElse(null);
		SelectionIntent applied = generations.appliedSelection(record.manifest().modpackId()).orElse(null);
		ClientPlatform effective = desired != null && desired.platform() != null ? desired.platform() : pending.platform();
		if (record.manifest().modpackId().equals(pending.plan().modpackId()) && Objects.equals(desired, pending.targetIntent()) && Objects.equals(effective, pending.platform()))
			return SelectedModpackTarget.resolve(record, pending.targetIntent(), applied, pending.platform());
		return SelectedModpackTarget.resolve(record, desired, applied, effective);
	}

	private static PackDocument newest(ClientGenerationStore generations, String modpackId) throws IOException {
		if (!ModpackId.isValid(modpackId)) return null;
		return generations.newestDocument(modpackId);
	}

	private static PackDocument newer(PackDocument first, PackDocument second) {
		if (second == null) return first;
		if (first == null) return second;
		return Comparator.comparing(PackDocument::createdAt).thenComparing(PackDocument::contentToken).compare(first, second) >= 0 ? first : second;
	}

	private void finishPendingRecovery(UpdateCommit.Outcome outcome, UpdateTransaction original, UpdateCommit commits) throws IOException {
		UpdateTransaction deferred = outcome instanceof UpdateCommit.Blocked blocked ? blocked.transaction() : original;
		boolean done = outcome.settled();
		if (!done) {
			UpdateRecovery.RecoveryAttempt attempt = UpdateRecovery.blockedRecovery(storage, deferred, outcome, () -> commits.run(new UpdateCommit.Recover(null)));
			outcome = attempt.outcome();
			deferred = attempt.deferred();
			done = outcome.settled();
			if (attempt.bootAsIs()) {
				bootAsIs = true;
				nameUnscannedChanges(commits);
				return;
			}
			if (!done && outcome instanceof UpdateCommit.Blocked blocked) {
				new ReLauncher(UpdateType.UPDATE, null, PreloadText.deferred(blocked.held())).restart(true);
				throw new UpdateDeferredException(deferred.transactionId, blocked.blockedPath(), blocked.message());
			}
		}
		UpdateRecovery.clearDeferredGuard(storage);
		if (deferred.purpose == UpdateTransaction.Purpose.MODPACK_UPDATE) {
			storage.clientConfig().adopt(TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
					.orElseThrow(() -> new ConfigTools.ConfigException("Recovered client config is missing")));
		}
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
		if (!commits.scannedChanges().isEmpty())
			LOGGER.warn("This session runs on what the loader scanned before the replay changed it; the next launch loads: {}", String.join(", ", commits.scannedChanges()));
	}

	private void importBootstrap() {
		BootstrapInstaller.importIfPresent(storage, storage.clientConfig().current()).ifPresent(receipt -> {
			storage.clientConfig().adopt(receipt.clientConfig());
			trustedBootstrapApply = receipt.installsModpack();
		});
	}
}
