package pl.skidam.automodpack_core.update;

import java.io.IOException;

import pl.skidam.automodpack_core.modpack.ModpackId;

/**
 * The installed packs the player agreed to re-serve. Sharing re-serves bytes a pack's server may only hand to its own
 * players, so a pack is shared only after the player says so here.
 */
public final class RelayConsent {
	private RelayConsent() {}

	public static boolean isRelayed(ClientStorage storage, String modpackId) throws IOException {
		return storage.stateFiles().isRelayed(ModpackId.requireValid(modpackId));
	}

	public static void setRelayed(ClientStorage storage, String modpackId, boolean relayed) throws IOException {
		storage.stateFiles().putRelayed(ModpackId.requireValid(modpackId), relayed);
	}
}
