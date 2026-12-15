package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;
import pl.skidam.automodpack_core.storage.LogicalPath;

/**
 * One lazy, ascending pass over a pack's journal mirror: policy documents are validated once through a positive-only
 * {@link PolicyCatalog}, ledgers fold forward on one cursor, and rollback availability shares one object probe across
 * candidates. Entries are read only when a caller asks for them, so a history view with no rollback candidate pays
 * nothing beyond parsing the mirror it already returns.
 */
public final class GenerationHistory {
	private static final Logger LOGGER = LogManager.getLogger(GenerationHistory.class);
	private static final AtomicLong LEDGER_MATERIALIZE_CALLS = new AtomicLong();

	public record HistoryView(List<JournalEntry> journal, long currentSeq, Set<Long> restorableSeqs) {
		public HistoryView {
			journal = List.copyOf(journal);
			Set<Long> ordered = new TreeSet<>(restorableSeqs == null ? Set.of() : restorableSeqs);
			restorableSeqs = Collections.unmodifiableSet(ordered);
		}
	}

	private final ClientStorage storage;
	private final String modpackId;
	private final PackMirror mirror;
	private final PolicyCatalog policies;
	private final LedgerFold ledgerFold = new LedgerFold();
	private List<JournalEntry> entries;
	private ActiveState activeState;
	private boolean activeStateLoaded;
	private SelectionIntent desiredSelection;
	private boolean desiredSelectionLoaded;
	private ObjectAvailability availability;

