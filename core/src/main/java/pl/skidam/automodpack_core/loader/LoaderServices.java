package pl.skidam.automodpack_core.loader;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/** The services the platform side hands to core, and this launch's load plan: loading a modpack at runtime and the projection jars the locators load. */
public final class LoaderServices {
	private static volatile ModpackLoaderService modpackLoader;
	private static volatile LoadPlan loadPlan;
	private static volatile LiveModService liveMods;
	private static volatile BooleanSupplier optionsReloader;
	private static volatile PreloadProgress preloadProgress;

	private LoaderServices() {}

	public static void installModpackLoader(ModpackLoaderService loader) {
		modpackLoader = loader;
	}

	/** The loader's runtime modpack loader; reading it before the platform installs it is a bug. */
	public static ModpackLoaderService modpackLoader() {
		ModpackLoaderService loader = modpackLoader;
		if (loader == null) {
			throw new IllegalStateException(
					"The modpack loader is not installed yet: the platform side must install it during prelaunch");
		}
		return loader;
	}

	/** The installed loader, or null before the platform installs one: tests run without a loader. */
	public static ModpackLoaderService modpackLoaderOrNull() {
		return modpackLoader;
	}

	public static void installLiveMods(LiveModService service) {
		liveMods = service;
	}

	/** The running game's live mod service, or null when it has none: no live-loading mod is installed. */
	public static LiveModService liveModsOrNull() {
		return liveMods;
	}

	/** Installs the running client's options reloader; null clears it for tests and server processes. */
	public static void installOptionsReloader(BooleanSupplier reloader) {
		optionsReloader = reloader;
	}

	/** Whether this process has a client options reloader installed. */
	public static boolean hasOptionsReloader() {
		return optionsReloader != null;
	}

	/** Reloads the running client's options; false when this process has no reloader. */
	public static boolean reloadOptions() {
		BooleanSupplier reloader = optionsReloader;
		return reloader != null && reloader.getAsBoolean();
	}

	/** Installs the preload progress sink for loaders with an early loading screen; null resets it to a no-op. */
	public static void installPreloadProgress(PreloadProgress progress) {
		preloadProgress = progress;
	}

	/** The installed preload progress sink, or {@link PreloadProgress#NOOP} when the loader has no early screen. */
	public static PreloadProgress preloadProgress() {
		PreloadProgress progress = preloadProgress;
		return progress == null ? PreloadProgress.NOOP : progress;
	}

	/** Publishes this launch's plan. The projection loads once per launch, so a second publish is a bug and crashes. */
	public static synchronized void publishLoadPlan(LoadPlan plan) {
		if (loadPlan != null) {
			throw new IllegalStateException("The modpack load plan was already published for this launch");
		}
		loadPlan = Objects.requireNonNull(plan, "plan");
	}

	/** This launch's plan, or {@link LoadPlan#EMPTY} when the launch loads no projection. */
	public static LoadPlan loadPlan() {
		LoadPlan plan = loadPlan;
		return plan == null ? LoadPlan.EMPTY : plan;
	}
}
