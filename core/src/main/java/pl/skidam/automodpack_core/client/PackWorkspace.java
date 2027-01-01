package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.export.LauncherArchive;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership.MissingInstance;
import pl.skidam.automodpack_core.update.ActivePointerView;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.FreeableFile;
import pl.skidam.automodpack_core.update.GenerationHistory;
import pl.skidam.automodpack_core.update.OwedFiles;
import pl.skidam.automodpack_core.update.PackLifecycle;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.RelayConsent;
import pl.skidam.automodpack_core.update.StateRecorder;
import pl.skidam.automodpack_core.update.StateRestore;
import pl.skidam.automodpack_core.update.StorageCleanUp;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;
import pl.skidam.automodpack_core.update.Timeline;
import pl.skidam.automodpack_core.update.TimelinePoint;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdatePreview;

/**
 * The client's pack workspace: the installed catalogue, saved and applied selections, the client TOML, the instance
 * timeline and its storage, relay consent, launch-apply state, and the display projections the pack screens read.
 * Every read and write happens here on core storage; the screens supply only the background runner, the server-name
 * lookup, the client-thread delivery, and the failure surface. Settings a click changes are written in the background in
 * click order, by one {@link SerialExecutor}; a method that throws {@link IOException} writes before it returns.
 */
public final class PackWorkspace {
	private static final Logger LOGGER = LogManager.getLogger(PackWorkspace.class);

	private final Supplier<ClientStorage> storage;
	private final InstalledPacks.ServerNames serverNames;
	private final SerialExecutor writes;
	private volatile Throwable discoveryFailure;

	public PackWorkspace(Supplier<ClientStorage> storage, InstalledPacks.ServerNames serverNames,
			Consumer<Runnable> background, Consumer<Throwable> writeFailure) {
		this.storage = Objects.requireNonNull(storage, "client storage supplier");
		this.serverNames = Objects.requireNonNull(serverNames, "server names");
		this.writes = new SerialExecutor(
				Objects.requireNonNull(background, "background runner"),
				Objects.requireNonNull(writeFailure, "write failure sink"));
	}

	/** The client TOML as the screens read it; an absent config reports the shipped defaults. */
	public record Preferences(
			boolean playMusic,
			boolean autoPruneStorage,
			int autoPruneDays,
			List<String> pinnedModIds) {}

	/** One live mod file in the mods folder, with every id its metadata declares. */
	public record LiveMod(String modId, Set<String> ids, String fileName, Path path) {}

	/** The settings facts one pack screen needs, read together off the render thread. */
	public record PackFacts(
			boolean launchWritesUnverified,
			boolean followsOlder,
			boolean pendingGroupChanges,
			SelectionIntent savedSelection,
			String origin,
			Set<String> newGroups,
			/** The pack that activating this one replaces, or empty. */
			String activePackName) {}

	/** What the player shares with joiners: the active pack, or with an empty id the pack made from this instance. */
	public record SharingState(String modpackId, String name, boolean shared) {}

	/** The journal projection one pack history screen renders, already narrowed to the restorable generations. */
	public record HistoryView(
			List<JournalEntry> journal,
			long currentSeq,
			Set<Long> restorableSeqs,
			boolean activePack) {}

	/** The latest read failure that hid part of the catalogue, or null; the list screens report it once. */
	public Throwable discoveryFailure() {
		return discoveryFailure;
	}

	// ---- client preferences ----

	public Preferences preferences() {
		var current = storage().clientConfig().current();
		return current == null ? new Preferences(true, true, 30, List.of())
				: new Preferences(
						current.playMusic, current.autoPruneStorage, Math.max(0, current.autoPruneDays),
						List.copyOf(PinnedMods.normalize(current.pinnedModIds)));
	}

	public void setMusicEnabled(boolean enabled) {
		writes.execute(() -> storage().clientConfig().commit(current -> current.withPlayMusic(enabled)));
	}