	private GenerationHistory(ClientStorage storage, String modpackId) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackId = ModpackId.requireValid(modpackId);
		this.mirror = new PackMirror(this.storage);
		this.policies = new PolicyCatalog(this.storage);
	}

	public static GenerationHistory load(ClientStorage storage, String modpackId) throws IOException {
		return new GenerationHistory(storage, modpackId);
	}

	static GenerationHistory load(ClientStorage storage, String modpackId, ActiveState activeState) throws IOException {
		GenerationHistory history = new GenerationHistory(storage, modpackId);
		history.activeState = activeState;
		history.activeStateLoaded = true;
		return history;
	}

	static GenerationHistory load(
			ClientStorage storage,
			String modpackId,
			ClientStorageJsons.ClientGenerationStateFields activeState) throws IOException {
		return load(
				storage, modpackId, activeState == null ? null : ClientStateFiles.activeStateFromLegacy(activeState));
	}

	public HistoryView view(String activeModpackId, String activeContentToken, long boundarySeq) throws IOException {
		List<JournalEntry> journal = entries();
		boolean activePack = activeModpackId != null && activeModpackId.equals(modpackId);
		long currentSeq = -1;
		Set<Long> restorable = new TreeSet<>();
		if (activePack) {
			for (JournalEntry entry : journal) {
				if (entry.contentToken().equals(activeContentToken)) {
					currentSeq = entry.seq();
				} else if (entry.seq() >= boundarySeq && rollbackKept(entry)) {
					restorable.add(entry.seq());
				}
			}
		}
		return new HistoryView(journal, currentSeq, restorable);
	}

	public PackDocument document(JournalEntry entry) throws IOException {
		Objects.requireNonNull(entry, "entry");
		ActiveState active = activeState();
		if (active != null && modpackId.equals(active.modpackId()) && active.contentToken() != null
				&& active.contentToken().equals(entry.contentToken())) {
			return document(entry, active.ownershipLedger());
		}
		Folded folded = ledgerFold.fold(entry);
		return document(entry, folded.ledger(), folded.manifest());
	}

	PackDocument document(JournalEntry entry, OwnershipLedger ledger) throws IOException {
		try {
			return document(entry, ledger, policies.manifest(entry.policySha1()));
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException(
					"Client generation could not be reconstructed from the journal mirror: " + entry.contentToken(), e);
		}
	}

	private PackDocument document(JournalEntry entry, OwnershipLedger ledger, GroupManifest manifest)
			throws IOException {
		try {
			return new PackDocument(
					manifest, entry.contentToken(), entry.policySha1(), entry.createdAt(), ledger,
					mirror.advertisedTrack(modpackId, entry.contentToken(), entry.policySha1()));
		} catch (IOException e) {
			throw e;
		} catch (RuntimeException e) {
			throw new IOException(
					"Client generation could not be reconstructed from the journal mirror: " + entry.contentToken(), e);
		}
	}

	SelectedModpackTarget rollbackTarget(JournalEntry entry) throws IOException {
		SelectionIntent desired = desiredSelection();
		SelectionIntent selection = desired == null ? SelectionIntent.DEFAULTS : desired;
		return SelectedModpackTarget
				.prepare(document(entry), appliedSelection(), selection, ClientPlatform.effective(selection));
	}

	boolean rollbackKept(JournalEntry entry) throws IOException {
		SelectedModpackTarget target;
		try {
			target = rollbackTarget(entry);
		} catch (MissingGenerationContentException | SelectionResolutionException notRestorable) {
			return false;
		}
		return availability().kept(target);
	}

	private List<JournalEntry> entries() throws IOException {
		if (entries == null) entries = mirror.journalEntries(modpackId);
		return entries;
	}

	private ActiveState activeState() throws IOException {
		if (!activeStateLoaded) {
			activeState = storage.activeState();
			activeStateLoaded = true;
		}
		return activeState;
	}

	private SelectionIntent appliedSelection() throws IOException {
		ActiveState state = activeState();
		if (state == null || state.modpackId() == null || !modpackId.equals(state.modpackId())) return null;
		if (state.selection() == null) return storage.selections().get(modpackId).orElse(null);
		return state.selection();
	}

	private SelectionIntent desiredSelection() throws IOException {
		if (!desiredSelectionLoaded) {
			desiredSelection = storage.selections().get(modpackId).orElse(null);
			desiredSelectionLoaded = true;
		}
		return desiredSelection;
	}

	private ObjectAvailability availability() {
		if (availability == null) availability = new ObjectAvailability(storage);
		return availability;
	}

	private record Folded(OwnershipLedger ledger, GroupManifest manifest) {}

	private final class LedgerFold {
		private int cursor;
		private OwnershipLedger ledger;
		private int unwitnessed;

		Folded fold(JournalEntry target) throws IOException {
			List<JournalEntry> journal = entries();
			if (cursor > 0 && cursor <= journal.size() && target.seq() <= journal.get(cursor - 1).seq()) {
				cursor = 0;
				ledger = null;
				unwitnessed = 0;
			}
			while (cursor < journal.size()) {
				JournalEntry entry = journal.get(cursor);
				GroupManifest manifest;
				try {
					manifest = policies.manifest(entry.policySha1());
				} catch (MissingGenerationContentException unavailable) {
					if (entry.seq() == target.seq()) {
						if (ledger == null) {
							throw new MissingGenerationContentException(
									"No stored policy document reconstructs generation " + target.contentToken()
											+ " of " + modpackId + "; its " + (unwitnessed + 1)
											+ " journal entries are history this client never fetched, and one sync stores the newest");
						}
						throw unavailable;
					}
					unwitnessed++;
					cursor++;
					continue;
				}
				if (!modpackId.equals(manifest.modpackId())) {
					throw new IOException("Cached policy document belongs to another modpack: " + entry.policySha1());
				}
				LEDGER_MATERIALIZE_CALLS.incrementAndGet();
				ledger = OwnershipLedger
						.materialize(ledger == null ? OwnershipLedger.empty(manifest.modpackId()) : ledger, manifest);
				cursor++;
				if (entry.seq() == target.seq()) return new Folded(ledger, manifest);
			}
			if (ledger == null) {
				throw new MissingGenerationContentException(
						"No stored policy document reconstructs generation " + target.contentToken() + " of "
								+ modpackId + "; its " + unwitnessed
								+ " journal entries are history this client never fetched, and one sync stores the newest");
			}
			throw new IOException("The journal mirror holds no entry " + target.seq() + " for " + modpackId);
		}
	}

	private static final class ObjectAvailability {
		private final ClientStorage storage;
		private final FileCache cache;
		private final Map<CasKey, Boolean> casHits = new HashMap<>();
		private final Map<RepresentativeKey, Boolean> representativeHits = new HashMap<>();
		private PendingUpdateView pending;
		private boolean observed;

		private ObjectAvailability(ClientStorage storage) {
			this.storage = storage;
			this.cache = storage.identity().files;
		}

		private void observe() throws IOException {
			if (observed) return;
			ActiveState active = storage.activeState();
			PendingUpdateView view = PendingUpdateView.observe(storage);
			ModpackJsons.ModpackContentFields committed = committed(active);
			// ClientGenerationDiff.observe(OBJECTS) resolves the staged target before its census, so any staged-target
			// failure stays the same error here.
			view.installed(committed);
			pending = view;
			observed = true;
		}

		private ModpackJsons.ModpackContentFields committed(ActiveState active) {
			if (active == null) return null;
			try {
				return new ClientGenerationStore(storage).readActiveTargetState(active)
						.map(SelectedModpackTarget::flatTarget)
						.orElse(null);
			} catch (IOException unavailable) {
				LOGGER.info(
						"The installed generation cannot be reconstructed; treating the pack as an update",
						unavailable);
				return null;
			} catch (RuntimeException unavailable) {
				LOGGER.info(
						"The installed generation cannot be reconstructed; treating the pack as an update",
						unavailable);
				return null;
			}
		}

		private boolean kept(SelectedModpackTarget target) throws IOException {
			observe();
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = publishedItems(
					target.flatTarget());
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> representatives = new LinkedHashMap<>();
			for (var item : targetItems.values()) {
				if (item == null || item.sha1 == null) continue;
				representatives.putIfAbsent(normalize(item.sha1), item);
			}
			for (var entry : representatives.entrySet()) {
				if (!available(entry.getKey(), entry.getValue())) return false;
			}
			return true;
		}

		private boolean available(String hash, ModpackJsons.ModpackContentFields.ModpackContentItem item) {
			CasKey casKey = new CasKey(hash, item.size);
			Boolean cas = casHits.get(casKey);
			if (cas == null) {
				cas = FileIntegrity.matchesNamed(storage.objectFile(hash), item.size, hash, cache);
				casHits.put(casKey, cas);
			}
			if (cas) return true;
			RepresentativeKey representativeKey = new RepresentativeKey(
					hash, item.size, LogicalPath.normalize(item.file));
			Boolean representative = representativeHits.get(representativeKey);
			if (representative != null) return representative;
			Path object = storage.objectFile(hash);
			boolean verified = false;
			for (Path candidate : ClientGenerationDiff.candidatePaths(storage, item, pending)) {
				if (FileIntegrity.matchesObject(candidate, object, item.size, hash, cache)) {
					verified = true;
					break;
				}
			}
			representativeHits.put(representativeKey, verified);
			return verified;
		}

		private static Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> publishedItems(
				ModpackJsons.ModpackContentFields manifest) {
			if (manifest == null || manifest.list == null) return Map.of();
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new TreeMap<>();
			for (var item : manifest.list) {
				if (item == null || item.file == null || item.sha1 == null) continue;
				items.put(LogicalPath.normalize(item.file), item);
			}
			return Collections.unmodifiableMap(items);
		}

		private static String normalize(String hash) {
			return hash == null ? "" : hash.toLowerCase(Locale.ROOT);
		}

		private record CasKey(String hash, long size) {}

		private record RepresentativeKey(String hash, long size, String relativePath) {}
	}
}
