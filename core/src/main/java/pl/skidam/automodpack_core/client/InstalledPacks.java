package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ActiveState;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PackMirror;

/**
 * The installed packs this client can see, and why it cannot read them when it cannot. A pack is listed when the
 * generation store says the client installed it, or a bootstrap file asked for an install that has yet to finish, and its
 * newest generation still has documents here; a pack awaiting its first sync is not broken storage, so it is skipped
 * quietly while a real read failure is reported once with the list.
 */
public final class InstalledPacks {
	private static final Logger LOGGER = LogManager.getLogger(InstalledPacks.class);

	/** The vanilla server-list name for an origin, or blank; the one thing the catalogue needs from the game. */
	@FunctionalInterface
	public interface ServerNames {
		String nameOf(String origin);

		ServerNames NONE = origin -> "";
	}

	public record Pack(
			PackDocument record,
			String name,
			boolean active,
			boolean detached,
			boolean trusted,
			/** Asked for by a bootstrap file and not installed yet. */
			boolean pending,
			String connectionOrigin,
			int fileCount,
			long fileBytes) {
		public boolean connectionAvailable() {
			return connectionOrigin != null;
		}

		public String modpackId() {
			return record.manifest().modpackId();
		}
	}

	/** One installed pack this origin no longer serves, with its player-facing name or raw id. */
	public record Stale(String modpackId, String name) {}

	/** Every pack the client can see, with the first read failure that hid any of them. */
	public record Catalogue(List<Pack> packs, Throwable failure) {
		public Pack byId(String modpackId) {
			for (Pack pack : packs) {
				if (pack.modpackId().equals(modpackId)) return pack;
			}
			return null;
		}
	}

	private InstalledPacks() {}

	public static Catalogue read(ClientStorage storage, ServerNames serverNames) {
		Throwable[] failure = {null};
		ActiveState activeState;
		try {
			activeState = storage.activeState();
		} catch (IOException | RuntimeException e) {
			failure[0] = e;
			activeState = null;
		}
		try {
			ClientSelectionStore selections = storage.selections();
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			ActivePointerView activePointer = activeState == null ? null : activeState.pointer();
			List<String> mirrored = new PackMirror(storage).mirroredPackIds();
			List<String> packIds = new ArrayList<>(
					failure[0] != null ? mirrored : generations.installedPackIds(activePointer, selections));
			String pendingId = failure[0] != null ? "" : storage.pendingInstallId();
			boolean awaitsInstall = !packIds.contains(pendingId) && mirrored.contains(pendingId);
			if (awaitsInstall) packIds.add(pendingId);
			List<Pack> packs = new ArrayList<>();
			for (String modpackId : packIds) {
				PackDocument record;
				try {
					record = generations.newestDocumentState(modpackId, activeState);
				} catch (MissingGenerationContentException e) {
					// The generation's own documents are not on this machine yet. That is what a pack awaiting its
					// first sync looks like, not broken storage, so the list keeps every pack it could read.
					LOGGER.info(
							"Installed modpack {} has no stored documents for its newest generation yet, so it is not listed until the next sync: {}",
							modpackId, e.getMessage());
					continue;
				} catch (IOException | RuntimeException e) {
					failure[0] = e;
					continue;
				}
				packs.add(
						pack(
								record, modpackId.equals(activeId(activeState)), detached(activeState, modpackId),
								LaunchApplyState.allowsUnverifiedLaunchWrites(storage, modpackId),
								awaitsInstall && modpackId.equals(pendingId), connection(storage, modpackId, failure),
								serverNames));
			}
			packs.sort(Comparator.comparing(Pack::name, String.CASE_INSENSITIVE_ORDER));
			return new Catalogue(List.copyOf(packs), failure[0]);
		} catch (IOException | RuntimeException e) {
			return new Catalogue(List.of(), e);
		}
	}

	public static Pack read(ClientStorage storage, String modpackId, ServerNames serverNames) {
		return read(storage, serverNames).byId(modpackId);
	}

