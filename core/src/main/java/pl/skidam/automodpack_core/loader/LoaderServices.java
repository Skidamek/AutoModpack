package pl.skidam.automodpack_core.loader;

import java.net.SocketAddress;
import java.util.Objects;

/** The services the platform side hands to core, and this launch's load plan: loading a modpack at runtime, asking the game about a player, and the projection jars the locators load. */
public final class LoaderServices {
	private static volatile ModpackLoaderService modpackLoader;
	private static volatile GameCallService gameCall = new NullGameCall();
	private static volatile LoadPlan loadPlan;

	private LoaderServices() {}

	private static final class NullGameCall implements GameCallService {
		@Override
		public boolean isPlayerAuthorized(SocketAddress address, String id, String playerName) {
			return false;
		}
	}

	public static void installModpackLoader(ModpackLoaderService loader) {
		modpackLoader = loader;
	}

	public static void installGameCall(GameCallService call) {
		gameCall = call;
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

	/** The game's authorization answers; a process without a game side answers through the null implementation. */
	public static GameCallService gameCall() {
		return gameCall;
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
