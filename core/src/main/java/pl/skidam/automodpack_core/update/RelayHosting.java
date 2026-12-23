package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The active pack's relay surface: the mirrored head and journal plus every object its policy references. */
public final class RelayHosting {
	private static final Logger LOGGER = LogManager.getLogger(RelayHosting.class);

	private RelayHosting() {}

	/**
	 * The active pack's full hosting surface: the mirrored head and journal plus every object the policy references, so
	 * joining players get byte-exactly what this client runs. Every mapped file must exist; a missing object means the
	 * host cannot keep its promise and fails loudly instead of starving a download halfway. The caller names the pack
	 * it decided to serve, so an active pack that changed since is refused instead of served in its place.
	 */
	public static GenerationHosting of(ClientStorage storage, String modpackId) throws IOException {
		ActiveState state = ClientGenerationStore.requireActive(storage, modpackId);
		Path head = storage.historyHeadFile(state.modpackId());
		Path journal = storage.historyJournalFile(state.modpackId());
		if (!Files.isRegularFile(head, LinkOption.NOFOLLOW_LINKS)
				|| !Files.isRegularFile(journal, LinkOption.NOFOLLOW_LINKS)) {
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
		GenerationHosting hosting = GenerationHosting.of(
				head, journal, headFields.policySha1, ContentTree.fromManifest(manifest), headFields.waitingMusicSha1,
				storage::objectFile, new GenerationHosting.HostedCatalogue(manifest, headFields.contentToken));
		List<Path> missing = hosting.asMap()
				.values()
				.stream()
				.filter(path -> !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
				.toList();
		if (!missing.isEmpty()) {
			LOGGER.warn("Cannot share {}, these objects are not in local storage: {}", state.modpackId(), missing);
			throw new IOException(
					"This computer does not have every file of the modpack, including its optional groups. Missing files: "
							+ missing.size());
		}
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (IOException e) {
			LOGGER.warn("Could not publish the relay ownership receipt for {}", state.modpackId(), e);
		}
		return hosting;
	}

	/**
	 * Whether the mirrored head names exactly the generation the active pointer runs. A mirror can be replaced by
	 * another lineage for the same pack, and then its head describes something this client does not run; serving it
	 * would hand guests a pack the host never installed.
	 */
	private static boolean sameGeneration(ActiveState state, GenerationJsons.HeadDocumentFields head) {
		if (!HashUtils.isSha1(head.contentToken)
				|| !HashUtils.normalizeSha1(head.contentToken).equals(HashUtils.normalizeSha1(state.contentToken()))) {
			return false;
		}
		if (!HashUtils.isSha1(state.manifestSha1())) return true;
		return HashUtils.isSha1(head.policySha1)
				&& HashUtils.normalizeSha1(head.policySha1).equals(HashUtils.normalizeSha1(state.manifestSha1()));
	}
}
