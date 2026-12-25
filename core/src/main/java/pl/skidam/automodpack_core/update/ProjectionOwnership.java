package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Who owns the active projection's files: the store (attached, sealed hard links) or the player (detached, private copies). */
public final class ProjectionOwnership {
	private static final Logger LOGGER = LogManager.getLogger(ProjectionOwnership.class);

	private final ClientStorage storage;
	private final ClientGenerationStore generations;
	private final PackMirror mirror;

	public ProjectionOwnership(ClientStorage storage) {
		this.storage = Objects.requireNonNull(storage);
		this.generations = new ClientGenerationStore(storage);
		this.mirror = new PackMirror(storage);
	}

	/**
	 * Declining a reviewed advance detaches the active pack: the player refused the server's generation, so nothing
	 * syncs until they attach. A decline without an active state, or of the already-active generation, cannot detach.
	 */
	public void detachOnDeclinedAdvance(String modpackId, String offeredToken) throws IOException {
		storage.apply(() -> {
			String activeToken = generations.activeToken(modpackId);
			if (activeToken == null || activeToken.equals(HashUtils.normalizeSha1(offeredToken))) return;
			declareDetachedLocked(modpackId);
		});
	}

	/**
	 * Points the active pointer at the pack the restored tree ran, and nowhere when it ran none. Claims never move: a
	 * restore is a file operation, so the selection store is left exactly as the player last consented it. A pack the
	 * snapshot names but this client no longer claims is not resurrected; a generation whose policy the mirror cannot
	 * rebuild clears the pointer instead of letting it describe a tree it does not carry. The restored pack is detached
	 * because the restored tree is not the head the next join would sync to.
	 */
	void reconcileActiveClaim(InstanceTree target) throws IOException {
		InstanceTree.LiveIdentity identity = target.identity();
		ActivePointerView current = storage.activePointer();
		String modpackId = identity.activeModpackId();
		if (modpackId.isEmpty()) {
			clearActivePointer(current);
			return;
		}
		if (!generations.hasLocalState(modpackId)) {
			LOGGER.info(
					"Timeline restore names {} but this client no longer claims it; clearing the active pointer",
					modpackId);
			clearActivePointer(current);
			return;
		}
		PackDocument document = snapshotDocument(modpackId, identity.contentToken());
		if (document == null) {
			LOGGER.warn(
					"Timeline restore cannot rebuild the {} generation {}; clearing the active pointer so it cannot describe another tree",
					modpackId, identity.contentToken());
			clearActivePointer(current);
			return;
		}
		SelectionIntent applied = appliedSelection(identity, modpackId);
		if (current != null && modpackId.equals(current.modpackId())
				&& document.contentToken().equals(current.contentToken()) && current.detached()
				&& current.selection() != null && current.selection().equals(applied)) {
			storage.clearPendingInstall();
			return;
		}
		TrackedFile bundle = target.file(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath());
		ActivePointer pointer = new ActivePointer(
				document, applied,
				bundle == null ? null
						: new NestedCopy(ModpackPathPolicy.generatedBundlePath(), bundle.sha1(), bundle.size()),
				ActivePointer.Detachment.DETACHED);
		new ClientGenerationCatalog(storage).record(document);
		storage.writeActiveStateClearingPending(pointer);
	}

	private void clearActivePointer(ActivePointerView current) throws IOException {
		if (current == null) storage.clearPendingInstall();
		else storage.clearActiveStateClearingPending();
	}

	/** The generation the snapshot ran: its own mirror entry when still retained, the newest generation as the fallback. */
	private PackDocument snapshotDocument(String modpackId, String contentToken) throws FileSystemException {
		try {
			if (!contentToken.isEmpty()) {
				Optional<JournalEntry> entry = mirror.findMirrorEntry(modpackId, contentToken);
				if (entry.isPresent()) return generations.document(modpackId, entry.get());
				LOGGER.info(
						"Timeline snapshot generation {} of {} is no longer in the mirror; pointing at the newest generation",
						contentToken, modpackId);
			}
			return generations.newestDocument(modpackId);
		} catch (FileSystemException e) {
			throw e;
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot rebuild the {} generation {} from the mirror and CAS", modpackId, contentToken, e);
			return null;
		}
	}

	/** The restored tree's own group choice, with the platform the player's stored desire carries; claims are never rewritten here. */
	private SelectionIntent appliedSelection(InstanceTree.LiveIdentity identity, String modpackId) {
		SelectionIntent stored = storage.selections().get(modpackId).orElse(null);
		SelectionIntent applied = identity.selection() == null ? stored : identity.selection();
		if (applied == null) return SelectionIntent.DEFAULTS;
		return stored == null ? applied : applied.withPlatform(stored.platform());
	}

