package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.update.ClientStorage;

/** Sharing from a player's own world: the pack they have installed, or the one made from their instance. */
public final class WorldSharing implements SharingControl {
	private final Path gameDirectory;
	private final Runnable changed;

	/** {@code changed} makes the open world serve what its owner just chose. */
	public WorldSharing(Path gameDirectory, Runnable changed) {
		this.gameDirectory = gameDirectory;
		this.changed = changed;
	}

	@Override
	public Optional<ServerScreenJsons.Sharing> current() throws IOException {
		PackWorkspace.SharingState current = workspace().sharingState();
		ServerScreenJsons.Sharing sharing = new ServerScreenJsons.Sharing();
		sharing.packId = current.modpackId();
		sharing.packName = current.name();
		sharing.shared = current.shared();
		return Optional.of(sharing);
	}

	@Override
	public boolean set(String packId, boolean shared) throws IOException {
		PackWorkspace workspace = workspace();
		if (!workspace.sharingState().modpackId().equals(packId)) return false;
		workspace.setShared(packId, shared);
		changed.run();
		return true;
	}

	private PackWorkspace workspace() {
		return new PackWorkspace(
				() -> ClientStorage.open(gameDirectory), address -> null, Runnable::run, failure -> {});
	}
}
