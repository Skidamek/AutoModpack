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
import java.util.TreeSet;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;

/**
 * One lazy pass over a pack's journal mirror backed by the local generation catalog: each generation's exact document
 * comes from its retained record, and rollback availability shares one object probe across candidates. Entries are read
 * only when a caller asks for them, so a history view with no rollback candidate pays nothing beyond parsing the mirror
 * it already returns.
 */
public final class GenerationHistory {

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
	/** Whether one item's bytes were found, across every generation asked about. */
	private final Map<String, Boolean> available = new HashMap<>();

	private GenerationHistory(ClientStorage storage, String modpackId) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.modpackId = ModpackId.requireValid(modpackId);
		this.mirror = new PackMirror(storage);
	}

	public static GenerationHistory load(ClientStorage storage, String modpackId) throws IOException {
		return new GenerationHistory(storage, modpackId);
	}

	public HistoryView view(String activeModpackId, String activeContentToken) throws IOException {
		List<JournalEntry> journal = mirror.journalEntries(modpackId);
		long currentSeq = -1;
		Set<Long> restorable = new TreeSet<>();
		if (modpackId.equals(activeModpackId)) {
			for (JournalEntry entry : journal) {
				if (entry.contentToken().equals(activeContentToken)) {
					currentSeq = entry.seq();
				} else if (rollbackKept(entry)) {
					restorable.add(entry.seq());
				}
			}
		}
		return new HistoryView(journal, currentSeq, restorable);
	}

	/**
	 * One generation's exact document from the local retention catalog. A generation this client never retained reports
	 * as not retained instead of guessing through a lossy ledger replay or a missing CAS policy document.
	 */
	public PackDocument document(JournalEntry entry) throws IOException {
		return new ClientGenerationCatalog(storage).lookupPolicy(modpackId, entry.contentToken(), entry.policySha1())
				.require(modpackId, entry.contentToken())
				.document(mirror.advertisedTrack(modpackId, entry.contentToken(), entry.policySha1()));
	}

	/**
	 * What restoring one older generation applies: that generation under the selection the player keeps for the pack,
	 * so groups the player never picked are neither restored nor needed on this computer.
	 */
	public SelectedModpackTarget rollbackTarget(JournalEntry entry) throws IOException {
		SelectionIntent selection = storage.selections().get(modpackId).orElse(SelectionIntent.DEFAULTS);
		return SelectedModpackTarget.prepare(
				document(entry), new ClientGenerationStore(storage).appliedSelection(modpackId).orElse(null), selection,
				ClientPlatform.effective(selection));
	}

	/**
	 * Whether restoring one older generation would find every file it needs on this computer; the pack history offer
	 * asks this and the rollback plan refuses exactly when it is false. A policy this client never fetched, or a kept
	 * selection that cannot resolve against that generation, cannot be restored either.
	 */
	public boolean rollbackKept(JournalEntry entry) throws IOException {
		SelectedModpackTarget target;
		try {
			target = rollbackTarget(entry);
		} catch (MissingGenerationContentException | SelectionResolutionException notRestorable) {
			return false;
		}
		Map<String, ModpackContentItem> representatives = new LinkedHashMap<>();
		for (var item : ClientGenerationDiff.publishedItems(target.flatTarget()).values()) {
			if (item != null && item.sha1 != null) {
				representatives.putIfAbsent(item.sha1.toLowerCase(Locale.ROOT), item);
			}
		}
		for (var item : representatives.entrySet()) {
			if (!available.computeIfAbsent(
					item.getKey() + ' ' + item.getValue().size + ' ' + item.getValue().file,
					ignored -> available(item.getKey(), item.getValue()))) {
				return false;
			}
		}
		return true;
	}

	private boolean available(String hash, ModpackContentItem item) {
		FileCache cache = storage.identity().files;
		Path object = storage.objectFile(hash);
		if (FileIntegrity.matchesNamed(object, item.size, hash, cache)) return true;
		for (Path candidate : ClientGenerationDiff.candidatePaths(storage, item)) {
			if (FileIntegrity.matchesObject(candidate, object, item.size, hash, cache)) return true;
		}
		return false;
	}
}