	/** The light name lookup: one document read, no catalogue projection. For labels; never for pack actions. */
	public static String nameOf(ClientStorage storage, String modpackId, ServerNames serverNames) {
		try {
			PackDocument record = new ClientGenerationStore(storage).newestDocument(modpackId);
			if (record != null) return displayName(record.manifest(), originOf(storage, modpackId), serverNames);
		} catch (IOException | RuntimeException ignored) {
			// The name is cosmetic; the raw id is the honest fallback, not a discovery failure.
		}
		return modpackId;
	}

	/** What a preload notice calls a pack: its name, else the server address the pack list also shows. */
	static String noticeName(ClientStorage storage, GroupManifest manifest) {
		return displayName(manifest, originOf(storage, manifest.modpackId()), ServerNames.NONE);
	}

	/** Installed packs whose saved origin now serves the active pack instead: the leftovers of a republished server. */
	public static List<Stale> stale(ClientStorage storage, ServerNames serverNames) throws IOException {
		String activeId = activeId(storage.activeState());
		if (activeId.isBlank()) return List.of();
		List<Stale> stale = new ArrayList<>();
		for (String modpackId : ConnectionStore.staleSameOriginPackIds(storage, activeId)) {
			stale.add(new Stale(modpackId, nameOf(storage, modpackId, serverNames)));
		}
		return List.copyOf(stale);
	}

	/** The origin to show for a pack: the saved origin without the default port, or "" when there is none. */
	public static String displayOrigin(String origin) {
		if (origin == null || origin.isBlank()) return "";
		return origin.endsWith(":25565") ? origin.substring(0, origin.length() - 6) : origin;
	}

	private static String originOf(ClientStorage storage, String modpackId) {
		try {
			ConnectionJsons.ConnectionRecordFields fields = ConnectionStore.read(storage, modpackId);
			return fields.connection == null ? null
					: displayOrigin(AddressHelpers.formatAddress(fields.connection.origin));
		} catch (IOException | RuntimeException ignored) {
			return null;
		}
	}

	private static ConnectionJsons.ConnectionInfo connection(
			ClientStorage storage,
			String modpackId,
			Throwable[] failure) {
		try {
			ConnectionJsons.ConnectionRecordFields fields = ConnectionStore.read(storage, modpackId);
			return fields.connection != null && fields.connection.isComplete() ? fields.connection : null;
		} catch (IOException | RuntimeException e) {
			failure[0] = e;
			return null;
		}
	}

	private static Pack pack(
			PackDocument record,
			boolean active,
			boolean detached,
			boolean trusted,
			boolean pending,
			ConnectionJsons.ConnectionInfo connection,
			ServerNames serverNames) {
		int fileCount = 0;
		long byteCount = 0;
		for (GroupManifest.Group group : record.manifest().groups().values()) {
			for (GroupManifest.GroupFile file : group.files().values()) {
				fileCount++;
				byteCount += file.size();
			}
		}
		String origin = connection == null ? null : displayOrigin(AddressHelpers.formatAddress(connection.origin));
		return new Pack(
				record, displayName(record.manifest(), origin, serverNames), active, detached, trusted, pending, origin,
				fileCount, byteCount);
	}

	private static String displayName(GroupManifest manifest, String connectionOrigin, ServerNames serverNames) {
		String name = manifest.modpackName();
		if (!name.isBlank()) return name;
		if (connectionOrigin != null) {
			String server = serverNames.nameOf(connectionOrigin);
			if (server != null && !server.isBlank()) return server;
			return connectionOrigin;
		}
		return manifest.modpackId();
	}

	private static boolean detached(ActiveState activeState, String modpackId) {
		return activeState != null && activeState.modpackId().equals(modpackId) && activeState.detached();
	}

	private static String activeId(ActiveState state) {
		return state == null || state.modpackId() == null ? "" : state.modpackId();
	}
}
