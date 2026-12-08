package pl.skidam.automodpack.client;

import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.LevelSummary;

import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.screen.WorldModpackWarningScreen;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.client.WorldModpackGuard;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * Sits between the vanilla singleplayer open and the per-world modpack stamp: it asks {@link WorldModpackGuard} whether
 * the world fits the active pack and, when it does not, holds the open behind {@link WorldModpackWarningScreen}. The
 * stamp itself is written only when an integrated server actually starts, so a world that never loads keeps its old
 * stamp and warns again.
 */
public final class WorldLoadGuard {
	private static final Logger LOGGER = LogManager.getLogger(WorldLoadGuard.class);

	// Client thread only: set while a held open is resumed, so the hook lets that one call through.
	private static boolean bypassing;

	private WorldLoadGuard() {}

	/**
	 * Called by the world-open hook on the client thread before vanilla touches the world. Returns true when the open is
	 * held (the caller must not proceed); {@code proceed} then runs later if the player continues, and {@code onBack}
	 * runs if they back out or a pack switch is abandoned.
	 */
	public static boolean interceptOpen(String levelId, Screen parent, Runnable onBack, Runnable proceed) {
		if (bypassing) return false;
		Minecraft minecraft = Minecraft.getInstance();
		LevelStorageSource levelSource = minecraft.getLevelSource();
		Path worldDir = levelSource.getBaseDir().resolve(levelId);
		ClientStorage storage;
		WorldModpackGuard.Decision decision;
		try {
			storage = ClientStorage.current();
			decision = WorldModpackGuard.evaluate(worldDir, storage);
		} catch (RuntimeException e) {
			LOGGER.warn("Could not check the modpack stamp of world {}; it opens unchecked", levelId, e);
			return false;
		}
		if (!decision.warn()) return false;

		WorldModpackGuard.Mismatch mismatch = decision.mismatch();
		WorldModpackGuard.SwitchTarget target = mismatch.switchTarget();
		String expected = mismatch.worldModpackName().isBlank() ? mismatch.worldModpackId()
				: mismatch.worldModpackName();
		WorldModpackWarningScreen.Model model = new WorldModpackWarningScreen.Model(
				displayName(levelSource, levelId), expected, formatTimestamp(mismatch.world().updatedAt()),
				mismatch.currentModpackName(), reason(mismatch.kind()), target != null);
		LOGGER.info("World {} was last opened with {}; holding the open: {}", levelId, expected, mismatch.kind());

		ScreenImpl.setScreen(
				new WorldModpackWarningScreen(
						parent, model, onBack, () -> onClient(() -> resume(proceed)),
						() -> backup(levelSource, levelId), () -> switchPack(storage, target, onBack)));
		return true;
	}

	/** Stamps the world an integrated server just started, so the next open can tell if the pack moved under it. */
	public static void recordIntegratedWorld(Path worldDir) {
		try {
			WorldModpackGuard.recordWorldOpened(worldDir.normalize(), ClientStorage.current());
		} catch (RuntimeException e) {
			LOGGER.warn("Could not record the modpack stamp of world {}", worldDir, e);
		}
	}

	private static void resume(Runnable proceed) {
		bypassing = true;
		try {
			proceed.run();
		} finally {
			bypassing = false;
		}
	}

	private static void switchPack(ClientStorage storage, WorldModpackGuard.SwitchTarget target, Runnable onBack) {
		if (target == null) return;
		ModpackUpdater.switchInstalledDetached(
				storage, target.document(), target.selection(), target.modpackName(), onBack,
				LoaderServices.modpackLoader());
	}

	/** Vanilla's own backup zip; runs off the client thread and throws so the screen keeps the player on a failure. */
	private static void backup(LevelStorageSource levelSource, String levelId) throws Exception {
		try (LevelStorageSource.LevelStorageAccess access = levelSource.createAccess(levelId)) {
			access.makeWorldBackup();
		}
	}

	private static String displayName(LevelStorageSource levelSource, String levelId) {
		try (LevelStorageSource.LevelStorageAccess access = levelSource.createAccess(levelId)) {
			/*? if >=26.1 {*/
			LevelSummary summary = access.fixAndGetSummary();
			/*?} elif >=1.20.5 {*/
			/*LevelSummary summary = access.getSummary(access.getDataTag());
			*//*?} else {*/
			/*LevelSummary summary = access.getSummary();
			*//*?}*/
			String name = summary == null ? null : summary.getLevelName();
			return name == null || name.isBlank() ? levelId : name;
		} catch (Exception e) {
			LOGGER.debug("Could not read the display name of world {}", levelId, e);
			return levelId;
		}
	}

	private static String formatTimestamp(String updatedAt) {
		if (updatedAt == null || updatedAt.isBlank()) return "";
		try {
			return UiFormat.formatInstant(Instant.parse(updatedAt));
		} catch (DateTimeParseException e) {
			return "";
		}
	}

	private static WorldModpackWarningScreen.Reason reason(WorldModpackGuard.MismatchKind kind) {
		return switch (Objects.requireNonNull(kind, "kind")) {
			case NO_ACTIVE_MODPACK -> WorldModpackWarningScreen.Reason.NO_ACTIVE_PACK;
			case DIFFERENT_MODPACK -> WorldModpackWarningScreen.Reason.DIFFERENT_PACK;
			case OLDER_GENERATION -> WorldModpackWarningScreen.Reason.OLDER_GENERATION;
			case MISSING_OPTIONAL_GROUPS -> WorldModpackWarningScreen.Reason.MISSING_GROUPS;
		};
	}

	private static void onClient(Runnable task) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.isSameThread()) {
			task.run();
		} else {
			minecraft.execute(task);
		}
	}
}
