package pl.skidam.automodpack_core.host;

import static pl.skidam.automodpack_core.storage.StoragePaths.HOST_MODPACK_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.PATCH_NOTES_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.WAITING_MUSIC_FILE;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.GenerationDiff;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.export.LauncherArchive;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.host.PackOutcomes.CandidateState;
import pl.skidam.automodpack_core.host.PackOutcomes.CandidateSummary;
import pl.skidam.automodpack_core.host.PackOutcomes.Commit;
import pl.skidam.automodpack_core.host.PackOutcomes.CommittedOutcome;
import pl.skidam.automodpack_core.host.PackOutcomes.LoadResult;
import pl.skidam.automodpack_core.host.PackOutcomes.Loaded;
import pl.skidam.automodpack_core.host.PackOutcomes.NoChanges;
import pl.skidam.automodpack_core.host.PackOutcomes.NotesReplaced;
import pl.skidam.automodpack_core.host.PackOutcomes.PacksExported;
import pl.skidam.automodpack_core.host.PackOutcomes.PacksResult;
import pl.skidam.automodpack_core.host.PackOutcomes.PreviewReady;
import pl.skidam.automodpack_core.host.PackOutcomes.PreviewResult;
import pl.skidam.automodpack_core.host.PackOutcomes.PublishResult;
import pl.skidam.automodpack_core.host.PackOutcomes.Published;
import pl.skidam.automodpack_core.host.PackOutcomes.Rejected;
import pl.skidam.automodpack_core.host.PackOutcomes.ReplaceNotesResult;
import pl.skidam.automodpack_core.host.PackOutcomes.RevertResult;
import pl.skidam.automodpack_core.host.PackOutcomes.Reverted;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.VersionRules;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.PackAbsence.Kind;
import pl.skidam.automodpack_core.modpack.Refusal;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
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
import pl.skidam.automodpack_core.platforms.PlatformSideVerdicts;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Threads;

/** Builds, publishes, reverts, prunes and exports an instance's pack; one {@link OperationLocks} keeps those from overlapping. */
public class ModpackExecutor {
	private static final Logger LOGGER = LogManager.getLogger(ModpackExecutor.class);
	private static final int SOURCE_CHANGE_ATTEMPTS = 4;

	private final ThreadPoolExecutor creationExecutor;
	private final OperationLocks locks = new OperationLocks();
	/** The refusal of a guarded operation when the pack changed after its preview. */
	static final String GUARD_MISMATCH = "Fresh candidate content does not match the requested guard";

	private static final String NEVER_PUBLISHED = "No modpack has been published yet. Run /automodpack generate, or leave generate-modpack-on-start enabled to publish one at startup.";

	private final Path patchNotesFile;
	private final GenerationStore generationStore;
	private final DataRootResolver.Layout dataLayout;
	private final Supplier<ServerConfigJsons.ServerConfigFieldsV3> config;
	private final HttpExporter httpExporter;
	private final PlatformSourceLookup platformSourceLookup;
	private final CandidateBuilder candidates;
	private final HostedPack hosted;

	/**
	 * An instance's executor whose scans leave out every file {@code ownedElsewhere} owns, exporting under the host's
	 * {@code signingKeys} so a mirror carries the identity the host serves.
	 */
	public ModpackExecutor(Path gameDirectory, OwnedFiles ownedElsewhere, SigningKeyStore signingKeys) {
		this(gameDirectory, gameDirectory.resolve(HOST_MODPACK_DIR), gameDirectory.resolve(SERVER_DIR),
				productionDeps(
						gameDirectory, gameDirectory.resolve(SERVER_DIR), platformLookup(gameDirectory), ownedElsewhere,
						signingKeys));
	}

