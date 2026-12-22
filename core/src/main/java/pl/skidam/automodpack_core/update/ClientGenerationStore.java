package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Reads pack documents and the active target offline: the active pointer carries the exact ledger, and {@link PackMirror}
 * supplies every other generation.
 */
public final class ClientGenerationStore {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationStore.class);

	private final ClientStorage storage;
	private final PackMirror mirror;
	private final ClientGenerationCatalog catalog;

	public ClientGenerationStore(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
		this.mirror = new PackMirror(this.storage);
		this.catalog = new ClientGenerationCatalog(this.storage);
	}

	static void retainGeneration(ContentTree tree, ExpectedSizes retained, String source) throws IOException {
		for (var pathEntry : tree.files().entrySet()) {
			for (ContentRef file : pathEntry.getValue()) retained.optional(file.sha1(), file.size(), source);
		}
	}

	/** Every installed pack: fetched from a server AND locally consented. A fetch alone is cache; only {@link #hasLocalState} is an install. */
	public List<String> installedPackIds() throws IOException {
		return installedPackIds(storage.activePointer(), storage.selections());
	}

	/** Compatibility overload for callers holding the mutable schema-1 DTO. */
	public List<String> installedPackIds(
			ClientStorageJsons.ClientGenerationStateFields activeState,
			ClientSelectionStore selections) throws IOException {
		List<String> installed = new ArrayList<>();
		for (String modpackId : mirror.mirroredPackIds()) {
			String normalizedModpackId = ModpackId.requireValid(modpackId);
			if (activeState != null && normalizedModpackId.equals(activeState.modpackId)
					|| selections.get(normalizedModpackId).isPresent()) {
				installed.add(modpackId);
			}
		}
		return List.copyOf(installed);
	}

	/** One shared-state read per discovery pass: the active pointer and the selection file are parsed for every pack otherwise. */
	public List<String> installedPackIds(ActivePointerView activeState, ClientSelectionStore selections)
			throws IOException {
		List<String> installed = new ArrayList<>();
		for (String modpackId : mirror.mirroredPackIds()) {
			if (hasLocalState(modpackId, activeState, selections)) installed.add(modpackId);
		}
		return List.copyOf(installed);
	}

	/**
	 * Whether this pack ever committed locally: it holds the active pointer or a stored group selection. This is the one
	 * consent predicate: the mirror cannot answer it, because the mirror is already fetched when the first install's
	 * review starts. Deactivation keeps the selection, so a deactivated pack is still not a first install; removal forgets both.
	 */
	public boolean hasLocalState(String modpackId) throws IOException {
		return hasLocalState(modpackId, storage.activePointer(), storage.selections());
	}

	private boolean hasLocalState(String modpackId, ActivePointerView activeState, ClientSelectionStore selections)
			throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (activeState != null && normalizedModpackId.equals(activeState.modpackId())) return true;
		return selections.get(normalizedModpackId).isPresent();
	}

	/**
	 * What a generation on this instance must never publish as the player's own. Only an update not yet committed
	 * manages paths here whatever their bytes: every game-directory path its generation ships and its plan holds.
	 * Everything else is owned only at the exact bytes a pack held, from every snapshot's pack-held rows and every
	 * installed pack's ledger, so the files a deactivation or removal gave back to the player still ship. An instance
	 * running a pack has no answer: its files are that pack's.
	 */
	public PackOwnedFiles packOwnedFiles() throws IOException {
		ActiveState activeState = storage.activeState();
		if (activeState != null && activeState.modpackId() != null && !activeState.modpackId().isBlank()) {
			throw new IOException(
					"This instance runs installed modpack " + activeState.modpackId()
							+ ", so it cannot generate a pack of its own");
		}
		PackOwnedFiles.Builder owned = PackOwnedFiles.builder();
		StateHistory.addPackHeldRows(storage, owned);
		for (String modpackId : installedPackIds(storage.activePointer(), storage.selections())) {
			PackDocument newest = readableNewest(modpackId, activeState);
			if (newest == null) continue;
			for (OwnershipLedger.Entry entry : newest.ownershipLedger().entries().values()) {
				for (ContentRef content : entry.historicalHashes()) owned.historic(entry.logicalPath(), content.sha1());
			}
		}
		addPendingPaths(owned, activeState);
		if (activeState != null && HashUtils.isSha1(activeState.bundleSha1())) {
			owned.historic(ModpackPathPolicy.generatedBundlePath(), HashUtils.normalizeSha1(activeState.bundleSha1()));
		}
		return owned.build();
	}

	private PackDocument readableNewest(String modpackId, ActiveState activeState) {
		try {
			return newestDocumentState(modpackId, activeState);
		} catch (IOException | RuntimeException unreadable) {
			LOGGER.warn(
					"Modpack {} has no document this instance can read; only the bytes a pack held here stay out of generated packs",
					modpackId, unreadable);
			return null;
		}
	}

	/**
	 * Every game-directory path of its own generation an update not yet committed plans to hold: the active state still
	 * names the generation before it, and a deferred journal keeps only the operations still owed, so its whole final
	 * state is what says which files it may already have put here. The journal is read without setting anything aside,
	 * since recovery owns it; one that cannot be read leaves out, with a warning, every path any mirrored pack ships.
	 */
	private void addPendingPaths(PackOwnedFiles.Builder owned, ActiveState activeState) throws IOException {
		Set<String> planned = new TreeSet<>();
		try {
			UpdateJournal.Cursor cursor = new UpdateJournal(storage).observe();
			if (cursor == null) return;
			UpdateTransaction pending = cursor.transaction();
			Set<String> ships = pending.ownershipLedger == null ? Set.of()
					: shippedPaths(OwnershipLedger.fromFields(pending.ownershipLedger));
			for (UpdatePlan.FileEdit row : pending.plan().files()) {
				String path = LogicalPath.normalize(row.relativePath());
				if (row.root() == UpdatePlan.Root.GAME_DIR && row.after() != null && ships.contains(path)) {
					planned.add(path);
				}
			}
		} catch (IOException | RuntimeException unreadable) {
			LOGGER.warn(
					"The pending update transaction cannot be read; every path a mirrored modpack ships stays out of generated packs",
					unreadable);
			for (String modpackId : mirror.mirroredPackIds()) {
				PackDocument newest = readableNewest(modpackId, activeState);
				if (newest != null) planned.addAll(shippedPaths(newest.ownershipLedger()));
			}
		}
		for (String path : planned) owned.managed(path);
	}

	private static Set<String> shippedPaths(OwnershipLedger ledger) {
		Set<String> paths = new TreeSet<>();
		for (OwnershipLedger.Entry entry : ledger.entries().values()) {
			if (entry.currentStatus() == OwnershipLedger.Status.PRESENT) paths.add(entry.logicalPath());
		}
		return paths;
	}

	public Optional<PackDocument> activeDocument() throws IOException {
		ActiveState state = storage.activeState();
		return state == null ? Optional.empty() : Optional.of(activeDocumentState(state));
	}

	/** The active pack's document, refused when the active pack is not {@code modpackId}, as {@link RelayHosting#of} refuses. */
	public PackDocument activeDocument(String modpackId) throws IOException {
		return activeDocumentState(requireActive(storage, modpackId));
	}

	/** One build per caller: the pointer's own parse and validation are what the cache answers, and the derived document is cheap enough to rebuild. */
	private PackDocument activeDocumentState(ActiveState state) throws IOException {
		if (state.manifest() != null && HashUtils.isSha1(state.manifestSha1())) {
			try {
				GroupManifest manifest = state.manifest();
				String policySha1 = HashUtils.normalizeSha1(state.manifestSha1());
				Instant createdAt;
				if (!state.createdAt().isBlank()) {
					createdAt = Instant.parse(state.createdAt());
				} else {
					Optional<JournalEntry> entry = mirror.findMirrorEntry(state.modpackId(), state.contentToken());
					if (entry.isPresent()) {
						createdAt = entry.get().createdAt();
					} else {
						LOGGER.warn(
								"Active pack {} ({}) has no recorded creation timestamp and no matching journal mirror entry; using unknown creation time",
								state.modpackId(), state.contentToken());
						createdAt = Instant.EPOCH;
					}
				}
				String waitingMusicSha1 = mirror.advertisedTrack(state.modpackId(), state.contentToken(), policySha1);
				return new PackDocument(
						manifest, state.contentToken(), policySha1, createdAt, state.ownershipLedger(),
						waitingMusicSha1);
			} catch (IOException e) {
				throw e;
			} catch (RuntimeException e) {
				throw new IOException("Client active state could not be reconstructed: " + state.contentToken(), e);
			}
		}
		ClientGenerationCatalog.GenerationLookup lookup = state.manifestSha1() != null
				&& HashUtils.isSha1(state.manifestSha1())
						? catalog.lookupPolicy(state.modpackId(), state.contentToken(), state.manifestSha1())
						: new ClientGenerationCatalog.GenerationLookup(
								ClientGenerationCatalog.LookupStatus.NOT_RETAINED, null, null);
		if (lookup.status() == ClientGenerationCatalog.LookupStatus.NOT_RETAINED) {
			lookup = catalog.lookup(state.modpackId(), state.contentToken());
		}
		if (lookup.status() == ClientGenerationCatalog.LookupStatus.UNREADABLE) throw lookup.failure();
		if (lookup.status() == ClientGenerationCatalog.LookupStatus.NOT_RETAINED) {
			throw new MissingGenerationContentException(
					"Generation " + state.contentToken() + " of " + state.modpackId()
							+ " is not retained on this computer");
		}
		ClientGenerationCatalog.RetainedGeneration retained = lookup.generation();
		return retained
				.document(mirror.advertisedTrack(state.modpackId(), retained.contentToken(), retained.policySha1()));
	}

	static ActiveState requireActive(ClientStorage storage, String modpackId) throws IOException {
		ActiveState state = storage.activeState();
		if (state == null || state.modpackId() == null || state.modpackId().isBlank()) {
			throw new IOException("No active modpack is selected");
		}
		if (!state.modpackId().equals(ModpackId.requireValid(modpackId))) {
			throw new IOException("The active modpack is " + state.modpackId() + ", not the shared " + modpackId);
		}
		return state;
	}

	/** Reconstructs the active target from the active document and the persisted selection intent, without server access. */
	public Optional<SelectedModpackTarget> readActiveTarget(ClientPlatform platform) throws IOException {
		Objects.requireNonNull(platform, "platform");
		ActiveState state = storage.activeState();
		return state == null ? Optional.empty() : Optional.of(resolveActiveState(state, platform));
	}

	/** The active target resolved under the applied selection's own platform: the exact platform the selection last committed under. */
	public Optional<SelectedModpackTarget> readActiveTarget() throws IOException {
		return readActiveTargetState(storage.activeState());
	}

	/** Compatibility overload for callers holding the mutable schema-1 DTO. */
	public Optional<SelectedModpackTarget> readActiveTarget(ClientStorageJsons.ClientGenerationStateFields state)
			throws IOException {
		return readActiveTargetState(state == null ? null : ClientStateFiles.activeStateFromLegacy(state));
	}

	public Optional<SelectedModpackTarget> readActiveTargetState(ActiveState state) throws IOException {
		if (state == null) return Optional.empty();
		ClientPlatform platform = ClientPlatform.effective(appliedSelectionState(state).orElse(null));
		return Optional.of(resolveActiveState(state, platform));
	}

	/**
	 * The selection the active pointer was committed under: the applied answer to "what is installed", which the
	 * store's desire may already sit ahead of. Pointers written before the selection was recorded fall back to the
	 * store, which was the applied record before the two meanings split.
	 */
	public Optional<SelectionIntent> appliedSelection(String modpackId) throws IOException {
		return appliedSelectionPointer(storage.activePointer(), modpackId);
	}

	private Optional<SelectionIntent> appliedSelectionPointer(ActivePointerView state, String modpackId)
			throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		if (state == null || !normalizedModpackId.equals(state.modpackId())) return Optional.empty();
		if (state.selection() == null) return storage.selections().get(normalizedModpackId);
		return Optional.of(state.selection());
	}

	private Optional<SelectionIntent> appliedSelectionState(ActiveState state) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(state.modpackId());
		if (state.selection() == null) return storage.selections().get(normalizedModpackId);
		return Optional.of(state.selection());
	}

	private SelectedModpackTarget resolveActiveState(ActiveState state, ClientPlatform platform) throws IOException {
		Objects.requireNonNull(platform, "platform");
		PackDocument document = activeDocumentState(state);
		Optional<SelectionIntent> applied = appliedSelectionState(state);
		return applied.isPresent() ? SelectedModpackTarget.prepare(document, null, applied.get(), platform)
				: SelectedModpackTarget.prepareDefault(document, platform);
	}

	public PackDocument document(UpdateTransaction transaction) throws IOException {
		Objects.requireNonNull(transaction, "transaction");
		if (transaction.ownershipLedger == null) {
			throw new IOException(
					"Pending modpack transaction carries no ownership ledger: " + transaction.transactionId);
		}
		String modpackId = transaction.plan().modpackId();
		String contentToken = transaction.plan().packTarget().contentToken();
		String policySha1 = transaction.plan().packTarget().policySha1();
		ClientGenerationCatalog.GenerationLookup lookup = catalog.lookupPolicy(modpackId, contentToken, policySha1);
		if (lookup.status() == ClientGenerationCatalog.LookupStatus.UNREADABLE) throw lookup.failure();
		if (lookup.status() == ClientGenerationCatalog.LookupStatus.FOUND) {
			ClientGenerationCatalog.RetainedGeneration retained = lookup.generation();
			return retained.document(mirror.advertisedTrack(modpackId, retained.contentToken(), retained.policySha1()));
		}
		try {
			JournalEntry entry = mirror.mirrorEntry(modpackId, contentToken);
			return new PackDocument(
					mirror.policyDocument(entry.policySha1()), entry.contentToken(), entry.policySha1(),
					entry.createdAt(), OwnershipLedger.fromFields(transaction.ownershipLedger),
					mirror.advertisedTrack(modpackId, entry.contentToken(), entry.policySha1()));
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException(
					"Client generation could not be reconstructed from the journal mirror: " + contentToken, e);
		}
	}

	/** The newest mirror generation of one pack; its ledger comes from the active pointer, else the head mirror, else a witnessed fold. */
	public PackDocument newestDocument(String modpackId) throws IOException {
		return newestDocumentState(modpackId, storage.activeState());
	}

	/** Compatibility overload for callers holding the mutable schema-1 DTO. */
	public PackDocument newestDocument(String modpackId, ClientStorageJsons.ClientGenerationStateFields activeState)
			throws IOException {
		return newestDocumentState(
				modpackId, activeState == null ? null : ClientStateFiles.activeStateFromLegacy(activeState));
	}

	public PackDocument newestDocumentState(String modpackId, ActiveState activeState) throws IOException {
		String normalizedModpackId = ModpackId.requireValid(modpackId);
		List<JournalEntry> entries = mirror.journalEntries(normalizedModpackId);
		if (entries.isEmpty()) {
			throw new IOException("Installed modpack journal mirror is missing: " + normalizedModpackId);
		}
		JournalEntry newest = entries.get(entries.size() - 1);
		if (activeState != null && activeState.modpackId().equals(normalizedModpackId)
				&& activeState.contentToken().equals(newest.contentToken())) {
			if (activeState.manifest() != null && HashUtils.isSha1(activeState.manifestSha1())
					&& activeState.manifestSha1().equals(newest.policySha1())) {
				return activeDocumentState(activeState);
			}
			return documentState(normalizedModpackId, newest, activeState);
		}
		return documentState(normalizedModpackId, newest, activeState);
	}

	/** One mirror generation's document: the entry's policy from the CAS, and the exact active-state ledger when that generation is active, else the mirror replay. */
	public PackDocument document(String modpackId, JournalEntry entry) throws IOException {
		return GenerationHistory.load(storage, modpackId).document(entry);
	}

	/** The document of exactly this version when this computer still has it. */
	public Optional<PackDocument> keptDocument(String modpackId, String contentToken) throws IOException {
		Optional<JournalEntry> entry = mirror.findMirrorEntry(ModpackId.requireValid(modpackId), contentToken);
		return entry.isEmpty() ? Optional.empty() : Optional.of(document(modpackId, entry.get()));
	}

	/**
	 * What restoring one older generation applies: that generation under the selection the player keeps for the pack,
	 * so groups the player never picked are neither restored nor needed on this computer.
	 */
	public SelectedModpackTarget rollbackTarget(String modpackId, JournalEntry entry) throws IOException {
		return GenerationHistory.load(storage, modpackId).rollbackTarget(entry);
	}

	/**
	 * Whether restoring one older generation would find every file it needs on this computer; the pack history offer
	 * asks this and the rollback plan refuses exactly when it is false. A policy this client never fetched, or a kept
	 * selection that cannot resolve against that generation, cannot be restored either.
	 */
	public boolean rollbackKept(String modpackId, JournalEntry entry) throws IOException {
		return GenerationHistory.load(storage, modpackId).rollbackKept(entry);
	}

	public PackDocument document(
			String modpackId,
			JournalEntry entry,
			ClientStorageJsons.ClientGenerationStateFields activeState) throws IOException {
		return documentState(
				modpackId, entry, activeState == null ? null : ClientStateFiles.activeStateFromLegacy(activeState));
	}

	public PackDocument documentState(String modpackId, JournalEntry entry, ActiveState activeState)
			throws IOException {
		return GenerationHistory.load(storage, modpackId, activeState).document(entry);
	}

	/**
	 * Whether the server head is the generation the active state already points at. Token equality says nothing about
	 * content: a detached pack may have edited any file of its generation, so this only informs the join prompt and
	 * never moves the flag. Detachment ends only by an explicit attach.
	 */
	public boolean headMatchesActive(String modpackId, String headToken) throws IOException {
		String activeToken = activeToken(modpackId);
		return activeToken != null && activeToken.equals(HashUtils.normalizeSha1(headToken));
	}

	String activeToken(String modpackId) throws IOException {
		ActivePointerView state = storage.activePointer();
		return state != null && state.modpackId().equals(ModpackId.requireValid(modpackId)) ? state.contentToken()
				: null;
	}

}
