package pl.skidam.automodpack.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.server.packs.repository.Pack;
import net.minecraft.server.packs.repository.PackRepository;

/*? if <1.19.2 {*/
/*import java.util.Arrays;

import net.minecraft.client.gui.chat.NarratorChatListener;
import net.minecraft.sounds.SoundSource;

import pl.skidam.automodpack.mixin.core.MinecraftFontAccessor;
*//*?}*/

import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;

/** Reloads the running game's options from options.txt and applies the same visible effects on every version. */
public final class ClientOptionsReload {
	private static final Logger LOGGER = LogManager.getLogger(ClientOptionsReload.class);
	private static final ThreadLocal<Boolean> RELOADING = ThreadLocal.withInitial(() -> false);
	private static final AtomicBoolean JOINING = new AtomicBoolean(false);
	private static final AtomicBoolean PENDING_RESOURCE_RELOAD = new AtomicBoolean(false);

	private ClientOptionsReload() {}

	/** Registers the client's reloader with core transactions. */
	public static void install() {
		LoaderServices.installOptionsReloader(ClientOptionsReload::reload);
	}

	/** A login connection is active; resource reloads wait for the play handler so Forge finishes registry sync. */
	public static void loginStarted() {
		JOINING.set(true);
	}

	/** The play handler took over; reload resources deferred while joining. */
	public static void worldEntered() {
		JOINING.set(false);
		schedulePendingResourceReload();
	}

	/** The connection closed before a play handler took over; reload resources if options deferred them. */
	public static void connectionClosed() {
		JOINING.set(false);
		schedulePendingResourceReload();
	}

