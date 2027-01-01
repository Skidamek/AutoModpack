package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.generation.HeadRequirementsException;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * Shared client actions for {@code requires}, backwards-head, and SHA-1 collision failure prompts, wired once into
 * {@link ScreenManager} and reused by launch's queued title-screen prompts.
 */
public final class HeadFailureActions {
	private static final Logger LOGGER = LogManager.getLogger(HeadFailureActions.class);

	private HeadFailureActions() {}

	public static void install(Supplier<ClientStorage> storage) {
		ScreenManager.installFailureActions(new ScreenManager.FailureActions() {
			@Override
			public boolean canUpdateMod() {
				return true;
			}

			@Override
			public void updateMod(String targetVersion) {
				PackSession.executor().execute(() -> {
					ModpackContentFields content = new ModpackContentFields();
					content.automodpackVersion = targetVersion;
					SelfUpdater.update(content, true);
				});
			}

			@Override
			public boolean canAcceptBackwards() {
				return true;
			}

			@Override
			public void acceptBackwards(HeadMovedBackwardsException backwards, boolean always, Runnable onAccepted) {
				PackSession.executor().execute(() -> {
					try {
						AcceptedHeadStore.recordAcceptedBackwards(
								storage.get(), backwards.key(), backwards.newJournalHead(), backwards.newHasSha512(),
								always && backwards.followable());
					} catch (IOException ex) {
						LOGGER.warn("Could not record accepted backwards head", ex);
						return;
					}
					if (onAccepted != null) onAccepted.run();
				});
			}
		});
	}

	/**
	 * Queues a title-screen prompt for a launch failure caused by {@code requires}, a backwards head, or a SHA-1
	 * collision. Returns true when {@code failure} was one of those three and queued a prompt.
	 */
	static boolean postTitlePrompt(ClientStorage storage, Throwable failure, Runnable retryAction) {
		install(() -> storage);
		HeadRequirementsException requires = Throwables.findCause(failure, HeadRequirementsException.class);
		HeadMovedBackwardsException backwards = Throwables.findCause(failure, HeadMovedBackwardsException.class);
		Sha1CollisionException collision = Throwables.findCause(failure, Sha1CollisionException.class);
		if (requires == null && backwards == null && collision == null) return false;
		Throwable enriched = collision != null && collision.ownerFolders().isEmpty()
				? SharedObjectOwnership.withOwners(storage.dataLocation(), collision)
				: failure;
		FailureRequest request = FailureRequest.of(
				enriched, "automodpack.error.update", FailureCategory.SECURITY, FailureDestination.CURRENT_SCREEN,
				retryAction);
		SessionNotices.postPrompt(
				Prompts.failure(request), answer -> ScreenManager.handleFailureAnswer(enriched, retryAction, answer));
		return true;
	}
}
