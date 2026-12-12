package pl.skidam.automodpack_loader_core_forge;

import java.io.IOException;
import java.util.List;

import net.minecraftforge.fml.loading.EarlyLoadingException;

import pl.skidam.automodpack_core.client.UnsupportedGame;
import pl.skidam.automodpack_core.loader.EarlyLaunchEnvironment;
import pl.skidam.automodpack_core.loader.ImplStore;

/**
 * Forge's loading error screen for a launch the jar carries no impl for. Forge has no message for a mod that rejects
 * one Minecraft version, so it shows our line, passed as an argument so its formatter leaves apostrophes alone.
 * Discovery collects only an {@link EarlyLoadingException}; anything else escapes as a raw launcher crash.
 */
final class MissingImpl {
	private MissingImpl() {}

	static void throwIfUncovered(Class<?> outerClass) throws IOException {
		String mcVersion = EarlyLaunchEnvironment.MC_VERSION;
		if (mcVersion == null) {
			throw new IllegalStateException(
					"AutoModpack cannot tell the Minecraft version before mounting the impl jar");
		}
		if (ImplStore.covers(outerClass, "forge", mcVersion)) return;
		String reason = UnsupportedGame.reason(mcVersion);
		throw new EarlyLoadingException(reason, null, List.of(new EarlyLoadingException.ExceptionData("{3}", reason)));
	}
}
