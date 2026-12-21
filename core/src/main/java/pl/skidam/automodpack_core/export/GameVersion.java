package pl.skidam.automodpack_core.export;

import java.io.IOException;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;

/** The game a pack runs on; launchers build the instance from it. */
record GameVersion(String minecraft, String loader, String loaderVersion) {
	static GameVersion running() {
		Environment environment = Environment.current();
		return new GameVersion(environment.mcVersion(), environment.loader(), environment.loaderVersion());
	}

	/** A pack that does not advertise its versions runs on whatever game it was applied to, so {@code running} stands in for them. */
	static GameVersion of(ModpackContentFields target, GameVersion running) throws IOException {
		GameVersion advertised = new GameVersion(target.mcVersion, target.loader, target.loaderVersion);
		GameVersion version = advertised.complete() ? advertised : running;
		if (!version.complete()) throw new IOException("The pack's Minecraft and mod loader versions are unknown");
		return version;
	}

	private boolean complete() {
		return present(minecraft) && present(loader) && present(loaderVersion);
	}

	private static boolean present(String value) {
		return value != null && !value.isBlank();
	}
}
