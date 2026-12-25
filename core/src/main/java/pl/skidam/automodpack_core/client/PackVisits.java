package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.PackVisit;

/**
 * Packs loaded only while the player is on their server. A join opens the visit ({@link PackSession}); leaving that
 * server, or else the next launch, puts back what was active before. A join waits for a running leave, so the two never
 * work on the instance at once.
 */
public final class PackVisits {
	private static final Logger LOGGER = LogManager.getLogger(PackVisits.class);
	private static final String STAYS_TITLE = "automodpack.visit.stays.title";
	private static final String STAYS_DESCRIPTION = "automodpack.visit.stays.description";

	private static volatile CompletableFuture<Void> leaving = CompletableFuture.completedFuture(null);
	/** Open from the moment a join starts, before its work exists, so a connection lost in between still counts as cut short. */
	private static volatile CompletableFuture<Void> joining = CompletableFuture.completedFuture(null);
	/** The name of the pack a leave is taking out right now, or empty. */
	private static volatile String unloading = "";

	private PackVisits() {}

	static boolean enabled(ClientStorage storage) {
		ClientConfigFieldsV3 config = storage.clientConfig().current();
		return config != null && config.loadPacksOnlyOnTheirServer;
	}

	/** Runs one join's work once the last leave is done. */
	static CompletableFuture<JoinOutcome> join(Supplier<CompletableFuture<JoinOutcome>> work) {
		CompletableFuture<Void> running = new CompletableFuture<>();
		CompletableFuture<Void> before;
		synchronized (PackVisits.class) {
			before = leaving;
			joining = running;
		}
		try {
			CompletableFuture<JoinOutcome> join = before.isDone() ? work.get()
					: before.thenComposeAsync(left -> work.get(), PackSession.executor());
			return join.whenComplete((outcome, error) -> running.complete(null));
		} catch (RuntimeException | Error e) {
			running.complete(null);
			throw e;
		}
	}

	/** Waits for a running leave; never called on the game thread, which the leave needs. */
	static void awaitLeave() {
		leaving.join();
	}

	/**
	 * The player's connection closed. A pack whose join was still running stays for the next try: a server that timed
	 * the player out while the pack loaded would do it again. The leave starts once {@code worldLeft} completes, and
	 * {@code finished} runs after it, whatever it did.
	 */
	public static synchronized void left(
			CompletableFuture<Void> worldLeft,
			Supplier<ClientStorage> storage,
			ModpackLoaderService modpackLoader,
			Runnable finished) {
		if (!joining.isDone()) return;
		leaving = CompletableFuture.allOf(leaving, worldLeft).thenRunAsync(() -> {
			try {
				leave(storage.get(), modpackLoader);
			} catch (Exception | LinkageError e) {
				LOGGER.error("Could not unload the visited modpack; the next launch tries again", e);
			} finally {
				unloading = "";
				finished.run();
			}
		}, PackSession.executor());
	}

	/** The pack being unloaded right now, by name. */
	public static Optional<String> unloading() {
		String name = unloading;
		return name.isEmpty() ? Optional.empty() : Optional.of(name);
	}

	private static void leave(ClientStorage storage, ModpackLoaderService modpackLoader) throws Exception {
		PackVisit visit = storage.openVisit();
		if (visit == null) return;
		if (!enabled(storage)) {
			LOGGER.info("Packs no longer load only on their server; {} stays", visit.modpackId());
			storage.forgetVisit();
			return;
		}
		String name = name(storage);
		unloading = name;
		LOGGER.info("Left the server of modpack {}; going back to {}", visit.modpackId(), describe(visit));
		PackSession session = new PackSession(
				storage, modpackLoader, previousTarget(storage, visit), PackSession.Source.offline());
		if (!session.leaveVisit(visit)) {
			LOGGER.info("The running game cannot unload modpack {}; the next launch does", visit.modpackId());
			SessionNotices.postKey(STAYS_TITLE, STAYS_DESCRIPTION, name);
		}
	}

	/**
	 * Ends a visit the last session left open, before this launch loads any mod. A visit that cannot be ended is
	 * forgotten: the pack then loads like any active one, and the player turns it off themselves.
	 */
	static void endAtLaunch(ClientStorage storage, ModpackLoaderService modpackLoader, PreloadProgress progress)
			throws IOException {
		PackVisit visit = storage.openVisit();
		if (visit == null || !enabled(storage)) {
			storage.forgetVisit();
			return;
		}
		LOGGER.info("Ending the last session's visit to modpack {}: {}", visit.modpackId(), describe(visit));
		try {
			try (LaunchApply launch = new LaunchApply(
					storage, modpackLoader, previousTarget(storage, visit), PackSession.Source.offline(), progress)) {
				launch.endVisit(visit);
			}
		} catch (Exception e) {
			PreloadErrors.error(LOGGER, "Could not unload the visited modpack; it stays active", e);
			storage.forgetVisit();
		}
	}

	/** The version that was active before the visit, or null for none; one the player removed meanwhile reads as none. */
	private static SelectedModpackTarget previousTarget(ClientStorage storage, PackVisit visit) throws IOException {
		if (!visit.hasPrevious()) return null;
		SelectionIntent selection = storage.selections().get(visit.previousModpackId()).orElse(null);
		Optional<PackDocument> document = selection == null ? Optional.empty()
				: new ClientGenerationStore(storage)
						.keptDocument(visit.previousModpackId(), visit.previousContentToken());
		if (document.isEmpty()) {
			LOGGER.warn("The previous modpack {} is no longer installed", visit.previousModpackId());
			return null;
		}
		return SelectedModpackTarget.prepare(document.get(), null, selection, ClientPlatform.effective(selection));
	}

	private static String name(ClientStorage storage) throws IOException {
		ActivePointerView active = storage.activePointer();
		return active.manifest() == null ? active.modpackId() : InstalledPacks.noticeName(storage, active.manifest());
	}

	private static String describe(PackVisit visit) {
		return visit.hasPrevious() ? "modpack " + visit.previousModpackId() : "no modpack";
	}

	/** Test seam: one unit test stands in for several sessions of the same process. */
	static void reset() {
		leaving = CompletableFuture.completedFuture(null);
		joining = CompletableFuture.completedFuture(null);
		unloading = "";
	}
}