	public void setPinnedModIds(List<String> ids) {
		List<String> copy = List.copyOf(ids);
		writes.execute(() -> storage().clientConfig().commit(current -> current.withPinnedModIds(copy)));
	}

	/**
	 * Adds pins to whatever the saved list already holds, inside the write lane: a screen that has not finished loading
	 * its copy yet can add a pin without erasing the persisted ones it never saw.
	 */
	public void addPinnedModIds(List<String> ids) {
		List<String> added = List.copyOf(PinnedMods.normalize(ids));
		if (added.isEmpty()) return;
		writes.execute(() -> storage().clientConfig().commit(current -> {
			List<String> merged = new ArrayList<>(PinnedMods.normalize(current.pinnedModIds));
			for (String id : added) {
				if (!merged.contains(id)) merged.add(id);
			}
			return current.withPinnedModIds(merged);
		}));
	}

	/** A snapshot of this instance's client config; an absent config reports the shipped defaults. */
	public ClientConfigFieldsV3 clientConfig() {
		ClientConfigFieldsV3 current = storage().clientConfig().current();
		return current == null ? new ClientConfigFieldsV3() : new ClientConfigFieldsV3(current);
	}

	public Path clientConfigFile() {
		return storage().clientConfigFile();
	}

	/** Applies one pure preference change to a copy of the live document on the serialized write lane. */
	public void updateClientConfig(UnaryOperator<ClientConfigFieldsV3> change) {
		Objects.requireNonNull(change, "client config change");
		writes.execute(() -> storage().clientConfig().commit(current -> {
			ClientConfigFieldsV3 copy = current == null ? new ClientConfigFieldsV3()
					: new ClientConfigFieldsV3(current);
			ClientConfigFieldsV3 next = change.apply(copy);
			next.autoPruneDays = Math.max(0, next.autoPruneDays);
			return next;
		}));
	}

	// ---- pack facts ----

