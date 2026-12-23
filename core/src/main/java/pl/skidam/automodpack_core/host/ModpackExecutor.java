package pl.skidam.automodpack_core.host;

import static pl.skidam.automodpack_core.storage.StoragePaths.HOST_MODPACK_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.PATCH_NOTES_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_STAGING_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.WAITING_MUSIC_FILE;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.GenerationDiff;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.export.LauncherArchive;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.VersionRules;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.PackAbsence.Kind;
import pl.skidam.automodpack_core.modpack.Refusal;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.boot.BootRules;
import pl.skidam.automodpack_core.modpack.boot.GroupBootCheck;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.ExcludedCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.candidate.SourceChangedException;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationPatchNotes;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;
import pl.skidam.automodpack_core.platforms.PlatformSideVerdicts;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;

public class ModpackExecutor {
	private static final Logger LOGGER = LogManager.getLogger(ModpackExecutor.class);
	private static final int SOURCE_CHANGE_ATTEMPTS = 4;
	// Receipt: a pack is one or two bulk requests per platform, far under Modrinth's 300 a minute, and players wait at most this long past an outage.
	private static final long PLATFORM_RECHECK_SECONDS = 60;

	private final ThreadPoolExecutor creationExecutor;
	private final OperationLocks locks = new OperationLocks();
	/** The refusal of a guarded operation when the pack changed after its preview. */
	static final String GUARD_MISMATCH = "Fresh candidate content does not match the requested guard";
	/** Starts the guard of a first version, which names its files: every preview of one makes up a new pack id, so the usual guard never matches again. */
	private static final String FIRST_VERSION = "first:";

	private final Path serverRoot;
	private final Path groupRoot;
	private final Path generationRoot;
	private final Path patchNotesFile;
	private final GenerationStore generationStore;
	private final DataRootResolver.Layout dataLayout;
	private final CandidateScan candidateScan;
	private final HostingBinder hostingBinder;
	private final Supplier<ServerConfigJsons.ServerConfigFieldsV3> config;
	private final HttpExporter httpExporter;
	private final Supplier<VersionRules> versionRules;
	private final PlatformSourceLookup platformSourceLookup;
	private final OwnedFiles ownedElsewhere;
	private final AtomicBoolean platformRecheckPending = new AtomicBoolean();
	private final AtomicBoolean groupCheckSkipLogged = new AtomicBoolean();
	private volatile PackAbsence packAbsence;
	/** The content token of the pack this host serves, whole or in part; null while it serves none. */
	private volatile String boundToken;

	/**
	 * An instance's executor whose scans leave out every file {@code ownedElsewhere} owns, exporting under the host's
	 * {@code signingKeys} so a mirror carries the identity the host serves.
	 */
	public ModpackExecutor(Path gameDirectory, OwnedFiles ownedElsewhere, SigningKeyStore signingKeys) {
		this(gameDirectory, gameDirectory.resolve(HOST_MODPACK_DIR), gameDirectory.resolve(SERVER_DIR),
				productionDeps(
						gameDirectory, gameDirectory.resolve(SERVER_DIR),
						PlatformSourceLookup.resolving(
								Identity.of(DataRootResolver.resolve(gameDirectory).layout().root()).platforms),
						ownedElsewhere, signingKeys));
	}

	static Deps productionDeps(
			Path serverRoot,
			Path generationRoot,
			PlatformSourceLookup platformSourceLookup,
			OwnedFiles ownedElsewhere,
			SigningKeyStore signingKeys) {
		DataRootResolver.Location location = DataRootResolver.resolve(serverRoot);
		DataRootResolver.Layout layout = location.layout();
		Identity identity = Identity.of(layout.root());
		return new Deps(
				new GenerationStore(
						generationRoot, layout.objectsDirectory(), location,
						serverRoot.resolve(HOST_MODPACK_DIR).resolve(WAITING_MUSIC_FILE),
						() -> retention(ServerConfigStore.installed())),
				new ModpackCandidateScanner(new PlatformSideVerdicts(identity.platforms))::scan,
				(ThreadPoolExecutor) Executors.newFixedThreadPool(
						Math.max(1, Runtime.getRuntime().availableProcessors() * 2),
						Threads.factory("AutoModpackCreation-%d", false)),
				hosting -> {
					NettyServer runningHost = Hosting.serverOrNull();
					if (runningHost != null) runningHost.replacePaths(hosting);
				}, ServerConfigStore::installed, LoaderServices::versionRulesOrNull, platformSourceLookup,
				ownedElsewhere, signingKeys);
	}

	/** How much history the config keeps restorable; null keeps every version, which is also the answer before a config is loaded. */
	static RetentionPolicy retention(ServerConfigJsons.ServerConfigFieldsV3 config) {
		if (config == null || !config.autoPruneStorage) return null;
		return RetentionPolicy.newestOrRecent(
				RetentionPolicy.PACK_VERSIONS, Duration.ofDays(Math.max(0, config.autoPruneDays)), Instant.now());
	}

	public ModpackExecutor(Path serverRoot, Path groupRoot, Path generationRoot, Deps deps) {
		this.serverRoot = serverRoot.toAbsolutePath().normalize();
		this.groupRoot = groupRoot.toAbsolutePath().normalize();
		this.generationRoot = generationRoot.toAbsolutePath().normalize();
		this.patchNotesFile = this.groupRoot.resolve(PATCH_NOTES_FILE).normalize();
		this.generationStore = Objects.requireNonNull(deps.generationStore());
		this.dataLayout = new DataRootResolver.Layout(this.generationStore.objectRoot().getParent());
		this.candidateScan = Objects.requireNonNull(deps.candidateScan());
		this.creationExecutor = Objects.requireNonNull(deps.creationExecutor());
		this.hostingBinder = Objects.requireNonNull(deps.hostingBinder());
		this.config = Objects.requireNonNull(deps.config());
		this.versionRules = Objects.requireNonNull(deps.versionRules());
		this.platformSourceLookup = Objects.requireNonNull(deps.platformSourceLookup());
		this.httpExporter = new HttpExporter(
				this.serverRoot, this.platformSourceLookup, Objects.requireNonNull(deps.signingKeys()));
		this.ownedElsewhere = Objects.requireNonNull(deps.ownedElsewhere());
	}