	private static void schedulePendingResourceReload() {
		if (!PENDING_RESOURCE_RELOAD.get()) return;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			PENDING_RESOURCE_RELOAD.set(false);
			return;
		}
		minecraft.submit(ClientOptionsReload::flushPendingResourceReload);
	}

	private static void flushPendingResourceReload() {
		if (JOINING.get() || !PENDING_RESOURCE_RELOAD.getAndSet(false)) return;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) return;
		minecraft.reloadResourcePacks();
		LOGGER.debug("Reloading Minecraft resources after deferred options reload");
	}

	/** False when no game is running or there is no options file to read; never throws. */
	public static boolean reload() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) return false;
		if (minecraft.isSameThread()) return reloadNow(minecraft, false).reloaded();
		CompletableFuture<ReloadResult> reloaded = new CompletableFuture<>();
		try {
			minecraft.execute(() -> {
				try {
					reloaded.complete(reloadNow(minecraft, true));
				} catch (Throwable e) {
					reloaded.completeExceptionally(e);
				}
			});
		} catch (RuntimeException e) {
			LOGGER.warn("Could not schedule Minecraft options reload", e);
			return false;
		}
		try {
			ReloadResult result = reloaded.get();
			if (result.resourceReload() != null) {
				result.resourceReload().get();
			}
			return result.reloaded();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException e) {
			LOGGER.warn("Could not reload Minecraft options", e.getCause());
			return false;
		}
	}

	private record ReloadResult(boolean reloaded, CompletableFuture<Void> resourceReload) {}

	private static ReloadResult reloadNow(Minecraft minecraft, boolean awaitResourceReload) {
		Options options = minecraft.options;
		if (options == null) return new ReloadResult(false, null);
		Path file = minecraft.gameDirectory.toPath().resolve(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
		if (!Files.isRegularFile(file)) return new ReloadResult(false, null);
		PackRepository packs = minecraft.getResourcePackRepository();
		String languageBefore = options.languageCode;
		TextureState textureBefore = textureState(options);
		List<String> packsBefore = List.copyOf(options.resourcePacks);
		List<String> selectedBefore = selectedPacks(packs);
		/*? if <1.21.11 {*/
		/*Object graphicsBefore = graphicsMode(options);
		*//*?}*/
		/*? if <1.21.1 {*/
		/*int guiScaleBefore = guiScale(options);
		*//*?}*/
		LegacyBefore legacyBefore = legacyBefore(options);
		RELOADING.set(true);
		try {
			options.load();
		} catch (RuntimeException | LinkageError e) {
			LOGGER.warn("Could not reload Minecraft options from {}", file, e);
			return new ReloadResult(false, null);
		} finally {
			RELOADING.set(false);
		}
		try {
			options.broadcastOptions();
			boolean reloadResources = false;
			if (!Objects.equals(languageBefore, options.languageCode)) {
				applyLanguage(minecraft, options.languageCode);
				reloadResources = true;
			}
			TextureState textureAfter = textureState(options);
			if (!textureBefore.equals(textureAfter)) {
				minecraft.updateMaxMipLevel(textureAfter.mipmapLevels());
				reloadResources = true;
			}
			if (!packsBefore.equals(options.resourcePacks) || !selectedBefore.equals(selectedPacks(packs))) {
				packs.reload();
				options.loadSelectedResourcePacks(packs);
				if (!selectedBefore.equals(selectedPacks(packs))) {
					reloadResources = true;
				}
			}
			/*? if <1.21.1 {*/
			/*if (guiScaleBefore != guiScale(options)) {
				minecraft.resizeDisplay();
			}
			*//*?}*/
			/*? if <1.21.11 {*/
			/*if (!Objects.equals(graphicsBefore, graphicsMode(options))) {
				minecraft.levelRenderer.allChanged();
			}
			*//*?}*/
			applyLegacy(minecraft, options, legacyBefore);
			CompletableFuture<Void> resourceReload = null;
			if (reloadResources) {
				if (awaitResourceReload) {
					resourceReload = minecraft.reloadResourcePacks();
					LOGGER.debug("Reloading Minecraft resources synchronously before continuing from {}", file);
				} else if (JOINING.get()) {
					PENDING_RESOURCE_RELOAD.set(true);
					LOGGER.debug("Deferring Minecraft resource reload after options reload from {} until joining finishes", file);
				} else {
					minecraft.reloadResourcePacks();
					LOGGER.debug("Reloading Minecraft resources after options reload from {}", file);
				}
			}
			LOGGER.debug("Reloaded Minecraft options from {}", file);
			return new ReloadResult(true, resourceReload);
		} catch (RuntimeException | LinkageError e) {
			LOGGER.warn("Could not apply reloaded Minecraft options from {}", file, e);
			return new ReloadResult(false, null);
		}
	}

	private record TextureState(int mipmapLevels, int maxAnisotropyBit, Object textureFiltering) {
	}

	private static TextureState textureState(Options options) {
		/*? if >=1.21.11 {*/
		return new TextureState(
				options.mipmapLevels().get(), options.maxAnisotropyBit().get(), options.textureFiltering().get());
		/*?} elif >=1.19.2 {*/
		/*return new TextureState(options.mipmapLevels().get(), 0, null);
		*//*?} else {*/
		/*return new TextureState(options.mipmapLevels, 0, null);
		*//*?}*/
	}

	/*? if >=1.19.2 && <1.21.1 {*/
	/*private static int guiScale(Options options) {
		return options.guiScale().get();
	}
	*//*?} elif <1.19.2 {*/
	/*private static int guiScale(Options options) {
		return options.guiScale;
	}
	*//*?}*/

	/*? if >=1.19.2 && <1.21.11 {*/
	/*private static Object graphicsMode(Options options) {
		return options.graphicsMode().get();
	}
	*//*?} elif <1.19.2 {*/
	/*private static Object graphicsMode(Options options) {
		return options.graphicsMode;
	}
	*//*?}*/

	private static void applyLanguage(Minecraft minecraft, String code) {
		/*? if >=1.20.1 {*/
		minecraft.getLanguageManager().setSelected(code);
		/*?} else {*/
		/*var language = minecraft.getLanguageManager().getLanguage(code);
		if (language == null) language = minecraft.getLanguageManager().getLanguage("en_us");
		if (language != null) minecraft.getLanguageManager().setSelected(language);
		*//*?}*/
	}

	private record LegacyBefore(
			int biomeBlendRadius,
			Object ambientOcclusion,
			double fov,
			int renderDistance,
			double chatOpacity,
			double textBackgroundOpacity,
			double chatScale,
			double chatWidth,
			double chatHeightFocused,
			double chatHeightUnfocused,
			boolean fullscreen,
			boolean forceUnicodeFont,
			boolean enableVsync,
			boolean rawMouseInput,
			String soundDevice,
			Object narratorStatus,
			float[] soundVolumes) {
	}

	private static LegacyBefore legacyBefore(Options options) {
		/*? if <1.19.2 {*/
		/*return new LegacyBefore(
				options.biomeBlendRadius,
				options.ambientOcclusion,
				options.fov,
				options.renderDistance,
				options.chatOpacity,
				options.textBackgroundOpacity,
				options.chatScale,
				options.chatWidth,
				options.chatHeightFocused,
				options.chatHeightUnfocused,
				options.fullscreen,
				options.forceUnicodeFont,
				options.enableVsync,
				options.rawMouseInput,
				options.soundDevice,
				options.narratorStatus,
				soundVolumes(options));
		*//*?} else {*/
		return null;
		/*?}*/
	}

	private static float[] soundVolumes(Options options) {
		/*? if <1.19.2 {*/
		/*SoundSource[] sources = SoundSource.values();
		float[] volumes = new float[sources.length];
		for (int i = 0; i < sources.length; i++) volumes[i] = options.getSoundSourceVolume(sources[i]);
		return volumes;
		*//*?} else {*/
		return null;
		/*?}*/
	}

	private static void applyLegacy(Minecraft minecraft, Options options, LegacyBefore before) {
		/*? if <1.19.2 {*/
		/*if (before == null) return;
		if (before.biomeBlendRadius != options.biomeBlendRadius
				|| !Objects.equals(before.ambientOcclusion, options.ambientOcclusion)) {
			minecraft.levelRenderer.allChanged();
		}
		if (before.fov != options.fov || before.renderDistance != options.renderDistance) {
			minecraft.levelRenderer.needsUpdate();
		}
		if (before.chatOpacity != options.chatOpacity
				|| before.textBackgroundOpacity != options.textBackgroundOpacity
				|| before.chatScale != options.chatScale
				|| before.chatWidth != options.chatWidth
				|| before.chatHeightFocused != options.chatHeightFocused
				|| before.chatHeightUnfocused != options.chatHeightUnfocused) {
			minecraft.gui.getChat().rescaleChat();
		}
		if (before.fullscreen != options.fullscreen) {
			var window = minecraft.getWindow();
			if (window != null && window.isFullscreen() != options.fullscreen) {
				window.toggleFullScreen();
				options.fullscreen = window.isFullscreen();
			}
		}
		if (before.forceUnicodeFont != options.forceUnicodeFont) {
			((MinecraftFontAccessor) minecraft).automodpack$selectMainFont(options.forceUnicodeFont);
			minecraft.resizeDisplay();
		}
		if (before.enableVsync != options.enableVsync) {
			var window = minecraft.getWindow();
			if (window != null) window.updateVsync(options.enableVsync);
		}
		if (before.rawMouseInput != options.rawMouseInput) {
			var window = minecraft.getWindow();
			if (window != null) window.updateRawMouseInput(options.rawMouseInput);
		}
		if (!Objects.equals(before.soundDevice, options.soundDevice)) {
			minecraft.getSoundManager().reload();
		}
		if (!Objects.equals(before.narratorStatus, options.narratorStatus)) {
			NarratorChatListener.INSTANCE.updateNarratorStatus(options.narratorStatus);
		}
		float[] volumes = soundVolumes(options);
		if (!Arrays.equals(before.soundVolumes, volumes)) {
			SoundSource[] sources = SoundSource.values();
			for (int i = 0; i < sources.length; i++) {
				minecraft.getSoundManager().updateSourceVolume(sources[i], volumes[i]);
			}
		}
		*//*?}*/
	}

	private static List<String> selectedPacks(PackRepository packs) {
		return packs.getSelectedPacks().stream().map(Pack::getId).toList();
	}

	/** Whether this thread is loading options for AutoModpack; option saves and resource reloads are skipped then. */
	public static boolean isReloading() {
		return RELOADING.get();
	}
}