	/** Whether the saved desire composes a different pack than the applied one: pending work the update button must still offer. */
	public boolean pendingGroupChanges(InstalledPacks.Pack pack) {
		try {
			SelectionIntent desired = storage().selections().get(pack.modpackId()).orElse(null);
			if (desired == null) return false;
			SelectionIntent applied = appliedSelection(pack.modpackId());
			return !desired.equals(applied)
					|| !Objects.equals(ClientPlatform.effective(desired), ClientPlatform.effective(applied));
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	public boolean launchWritesUnverified(InstalledPacks.Pack pack) {
		return LaunchApplyState.allowsUnverifiedLaunchWrites(storage(), pack.modpackId());
	}

	public void setLaunchWritesUnverified(InstalledPacks.Pack pack, boolean allowed) {
		writes.execute(() -> LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage(), pack.modpackId(), allowed));
	}

	/** An unreadable record reads as asking, like every other answer the player has to give. */
	private boolean followsOlder(InstalledPacks.Pack pack) {
		try {
			return AcceptedHeadStore.followsOlder(storage(), pack.modpackId());
		} catch (IOException e) {
			recordDiscoveryFailure(e);
			return false;
		}
	}

	public void askAboutOlder(InstalledPacks.Pack pack) {
		writes.execute(() -> {
			try {
				AcceptedHeadStore.askAboutOlder(storage(), pack.modpackId());
			} catch (IOException e) {
				LOGGER.warn("Could not turn asking about older versions of {} back on", pack.modpackId(), e);
			}
		});
	}

	public PackFacts packFacts(InstalledPacks.Pack pack) {
		return new PackFacts(
				launchWritesUnverified(pack), followsOlder(pack), pack.active() && pendingGroupChanges(pack),
				savedSelection(pack.modpackId()), originFor(pack.modpackId()), unseenGroups(pack),
				pack.active() ? "" : activePackName());
	}

	private String activePackName() {
		try {
			return sharingState().name();
		} catch (IOException e) {
			recordDiscoveryFailure(e);
			return "";
		}
	}

	/** Only groups the player can still find and choose in this pack; a removed one would stay news forever. */
	private Set<String> unseenGroups(InstalledPacks.Pack pack) {
		Map<String, GroupManifest.Group> groups = pack.record().manifest().groups();
		return LaunchApplyState.newGroups(storage(), pack.modpackId())
				.stream()
				.filter(id -> groups.containsKey(id) && groups.get(id).selection().choosable())
				.collect(Collectors.toUnmodifiableSet());
	}

	/** The player looked at this group, so it stops being news. */
	public void markGroupSeen(String modpackId, String groupId) {
		writes.execute(() -> LaunchApplyState.markGroupSeen(storage(), modpackId, groupId));
	}

	// ---- installed catalogue and selections ----

	/** The selection the player saved for this pack, or null when the pack has none yet. */
	public SelectionIntent savedSelection(String modpackId) {
		try {
			return storage().selections().get(modpackId).orElse(null);
		} catch (RuntimeException e) {
			recordDiscoveryFailure(e);
			return null;
		}
	}

	/** The saved desire with its read failure left to the caller, for lifecycle flows that must not guess. */
	public SelectionIntent selection(String modpackId) {
		return storage().selections().get(modpackId).orElse(null);
	}

	/** The selection the active pointer committed under; the prior every switch, activation, and update plans against. */
	public SelectionIntent appliedSelection(String modpackId) throws IOException {
		return new ClientGenerationStore(storage()).appliedSelection(modpackId).orElse(null);
	}

	/** The desire lands before the preview: backing out of the review still keeps the intent. */
	public void saveSelection(String modpackId, SelectionIntent target) throws IOException {
		storage().selections().put(modpackId, target);
	}

	public PackDocument activeRecord(String modpackId) {
		try {
			ActivePointerView state = storage().activePointer();
			if (state == null || !modpackId.equals(state.modpackId())) return null;
			return new ClientGenerationStore(storage()).activeDocument().orElse(null);
		} catch (IOException | RuntimeException e) {
			recordDiscoveryFailure(e);
			return null;
		}
	}

	public InstalledPacks.Pack installedPack(String modpackId) {
		for (InstalledPacks.Pack pack : installed()) {
			if (pack.modpackId().equals(modpackId)) return pack;
		}
		return null;
	}

	/** The newest installed document for a pack, or null when the pack has no generation on this machine. */
	public PackDocument newestRecord(String modpackId) throws IOException {
		return new ClientGenerationStore(storage()).newestDocument(modpackId);
	}

	/** The whole catalogue, with the first read failure that hid any of it recorded for the screens. */
	public List<InstalledPacks.Pack> installed() {
		InstalledPacks.Catalogue catalogue = InstalledPacks.read(storage(), serverNames);
		if (catalogue.failure() != null) recordDiscoveryFailure(catalogue.failure());
		return catalogue.packs();
	}

	/** The light name lookup: one document read, no catalogue projection. For labels; never for pack actions. */
	public String packName(String modpackId) {
		return InstalledPacks.nameOf(storage(), modpackId, serverNames);
	}

	public String activeModpackId() {
		try {
			ActivePointerView state = storage().activePointer();
			return state == null || state.modpackId() == null ? "" : state.modpackId();
		} catch (IOException | RuntimeException e) {
			recordDiscoveryFailure(e);
			return "";
		}
	}

	/** The display origin recorded for this pack, or "" when the pack has none (for example a locally imported record). */
	public String originFor(String modpackId) {
		ConnectionJsons.ConnectionInfo connection = connection(modpackId);
		return connection == null ? "" : InstalledPacks.displayOrigin(AddressHelpers.formatAddress(connection.origin));
	}

	/** Installed packs whose saved origin now serves the active pack instead: the leftovers of a republished server. */
	public List<InstalledPacks.Stale> stalePacks() {
		try {
			return InstalledPacks.stale(storage(), serverNames);
		} catch (IOException | RuntimeException e) {
			recordDiscoveryFailure(e);
			return List.of();
		}
	}

	// ---- detach, forget, relay ----

	/** Declares local sovereignty for the active pack: a pure local statement that stops every sync until the player explicitly syncs again. */
	public void stopSyncing(String modpackId) throws IOException {
		new ProjectionOwnership(storage()).declareDetached(modpackId);
	}

	public void forget(String modpackId) throws IOException {
		new PackLifecycle(storage()).forgetModpack(modpackId);
	}

	public SharingState sharingState() throws IOException {
		ActivePointerView active = storage().activePointer();
		String modpackId = active == null || active.modpackId() == null ? "" : active.modpackId();
		if (modpackId.isEmpty()) {
			var config = storage().clientConfig().current();
			return new SharingState("", "", config == null || config.shareGeneratedModpack);
		}
		boolean shared = RelayConsent.isRelayed(storage(), modpackId);
		PackDocument record = activeRecord(modpackId);
		String name = record == null ? "" : record.manifest().modpackName();
		return new SharingState(modpackId, name == null || name.isBlank() ? modpackId : name, shared);
	}

	/** Shares or stops sharing what {@link #sharingState} named; an empty id is the pack made from this instance. */
	public void setShared(String modpackId, boolean shared) throws IOException {
		if (modpackId.isEmpty()) storage().clientConfig().commit(config -> config.withShareGeneratedModpack(shared));
		else RelayConsent.setRelayed(storage(), modpackId, shared);
	}

	// ---- export ----

	/**
	 * Exports the pack for other launchers as this player has it installed, with their groups. The active
	 * pack exports its installed version, not a newer one that was fetched but not applied.
	 */
	public LauncherPacks exportPacks(InstalledPacks.Pack pack) throws IOException {
		Identity identity = storage().identity();
		return exportPacks(pack, PlatformSourceLookup.resolving(identity.platforms, identity.sha512));
	}

	LauncherPacks exportPacks(InstalledPacks.Pack pack, PlatformSourceLookup platforms) throws IOException {
		ClientStorage client = storage();
		ClientGenerationStore generations = new ClientGenerationStore(client);
		PackDocument document = pack.active() ? generations.activeDocument(pack.modpackId()) : pack.record();
		SelectionIntent applied = pack.active() ? appliedSelection(pack.modpackId()) : null;
		SelectionIntent selection = applied != null ? applied : selection(pack.modpackId());
		SelectedModpackTarget target = SelectedModpackTarget
				.resolve(document, selection, selection, ClientPlatform.effective(selection));
		LauncherPacks packs = LauncherPacks.write(
				client.gameDirectory(), LauncherArchive.fileName(pack.name(), pack.modpackId()), pack.name(),
				target.flatTarget(), client::objectFile, platforms);
		LOGGER.info(
				"Exported modpack {} to {} and {}; partial configs left out: {}", pack.modpackId(),
				packs.mrpack().file(), packs.curseForge().file(), packs.partialConfigs());
		return packs;
	}

	// ---- instance timeline and storage ----

	/** The timeline, with the instance as it is now as its newest entry. */
	public List<TimelinePoint> timeline() throws IOException {
		StateRecorder.recordNow(storage());
		return Timeline.points(storage());
	}

	public Map<String, StateRestore.FileGate> stateFileGates(Collection<String> paths) throws IOException {
		return StateRestore.fileRestoreGates(storage(), paths);
	}

	/** Puts one file of a timeline point back; true when it goes back only once the game closes. */
	public boolean restoreStateFile(long seq, Root root, String path) throws IOException {
		boolean waits = StateRestore.restoreFile(storage(), seq, root, path);
		if (UpdateCommit.transactionPending(storage())) UpdateRecovery.handoffToHelper();
		return waits;
	}

	public Path saveStateFileCopy(long seq, Root root, String path) throws IOException {
		return StateRestore.saveFileCopy(storage(), seq, root, path);
	}

	/** What the cache holds, what a plain Clean up would free, and the instances whose files it could free too. */
	public record StorageUse(
			ClientObjectStore.StorageReport report,
			long freeableBytes,
			List<MissingInstance> missingInstances) {}

	public StorageUse inspectStorage() throws IOException {
		return new StorageUse(
				ClientObjectStore.measure(storage()), cleanUpBytes(CleanUpChoice.ONLY_UNNEEDED),
				StorageCleanUp.missingInstances(storage()));
	}

	/** The bytes {@link #cleanUp} would free now. */
	public long cleanUpBytes(CleanUpChoice choice) throws IOException {
		return StorageCleanUp.cleanUpBytes(storage(), choice);
	}

	/** The stored files {@link #cleanUp} would delete now. */
	public List<FreeableFile> cleanUpFiles(CleanUpChoice choice) throws IOException {
		return StorageCleanUp.cleanUpFiles(storage(), choice);
	}

	/** Deletes what the timeline does not need, plus what {@code choice} adds, and returns the freed bytes. */
	public long cleanUp(CleanUpChoice choice) throws IOException {
		return StorageCleanUp.cleanUp(storage(), choice).deletedBytes();
	}

	public Path saveFileCopy(FreeableFile file) throws IOException {
		return StateRestore.saveFileCopy(storage(), file);
	}

	/**
	 * Builds the history projection from the pack's journal mirror, the client's replica of the server journal. The
	 * locally active generation is the current one, and every other generation whose rollback target is kept on this
	 * computer offers a restore.
	 */
	public HistoryView history(String modpackId) throws IOException {
		Objects.requireNonNull(modpackId, "modpack id");
		if (!Files.exists(storage().historyJournalFile(modpackId), LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Installed modpack journal is missing: " + modpackId);
		}
		ActivePointerView active = storage().activePointer();
		boolean activePack = active != null && active.modpackId().equals(modpackId);
		GenerationHistory history = GenerationHistory.load(storage(), modpackId);
		GenerationHistory.HistoryView view = history
				.view(activePack ? active.modpackId() : null, activePack ? active.contentToken() : null);
		return new HistoryView(view.journal(), view.currentSeq(), view.restorableSeqs(), activePack);
	}

	// ---- display projections ----

	/** Display names for the active pack's groups, for browsers that only see group ids, like the changelog. */
	public Map<String, String> activeGroupNames() {
		PackDocument record = activeRecord(activeModpackId());
		return record == null ? Map.of() : groupNames(record.manifest());
	}

	/** A group id to display-name map for a manifest; unnamed groups fall back to their id. */
	public static Map<String, String> groupNames(GroupManifest manifest) {
		Map<String, String> names = new TreeMap<>();
		manifest.groups().forEach((groupId, group) -> names.put(groupId, manifest.displayName(groupId)));
		return Map.copyOf(names);
	}

	public List<LiveMod> liveMods() {
		List<LiveMod> mods = new ArrayList<>();
		try {
			ClientStorage client = storage();
			Identity identity = client.identity();
			for (Map.Entry<String, Path> child : OwedFiles.observe(client).modsFolder().entrySet()) {
				Path path = child.getValue();
				if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
				JarFacts mod = identity.mods.getModOrNull(path, identity.files);
				if (mod == null || mod.ids().isEmpty() || mod.id() == null || mod.id().isBlank()) continue;
				if (ModpackPathPolicy.isSelfMod(mod.ids())) continue;
				String canonical = mod.id().strip().toLowerCase(Locale.ROOT);
				mods.add(
						new LiveMod(
								canonical, PinnedMods.ids(mod.ids()),
								client.gamePath(child.getKey()).getFileName().toString(), path));
			}
		} catch (IOException e) {
			LOGGER.warn("Failed to list live mods for pinned-mod settings", e);
		}
		return List.copyOf(mods);
	}

	/**
	 * Reads what the file with {@code hash} holds and how it differs from the one with {@code beforeHash}, which can be
	 * null; null when this computer does not have the file.
	 */
	public FileDetails fileDetails(String path, String hash, String beforeHash) throws IOException {
		Path file = storedFile(hash);
		return file == null ? null : FileDetails.read(path, file, storedFile(beforeHash));
	}

	private Path storedFile(String sha1) {
		if (sha1 == null) return null;
		Path object = storage().objectFile(sha1);
		return Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS) ? object : null;
	}

	/** What to call the jars of {@code writtenHashes}, by path, with the version each replaces from {@code beforeHashes}. */
	public Map<String, String> fileLabels(Map<String, String> writtenHashes, Map<String, String> beforeHashes)
			throws IOException {
		ClientStorage client = storage();
		ModFileCache mods = client.identity().mods;
		Map<String, PlatformCache.Record> records = client.identity().platforms
				.getAll(new HashSet<>(writtenHashes.values()));
		Map<String, String> labels = new HashMap<>();
		for (Map.Entry<String, String> entry : writtenHashes.entrySet()) {
			if (!JarUtils.hasJarExtension(entry.getKey())) continue;
			Path gamePath = client.gamePath(entry.getKey());
			String beforeHash = beforeHashes.get(entry.getKey());
			String label = modLabel(
					mods.getCachedFactsOrNull(entry.getValue(), gamePath),
					beforeHash == null ? null : mods.getCachedFactsOrNull(beforeHash, gamePath));
			if (label == null) label = storefrontLabel(records.get(entry.getValue()));
			if (label != null) labels.putIfAbsent(entry.getKey(), label);
		}
		return Map.copyOf(labels);
	}

	/** The generation's complete file set when its policy document is still kept; null when it was cleaned away. */
	public ChangeSet generationContents(JournalEntry entry) {
		try {
			GroupManifest manifest = new PackMirror(storage()).policyDocument(entry.policySha1());
			List<ChangeSet.Change> changes = new ArrayList<>();
			ContentTree.fromManifest(manifest).files().forEach((path, files) -> {
				List<ChangeSet.Occurrence> occurrences = new ArrayList<>();
				for (ContentRef file : files) {
					occurrences.add(
							new ChangeSet.Occurrence(
									"generation", path, file.size(), null, null, file.sha1(), null, List.of(),
									List.of()));
				}
				changes.add(new ChangeSet.Change(path, ChangeSet.Kind.PRESERVED, occurrences));
			});
			return ChangeSet.of(changes);
		} catch (Exception unavailable) {
			return null;
		}
	}

	/** The file diff from {@code from} to {@code to} when both policy documents are still kept; null if either was cleaned away. */
	public ChangeSet generationDiff(JournalEntry from, JournalEntry to) {
		if (from == null || to == null) return null;
		try {
			PackMirror mirror = new PackMirror(storage());
			ContentTree before = ContentTree.fromManifest(mirror.policyDocument(from.policySha1()));
			ContentTree after = ContentTree.fromManifest(mirror.policyDocument(to.policySha1()));
			return journalChangeSet(before.diff(after));
		} catch (Exception unavailable) {
			return null;
		}
	}

	/** Turns journal changes into the shared logical change model: a removal's size is the bytes it freed, a modification also carries its "was" size. */
	public static ChangeSet journalChangeSet(List<JournalEntry.Change> journalChanges) {
		List<ChangeSet.Change> changes = new ArrayList<>(journalChanges.size());
		for (JournalEntry.Change change : journalChanges) {
			JournalEntry.Change.Kind kind = change.kind();
			long size = kind == JournalEntry.Change.Kind.REMOVED ? change.fromSize() : change.toSize();
			Long beforeSize = kind == JournalEntry.Change.Kind.CHANGED ? change.fromSize() : null;
			changes.add(new ChangeSet.Change(change.path(), switch (kind) {
				case ADDED -> ChangeSet.Kind.ADDED;
				case CHANGED -> ChangeSet.Kind.MODIFIED;
				case REMOVED -> ChangeSet.Kind.REMOVED;
			}, List.of(
					new ChangeSet.Occurrence(
							"journal", change.path(), size, beforeSize, change.fromSha1(), change.toSha1(), null,
							List.of(), List.of()))));
		}
		return ChangeSet.of(changes);
	}

	/** Resolves storefront names cached for the references in a change set; the same label path the file browser uses. */
	public ChangeSet withCachedReferences(ChangeSet changes) throws IOException {
		if (changes == null) return null;
		return PlatformReferences.withCachedReferences(changes, storage().identity().platforms);
	}

	/** {@link PlatformReferences#lookUpMissingPages} for this instance; CurseForge is only asked about files it still holds. */
	public boolean lookUpMissingPages(Collection<ChangeSet> changes) throws IOException, InterruptedException {
		ClientStorage client = storage();
		Identity identity = client.identity();
		return PlatformReferences.lookUpMissingPages(changes, identity.platforms, sha1 -> {
			Path object = client.objectFile(sha1);
			if (!Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) return null;
			try {
				return identity.files.getOrComputeMurmur(object);
			} catch (IOException e) {
				LOGGER.warn("Could not fingerprint {} for CurseForge", object, e);
				return null;
			}
		}, FetchManager.Lookups.production());
	}

	/** The forget-this-pack preview: a removal plan over the installed record with no operations of its own. */
	public static UpdatePreview removalPreview(String modpackId, PackDocument record, ChangeSet changes) {
		UpdatePlan plan = new UpdatePlan(modpackId, PackTarget.from(record), List.of(), Set.of(), List.of(), changes);
		return UpdatePreview.create(plan, null, UpdatePreview.Mode.REMOVAL).withFeatureManifest(record.manifest());
	}

	// ---- internals ----

	private ClientStorage storage() {
		return Objects.requireNonNull(storage.get(), "client storage");
	}

	private void recordDiscoveryFailure(Throwable failure) {
		discoveryFailure = failure;
	}

	private ConnectionJsons.ConnectionInfo connection(String modpackId) {
		try {
			ConnectionJsons.ConnectionRecordFields fields = ConnectionStore.read(storage(), modpackId);
			return fields.connection != null && fields.connection.isComplete() ? fields.connection : null;
		} catch (IOException | RuntimeException e) {
			recordDiscoveryFailure(e);
			return null;
		}
	}

	/** "Sodium 0.6.13", or "Sodium 0.6.12 -> 0.6.13" for one that replaces another version. */
	private static String modLabel(JarFacts inspection, JarFacts before) {
		if (inspection == null || !inspection.hasMetadata()) return null;
		String name = inspection.displayName();
		if (name == null || name.isBlank()) {
			name = inspection.ids().stream().filter(id -> id != null && !id.isBlank()).findFirst().orElse(null);
		}
		String version = inspection.version();
		if (name == null || name.isBlank()) return version == null || version.isBlank() ? null : version;
		if (version == null || version.isBlank()) return name;
		String replaced = before == null ? null : before.version();
		boolean updated = replaced != null && !replaced.isBlank() && !replaced.equals(version);
		return name + " " + (updated ? replaced + " -> " : "") + version;
	}

	private static String storefrontLabel(PlatformCache.Record record) {
		if (record == null) return null;
		var modrinth = record.modrinth();
		var curseforge = record.curseforge();
		if (modrinth == null && curseforge == null) return null;
		String fileName = modrinth != null ? modrinth.fileName() : curseforge.fileName();
		if (fileName != null && !fileName.isBlank()) {
			return JarUtils.hasJarExtension(fileName) ? fileName.substring(0, fileName.length() - 4) : fileName;
		}
		String version = modrinth != null ? modrinth.fileVersion() : curseforge.fileVersion();
		return version == null || version.isBlank() ? null : version;
	}
}
