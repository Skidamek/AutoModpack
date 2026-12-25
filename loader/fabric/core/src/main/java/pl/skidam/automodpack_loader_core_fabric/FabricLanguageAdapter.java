package pl.skidam.automodpack_loader_core_fabric;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.LanguageAdapter;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.impl.FormattedException;
import net.fabricmc.loader.impl.gui.FabricGuiEntry;

import pl.skidam.automodpack_core.Preload;
import pl.skidam.automodpack_core.client.UnsupportedGame;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_loader_core_fabric.loader.LoaderManager;
import pl.skidam.automodpack_loader_core_fabric.mods.FabricLoaderMods;
import pl.skidam.automodpack_loader_core_fabric.mods.ImplMount;
import pl.skidam.automodpack_loader_core_fabric.mods.ModpackLoader;

public class FabricLanguageAdapter implements LanguageAdapter {
	private static final Logger LOGGER = LogManager.getLogger(FabricLanguageAdapter.class);

	public FabricLanguageAdapter() throws IllegalAccessException {
		FabricLoaderMods.install();
		LoaderManager loaderManager = new LoaderManager();
		new Preload(loaderManager, new ModpackLoader());
		mountImpl(loaderManager);
	}

	/**
	 * Surfaces the one jar's impl for this target explicitly (it carries no {@code jars} metadata): select it
	 * into the instance's impl cache and add it as a mod after {@link Preload}, as the Forge and NeoForge
	 * dependency locators do. This runs mid {@code FabricLoaderImpl#load()}, so the loader's own passes pick
	 * the impl up like any late-added modpack mod: access wideners, mixins and entrypoints all bootstrap
	 * after {@code load()} returns.
	 */
	private static void mountImpl(LoaderManager loaderManager) {
		boolean client = FabricLoader.getInstance().getEnvironmentType() == EnvType.CLIENT;
		String mcVersion = loaderManager.getModVersion("minecraft");
		try {
			if (!ImplStore.covers(FabricLanguageAdapter.class, "fabric", mcVersion)) reportMissingImpl(mcVersion);
			ImplMount.mount(ImplStore.select(FabricLanguageAdapter.class, "fabric", mcVersion, client));
		} catch (Exception e) {
			throw new RuntimeException("Failed to stage or mount the AutoModpack impl jar", e);
		}
	}

	/**
	 * Fabric's own incompatible-mods dialog with our line as its body. A language adapter's exception reaches the loader
	 * wrapped, so this shows the dialog itself, as {@code FabricLauncherBase#handleFormattedException} does, and exits.
	 */
	private static void reportMissingImpl(String mcVersion) {
		FormattedException error = FormattedException
				.ofLocalized("exception.incompatible", UnsupportedGame.reason(mcVersion));
		LOGGER.error(error.getMainText(), error);
		FabricGuiEntry.displayError(error.getDisplayedText(), error, true);
	}

	@Override
	public <T> T create(ModContainer mod, String value, Class<T> type) {
		throw new UnsupportedOperationException("AutoModpack");
	}
}
