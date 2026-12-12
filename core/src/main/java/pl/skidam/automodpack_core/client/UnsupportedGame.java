package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.text.L10n;

/**
 * The line a loader's own error shows when this jar carries no impl for the running Minecraft version. The loaders
 * never read our lang files, so it resolves here in the player's language from the options file, as the preload
 * window's text does.
 */
public final class UnsupportedGame {
	private UnsupportedGame() {}

	public static String reason(String mcVersion) {
		String language = L10n
				.languageFromOptions(GameDirectory.current().resolve(ModpackPathPolicy.MINECRAFT_OPTIONS_FILE));
		return L10n.get(language, "automodpack.preload.unsupportedGame", mcVersion);
	}
}
