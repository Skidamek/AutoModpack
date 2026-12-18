package pl.skidam.automodpack.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;

import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;

/** Reloads the running game's options from options.txt and reloads resources when its selected packs change. */
public final class ClientOptionsReload {
	private static final Logger LOGGER = LogManager.getLogger(ClientOptionsReload.class);
	private static final ThreadLocal<Boolean> RELOADING = ThreadLocal.withInitial(() -> false);

	private ClientOptionsReload() {}

	/** Registers the client's reloader with core transactions. */
	public static void install() {
		LoaderServices.installOptionsReloader(ClientOptionsReload::reload);
	}

	/** False when no game is running or there is no options file to read; never throws. */
	public static boolean reload() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) return false;
		if (minecraft.isSameThread()) return reloadNow(minecraft);
		CompletableFuture<Boolean> reloaded = new CompletableFuture<>();
		try {
			minecraft.execute(() -> {
				try {
					reloaded.complete(reloadNow(minecraft));
				} catch (Throwable e) {
					reloaded.completeExceptionally(e);
				}
			});
		} catch (RuntimeException e) {
			LOGGER.warn("Could not schedule Minecraft options reload", e);
			return false;
		}
		try {
			return reloaded.get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException e) {
			LOGGER.warn("Could not reload Minecraft options", e.getCause());
			return false;
		}
	}

	private static boolean reloadNow(Minecraft minecraft) {
		if (minecraft.options == null) return false;
		Path options = minecraft.gameDirectory.toPath().resolve(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
		if (!Files.isRegularFile(options)) return false;
		PackRepository packs = minecraft.getResourcePackRepository();
		List<String> packsBefore = List.copyOf(minecraft.options.resourcePacks);
		List<String> selectedBefore = selectedPacks(packs);
		RELOADING.set(true);
		try {
			minecraft.options.load();
		} catch (RuntimeException | LinkageError e) {
			LOGGER.warn("Could not reload Minecraft options from {}", options, e);
			return false;
		} finally {
			RELOADING.set(false);
		}
		try {
			minecraft.options.broadcastOptions();
			if (!packsBefore.equals(minecraft.options.resourcePacks) || !selectedBefore.equals(selectedPacks(packs))) {
				packs.reload();
				minecraft.options.loadSelectedResourcePacks(packs);
				if (!selectedBefore.equals(selectedPacks(packs))) {
					minecraft.reloadResourcePacks();
					LOGGER.debug("Reloading Minecraft resource packs after options reload from {}", options);
				}
			}
			LOGGER.debug("Reloaded Minecraft options from {}", options);
			return true;
		} catch (RuntimeException | LinkageError e) {
			LOGGER.warn("Could not apply reloaded Minecraft options from {}", options, e);
			return false;
		}
	}

	private static List<String> selectedPacks(PackRepository packs) {
		return packs.getSelectedPacks().stream().map(Pack::getId).toList();
	}

	/** Whether this thread is loading options for AutoModpack; option saves and resource reloads are skipped then. */
	public static boolean isReloading() {
		return RELOADING.get();
	}
}
