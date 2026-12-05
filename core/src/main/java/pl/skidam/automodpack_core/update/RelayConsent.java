package pl.skidam.automodpack_core.update;

import java.io.IOException;

import pl.skidam.automodpack_core.modpack.ModpackId;

/**
 * The installed packs this instance's player agreed to share with players joining their own world. Sharing re-serves
 * bytes a pack's server may only hand to its own players, so a pack is shared only after the player says so here.
 */
public final class RelayConsent {
	private RelayConsent() {}

	public static boolean isRelayed(ClientStorage storage, String modpackId) throws IOException {
		return storage.stateFiles().read().relayedPacks.contains(ModpackId.requireValid(modpackId));
	}

	public static void setRelayed(ClientStorage storage, String modpackId, boolean relayed) throws IOException {
		String id = ModpackId.requireValid(modpackId);
		ClientStorageMutation.run(storage, () -> {
			if (storage.stateFiles().read().relayedPacks.contains(id) == relayed) return null;
			storage.stateFiles().update(fields -> {
				if (relayed) fields.relayedPacks.add(id);
				else fields.relayedPacks.remove(id);
			});
			return null;
		});
	}
}
