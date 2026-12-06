package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.config.BootstrapInstaller;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.PublicationSweep;
import pl.skidam.automodpack_core.update.RecoveredFiles;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdateReplanRequiredException;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileIntegrity;

/**
 * The client boot ordering: load the config, recover the offline repair, recover the pending update transaction,
 * settle any staged projection swap, and import a bootstrap install - in that order, once, before any update work
 * runs. Preload is its thin loader adapter; the deferred-transaction policy itself lives in {@link UpdateRecovery}.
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
		long startTime = System.currentTimeMillis();
		ClientConfigJsons.ClientConfigFieldsV3 config = TomlConfigs.readOrCreate(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		if (config == null) throw new RuntimeException("Failed to load config!");
		storage.clientConfig().adopt(config);
		LOGGER.info("Loaded config! took {}ms", System.currentTimeMillis() - startTime);

		discardLegacyRepairJournal();
		recoverPendingTransaction();
		settleProjection();
		relaunchIfScannedProjectionMoved();
		BootstrapInstaller.importIfPresent(storage, storage.clientConfig().current()).ifPresent(receipt -> {
			storage.clientConfig().adopt(receipt.clientConfig());
			trustedBootstrapApply = receipt.installsModpack();
		});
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
	 * Whatever recovery achieved, this boot never runs on a half swap. A complete stage a locked live tree deferred is
	 * renamed in now, before any loader opens a jar; an incomplete stage is discarded, and a swap that still cannot
	 * finish leaves one complete live tree for a later boot instead of a mixture.
	 */
	private void settleProjection() {
		try {
			ProjectionAvailability.finishPendingSwap(storage.gameDirectory());
		} catch (IOException | RuntimeException e) {
			PreloadErrors.error(LOGGER, "The projection swap could not be finished; this boot runs without the modpack projection", e);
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

	/**
	 * rc.1-rc.7 kept a second repair journal at {@code client/repair.json}. Repair is idempotent from analysis now, so
	 * the file is only stale intent: recover the bytes it archived, say so loudly, and remove it instead of replaying a
	 * second transaction engine.
	 */
	private void discardLegacyRepairJournal() throws IOException {
		Path legacy = storage.repairJournalFile();
		if (!Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) return;
		LOGGER.warn("Discarding the legacy offline repair journal {}; repair is now a normal update transaction and can be re-run from the installed-pack screen", legacy);
		keepLegacyArchivedBytes(legacy);
		Files.deleteIfExists(legacy);
	}

	/**
	 * rc.7 could crash after deleting a source file but before deleting its journal, and its GC root is gone now. Recover
	 * any journaled bytes the live tree no longer holds and the store still matches, so deleting the journal loses
	 * nothing the player could have kept.
	 */
	private void keepLegacyArchivedBytes(Path legacy) {
		Map<?, ?> journal;
		try {
			journal = ConfigTools.GSON.fromJson(Files.readString(legacy, StandardCharsets.UTF_8), Map.class);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read the legacy repair journal; its archived bytes stay where the store keeps them", e);
			return;
		}
		if (journal == null) return;
		keepLegacyRows(journal.get("unownedMods"), "objectHash", "size", false);
		keepLegacyRows(journal.get("editableResets"), "currentHash", "currentSize", true);
	}

	private void keepLegacyRows(Object rows, String hashKey, String sizeKey, boolean editable) {
		if (!(rows instanceof List<?> list)) return;
		for (Object row : list) {
			if (!(row instanceof Map<?, ?> fields)) continue;
			try {
				if (editable && Boolean.TRUE.equals(fields.get("absent"))) continue;
				if (!(fields.get("logicalPath") instanceof String logicalPath) || !(fields.get(hashKey) instanceof String hash) || !(fields.get(sizeKey) instanceof Number size))
					continue;
				long bytes = size.longValue();
				Path live = storage.gamePath(logicalPath);
				Path object = storage.objectFile(hash);
				if (!FileIntegrity.matchesNamed(object, bytes, hash, null)) continue;
				boolean liveStillHoldsIt = editable ? FileIntegrity.matches(live, bytes, hash, null) : Files.exists(live, LinkOption.NOFOLLOW_LINKS);
				if (liveStillHoldsIt) continue;
				RecoveredFiles.keepFile(storage, object, logicalPath, hash, bytes);
			} catch (IOException | RuntimeException e) {
				LOGGER.warn("Cannot recover a file the legacy repair journal archived", e);
			}
		}
	}

	private void recoverPendingTransaction() throws IOException {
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

	/** The boot rebuild policy: a pending transaction is rebuilt from what the player now wants; a rebuild failure is terminal, never a crash. */
	private UpdateCommit.Built rebuildPending(UpdateTransaction pending) throws IOException {
		try {
			return switch (pending.purpose) {
				case MODPACK_UPDATE -> rebuildUpdate(pending);
				case MODPACK_REMOVAL, MODPACK_DEACTIVATION -> rebuildRemoval(pending);
				case TIMELINE_RESTORE -> UpdateCommit.Built.of(StateHistory.buildRestoreTransaction(storage, pending.restoreSeq));
				case REPAIR -> UpdateCommit.Built.of(pending);
			};
		} catch (UpdateReplanRequiredException e) {
			throw e;
		} catch (Exception e) {
			throw new UpdateReplanRequiredException(null, "Pending update could not be replanned", e);
		}
	}

	private UpdateCommit.Built rebuildUpdate(UpdateTransaction pending) throws Exception {
		SelectedModpackTarget target = targetFor(pending);
		ApplyPlan plans = new ApplyPlan(storage, modpackLoader, Environment.current().loader(), null);
		ApplyPlan.PreparedPlan rebuilt = plans.observe(target, ExistingMods.NONE, false, false, PrismMeta::isVersionResolvable);
		if (!pending.plan().sameOutcome(rebuilt.plan())) throw new UpdateReplanRequiredException(null, "Mutable inputs changed the pending update outcome; a new review is required");
		plans.preparePlanObjects(rebuilt.plan(), target.flatTarget());
		// The rebuilt transaction must keep the pending one's state-history story, or a resumed rollback lands mislabeled.
		UpdateTransaction transaction = UpdateTransaction.create(rebuilt.plan(), target, rebuilt.overlayDigest(), rebuilt.plannedAgainst());
		transaction.stateKind = pending.stateKind;
		return new UpdateCommit.Built(transaction, target);
	}

	private UpdateCommit.Built rebuildRemoval(UpdateTransaction pending) throws Exception {
		ApplyPlan.Removal preparation = new ApplyPlan(storage, modpackLoader, Environment.current().loader(), null).prepareRemoval();
		if (!pending.plan().sameOutcome(preparation.plan())) throw new UpdateReplanRequiredException(null, "Mutable inputs changed the pending removal outcome; a new review is required");
		boolean remove = pending.purpose == UpdateTransaction.Purpose.MODPACK_REMOVAL;
		return UpdateCommit.Built.of(ApplyPlan.transactionOf(preparation, remove, storage.overlayDigest(preparation.installed().modpackId)));
	}

	private SelectedModpackTarget targetFor(UpdateTransaction pending) throws IOException {
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackDocument pendingDocument = generations.document(pending);
		PackDocument newest = ModpackId.isValid(pending.plan().modpackId()) ? generations.newestDocument(pending.plan().modpackId()) : null;
		PackDocument record = pendingDocument == null
				? newest
				: newest == null ? pendingDocument : Comparator.comparing(PackDocument::createdAt).thenComparing(PackDocument::contentToken).compare(pendingDocument, newest) >= 0 ? pendingDocument : newest;
		SelectionIntent desired = storage.selections().get(record.manifest().modpackId()).orElse(null);
		SelectionIntent applied = generations.appliedSelection(record.manifest().modpackId()).orElse(null);
		ClientPlatform effective = desired != null && desired.platform() != null ? desired.platform() : pending.platform();
		if (record.manifest().modpackId().equals(pending.plan().modpackId()) && Objects.equals(desired, pending.targetIntent()) && Objects.equals(effective, pending.platform()))
			return SelectedModpackTarget.resolve(record, pending.targetIntent(), applied, pending.platform());
		return SelectedModpackTarget.resolve(record, desired, applied, effective);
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
}
