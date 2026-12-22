package pl.skidam.automodpack_core.loader;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/** The services the platform side hands to core, and this launch's load plan: loading a modpack at runtime and the projection jars the locators load. */
public final class LoaderServices {
	private static volatile ModpackLoaderService modpackLoader;
	private static volatile LoadPlan loadPlan;
	private static volatile LiveModService liveMods;
	private static volatile VersionRules versionRules;
	private static final CopyOnWriteArrayList<LiveReloader> LIVE_RELOADERS = new CopyOnWriteArrayList<>();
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

	public static void installVersionRules(VersionRules rules) {
		versionRules = rules;
	}

	/** The running loader's version ranges, or null when no loader runs: a standalone host. */
	public static VersionRules versionRulesOrNull() {
		return versionRules;
	}

	public static void installLiveMods(LiveModService service) {
		liveMods = service;
	}

	/** The running game's live mod service, or null when it has none: no live-loading mod is installed. */
	public static LiveModService liveModsOrNull() {
		return liveMods;
	}

	/** Registers a live reloader for the running client, keeping the pipeline sorted by {@link LiveReloader.Phase}. */
	public static void registerLiveReloader(LiveReloader reloader) {
		Objects.requireNonNull(reloader, "reloader");
		synchronized (LIVE_RELOADERS) {
			LIVE_RELOADERS.add(reloader);
			LIVE_RELOADERS.sort(Comparator.comparingInt(r -> r.phase().ordinal()));
		}
	}

	/** Replaces all registered live reloaders (null or empty clears them for tests and server processes). */
	public static void setLiveReloaders(List<LiveReloader> reloaders) {
		synchronized (LIVE_RELOADERS) {
			LIVE_RELOADERS.clear();
			if (reloaders != null && !reloaders.isEmpty()) {
				for (LiveReloader reloader : reloaders) {
					LIVE_RELOADERS.add(Objects.requireNonNull(reloader, "reloader"));
				}
				LIVE_RELOADERS.sort(Comparator.comparingInt(r -> r.phase().ordinal()));
			}
		}
	}

	/** Registered live reloaders in {@link LiveReloader.Phase} order. */
	public static List<LiveReloader> liveReloaders() {
		return List.copyOf(LIVE_RELOADERS);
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
