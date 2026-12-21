package pl.skidam.automodpack.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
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

import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ActivePacks;

/**
 * Reloads the running game's options from {@code options.txt} and refreshes active resource packs, applying the same
 * visible effects on every supported Minecraft version.
 */
public final class ClientOptionsReload implements LiveReloader {
	private static final Logger LOGGER = LogManager.getLogger(ClientOptionsReload.class);
	private static final ThreadLocal<Boolean> RELOADING = ThreadLocal.withInitial(() -> false);
	private static final AtomicBoolean JOINING = new AtomicBoolean(false);
	private static final AtomicBoolean PENDING_RESOURCE_RELOAD = new AtomicBoolean(false);
	private static final ConcurrentLinkedQueue<Runnable> AFTER_PENDING_RESOURCE_RELOAD = new ConcurrentLinkedQueue<>();

	private ClientOptionsReload() {}

	/** Registers the client's options and resource-pack reloader with core. */
	public static void install() {
		LoaderServices.registerLiveReloader(new ClientOptionsReload());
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

	/**
	 * If a resource reload is currently deferred until login finishes, queues {@code onRenderThread} to run right after
	 * that resource reload completes and returns {@code true}. Returns {@code false} when no resource reload is pending
	 * so the caller can run immediately.
	 */
	static boolean enqueueAfterPendingResourceReload(Runnable onRenderThread) {
		if (!PENDING_RESOURCE_RELOAD.get()) return false;
		AFTER_PENDING_RESOURCE_RELOAD.add(onRenderThread);
		// Re-check in case flushPendingResourceReload drained just before we added.
		if (!PENDING_RESOURCE_RELOAD.get() && AFTER_PENDING_RESOURCE_RELOAD.remove(onRenderThread)) {
			return false;
		}
		return true;
	}

	private static void schedulePendingResourceReload() {
		if (!PENDING_RESOURCE_RELOAD.get() && AFTER_PENDING_RESOURCE_RELOAD.isEmpty()) return;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			PENDING_RESOURCE_RELOAD.set(false);
			AFTER_PENDING_RESOURCE_RELOAD.clear();
			return;
		}
		minecraft.submit(ClientOptionsReload::flushPendingResourceReload);
	}

	private static void flushPendingResourceReload() {
		if (JOINING.get()) return;
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			PENDING_RESOURCE_RELOAD.set(false);
			AFTER_PENDING_RESOURCE_RELOAD.clear();
			return;
		}
		if (PENDING_RESOURCE_RELOAD.getAndSet(false)) {
			LOGGER.debug("Reloading Minecraft resources after deferred options/resource-pack reload");
			CompletableFuture<Void> future = minecraft.reloadResourcePacks();
			future.whenComplete((ignored, error) -> minecraft.execute(ClientOptionsReload::drainAfterResourceReload));
			return;
		}
		drainAfterResourceReload();
	}

	private static void drainAfterResourceReload() {
		Runnable task;
		while ((task = AFTER_PENDING_RESOURCE_RELOAD.poll()) != null) {
			try {
				task.run();
			} catch (RuntimeException | LinkageError e) {
				LOGGER.warn("Deferred post-resource-reload task failed", e);
			}
		}
	}

	@Override
	public Phase phase() {
		return Phase.OPTIONS_AND_RESOURCES;
	}

	@Override
	public Impact impact() {
		return Impact.DISRUPTIVE;
	}

	@Override
	public Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes) {
		Set<String> claimed = new LinkedHashSet<>();
		boolean optionsChanged = changes.containsKey(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
		if (optionsChanged) claimed.add(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
		ActivePacks packs = gameDirectory == null ? null : ActivePacks.read(gameDirectory);
		for (String path : changes.keySet()) {
			if (!ActivePacks.isResourcePackPath(path)) continue;
			if (optionsChanged || (packs != null && packs.isActiveResourcePack(path))) {
				claimed.add(path);
			}
		}
		return claimed;
	}

	@Override
	public Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes) {
		Set<String> claimed = claim(gameDirectory, changes);
		if (claimed.isEmpty()) return Set.of();
		boolean reloadOptions = claimed.contains(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
		boolean forceResourceReload = false;
		for (String path : claimed) {
			if (ActivePacks.isResourcePackPath(path)) {
				forceResourceReload = true;
				break;
			}
		}
		return reload(reloadOptions, forceResourceReload) ? claimed : Set.of();
	}

	private static boolean reload(boolean reloadOptions, boolean forceResourceReload) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) return false;
		if (minecraft.isSameThread()) return reloadNow(minecraft, reloadOptions, forceResourceReload, false).reloaded();
		CompletableFuture<ReloadResult> reloaded = new CompletableFuture<>();
		try {
			minecraft.execute(() -> {
				try {
					reloaded.complete(reloadNow(minecraft, reloadOptions, forceResourceReload, true));
				} catch (Throwable e) {
					reloaded.completeExceptionally(e);
				}
			});
		} catch (RuntimeException e) {
			LOGGER.warn("Could not schedule Minecraft options/resource reload", e);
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
			LOGGER.warn("Could not reload Minecraft options/resources", e.getCause());
			return false;
		}
	}

	private record ReloadResult(boolean reloaded, CompletableFuture<Void> resourceReload) {}

	private static ReloadResult reloadNow(
			Minecraft minecraft,
			boolean reloadOptions,
			boolean forceResourceReload,
			boolean awaitResourceReload) {
		Options options = minecraft.options;
		if (options == null) return new ReloadResult(false, null);
		PackRepository packs = minecraft.getResourcePackRepository();
		boolean reloadResources = forceResourceReload;
		if (reloadOptions) {
			Path file = minecraft.gameDirectory.toPath().resolve(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE);
			if (!Files.isRegularFile(file)) return new ReloadResult(false, null);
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
				if (!Objects.equals(languageBefore, options.languageCode)) {
					applyLanguage(minecraft, options.languageCode);
					reloadResources = true;
				}
				TextureState textureAfter = textureState(options);
				if (!textureBefore.equals(textureAfter)) {
					minecraft.updateMaxMipLevel(textureAfter.mipmapLevels());
					reloadResources = true;
				}
				if (forceResourceReload || !packsBefore.equals(options.resourcePacks)
						|| !selectedBefore.equals(selectedPacks(packs))) {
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
				LOGGER.debug("Reloaded Minecraft options from {}", file);
			} catch (RuntimeException | LinkageError e) {
				LOGGER.warn("Could not apply reloaded Minecraft options from {}", file, e);
				return new ReloadResult(false, null);
			}
		} else if (forceResourceReload) {
			try {
				packs.reload();
				options.loadSelectedResourcePacks(packs);
			} catch (RuntimeException | LinkageError e) {
				LOGGER.warn("Could not refresh Minecraft resource pack repository", e);
				return new ReloadResult(false, null);
			}
		}
		try {
			CompletableFuture<Void> resourceReload = null;
			if (reloadResources) {
				if (JOINING.get()) {
					PENDING_RESOURCE_RELOAD.set(true);
					LOGGER.debug("Deferring Minecraft resource reload until joining finishes");
				} else if (awaitResourceReload) {
					resourceReload = minecraft.reloadResourcePacks();
					LOGGER.debug("Reloading Minecraft resources synchronously before continuing");
				} else {
					minecraft.reloadResourcePacks();
					LOGGER.debug("Reloading Minecraft resources");
				}
			}
			return new ReloadResult(true, resourceReload);
		} catch (RuntimeException | LinkageError e) {
			LOGGER.warn("Could not start Minecraft resource reload", e);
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
