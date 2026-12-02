package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.time.Instant;
import java.util.Objects;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The active pack pointer: the one durable answer to what this client runs, and the detach flag that rides on it.
 *
 * <p>
 * It is unique state, so unusable content fails the boot in place and is never set aside: continuing as empty would
 * silently rejoin server enforcement. The {@link PackDocument} is the single write argument on purpose - pack,
 * generation, ledger and carried manifest describe one generation, and taking them apart once let a commit record a
 * pointer naming one thing while running another.
 */
final class ActivePackPointer {
	private final ClientStateStore store;

	ActivePackPointer(ClientStateStore store) {
		this.store = Objects.requireNonNull(store, "state store");
	}

	ClientStorageJsons.ClientGenerationStateFields read() throws IOException {
		return copy(store.read().active);
	}

	static ClientStorageJsons.ClientGenerationStateFields validated(ClientStorageJsons.ClientGenerationStateFields state) {
		if (!ModpackId.isValid(state.modpackId) || !HashUtils.isSha1(state.contentToken) || !"ACTIVE".equals(state.status))
			throw new IllegalArgumentException("Client active state identity is invalid");
		OwnershipLedger.fromFields(state.ownershipLedger);
		if (!state.modpackId.equals(state.ownershipLedger.modpackId)) throw new IllegalArgumentException("Client active state and its ledger belong to different modpacks");
		// A carried manifest has to be the generation this pointer names, or the pointer would describe something it does not run.
		if (state.manifest != null && !ContentTree.fromManifest(GroupManifestValidator.validate(state.manifest)).token().equals(state.contentToken))
			throw new IllegalArgumentException("Client active state carries a manifest that is not its own generation");
		// An absent timestamp reads through the mirror; an unreadable one is corruption of the pointer, never silent absence.
		if (state.createdAt != null && !state.createdAt.isBlank()) Instant.parse(state.createdAt);
		return state;
	}

	/** Publishes the pointer for what the client now runs, keeping the pack's current detachment. */
	void write(PackDocument document, SelectionIntent applied) throws IOException {
		write(applied, base(document));
	}

	/** Publishes a generation with the detachment chosen by an explicit state transition. */
	void write(PackDocument document, SelectionIntent applied, boolean detached) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = base(document);
		state.detached = detached;
		write(applied, state);
	}

	/** Stages a pointer with no recorded selection: the pre-split shape, whose applied answer falls back to the store. */
	void write(PackDocument document) throws IOException {
		publish(base(document));
	}

	/** Clears the pointer: the client runs no active pack. */
	void clear() throws IOException {
		store.update(fields -> fields.active = null);
	}

	/** Whether the active pack runs detached: local sovereignty over server enforcement. Packs without the pointer never are. */
	boolean isDetached(String modpackId) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields state = read();
		return state != null && state.modpackId.equals(ModpackId.requireValid(modpackId)) && state.detached;
	}

	/** Sets the detachment flag; a no-op for packs without the pointer, since the flag lives there. */
	void setDetached(String modpackId, boolean detached) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		ClientStorageJsons.ClientGenerationStateFields state = read();
		if (state == null || !state.modpackId.equals(normalizedModpackId) || state.detached == detached) return;
		state.detached = detached;
		publish(state);
	}

	private void write(SelectionIntent applied, ClientStorageJsons.ClientGenerationStateFields state) throws IOException {
		state.selection = SelectionJsons.SelectionFields.from(Objects.requireNonNull(applied, "applied selection"));
		publish(state);
	}

	private ClientStorageJsons.ClientGenerationStateFields base(PackDocument document) throws IOException {
		Objects.requireNonNull(document, "installed document");
		ClientStorageJsons.ClientGenerationStateFields state = new ClientStorageJsons.ClientGenerationStateFields();
		state.modpackId = ModpackId.requireValid(document.manifest().modpackId());
		state.contentToken = HashUtils.requireDigest(document.contentToken(), "generation ID");
		state.ownershipLedger = document.ownershipLedger().toFields();
		state.manifest = document.manifest().toFields();
		state.manifestSha1 = document.policySha1();
		state.createdAt = document.createdAt().toString();
		state.detached = currentDetachmentFor(state.modpackId);
		return state;
	}

	private void publish(ClientStorageJsons.ClientGenerationStateFields state) throws IOException {
		store.update(fields -> fields.active = state);
	}

	/** What one read hands out: a top-level copy of the cached document, so no reader can edit another's answer. */
	static ClientStorageJsons.ClientGenerationStateFields copy(ClientStorageJsons.ClientGenerationStateFields state) {
		if (state == null) return null;
		ClientStorageJsons.ClientGenerationStateFields copy = new ClientStorageJsons.ClientGenerationStateFields();
		copy.modpackId = state.modpackId;
		copy.contentToken = state.contentToken;
		copy.status = state.status;
		copy.ownershipLedger = state.ownershipLedger;
		copy.manifest = state.manifest;
		copy.manifestSha1 = state.manifestSha1;
		copy.createdAt = state.createdAt;
		copy.selection = state.selection == null ? null : state.selection.copy();
		copy.detached = state.detached;
		return copy;
	}

	/**
	 * The persistent detachment flag of the active pack: commits republish the same pack's sovereignty, so only an
	 * explicit attach or a cleared state may end it. An unreadable pointer fails the write instead of clearing the flag.
	 */
	private boolean currentDetachmentFor(String modpackId) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields current = read();
		return current != null && current.modpackId.equals(modpackId) && current.detached;
	}
}