	/** The files another manager owns on this instance, read fresh for every scan. */
	@FunctionalInterface
	public interface OwnedFiles {
		PackOwnedFiles read() throws IOException;
	}

	/** One executor's collaborators; production fills them from the roots, tests swap any of them. */
	public record Deps(
			GenerationStore generationStore,
			CandidateScan candidateScan,
			ThreadPoolExecutor creationExecutor,
			HostingBinder hostingBinder,
			Supplier<ServerConfigJsons.ServerConfigFieldsV3> config,
			Supplier<VersionRules> versionRules,
			PlatformSourceLookup platformSourceLookup,
			OwnedFiles ownedElsewhere,
			SigningKeyStore signingKeys) {}

	@FunctionalInterface
	public interface CandidateScan {
		ModpackCandidate scan(ModpackCandidateScanner.Request request) throws CandidateBuildException;
	}

	@FunctionalInterface
	public interface HostingBinder {
		void bind(GenerationHosting hosting) throws Exception;
	}

	public PreviewResult preview() {
		return preview(null);
	}

	public PreviewResult preview(String inlineNotes) {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		return under(OperationLocks.Operation.SCAN, "Failed to preview modpack generation", lease -> {
			GenerationStore.Current current = generationStore.loadCurrent().orElse(null);
			try (ModpackCandidate candidate = buildCandidate(serverConfig, current, false)) {
				warnUnusableSelectedGroups(candidate.manifest());
				PackAbsence absence = refuse(candidate);
				GenerationDiff diff = GenerationDiff
						.between(current == null ? null : current.manifest(), candidate.manifest());
				String token = ContentTree.tokenOf(candidate.manifest());
				GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve(inlineNotes, patchNotesFile);
				return new PreviewReady(
						candidateState(
								current, candidate, token, diff, checkGroups(candidate, serverConfig),
								Optional.of(notes.source())),
						Optional.ofNullable(absence));
			}
		}, e -> new Rejected(new Refusal(Throwables.detail(e), e)));
	}

	public PublishResult publish() {
		return publish(null);
	}

	public PublishResult publish(String inlineNotes) {
		return publishInternal(null, inlineNotes);
	}

	/** Publishes only when the fresh candidate's {@link CandidateState#guardToken} equals the one a preview printed. */
	public PublishResult publishIfContent(String expectedGuardToken, String inlineNotes) {
		if (!HashUtils.isCanonicalSha1(expectedGuardToken)) {
			return new Rejected(new Refusal("Guard token must be a canonical 40-character lowercase SHA-1", null));
		}
		return publishInternal(expectedGuardToken, inlineNotes);
	}

	/** Publishes only what the preview with this {@link CandidateState#reviewGuard} showed, also when that was the first version. */
	PublishResult publishReviewed(String reviewGuard, String inlineNotes) {
		return publishInternal(Objects.requireNonNull(reviewGuard, "reviewGuard"), inlineNotes);
	}

	/** Whether patch-notes.md holds notes that a change without its own notes would use. */
	boolean hasNotesFile() throws IOException {
		return GenerationPatchNotes.resolve(null, patchNotesFile).source() == GenerationPatchNotes.Source.FILE;
	}

	public RevertResult revert(long targetSeq, String inlineNotes) {
		return revert(targetSeq, inlineNotes, null);
	}