	private static PlatformSourceLookup platformLookup(Path gameDirectory) {
		Identity identity = Identity.of(DataRootResolver.resolve(gameDirectory).layout().root());
		return PlatformSourceLookup.resolving(identity.platforms, identity.sha512);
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
				new ModpackCandidateScanner(new PlatformSideVerdicts(identity.platforms))::scan, creationPool(),
				hosting -> {
					NettyServer runningHost = Hosting.serverOrNull();
					if (runningHost != null) runningHost.replacePaths(hosting);
				}, ServerConfigStore::installed, LoaderServices::versionRulesOrNull, platformSourceLookup,
				ownedElsewhere, signingKeys);
	}

	/** The scan's threads. They end between scans: a server publishes a few times a day and would hold two per core for nothing. */
	private static ThreadPoolExecutor creationPool() {
		int threads = Runtime.getRuntime().availableProcessors() * 2;
		ThreadPoolExecutor pool = new ThreadPoolExecutor(
				threads, threads, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
				Threads.factory("AutoModpackCreation-%d", false));
		pool.allowCoreThreadTimeOut(true);
		return pool;
	}

	/** How much history the config keeps restorable; null keeps every version, which is also the answer before a config is loaded. */
	static RetentionPolicy retention(ServerConfigJsons.ServerConfigFieldsV3 config) {
		if (config == null || !config.autoPruneStorage) return null;
		return RetentionPolicy.newestOrRecent(
				RetentionPolicy.PACK_VERSIONS, Duration.ofDays(Math.max(0, config.autoPruneDays)), Instant.now());
	}

	public ModpackExecutor(Path serverRoot, Path groupRoot, Path generationRoot, Deps deps) {
		Path server = serverRoot.toAbsolutePath().normalize();
		Path groups = groupRoot.toAbsolutePath().normalize();
		this.patchNotesFile = groups.resolve(PATCH_NOTES_FILE).normalize();
		this.generationStore = Objects.requireNonNull(deps.generationStore());
		this.dataLayout = new DataRootResolver.Layout(this.generationStore.objectRoot().getParent());
		this.creationExecutor = Objects.requireNonNull(deps.creationExecutor());
		this.config = Objects.requireNonNull(deps.config());
		this.platformSourceLookup = Objects.requireNonNull(deps.platformSourceLookup());
		this.httpExporter = new HttpExporter(
				server, this.platformSourceLookup, Objects.requireNonNull(deps.signingKeys()));
		this.candidates = new CandidateBuilder(
				server, groups, generationRoot.toAbsolutePath().normalize(), patchNotesFile, dataLayout, deps);
		this.hosted = new HostedPack(deps, httpExporter, locks);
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
		return under(OperationLocks.Operation.SCAN, "Failed to preview modpack generation", () -> {
			GenerationStore.Current current = generationStore.loadCurrent().orElse(null);
			try (ModpackCandidate candidate = candidates
					.build(serverConfig, current, false, Identity.of(dataLayout.root()).files)) {
				PackAbsences.warnUnusableSelectedGroups(candidate.manifest());
				PackAbsence absence = PackAbsences.refuse(candidate);
				GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve(inlineNotes, patchNotesFile);
				return new PreviewReady(
						candidateState(current, candidate, serverConfig, Optional.of(notes.source())),
						Optional.ofNullable(absence));
			}
		}, Rejected::of);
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
			return Rejected.of("Guard token must be a canonical 40-character lowercase SHA-1");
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
			return Rejected.of("Rollback target must be a positive journal sequence");
		}
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		return under(OperationLocks.Operation.PUBLICATION, "Failed to publish modpack revert", () -> {
			if (changedSince(expectedToken)) return Rejected.of(GUARD_MISMATCH);
			try {
				return pruned(hosted.bindCommitted(revertLocked(targetSeq, inlineNotes), serverConfig));
			} catch (IllegalArgumentException e) {
				return new Rejected(
						new Refusal(e.getMessage() == null ? "Invalid rollback target" : e.getMessage(), e));
			}
		}, Rejected::of);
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
			return new Reverted(targetSeq, commit(publication));
		} catch (Exception e) {
			if (publication == null) throw e;
			LOGGER.error("Modpack revert committed, but post-publication cleanup was incomplete", e);
			return new Reverted(
					targetSeq, commit(publication, "Revert published, but post-publication cleanup was incomplete"));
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
				() -> changedSince(expectedToken) ? Rejected.of(GUARD_MISMATCH)
						: hosted.bindCommitted(replaceNotesLocked(inlineNotes), serverConfig),
				Rejected::of);
	}

	private ReplaceNotesResult replaceNotesLocked(String inlineNotes) throws Exception {
		GenerationStore.Current current = generationStore.loadCurrent().orElse(null);
		if (current == null) {
			return Rejected.of(NEVER_PUBLISHED);
		}
		GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve(inlineNotes, patchNotesFile);
		if (notes.text().isBlank()) return Rejected.of("Patch notes are empty");
		JournalEntry entry = generationStore.replaceHeadNotes(notes.text());
		consumePatchNotes(notes);
		return new NotesReplaced(entry, new Commit(currentDocument(current), generationStore.hosting()));
	}

	public HttpExporter.Result exportHttp(Path targetDirectory, boolean includeAll) throws IOException {
		return exportHttp(targetDirectory, null, includeAll);
	}

	public HttpExporter.Result exportHttp(Path targetDirectory, String documentsPathOverride, boolean includeAll)
			throws IOException {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.SCAN)) {
			return httpExporter.export(
					targetDirectory, documentsPathOverride, includeAll, serverConfig, generationStore.hosting());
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
		return under(OperationLocks.Operation.SCAN, "Failed to export the modpack", () -> {
			GenerationHosting hosting = generationStore.hosting();
			GroupManifest manifest = hosting.catalogue().manifest();
			ModpackJsons.ModpackContentFields target = SelectedModpackTarget.composeDefault(manifest, null);
			target.contentToken = hosting.catalogue().contentToken();
			String name = CandidateBuilder.present(manifest.modpackName()) ? manifest.modpackName()
					: manifest.modpackId();
			LauncherPacks packs = LauncherPacks.write(
					gameDirectory, LauncherArchive.fileName(name, manifest.modpackId()), name, target, hosting::get,
					includeAll ? PlatformSourceLookup.none() : platformSourceLookup);
			List<String> leftOut = manifest.groups()
					.keySet()
					.stream()
					.filter(group -> !target.selectedGroups.contains(group))
					.toList();
			return new PacksExported(packs, leftOut);
		}, Rejected::of);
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
					() -> pruned(
							hosted.bindCommitted(
									publishLocked(serverConfig, expectedGuardToken, inlineNotes), serverConfig)),
					Rejected::of);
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
		if (result instanceof PublishResult.NothingToPublish nothing) hosted.absent(nothing.absence());
		return result;
	}

	private static SourceChangedException sourceChange(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof SourceChangedException changed) return changed;
		}
		return null;
	}

	private PublishResult publishLocked(
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig,
			String expectedGuardToken,
			String inlineNotes) throws Exception {
		GenerationStore.Publication publication = null;
		CandidateState committedState = null;
		candidates.dropStagingLeftovers();
		try {
			GenerationStore.Current current = generationStore.loadCurrent().orElse(null);
			boolean first = expectedGuardToken != null && expectedGuardToken.startsWith(PackOutcomes.FIRST_VERSION);
			if (first && current != null) return Rejected.of(GUARD_MISMATCH);
			if (expectedGuardToken != null && !first && current == null) {
				return Rejected.of("A state guard is unavailable before the root generation is published");
			}
			FileCache fileCache = Identity.of(dataLayout.root()).files;
			try (ModpackCandidate candidate = candidates.build(serverConfig, current, true, fileCache)) {
				PackAbsences.warnUnusableSelectedGroups(candidate.manifest());
				PackAbsence absence = PackAbsences.refuse(candidate);
				if (absence != null) return new PublishResult.NothingToPublish(absence);
				CandidateState candidateState = candidateState(current, candidate, serverConfig, Optional.empty());
				logProblems(candidateState.boot());
				if (expectedGuardToken != null && !expectedGuardToken.equals(candidateState.reviewGuard())) {
					return Rejected.of(GUARD_MISMATCH);
				}

				GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve(inlineNotes, patchNotesFile);
				publication = generationStore.publish(candidate, notes.text(), fileCache);
				if (current != null && publication.entry().seq() == current.seq()) {
					return new NoChanges(candidateState, commit(publication));
				}

				candidateState = candidateState.withPatchNotesSource(notes.source());
				committedState = candidateState;
				consumePatchNotes(notes);
				return new Published(candidateState, commit(publication));
			}
		} catch (Exception e) {
			if (publication == null || committedState == null) throw e;
			LOGGER.error("Modpack publication committed, but candidate staging cleanup was incomplete", e);
			return new Published(
					committedState,
					commit(publication, "Publication committed, but candidate staging cleanup was incomplete"));
		}
	}

	public LoadResult loadLast() {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		return under(OperationLocks.Operation.SCAN, "Failed to load the current modpack generation", () -> {
			GenerationStore.Current current = generationStore.loadPinned().orElse(null);
			if (current == null) {
				PackAbsence absence = new PackAbsence(Kind.NEVER_PUBLISHED, NEVER_PUBLISHED);
				hosted.absent(absence);
				return new LoadResult.NothingPublished(absence);
			}
			PackDocument document = currentDocument(current);
			PackAbsences.warnUnusableSelectedGroups(document.manifest());
			LoadResult loaded = hosted
					.bindCommitted(new Loaded(new Commit(document, generationStore.hosting())), serverConfig);
			// The bind clears the absence; the loaded generation's own emptiness sets it right back when it serves nobody.
			hosted.absent(PackAbsences.absenceOf(document.manifest()));
			return loaded;
		}, Rejected::of);
	}

	public Optional<PackDocument> currentDocument() throws IOException {
		return generationStore.loadCurrent().map(this::currentDocument);
	}

	/**
	 * Why this server hosts no modpack, or null when it hosts one: the verdict of the last attempt, shared by boot, the
	 * handshake and the commands. Binding a commit clears it; a rejected attempt leaves the previous verdict standing.
	 */
	public PackAbsence packAbsence() {
		return hosted.absence();
	}

	private PackDocument currentDocument(GenerationStore.Current current) {
		return new PackDocument(
				current.manifest(), current.contentToken(), current.policySha1(), current.createdAt(), current.ledger(),
				"");
	}

	private static Commit commit(GenerationStore.Publication publication, String... warnings) {
		PackDocument document = new PackDocument(
				publication.manifest(), publication.entry().contentToken(), publication.entry().policySha1(),
				publication.entry().createdAt(), publication.ledger(), "");
		return new Commit(document, publication.hostingPaths(), warnings);
	}

	private CandidateState candidateState(
			GenerationStore.Current current,
			ModpackCandidate candidate,
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig,
			Optional<GenerationPatchNotes.Source> source) {
		GroupManifest manifest = candidate.manifest();
		return new CandidateState(
				Optional.ofNullable(current).map(this::currentDocument), ContentTree.tokenOf(manifest),
				GenerationStore.policySha1(manifest),
				GenerationDiff.between(current == null ? null : current.manifest(), manifest),
				CandidateSummary.from(candidate), candidates.checkGroups(candidate, serverConfig), source);
	}

	private static void logProblems(BootReport report) {
		for (BootReport.Problem problem : report.problems()) {
			String text = problem.headline() + "\n  " + String.join("\n  ", problem.lines());
			if (problem.byDefault()) LOGGER.error(text);
			else LOGGER.warn(text);
		}
	}

	private <R> R under(
			OperationLocks.Operation operation,
			String failureLog,
			Callable<R> body,
			Function<Exception, ? extends R> rejected) {
		try (OperationLocks.Lease lease = locks.acquire(operation)) {
			return body.call();
		} catch (OperationLocks.BusyException busy) {
			return rejected.apply(busy);
		} catch (Exception e) {
			LOGGER.error(failureLog, e);
			return rejected.apply(e);
		}
	}

	/**
	 * Binds the published generation again under the current config, so a host restart applies a changed
	 * {@code fallback-downloads}; returns how many files stay withheld until the platforms answer.
	 */
	public int rebind() throws IOException {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.SCAN)) {
			if (generationStore.loadCurrent().isEmpty()) return 0;
			return hosted.bind(generationStore.hosting(), serverConfig, true);
		} catch (OperationLocks.BusyException busy) {
			throw new IOException(OperationLocks.BUSY, busy);
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Could not swap the hosted modpack", e);
		}
	}

	/** Test seam: one recheck now instead of a minute from now. */
	void recheckPlatforms() {
		hosted.recheckPlatforms();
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

	public boolean isGenerating() {
		return locks.isPublishing();
	}

	public void stop() {
		creationExecutor.shutdown();
	}
}
