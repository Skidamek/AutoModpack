package pl.skidam.automodpack_core.modpack.group;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;

/** The player's sparse per-modpack group selection, written at every consent. */
public final class ClientSelectionStore {
	public interface Backing {
		Optional<SelectionIntent> get(String modpackId) throws IOException;

		void put(String modpackId, SelectionIntent target) throws IOException;

		void remove(String modpackId) throws IOException;
	}

	private final Path path;
	private final Durable.Rebuildable<SelectionJsons.ClientSelectionStoreFields> document;
	private final Backing backing;

	public ClientSelectionStore(Path path) {
		this.path = Objects.requireNonNull(path);
		this.document = Durable.rebuildable(
				path, SelectionJsons.ClientSelectionStoreFields.class, "Client group selection",
				ClientSelectionStore::validated);
		this.backing = null;
	}

	public ClientSelectionStore(Backing backing) {
		this.path = null;
		this.document = null;
		this.backing = Objects.requireNonNull(backing);
	}

	public Optional<SelectionIntent> get(String modpackId) {
		ModpackId.requireValid(modpackId);
		if (backing != null) {
			try {
				return backing.get(modpackId);
			} catch (IOException e) {
				throw new ConfigTools.ConfigException("Failed to read client selection for " + modpackId, e);
			}
		}
		SelectionJsons.ClientSelectionStoreFields fields = read();
		SelectionJsons.SelectionFields selection = fields.selections.get(modpackId);
		return selection == null ? Optional.empty() : Optional.of(selection.toIntent());
	}

	/** Records the desire verbatim: the store is the player's declared choice, and the last consent wins. */
	public void put(String modpackId, SelectionIntent target) throws IOException {
		ModpackId.requireValid(modpackId);
		Objects.requireNonNull(target);
		if (backing != null) {
			backing.put(modpackId, target);
			return;
		}
		SelectionJsons.ClientSelectionStoreFields fields = read();
		fields.selections.put(modpackId, SelectionJsons.SelectionFields.from(target));
		write(fields);
	}

	/** Clears the desire: the player asked for the pack to go. */
	public void remove(String modpackId) throws IOException {
		ModpackId.requireValid(modpackId);
		if (backing != null) {
			backing.remove(modpackId);
			return;
		}
		SelectionJsons.ClientSelectionStoreFields fields = read();
		if (fields.selections.remove(modpackId) == null) return;
		write(fields);
	}

	private void write(SelectionJsons.ClientSelectionStoreFields fields) throws IOException {
		fields.selections = new LinkedHashMap<>(new TreeMap<>(fields.selections));
		document.write(fields);
	}

	private SelectionJsons.ClientSelectionStoreFields read() {
		try {
			SelectionJsons.ClientSelectionStoreFields fields = document.read()
					.orElseGet(SelectionJsons.ClientSelectionStoreFields::new);
			if (fields.selections == null) fields.selections = new LinkedHashMap<>();
			return fields;
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to read configuration " + path.toAbsolutePath().normalize(), e);
		}
	}

	/** The document's completeness contract: unusable content is set aside as evidence and reads as no selection. */
	private static SelectionJsons.ClientSelectionStoreFields validated(
			SelectionJsons.ClientSelectionStoreFields fields) {
		if (fields.schemaVersion != 2) {
			throw new IllegalArgumentException(
					"Client group selection file version " + fields.schemaVersion + " is not supported");
		}
		if (fields.selections == null) fields.selections = new LinkedHashMap<>();
		for (var entry : fields.selections.entrySet()) {
			ModpackId.requireValid(entry.getKey());
			SelectionJsons.SelectionFields value = entry.getValue();
			if (value == null || value.enabled == null || value.disabled == null) {
				throw new IllegalArgumentException("Selection entry for " + entry.getKey() + " is incomplete");
			}
			value.toIntent();
		}
		return fields;
	}
}
