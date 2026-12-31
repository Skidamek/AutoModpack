package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.HeadSha512;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The active pack's relay surface: a head, a journal, and every object the head names. */
public final class RelayHosting {
	private static final Logger LOGGER = LogManager.getLogger(RelayHosting.class);

	private RelayHosting() {}

	/** What a relay serves; {@code trimmed} is the document joining players get when groups were left out, else null. */
	public record Relayed(GenerationHosting hosting, PackDocument trimmed) {}

	/**
	 * The active pack as this computer can really provide it. A group with a file that is not stored here, such as an
	 * optional one the player never picked, is left out of the advertised pack, so no joining player can choose a file
	 * the host cannot send. Files this computer needs itself are never left out: a missing one is damage, and fails.
	 * The caller names the pack it decided to serve, so an active pack that changed since is refused instead of served
	 * in its place.
	 */
	public static Relayed of(ClientStorage storage, String modpackId) throws IOException {
		ActivePointerView state = ClientGenerationStore.requireActive(storage, modpackId);
		Path head = storage.historyHeadFile(state.modpackId());
		Path journal = storage.historyJournalFile(state.modpackId());
		if (!isStored(head) || !isStored(journal)) {
			throw new IOException("The active modpack's mirror is incomplete: " + state.modpackId());
		}
		GenerationJsons.HeadDocumentFields headFields = ModpackContentTools.readHeadDocument(head);
		if (headFields == null) throw new IOException("The active modpack's head document is empty: " + head);
		if (!sameGeneration(state, headFields)) {
			throw new IOException(
					"The active modpack's mirror head names a different generation than the active state: "
							+ state.modpackId());
		}
		GroupManifest manifest = new PackMirror(storage).policyDocument(headFields.policySha1);
		if (!state.modpackId().equals(manifest.modpackId())) {
			throw new IOException("The active modpack's head names a different pack: " + manifest.modpackId());
		}
		Set<String> leftOut = unprovidable(storage, manifest);
		Relayed relayed = leftOut.isEmpty() ? new Relayed(
				hosting(storage, head, journal, headFields, storage.objectFile(headFields.policySha1), manifest), null)
				: trimmed(storage, headFields, journal, manifest, leftOut);
		for (Path path : relayed.hosting().asMap().values()) {
			if (!isStored(path)) throw new IOException("The active modpack is missing a hosted object: " + path);
		}
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (IOException e) {
			LOGGER.warn("Could not publish the relay ownership receipt for {}", state.modpackId(), e);
		}
		return relayed;
	}