	/**
	 * Declares local sovereignty over the active pack: no sync until an explicit attach, and the active projection
	 * loses its immutability so the owner can edit, delete, and rearrange every file of the kept state. The files are
	 * made private first: a crash between the two leaves an attached pack whose rows are already copies, which the
	 * next projection commit re-links, where the other order would leave a detached pack that silently stays sealed.
	 */
	public void declareDetached(String modpackId) throws IOException {
		storage.apply(() -> { declareDetachedLocked(modpackId); });
	}

	private void declareDetachedLocked(String modpackId) throws IOException {
		boolean wasDetached = storage.isDetached(modpackId);
		// Landing the owed files ends with reconcile, which frees the finished projection instead of the one about to go.
		if (!UpdateCommit.transactionPending(storage)) unprotectProjection();
		storage.setDetached(modpackId, true);
		if (!wasDetached) {
			LOGGER.info(
					"Modpack {} is detached: every file stays as it is and server updates stop until you resume syncing",
					modpackId);
		}
	}

	/**
	 * One pass that puts projection ownership back where the durable flag says it belongs, and does nothing when it
	 * already is. Attaching re-seals what a detach left private; detaching frees what an attach left sealed, copying only
	 * rows that still share a CAS object's inode. {@link UpdateCommit} runs it after every projection commit through its
	 * one write funnel and every attach exit runs it, so a crash in either direction is repaired by the next run instead
	 * of leaving a half-owned projection behind.
	 */
	public void reconcile() throws IOException {
		ActivePointerView active = storage.activePointer();
		if (active == null) return;
		Path activeDirectory = storage.activeDirectory();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS)) return;
		if (FileTrees.isRedirectingLink(activeDirectory)) {
			LOGGER.warn(
					"Leaving the active projection as it is: the managed root is a symbolic link: {}", activeDirectory);
			return;
		}
		if (active.detached()) unprotectProjection();
		else resealProjection();
	}

	/**
	 * Detach: every projection file that still shares an inode with a CAS object becomes a private copy, and every
	 * file loses the read-only policy. A file that cannot be taken fails loudly - a half-detached pack would keep
	 * sealing files the player was promised, and the object behind a shared inode would stay editable.
	 */
	private void unprotectProjection() throws IOException {
		Path active = storage.activeDirectory();
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) return;
		if (FileTrees.isRedirectingLink(active)) {
			LOGGER.warn("Leaving the active projection protected: the managed root is a symbolic link: {}", active);
			return;
		}
		FileCache cache = storage.identity().files;
		Map<Path, String> detachedHashes = new LinkedHashMap<>();
		Map<Path, FileCache.FileFingerprint> detachedFingerprints = new LinkedHashMap<>();
		Set<Path> touchedDirectories = new LinkedHashSet<>();
		Files.walkFileTree(active, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
				// A junction is a directory to Java but opens its target; skipping it keeps every external file out
				// of the detach, which only ever speaks for files this projection actually owns.
				if (!directory.equals(active) && FileTrees.isRedirectingLink(directory)) {
					return FileVisitResult.SKIP_SUBTREE;
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
				if (!attributes.isRegularFile()) return FileVisitResult.CONTINUE;
				breakSharedObjectLink(file, cache, detachedHashes, detachedFingerprints, touchedDirectories);
				ImmutableFiles.unprotect(file);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
				throw failure;
			}
		});
		for (Path directory : touchedDirectories) {
			if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
		}
		if (!detachedHashes.isEmpty()) cache.overwriteCacheBatch(detachedHashes, detachedFingerprints, Set.of());
	}

	/**
	 * Attach: every projection file whose bytes are a CAS object again becomes that object's hard link, so the store
	 * and the projection share one inode and one sealed policy again. A row the store holds no copy of is the player's
	 * own file or a generation this client never fetched; it is left alone and the next projection commit decides it.
	 */
	private void resealProjection() throws IOException {
		Path active = storage.activeDirectory();
		int relinked = 0;
		int keptCopies = 0;
		IOException firstLinkFailure = null;
		FileCache cache = storage.identity().files;
		for (Path file : projectionFiles(active)) {
			try {
				// A sealed file cannot be rewritten in place, so the immutable tripwire answers it from one stat; an
				// unsealed copy is the player's until this pass re-links it, so it needs the one that also proves a
				// same-tick rewrite before its bytes are allowed to become an object's.
				String hash = ImmutableFiles.isProtected(file) ? cache.getOrComputeHashImmutable(file)
						: cache.getOrComputeHashEditable(file);
				Path object = HashUtils.isSha1(hash) ? storage.objectFile(HashUtils.normalizeSha1(hash)) : null;
				if (object == null || !Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) continue;
				if (FileIntegrity.sameInode(file, object)) {
					ImmutableFiles.protect(file);
					continue;
				}
				IOException failure = relink(file, object);
				if (failure == null) {
					relinked++;
					continue;
				}
				keptCopies++;
				if (firstLinkFailure == null) firstLinkFailure = failure;
				ImmutableFiles.protect(file);
			} catch (IOException e) {
				LOGGER.warn("Cannot re-seal {}: it stays the file it is until the next sync", file, e);
			}
		}
		if (relinked > 0) {
			LOGGER.info(
					"Re-linked {} projection files to the shared store after the pack was attached again", relinked);
		}
		if (keptCopies > 0) {
			LOGGER.warn(
					"{} projection files stay verified copies: the store and the projection cannot share a hard link ({})",
					keptCopies, firstLinkFailure);
		}
	}

	/** The regular files of the active projection, with every unreadable entry named rather than skipped silently. */
	private List<Path> projectionFiles(Path active) throws IOException {
		List<Path> files = new ArrayList<>();
		Files.walkFileTree(active, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
				if (!directory.equals(active) && FileTrees.isRedirectingLink(directory)) {
					return FileVisitResult.SKIP_SUBTREE;
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
				if (attributes.isRegularFile()) files.add(file);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException failure) {
				LOGGER.warn("Cannot read {} while re-sealing the projection: it stays as it is", file, failure);
				return FileVisitResult.CONTINUE;
			}
		});
		return files;
	}

	/** Publishes {@code object} as a hard link over {@code file}, or returns why this store pair cannot link. */
	private static IOException relink(Path file, Path object) {
		Path temporary = file.resolveSibling("." + file.getFileName() + DurableFiles.TEMPORARY_SUFFIX);
		try {
			dropObjectLink(temporary, object);
			if (DurableFiles.tryHardLink(temporary, object) != DurableFiles.LinkOutcome.LINKED) {
				return new IOException("This filesystem cannot create hard links between store and projection");
			}
		} catch (IOException failure) {
			return failure;
		}
		try {
			replaceSealed(temporary, file);
			return null;
		} catch (IOException failed) {
			try {
				dropObjectLink(temporary, object);
			} catch (IOException deleteFailure) {
				// The temporary of a failed replace stays as evidence; the file itself is untouched.
				LOGGER.warn("Could not delete the failed replace temporary {}", temporary, deleteFailure);
			}
			return failed;
		}
	}

	/** Windows deletes no read-only name, and the attribute belongs to the shared inode, so the object is sealed again. */
	private static void dropObjectLink(Path link, Path object) throws IOException {
		if (!Files.exists(link, LinkOption.NOFOLLOW_LINKS)) return;
		try {
			ImmutableFiles.deleteIfExists(link);
		} finally {
			ImmutableFiles.protect(object);
		}
	}

	/** Windows also refuses to replace a read-only file, such as a sealed copy made where links did not work. */
	private static void replaceSealed(Path temporary, Path file) throws IOException {
		try {
			DurableFiles.replace(temporary, file);
		} catch (AccessDeniedException denied) {
			if (!ImmutableFiles.isProtected(file)) throw denied;
			ImmutableFiles.unprotect(file);
			try {
				DurableFiles.replace(temporary, file);
			} catch (IOException stillDenied) {
				ImmutableFiles.protect(file);
				throw stillDenied;
			}
		}
	}

	private void breakSharedObjectLink(
			Path file,
			FileCache cache,
			Map<Path, String> detachedHashes,
			Map<Path, FileCache.FileFingerprint> detachedFingerprints,
			Set<Path> touchedDirectories) throws IOException {
		Optional<Path> shared = FileIntegrity.sharedObject(file, cache, storage::objectFile);
		if (shared.isEmpty()) return;
		String hash = cache.getOrComputeHashImmutable(file);
		if (!HashUtils.isSha1(hash)) return;
		hash = HashUtils.normalizeSha1(hash);
		VerifiedFileTransfer.Publication publication = VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								shared.get(), file, Files.size(file), hash, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.MUTABLE)
						.cache(cache)
						.objectPath(storage::objectFile)
						.deferred());
		if (!publication.changed()) return;
		Path cachedPath = file.toAbsolutePath().normalize();
		detachedHashes.put(cachedPath, hash);
		detachedFingerprints.put(cachedPath, FileCache.fingerprint(cachedPath));
		if (publication.directory() != null) touchedDirectories.add(publication.directory());
	}
}