	/** Reverts only while {@code expectedToken} is the current content; null reverts from whatever is current. */
	RevertResult revert(long targetSeq, String inlineNotes, String expectedToken) {
		if (targetSeq < 1) {
			return new Rejected(new Refusal("Rollback target must be a positive journal sequence", null));
		}
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.PUBLICATION)) {
			if (changedSince(expectedToken)) return new Rejected(new Refusal(GUARD_MISMATCH, null));
			return pruned(bindHosting(revertLocked(targetSeq, inlineNotes), serverConfig));
		} catch (IllegalArgumentException e) {
			return new Rejected(new Refusal(e.getMessage() == null ? "Invalid rollback target" : e.getMessage(), e));
		} catch (OperationLocks.BusyException busy) {
			return new Rejected(new Refusal(OperationLocks.BUSY, busy));
		} catch (Exception e) {
			LOGGER.error("Failed to publish modpack revert", e);
			return new Rejected(new Refusal(Throwables.detail(e), e));
		}
	}

	/** Whether another version is current than the one a player looked at; asked inside the operation's lease. */
	private boolean changedSince(String expectedToken) throws IOException {
		return expectedToken != null && !generationStore.loadCurrent()
				.map(GenerationStore.Current::contentToken)
				.filter(expectedToken::equals)
				.isPresent();
	}

	private RevertResult revertLocked(long targetSeq, String inlineNotes) throws Exception {
		GenerationStore.Publication publication = null;
		try {
			GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve(inlineNotes, patchNotesFile);
			publication = generationStore.publishRestore(targetSeq, notes.text());
			consumePatchNotes(notes);
			PackDocument document = new PackDocument(
					publication.manifest(), publication.entry().contentToken(), publication.entry().policySha1(),
					publication.entry().createdAt(), publication.ledger(), "");
			return new Reverted(document, targetSeq, List.of(), publication.hostingPaths());
		} catch (Exception e) {
			if (publication == null) throw e;
			LOGGER.error("Modpack revert committed, but post-publication cleanup was incomplete", e);
			return new Reverted(
					currentDocument(publication), targetSeq,
					List.of("Revert published, but post-publication cleanup was incomplete"),
					publication.hostingPaths());
		}
	}

	public List<JournalEntry> technicalHistory(int limit) throws IOException {
		return generationStore.history(limit);
	}

	/** The versions a revert can still restore. */
	public Set<Long> restorableVersions() throws IOException {
		return generationStore.restorableVersions();
	}

	/** The revert preview: the target entry and exactly the changes a revert would publish. */
	public GenerationStore.RevertPreview revertPreview(long targetSeq) throws IOException {
		return generationStore.revertPreview(targetSeq);
	}

	public ReplaceNotesResult replaceNotes(String inlineNotes) {
		return replaceNotes(inlineNotes, null);
	}

	/** Replaces the notes only while {@code expectedToken} is the current content; null replaces whatever is current. */
	ReplaceNotesResult replaceNotes(String inlineNotes, String expectedToken) {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		return under(
				OperationLocks.Operation.PUBLICATION, "Failed to replace patch notes",
				lease -> changedSince(expectedToken) ? new Rejected(new Refusal(GUARD_MISMATCH, null))
						: bindHosting(replaceNotesLocked(inlineNotes), serverConfig),
				e -> new Rejected(new Refusal(Throwables.detail(e), e)));
	}

	private ReplaceNotesResult replaceNotesLocked(String inlineNotes) throws Exception {
		GenerationStore.Current current = generationStore.loadCurrent().orElse(null);
		if (current == null) {
			return new Rejected(
					new Refusal(
							"No modpack has been published yet. Run /automodpack generate, or leave generate-modpack-on-start enabled to publish one at startup.",
							null));
		}
		GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve(inlineNotes, patchNotesFile);
		if (notes.text().isBlank()) return new Rejected(new Refusal("Patch notes are empty", null));
		JournalEntry entry = generationStore.replaceHeadNotes(notes.text());
		consumePatchNotes(notes);
		return new NotesReplaced(entry, currentDocument(current), List.of(), generationStore.hosting());
	}

	public HttpExporter.Result exportHttp(Path targetDirectory, boolean includeAll) throws IOException {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.SCAN)) {
			return httpExporter.export(targetDirectory, includeAll, serverConfig, generationStore.hosting());
		} catch (OperationLocks.BusyException busy) {
			return new HttpExporter.Result.Refused(new Refusal(OperationLocks.BUSY, busy));
		}
	}

	/**
	 * Exports the published pack for other launchers into {@code gameDirectory}'s exports folder: the groups a player
	 * gets by default on any system, since their formats have neither groups nor platforms. {@code includeAll} embeds
	 * the files a platform would serve.
	 */
	public PacksResult exportPacks(Path gameDirectory, boolean includeAll) {
		return under(OperationLocks.Operation.SCAN, "Failed to export the modpack", lease -> {
			GenerationHosting hosting = generationStore.hosting();
			GroupManifest manifest = hosting.catalogue().manifest();
			ModpackJsons.ModpackContentFields target = SelectedModpackTarget.composeDefault(manifest, null);
			target.contentToken = hosting.catalogue().contentToken();
			String name = present(manifest.modpackName()) ? manifest.modpackName() : manifest.modpackId();
			LauncherPacks packs = LauncherPacks.write(
					gameDirectory, LauncherArchive.fileName(name, manifest.modpackId()), name, target, hosting::get,
					includeAll ? PlatformSourceLookup.none() : platformSourceLookup);
			List<String> leftOut = manifest.groups()
					.keySet()
					.stream()
					.filter(group -> !target.selectedGroups.contains(group))
					.toList();
			return new PacksExported(packs, leftOut);
		}, e -> new Rejected(new Refusal(Throwables.detail(e), e)));
	}

	PlatformSourceLookup platforms() {
		return platformSourceLookup;
	}

	/** The changes with the Modrinth and CurseForge pages this host already knows. */
	ChangeSet withKnownPages(ChangeSet changes) {
		return PlatformReferences.withCachedReferences(changes, Identity.of(dataLayout.root()).platforms);
	}

	public GenerationStore.StorageReport storageReport() throws IOException {
		return generationStore.measureStorage();
	}

	/** Deletes the files only versions older than the newest {@code keep} serve, or measures what that would delete. */
	public GenerationStore.CollectionSummary collectOldVersions(int keep, boolean preview) throws IOException {
		return collectOldVersions(keep, preview, null);
	}

	/** Collects only while {@code expectedToken} is the current content; null collects behind whatever is current. */
	GenerationStore.CollectionSummary collectOldVersions(int keep, boolean preview, String expectedToken)
			throws IOException {
		RetentionPolicy policy = RetentionPolicy.newest(keep);
		try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.PUBLICATION)) {
			if (changedSince(expectedToken)) throw new IOException(GUARD_MISMATCH);
			return preview ? generationStore.previewCollect(policy) : generationStore.collect(policy);
		} catch (OperationLocks.BusyException busy) {
			throw new IOException(OperationLocks.BUSY, busy);
		}
	}

	/** Prunes old versions behind a commit, still inside its lease; a failure costs disk space, never the commit. */
	private <R> R pruned(R result) {
		if (!(result instanceof CommittedOutcome)) return result;
		try {
			GenerationStore.CollectionSummary summary = generationStore.prune();
			if (summary.deletedObjects() > 0) {
				LOGGER.info(
						"Deleted the files of {} old pack versions and freed {}; auto-prune-storage and auto-prune-days in server.toml control this",
						summary.lostVersions(), ByteFormat.formatSize(summary.deletedBytes()));
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Could not delete the files of old pack versions; the next publish tries again", e);
		}
		return result;
	}

	private PublishResult publishInternal(String expectedGuardToken, String inlineNotes) {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		PublishResult result = null;
		for (int attempt = 1; attempt <= SOURCE_CHANGE_ATTEMPTS; attempt++) {
			result = under(
					OperationLocks.Operation.PUBLICATION, "Failed to publish modpack generation",
					lease -> pruned(
							bindHosting(publishLocked(serverConfig, expectedGuardToken, inlineNotes), serverConfig)),
					e -> new Rejected(new Refusal(Throwables.detail(e), e)));
			// Mods write their configs while the server starts; a file caught mid-write settles quickly.
			SourceChangedException changed = result instanceof Rejected rejected ? sourceChange(rejected.cause())
					: null;
			if (changed == null || attempt == SOURCE_CHANGE_ATTEMPTS) break;
			LOGGER.warn("{}; scanning again", changed.getMessage());
			try {
				Thread.sleep(250L * attempt);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		if (result instanceof PublishResult.NothingToPublish nothing) packAbsence = nothing.absence();
		return result;
	}

	private static SourceChangedException sourceChange(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof SourceChangedException changed) return changed;
		}
		return null;
	}

	private void checkpointIdentity() {
		try {
			Identity.of(dataLayout.root()).checkpoint();
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Could not checkpoint the host file identity cache; the next start rehashes", e);
		}
	}

	private PublishResult publishLocked(
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig,
			String expectedGuardToken,
			String inlineNotes) throws Exception {
		GenerationStore.Publication publication = null;
		CandidateState committedState = null;
		dropStagingLeftovers();
		try {
			GenerationStore.Current current = generationStore.loadCurrent().orElse(null);
			boolean first = expectedGuardToken != null && expectedGuardToken.startsWith(FIRST_VERSION);
			if (first && current != null) return new Rejected(new Refusal(GUARD_MISMATCH, null));
			if (expectedGuardToken != null && !first && current == null) {
				return new Rejected(
						new Refusal("A state guard is unavailable before the root generation is published", null));
			}
			FileCache fileCache = Identity.of(dataLayout.root()).files;
			try (ModpackCandidate candidate = buildCandidate(serverConfig, current, true, fileCache)) {
				warnUnusableSelectedGroups(candidate.manifest());
				PackAbsence absence = refuse(candidate);
				if (absence != null) return new PublishResult.NothingToPublish(absence);
				GenerationDiff diff = GenerationDiff
						.between(current == null ? null : current.manifest(), candidate.manifest());
				String token = ContentTree.tokenOf(candidate.manifest());
				CandidateState candidateState = candidateState(
						current, candidate, token, diff, checkGroups(candidate, serverConfig), Optional.empty());
				logProblems(candidateState.boot());
				if (expectedGuardToken != null && !expectedGuardToken.equals(candidateState.reviewGuard())) {
					return new Rejected(new Refusal(GUARD_MISMATCH, null));
				}

				GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve(inlineNotes, patchNotesFile);
				publication = generationStore.publish(candidate, notes.text(), fileCache);
				if (current != null && publication.entry().seq() == current.seq()) {
					return new NoChanges(
							candidateState.withoutPatchNotesSource(), currentDocument(publication), List.of(),
							publication.hostingPaths());
				}

				candidateState = candidateState.withPatchNotesSource(notes.source());
				committedState = candidateState;
				consumePatchNotes(notes);
				return new Published(
						candidateState, currentDocument(publication), List.of(), publication.hostingPaths());
			}
		} catch (Exception e) {
			if (publication == null || committedState == null) throw e;
			LOGGER.error("Modpack publication committed, but candidate staging cleanup was incomplete", e);
			return new Published(
					committedState, currentDocument(publication),
					List.of("Publication committed, but candidate staging cleanup was incomplete"),
					publication.hostingPaths());
		}
	}

	/** A publish that was killed leaves its staged copies behind. This one holds the publication lock, so none are in use. */
	private void dropStagingLeftovers() {
		try {
			FileTrees.delete(stagingDirectory());
		} catch (IOException e) {
			LOGGER.warn("Could not delete the staged files an interrupted publish left in {}", stagingDirectory(), e);
		}
	}

	private Path stagingDirectory() {
		return generationRoot.resolve(SERVER_STAGING_DIR.getFileName());
	}

	public LoadResult loadLast() {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		return under(OperationLocks.Operation.SCAN, "Failed to load the current modpack generation", lease -> {
			GenerationStore.Current current = generationStore.loadPinned().orElse(null);
			if (current == null) {
				PackAbsence absence = new PackAbsence(
						Kind.NEVER_PUBLISHED,
						"No modpack has been published yet. Run /automodpack generate, or leave generate-modpack-on-start enabled to publish one at startup.");
				packAbsence = absence;
				return new LoadResult.NothingPublished(absence);
			}
			PackDocument document = currentDocument(current);
			warnUnusableSelectedGroups(document.manifest());
			LoadResult loaded = bindHosting(new Loaded(document, generationStore.hosting()), serverConfig);
			// The bind clears the absence; the loaded generation's own emptiness sets it right back when it serves nobody.
			packAbsence = absenceOf(document.manifest());
			return loaded;
		}, e -> new Rejected(new Refusal(Throwables.detail(e), e)));
	}

	public Optional<PackDocument> currentDocument() throws IOException {
		return generationStore.loadCurrent().map(this::currentDocument);
	}

	/**
	 * Why this server hosts no modpack, or null when it hosts one: the verdict of the last attempt, shared by boot, the
	 * handshake and the commands. Binding a commit clears it; a rejected attempt leaves the previous verdict standing.
	 */
	public PackAbsence packAbsence() {
		return packAbsence;
	}

	private PackDocument currentDocument(GenerationStore.Current current) {
		return new PackDocument(
				current.manifest(), current.contentToken(), current.policySha1(), current.createdAt(), current.ledger(),
				"");
	}

	private PackDocument currentDocument(GenerationStore.Publication publication) {
		return new PackDocument(
				publication.manifest(), publication.entry().contentToken(), publication.entry().policySha1(),
				publication.entry().createdAt(), publication.ledger(), "");
	}

	private CandidateState candidateState(
			GenerationStore.Current current,
			ModpackCandidate candidate,
			String token,
			GenerationDiff diff,
			BootReport boot,
			Optional<GenerationPatchNotes.Source> source) {
		return new CandidateState(
				Optional.ofNullable(current).map(this::currentDocument), token,
				GenerationStore.policySha1(candidate.manifest()), diff, CandidateSummary.from(candidate), boot, source);
	}

	private static boolean present(String value) {
		return value != null && !value.isBlank();
	}

	private ModpackCandidate buildCandidate(
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig,
			GenerationStore.Current previous,
			boolean materializeMissingObjects) throws IOException, CandidateBuildException {
		return buildCandidate(serverConfig, previous, materializeMissingObjects, Identity.of(dataLayout.root()).files);
	}

	private ModpackCandidate buildCandidate(
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig,
			GenerationStore.Current previous,
			boolean materializeMissingObjects,
			FileCache fileCache) throws IOException, CandidateBuildException {
		validateConfiguration(serverConfig);
		prepareDirectories(serverConfig);
		warnUndeclaredGroupFolders(serverConfig);
		String modpackId = previous == null ? ModpackId.generate()
				: ModpackId.requireValid(previous.manifest().modpackId());
		// Unadvertised versions leave the manifest fields empty, so clients see a files-only pack instead of a
		// pack whose versions they must switch to.
		Environment environment = Environment.current();
		// A loaderless standalone host has no game to advertise; a loader that cannot name its own version still can.
		boolean advertiseVersions = serverConfig.advertiseVersionsToSync && present(environment.loader())
				&& present(environment.mcVersion());
		ModpackCandidateScanner.Request request = new ModpackCandidateScanner.Request(
				modpackId, serverConfig.modpack.name, environment.modVersion(),
				advertiseVersions ? environment.loader() : null, advertiseVersions ? environment.loaderVersion() : null,
				advertiseVersions ? environment.mcVersion() : null, serverRoot, groupRoot, serverConfig.modpack,
				stagingDirectory(), creationExecutor, generationStore.objectRoot(), fileCache,
				Identity.of(dataLayout.root()).mods, materializeMissingObjects, ownedElsewhere.read());
		ModpackCandidate candidate = candidateScan.scan(request);
		for (var entry : candidate.manifest().groups().entrySet()) {
			if (entry.getValue().files().isEmpty()) {
				String groupId = entry.getKey();
				LOGGER.warn(
						"Group '{}' has no files (host-modpack/{}/ is empty and no from-server rules matched). Add files to host-modpack/{}/ or remove [groups.{}] from server.toml to delete it.",
						groupId, groupId, groupId, groupId);
			}
		}
		for (ExcludedCandidate exclusion : candidate.exclusions()) {
			LOGGER.info(
					"Excluded from the modpack: {}/{} - {} ({})", exclusion.source().groupId(),
					exclusion.source().logicalPath(), exclusion.reason().name().toLowerCase(Locale.ROOT),
					exclusion.message());
		}
		checkpointIdentity();
		return candidate;
	}

	/** Checks which group choices this candidate would let a player make that do not start the game; it only ever warns. */
	private BootReport checkGroups(ModpackCandidate candidate, ServerConfigJsons.ServerConfigFieldsV3 serverConfig) {
		Environment environment = Environment.current();
		VersionRules versions = versionRules.get();
		if (versions == null || !present(environment.loader())) {
			if (!groupCheckSkipLogged.getAndSet(true)) {
				LOGGER.info("No mod loader runs here, so the pack is not checked for mods that stop the game");
			}
			return BootReport.CLEAN;
		}
		try {
			boolean advertised = serverConfig.advertiseVersionsToSync;
			Identity identity = Identity.of(dataLayout.root());
			JarFacts ownJar = environment.thisModJar() == null ? null
					: identity.mods.inspect(environment.thisModJar(), identity.files);
			BootRules rules = new BootRules(
					environment.loader(), versions, advertised ? environment.mcVersion() : null,
					advertised ? environment.loaderVersion() : null, ownJar);
			Path overrides = rules.overrideFile() == null ? null : serverRoot.resolve(rules.overrideFile());
			return GroupBootCheck.run(
					candidate.manifest(), candidate.shippedMods(), rules,
					overrides == null || !Files.isRegularFile(overrides) ? null : Files.readAllBytes(overrides));
		} catch (IOException | RuntimeException e) {
			LOGGER.error("Could not check the pack for mods that stop the game", e);
			return new BootReport(
					List.of(
							new BootReport.Problem(
									"Could not check the pack for mods that stop the game:",
									List.of(Throwables.detail(e)), false)));
		}
	}

	private static void logProblems(BootReport report) {
		for (BootReport.Problem problem : report.problems()) {
			String text = problem.headline() + "\n  " + String.join("\n  ", problem.lines());
			if (problem.byDefault()) LOGGER.error(text);
			else LOGGER.warn(text);
		}
	}

	/**
	 * Why this candidate must never be published, or null when it may. Scanning whatever is on disk is the scanner's
	 * whole job and a zero-file manifest is a truthful answer to it; refusing to publish one is a separate policy, and
	 * it lives here so a caller that only wants to look at the candidate is never refused one.
	 */
	private static PackAbsence refuse(ModpackCandidate candidate) {
		GroupManifest manifest = candidate.manifest();
		if (manifest.groups().values().stream().allMatch(group -> group.files().isEmpty())) {
			return candidate.exclusions().isEmpty() ? new PackAbsence(
					Kind.NOTHING_FOUND,
					"Nothing to sync: the scan found no publishable file for any of the " + manifest.groups().size()
							+ " configured groups (" + String.join(", ", manifest.groups().keySet())
							+ "). Install mods on the server, or check the from-server rules and the group directories under host-modpack/.")
					: new PackAbsence(
							Kind.ALL_EXCLUDED, "Nothing to sync: all " + candidate.exclusions().size()
									+ " files the scan found were excluded from the modpack. Check the exclude rules; the AutoModpack jar and server-side-only mods are never published.");
		}
		return absenceOf(manifest);
	}

	/**
	 * Why a generation would hand no default client any file, or null when it serves one. The selection story is the
	 * same for a refused publication and a loaded journal, so both verdicts come from here: the flags decide who
	 * receives the pack, and only the files decide whether that reception is empty - an empty group holding the flags
	 * satisfies nobody.
	 */
	public static PackAbsence absenceOf(GroupManifest manifest) {
		if (manifest.groups().values().stream().allMatch(group -> group.files().isEmpty())) {
			return new PackAbsence(
					Kind.NOTHING_FOUND,
					"Nothing to sync: the published generation holds no files for any of the "
							+ manifest.groups().size() + " configured groups ("
							+ String.join(", ", manifest.groups().keySet()) + ").");
		}
		Set<String> defaultActive = defaultSelectedGroups(manifest);
		boolean anyDefaultHasFiles = defaultActive.stream()
				.anyMatch(id -> !manifest.groups().get(id).files().isEmpty());
		if (!anyDefaultHasFiles) {
			return new PackAbsence(
					Kind.NOTHING_SELECTED, "Nothing to sync: the modpack holds " + fileCount(manifest)
							+ " files, but no group selected by default carries any of them. Mark a group that carries files REQUIRED or RECOMMENDED.");
		}
		return null;
	}

	private static Set<String> defaultSelectedGroups(GroupManifest manifest) {
		Set<String> active = new HashSet<>();
		for (ClientPlatform platform : manifest.coveredPlatforms()) {
			try {
				active.addAll(SelectedModpackTarget.resolveDefault(manifest, platform).selectedGroups());
			} catch (SelectionResolutionException invalidDefaults) {
				LOGGER.warn(
						"Default group selection is invalid on {}; it contributes nothing to the absence check: {}",
						platform.id(), invalidDefaults.errors());
			}
		}
		return active;
	}

	private static void warnUnusableSelectedGroups(GroupManifest manifest) {
		Set<String> reachableFromSelectable = new HashSet<>();
		for (var entry : manifest.groups().entrySet()) {
			if (entry.getValue().selection().automatic()) continue;
			reachableFromSelectable.addAll(manifest.activationClosure(entry.getKey()));
		}
		for (var entry : manifest.groups().entrySet()) {
			GroupManifest.Group group = entry.getValue();
			if (group.selection().automatic() && !reachableFromSelectable.contains(entry.getKey())) {
				LOGGER.warn(
						"Group '{}' is AUTOMATIC but no other group requires it; it will never be installed",
						entry.getKey());
			} else if (group.arrivesSelected() && group.files().isEmpty()) {
				LOGGER.warn(
						"Group '{}' is {} but carries no files; a default client receives nothing through it",
						entry.getKey(), group.selection().name().toLowerCase(Locale.ROOT));
			}
		}
	}

	private static int fileCount(GroupManifest manifest) {
		return manifest.groups().values().stream().mapToInt(group -> group.files().size()).sum();
	}

	@FunctionalInterface
	private interface OperationBody<R> {
		R run(OperationLocks.Lease lease) throws Exception;
	}

	private <R> R under(
			OperationLocks.Operation operation,
			String failureLog,
			OperationBody<R> body,
			Function<Exception, R> rejected) {
		try (OperationLocks.Lease lease = locks.acquire(operation)) {
			return body.run(lease);
		} catch (OperationLocks.BusyException busy) {
			return rejected.apply(busy);
		} catch (Exception e) {
			LOGGER.error(failureLog, e);
			return rejected.apply(e);
		}
	}

	/**
	 * Binds the committed generation inside the caller's lease. A failed swap is reported on the commit, never as a
	 * rejection of durable state; binding also clears the pack absence.
	 */
	private <R> R bindHosting(R result, ServerConfigJsons.ServerConfigFieldsV3 serverConfig) {
		if (!(result instanceof CommittedOutcome committed)) return result;
		packAbsence = null;
		R bound = result;
		try {
			bind(committed.hosting(), serverConfig, false);
		} catch (Exception e) {
			LOGGER.error("The generation committed, but the hosting swap failed", e);
			@SuppressWarnings("unchecked")
			R failed = (R) committed.withHostingFailure(e);
			bound = failed;
		}
		autoExportHttp(committed.hosting(), serverConfig);
		return bound;
	}

	/**
	 * Binds what {@code fallback-downloads} lets this host serve, and returns how many files wait for a platform to
	 * answer. A pack it cannot offer whole never replaces another one, unless {@code force} says the admin asked for it.
	 */
	private int bind(GenerationHosting hosting, ServerConfigJsons.ServerConfigFieldsV3 serverConfig, boolean force)
			throws Exception {
		FallbackPolicy policy = fallbackPolicy(hosting, serverConfig);
		boolean waiting = !policy.unverified().isEmpty();
		if (waiting) schedulePlatformRecheck();
		if (policy.problem() != null) {
			String retry = waiting ? ". The host checks again every " + PLATFORM_RECHECK_SECONDS + " seconds" : "";
			boolean replaces = boundToken != null && !boundToken.equals(hosting.catalogue().contentToken());
			if (replaces && !force) {
				throw new RefusedPackException("Players keep the previous pack: " + policy.problem() + retry);
			}
			LOGGER.error("Players will miss files of this pack: {}{}", policy.problem(), retry);
		}
		hostingBinder.bind(hosting.withoutObjects(policy.withheld()));
		boundToken = hosting.catalogue() == null ? "" : hosting.catalogue().contentToken();
		return policy.unverified().size();
	}

	private static final class RefusedPackException extends IOException {
		private RefusedPackException(String message) {
			super(message);
		}
	}

	private FallbackPolicy fallbackPolicy(
			GenerationHosting hosting,
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig) throws IOException {
		if (serverConfig == null || serverConfig.fallbackDownloads) return FallbackPolicy.SERVE_ALL;
		return FallbackPolicy.resolve(hosting, platformSourceLookup);
	}

	/**
	 * Binds the published generation again under the current config, so a host restart applies a changed
	 * {@code fallback-downloads}; returns how many files stay withheld until the platforms answer.
	 */
	public int rebind() throws IOException {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.SCAN)) {
			if (generationStore.loadCurrent().isEmpty()) return 0;
			return bind(generationStore.hosting(), serverConfig, true);
		} catch (OperationLocks.BusyException busy) {
			throw new IOException(OperationLocks.BUSY, busy);
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Could not swap the hosted modpack", e);
		}
	}

	private void schedulePlatformRecheck() {
		if (!platformRecheckPending.compareAndSet(false, true)) return;
		CompletableFuture.delayedExecutor(PLATFORM_RECHECK_SECONDS, TimeUnit.SECONDS, creationExecutor)
				.execute(this::recheckPlatforms);
	}

	/** Serves the published generation in full once the platforms answer; the round trip runs before the lease, so an outage never blocks a publish. */
	void recheckPlatforms() {
		platformRecheckPending.set(false);
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		try {
			if (!fallbackPolicy(generationStore.hosting(), serverConfig).unverified().isEmpty()) {
				schedulePlatformRecheck();
				return;
			}
			try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.SCAN)) {
				if (creationExecutor.isShutdown()) return;
				GenerationHosting hosting = generationStore.hosting();
				bind(hosting, serverConfig, false);
				LOGGER.info("The platforms answer again; this host now serves the published modpack");
				autoExportHttp(hosting, serverConfig);
			}
		} catch (RefusedPackException e) {
			LOGGER.error(e.getMessage());
		} catch (Exception e) {
			LOGGER.warn("Could not check the platform files again; trying later", e);
			schedulePlatformRecheck();
		}
	}

	/** Copies the committed snapshot to the static mirror; failures are logged, never fail the publication. */
	private void autoExportHttp(GenerationHosting hosting, ServerConfigJsons.ServerConfigFieldsV3 serverConfig) {
		String directory = serverConfig == null || serverConfig.exportHttpDirectory == null ? ""
				: serverConfig.exportHttpDirectory.trim();
		if (directory.isEmpty()) return;
		try {
			HttpExporter.Result result = httpExporter.export(Path.of(directory), false, serverConfig, hosting);
			if (result instanceof HttpExporter.Result.Exported exported) {
				LOGGER.info(exported.receipt(directory));
			} else if (result instanceof HttpExporter.Result.Refused refused) {
				LOGGER.warn(
						"Refused to export the HTTP contract tree to {}: {}", directory, refused.refusal().detail());
			}
		} catch (Exception e) {
			LOGGER.error("Failed to export the HTTP contract tree to {}", directory, e);
		}
	}

	private void consumePatchNotes(GenerationPatchNotes.Resolution notes) {
		String warning = notes.consumeIfUnchanged();
		if (!warning.isEmpty()) LOGGER.warn("Patch notes cleanup: {}", warning);
		try {
			GenerationPatchNotes.ensurePresent(patchNotesFile);
		} catch (IOException e) {
			LOGGER.warn("Patch notes file could not be kept present", e);
		}
	}

	private void validateConfiguration(ServerConfigJsons.ServerConfigFieldsV3 serverConfig)
			throws CandidateBuildException {
		if (serverConfig == null) throw new CandidateBuildException("Server configuration is missing");
		ModpackCandidateScanner.validateDeclarations(serverConfig.modpack);
	}

	private void prepareDirectories(ServerConfigJsons.ServerConfigFieldsV3 serverConfig)
			throws IOException, CandidateBuildException {
		Map<String, Path> groupDirectories = new TreeMap<>();
		for (String groupId : serverConfig.modpack.groups.keySet()) {
			Path groupDirectory = groupRoot.resolve(groupId).normalize();
			if (!groupDirectory.startsWith(groupRoot)) {
				throw new CandidateBuildException("Group directory escapes host-modpack: " + groupId);
			}
			if (groupDirectory.startsWith(generationRoot) || generationRoot.startsWith(groupDirectory)) {
				throw new CandidateBuildException("Group directory overlaps managed generation store: " + groupId);
			}
			groupDirectories.put(groupId, groupDirectory);
		}
		Files.createDirectories(groupRoot);
		GenerationPatchNotes.ensurePresent(patchNotesFile);
		for (Path groupDirectory : groupDirectories.values()) Files.createDirectories(groupDirectory);
		Path main = groupDirectories.get("main");
		if (main == null) return;
		for (String root : List.of(
				ModpackPathPolicy.MODS_ROOT, ModpackPathPolicy.CONFIG_ROOT, ModpackPathPolicy.SHADERPACKS_ROOT,
				ModpackPathPolicy.RESOURCEPACKS_ROOT)) {
			Files.createDirectories(main.resolve(root));
		}
	}

	private void warnUndeclaredGroupFolders(ServerConfigJsons.ServerConfigFieldsV3 serverConfig) {
		if (!Files.isDirectory(groupRoot)) return;
		try (Stream<Path> children = Files.list(groupRoot)) {
			for (Path child : children.toList()) {
				if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) continue;
				String folder = child.getFileName().toString();
				if (serverConfig.modpack.groups.containsKey(folder)) continue;
				if (!FileTrees.containsNoFiles(child)) {
					LOGGER.warn(
							"Folder '{}' under host-modpack/ has files but is not declared in server.toml; run '/automodpack groups import {}' or add [groups.{}] to include it",
							folder, folder, folder);
				}
			}
		} catch (IOException e) {
			LOGGER.warn("Failed to check for undeclared group folders under {}", groupRoot, e);
		}
	}

	public boolean isGenerating() {
		return locks.isPublishing();
	}

	public void stop() {
		creationExecutor.shutdown();
	}

	public record CandidateSummary(int files, List<ExcludedCandidate> excluded) {
		public CandidateSummary {
			if (files < 0) throw new IllegalArgumentException("Negative generation summary count");
			excluded = List.copyOf(excluded);
		}

		public int exclusions() {
			return excluded.size();
		}

		static CandidateSummary from(ModpackCandidate candidate) {
			return new CandidateSummary(fileCount(candidate.manifest()), candidate.exclusions());
		}
	}

	/**
	 * A scanned candidate. {@code contentToken} names its files alone and is what history and reverts record;
	 * {@code guardToken} names everything it would publish, so a guarded publication catches group and editable edits too.
	 */
	public record CandidateState(
			Optional<PackDocument> parent,
			String contentToken,
			String guardToken,
			GenerationDiff diff,
			CandidateSummary summary,
			BootReport boot,
			Optional<GenerationPatchNotes.Source> patchNotesSource) {
		public CandidateState {
			if (!HashUtils.isCanonicalSha1(contentToken)) {
				throw new IllegalArgumentException("Invalid candidate content token");
			}
			if (!HashUtils.isCanonicalSha1(guardToken)) {
				throw new IllegalArgumentException("Invalid candidate guard token");
			}
		}

		/** The guard for a player who reviews before publishing: it exists for the first version too. */
		String reviewGuard() {
			return parent.isPresent() ? guardToken : FIRST_VERSION + contentToken;
		}

		CandidateState withPatchNotesSource(GenerationPatchNotes.Source source) {
			return new CandidateState(parent, contentToken, guardToken, diff, summary, boot, Optional.of(source));
		}

		CandidateState withoutPatchNotesSource() {
			return new CandidateState(parent, contentToken, guardToken, diff, summary, boot, Optional.empty());
		}
	}

	/** The refusal every outcome shares; each result family stays a separate sealed type so a publication result cannot pass for a preview. */
	public record Rejected(Refusal refusal)
			implements PreviewResult, RevertResult, PublishResult, LoadResult, ReplaceNotesResult, PacksResult {
		public String detail() {
			return refusal.detail();
		}

		public Throwable cause() {
			return refusal.cause();
		}
	}

	/**
	 * An outcome that committed a generation: the host must serve its hosting view, and a failed live swap of that view
	 * is reported on the commit itself instead of failing the durable commit.
	 */
	public interface CommittedOutcome {

		GenerationHosting hosting();

		Throwable hostingSwapFailure();

		default Optional<Throwable> hostingFailure() {
			return Optional.ofNullable(hostingSwapFailure());
		}

		/** The same commit carrying its failed hosting swap; the swap failure never changes what was committed. */
		CommittedOutcome withHostingFailure(Throwable failure);
	}

	public sealed interface PreviewResult permits PreviewReady, Rejected {}

	/** A ready preview carrying the absence that would refuse its publication; an unpublishable candidate previews truthfully. */
	public record PreviewReady(CandidateState state, Optional<PackAbsence> absence) implements PreviewResult {
		public PreviewReady {
			if (state.patchNotesSource().isEmpty()) {
				throw new IllegalArgumentException("Preview result requires a resolved patch-note source");
			}
		}
	}

	public sealed interface RevertResult permits Reverted, Rejected {}

	public record Reverted(
			PackDocument current,
			long targetSeq,
			List<String> warnings,
			GenerationHosting hosting,
			Throwable hostingSwapFailure) implements RevertResult, CommittedOutcome {
		public Reverted {
			if (targetSeq < 1) throw new IllegalArgumentException("Invalid rollback target sequence");
			warnings = warnings == null ? List.of() : List.copyOf(warnings);
		}

		public Reverted(PackDocument current, long targetSeq, List<String> warnings, GenerationHosting hosting) {
			this(current, targetSeq, warnings, hosting, null);
		}

		@Override
		public Reverted withHostingFailure(Throwable failure) {
			return new Reverted(current, targetSeq, warnings, hosting, failure);
		}
	}

	public sealed interface PublishResult permits Published, NoChanges, PublishResult.NothingToPublish, Rejected {

		/** A truthful scan that must not be published; a state, not a failure, so boot logs it and keeps running. */
		record NothingToPublish(PackAbsence absence) implements PublishResult {}
	}

	public record Published(
			CandidateState state,
			PackDocument current,
			List<String> warnings,
			GenerationHosting hosting,
			Throwable hostingSwapFailure) implements PublishResult, CommittedOutcome {
		public Published {
			warnings = warnings == null ? List.of() : List.copyOf(warnings);
			if (!current.contentToken().equals(state.contentToken())) {
				throw new IllegalArgumentException("Published generation content does not match the candidate");
			}
			if (state.patchNotesSource().isEmpty()) {
				throw new IllegalArgumentException("Published generation requires a resolved patch-note source");
			}
		}

		public Published(CandidateState state, PackDocument current, List<String> warnings, GenerationHosting hosting) {
			this(state, current, warnings, hosting, null);
		}

		@Override
		public Published withHostingFailure(Throwable failure) {
			return new Published(state, current, warnings, hosting, failure);
		}
	}

	public record NoChanges(
			CandidateState state,
			PackDocument current,
			List<String> warnings,
			GenerationHosting hosting,
			Throwable hostingSwapFailure) implements PublishResult, CommittedOutcome {
		public NoChanges {
			warnings = warnings == null ? List.of() : List.copyOf(warnings);
			if (!current.contentToken().equals(state.contentToken())) {
				throw new IllegalArgumentException("Current generation content does not match the unchanged candidate");
			}
			if (state.patchNotesSource().isPresent()) {
				throw new IllegalArgumentException("No-change result cannot resolve patch notes");
			}
		}

		public NoChanges(CandidateState state, PackDocument current, List<String> warnings, GenerationHosting hosting) {
			this(state, current, warnings, hosting, null);
		}

		@Override
		public NoChanges withHostingFailure(Throwable failure) {
			return new NoChanges(state, current, warnings, hosting, failure);
		}
	}

	public sealed interface LoadResult permits Loaded, LoadResult.NothingPublished, Rejected {

		/** No generation was ever published, which is the same state a refused publication leaves behind. */
		record NothingPublished(PackAbsence absence) implements LoadResult {}
	}

	public record Loaded(PackDocument current, GenerationHosting hosting, Throwable hostingSwapFailure)
			implements LoadResult, CommittedOutcome {
		public Loaded {
		}

		public Loaded(PackDocument current, GenerationHosting hosting) {
			this(current, hosting, null);
		}

		@Override
		public Loaded withHostingFailure(Throwable failure) {
			return new Loaded(current, hosting, failure);
		}
	}

	public sealed interface PacksResult permits PacksExported, Rejected {}

	/** The written packs and the ids of the groups that are not in them. */
	public record PacksExported(LauncherPacks packs, List<String> leftOutGroups) implements PacksResult {}

	public sealed interface ReplaceNotesResult permits NotesReplaced, Rejected {}

	public record NotesReplaced(
			JournalEntry entry,
			PackDocument current,
			List<String> warnings,
			GenerationHosting hosting,
			Throwable hostingSwapFailure) implements ReplaceNotesResult, CommittedOutcome {
		public NotesReplaced {
			warnings = warnings == null ? List.of() : List.copyOf(warnings);
			if (entry.notes().isBlank()) throw new IllegalArgumentException("Replaced patch notes are empty");
		}

		public NotesReplaced(JournalEntry entry, PackDocument current, List<String> warnings,
				GenerationHosting hosting) {
			this(entry, current, warnings, hosting, null);
		}

		@Override
		public NotesReplaced withHostingFailure(Throwable failure) {
			return new NotesReplaced(entry, current, warnings, hosting, failure);
		}
	}
}