	private static boolean isStored(Path file) {
		return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS);
	}

	/** Every group with a file this computer lacks, and every group that requires one of those. */
	private static Set<String> unprovidable(ClientStorage storage, GroupManifest manifest) throws IOException {
		Set<String> leftOut = new LinkedHashSet<>();
		for (var group : manifest.groups().entrySet()) {
			for (GroupManifest.GroupFile file : group.getValue().files().values()) {
				if (!isStored(storage.objectFile(file.sha1()))) leftOut.add(group.getKey());
			}
		}
		for (String id : manifest.groups().keySet()) {
			if (!Collections.disjoint(manifest.activationClosure(id), leftOut)) leftOut.add(id);
		}
		ClientPlatform platform = ClientPlatform.current();
		for (String id : leftOut) {
			GroupManifest.Group group = manifest.groups().get(id);
			if (group.alwaysInstalled() && group.supports(platform)) {
				throw new IOException(
						"Required files of the modpack are missing on this computer. Repair the modpack, then share it again.");
			}
		}
		return leftOut;
	}

	/** Serves a copy of the head and journal whose last entry removes the left out groups; the mirrors stay as the server sent them. */
	private static Relayed trimmed(
			ClientStorage storage,
			GenerationJsons.HeadDocumentFields source,
			Path sourceJournal,
			GroupManifest manifest,
			Set<String> leftOut) throws IOException {
		ModpackJsons.CompleteModpackContentFields policy = manifest.toFields();
		policy.groups.keySet().removeAll(leftOut);
		if (policy.groups.isEmpty()) throw new IOException("None of the modpack's files are stored on this computer.");
		Set<String> categories = new HashSet<>();
		for (var group : policy.groups.values()) {
			group.conflicts.removeAll(leftOut);
			categories.add(group.category);
		}
		policy.categories.keySet().retainAll(categories);
		GroupManifest provided = GroupManifestValidator.validate(policy);
		byte[] policyBytes = ConfigTools.GSON.toJson(policy).getBytes(StandardCharsets.UTF_8);
		// The source's own time keeps the document identical on every start, so joined players see no false update.
		PackDocument document = PackDocument.create(
				provided, HashUtils.sha1(policyBytes), Instant.parse(source.createdAt),
				OwnershipLedger.fromFields(source.ownershipLedger));
		long seq = Journal.openComplete(sourceJournal).head().seq() + 1;
		JournalEntry removal = new JournalEntry(
				seq, document.contentToken(), document.policySha1(), document.createdAt(), "", JournalEntry.NO_RESTORE,
				ContentTree.fromManifest(manifest).diff(ContentTree.fromManifest(provided)));

		GenerationJsons.HeadDocumentFields fields = new GenerationJsons.HeadDocumentFields();
		fields.contentToken = document.contentToken();
		fields.policySha1 = document.policySha1();
		fields.createdAt = source.createdAt;
		fields.journalHead = seq;
		fields.waitingMusicSha1 = source.waitingMusicSha1;
		fields.ownershipLedger = document.ownershipLedger().toFields();
		fields.policy = policy;
		if (source.requires != null && !source.requires.isEmpty()) fields.requires = List.copyOf(source.requires);
		if (source.sha512 != null) {
			Map<String, String> sourceMap = HeadSha512.validateMap(source);
			Map<String, String> keptSha512 = new TreeMap<>();
			for (String sha1 : HeadSha512.requiredObjects(fields)) {
				String digest = sourceMap.get(sha1);
				if (digest != null) keptSha512.put(sha1, digest);
			}
			fields.sha512 = keptSha512;
		}

		Path directory = storage.sharedPackDirectory(manifest.modpackId());
		Path head = directory.resolve("head.json");
		Path journal = directory.resolve("journal.jsonl");
		Path policyFile = directory.resolve("policy.json");
		DurableFiles.writeAtomic(policyFile, policyBytes);
		DurableFiles.writeAtomic(
				journal, (Files.readString(sourceJournal) + ConfigTools.COMPACT.toJson(removal.toFields()) + "\n")
						.getBytes(StandardCharsets.UTF_8));
		DurableFiles.writeAtomic(head, ConfigTools.GSON.toJson(fields).getBytes(StandardCharsets.UTF_8));
		LOGGER.info(
				"Sharing {} without groups {}, whose files are not on this computer", manifest.modpackId(), leftOut);
		return new Relayed(hosting(storage, head, journal, fields, policyFile, provided), document);
	}

	private static GenerationHosting hosting(
			ClientStorage storage,
			Path head,
			Path journal,
			GenerationJsons.HeadDocumentFields fields,
			Path policyFile,
			GroupManifest manifest) {
		return GenerationHosting.of(
				head, journal, fields.policySha1, ContentTree.fromManifest(manifest), fields.waitingMusicSha1,
				sha1 -> sha1.equals(fields.policySha1) ? policyFile : storage.objectFile(sha1),
				new GenerationHosting.HostedCatalogue(manifest, fields.contentToken));
	}

	/**
	 * Whether the mirrored head names exactly the generation the active pointer runs. A mirror can be replaced by
	 * another lineage for the same pack, and then its head describes something this client does not run; serving it
	 * would hand guests a pack the host never installed.
	 */
	private static boolean sameGeneration(ActivePointerView state, GenerationJsons.HeadDocumentFields head) {
		if (!HashUtils.isSha1(head.contentToken)
				|| !HashUtils.normalizeSha1(head.contentToken).equals(HashUtils.normalizeSha1(state.contentToken()))) {
			return false;
		}
		if (!HashUtils.isSha1(state.manifestSha1())) return true;
		return HashUtils.isSha1(head.policySha1)
				&& HashUtils.normalizeSha1(head.policySha1).equals(HashUtils.normalizeSha1(state.manifestSha1()));
	}
}
