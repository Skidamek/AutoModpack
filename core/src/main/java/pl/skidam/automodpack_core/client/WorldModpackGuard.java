package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.ResolvedSelection;
import pl.skidam.automodpack_core.update.ClientGenerationInventory;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;
import pl.skidam.automodpack_core.update.PackMirror;

/**
 * The per-world modpack stamp: records which modpack generation a singleplayer world was opened with, and decides on
 * the next open whether the current client state can continue that world, needs a different pack, or needs an offline
 * switch back to the locally cached generation.
 *
 * <p>
 * A missing or unreadable stamp is only a rebuildable hint. Reading it never throws and never blocks the world from
 * loading; a corrupt stamp is logged loudly and treated as absent.
 * </p>
 */
public final class WorldModpackGuard {
	private static final Logger LOGGER = LogManager.getLogger(WorldModpackGuard.class);

	public static final String STAMP_FILE_NAME = "automodpack-world.json";
	private static final int SCHEMA_VERSION = 1;

	private WorldModpackGuard() {}

	public enum MismatchKind {
		NO_ACTIVE_MODPACK, DIFFERENT_MODPACK, OLDER_GENERATION, MISSING_OPTIONAL_GROUPS
	}

	/**
	 * Durable Gson shape of {@code automodpack-world.json}. Kept as a mutable class with non-final fields because the
	 * project's Gson 2.8.9 cannot bind JSON into a record.
	 */
	static class WorldStampFields {
		int schemaVersion = SCHEMA_VERSION;
		String modpackId = "";
		String modpackName = "";
		String contentToken = "";
		long packSeq = -1;
		List<String> enabledGroups = new ArrayList<>();
		String updatedAt = "";
	}

	/** One decoded world stamp. */
	public record WorldStamp(
			int schemaVersion,
			String modpackId,
			String modpackName,
			String contentToken,
			long packSeq,
			List<String> enabledGroups,
			String updatedAt) {
		public WorldStamp {
			modpackId = modpackId == null ? "" : modpackId;
			modpackName = modpackName == null ? "" : modpackName;
			contentToken = contentToken == null ? "" : contentToken;
			enabledGroups = List.copyOf(enabledGroups == null ? List.of() : enabledGroups);
			updatedAt = updatedAt == null ? "" : updatedAt;
		}

		static WorldStamp fromFields(WorldStampFields fields) {
			return new WorldStamp(
					fields.schemaVersion, fields.modpackId, fields.modpackName, fields.contentToken, fields.packSeq,
					fields.enabledGroups, fields.updatedAt);
		}
	}

	/** A pack the client can switch back to entirely from local content. */
	public record SwitchTarget(String modpackId, String modpackName, PackDocument document, SelectionIntent selection) {
		public SwitchTarget {
			modpackId = modpackId == null ? "" : modpackId;
			modpackName = modpackName == null ? "" : modpackName;
			Objects.requireNonNull(document, "document");
			Objects.requireNonNull(selection, "selection");
		}
	}

	/** One evaluated mismatch, with everything a screen or an offline switch needs. */
	public record Mismatch(
			MismatchKind kind,
			WorldStamp world,
			String currentModpackId,
			String currentModpackName,
			String currentContentToken,
			long currentPackSeq,
			List<String> missingGroups,
			SwitchTarget switchTarget) {
		public Mismatch {
			Objects.requireNonNull(kind, "kind");
			Objects.requireNonNull(world, "world stamp");
			currentModpackId = currentModpackId == null ? "" : currentModpackId;
			currentModpackName = currentModpackName == null ? "" : currentModpackName;
			currentContentToken = currentContentToken == null ? "" : currentContentToken;
			missingGroups = List.copyOf(missingGroups == null ? List.of() : missingGroups);
		}

		public String worldModpackId() {
			return world.modpackId();
		}

		public String worldModpackName() {
			return world.modpackName();
		}
	}

	/** The guard's answer: allow the world to open, or warn with the mismatch it found. */
	public record Decision(boolean warn, Mismatch mismatch) {
		public static final Decision ALLOW = new Decision(false, null);

		public Decision {
			if (warn && mismatch == null) throw new IllegalArgumentException("A warning needs a mismatch");
			if (!warn && mismatch != null) throw new IllegalArgumentException("An allowed decision has no mismatch");
		}

		public static Decision warn(Mismatch mismatch) {
			return new Decision(true, Objects.requireNonNull(mismatch, "mismatch"));
		}
	}

	/** Reads one world stamp, or empty when it is absent or unusable. Never throws. */
	public static Optional<WorldStamp> readStamp(Path worldDir) {
		Objects.requireNonNull(worldDir, "world directory");
		Path stampFile = worldDir.resolve(STAMP_FILE_NAME);
		if (!Files.exists(stampFile, LinkOption.NOFOLLOW_LINKS)) return Optional.empty();
		if (!Files.isRegularFile(stampFile, LinkOption.NOFOLLOW_LINKS)) {
			warnUnusable(stampFile, "it is not a regular file", null);
			return Optional.empty();
		}
		try {
			String json = Files.readString(stampFile, StandardCharsets.UTF_8);
			WorldStampFields fields = ConfigTools.GSON.fromJson(json, WorldStampFields.class);
			if (fields == null) {
				warnUnusable(stampFile, "it is empty", null);
				return Optional.empty();
			}
			WorldStamp stamp = WorldStamp.fromFields(fields);
			if (stamp.schemaVersion() != SCHEMA_VERSION) {
				warnUnusable(stampFile, "its schema version " + stamp.schemaVersion() + " is not supported", null);
				return Optional.empty();
			}
			if (!ModpackId.isValid(stamp.modpackId())) {
				warnUnusable(stampFile, "its modpack id is not valid", null);
				return Optional.empty();
			}
			return Optional.of(stamp);
		} catch (IOException | RuntimeException e) {
			warnUnusable(stampFile, "it cannot be read", e);
			return Optional.empty();
		}
	}

	/**
	 * Records the world's current modpack stamp, or removes it when the world now runs vanilla. A missing stamp is
	 * rebuilt on the next open; an IO failure warns and is swallowed so it never crashes world load.
	 */
	public static void recordWorldOpened(Path worldDir, ClientStorage storage) {
		Objects.requireNonNull(worldDir, "world directory");
		Objects.requireNonNull(storage, "client storage");
		Path stampFile = worldDir.resolve(STAMP_FILE_NAME);
		try {
			ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
			if (active == null) {
				Files.deleteIfExists(stampFile);
				return;
			}
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			PackMirror mirror = new PackMirror(storage);
			WorldStampFields fields = new WorldStampFields();
			fields.schemaVersion = SCHEMA_VERSION;
			fields.modpackId = active.modpackId;
			fields.modpackName = resolveModpackName(active);
			fields.contentToken = active.contentToken;
			fields.packSeq = findPackSeq(mirror, active.modpackId, active.contentToken);
			fields.enabledGroups = new ArrayList<>(resolveEnabledGroups(generations, active));
			fields.updatedAt = Instant.now().toString();
			DurableFiles.writeAtomic(stampFile, ConfigTools.GSON.toJson(fields).getBytes(StandardCharsets.UTF_8));
		} catch (IOException | RuntimeException e) {
			LOGGER.warn(
					"Could not record the world modpack stamp {}; the world still loads and the next open retries: {}",
					stampFile, e.toString(), e);
		}
	}

	/**
	 * Compares the world stamp with the client's active pack and resolves an offline switch target when one is needed.
	 * A missing or unreadable stamp, or unreadable client state, allows the world rather than blocking it.
	 */
	public static Decision evaluate(Path worldDir, ClientStorage storage) {
		Objects.requireNonNull(worldDir, "world directory");
		Objects.requireNonNull(storage, "client storage");
		Optional<WorldStamp> read = readStamp(worldDir);
		if (read.isEmpty()) return Decision.ALLOW;
		WorldStamp world = read.get();

		ClientStorageJsons.ClientGenerationStateFields active;
		try {
			active = storage.readActiveState();
		} catch (IOException | RuntimeException e) {
			LOGGER.warn(
					"Could not evaluate the world modpack stamp {} because client state is unreadable; allowing the world",
					worldDir.resolve(STAMP_FILE_NAME), e);
			return Decision.ALLOW;
		}

		if (active == null) {
			return Decision.warn(
					new Mismatch(
							MismatchKind.NO_ACTIVE_MODPACK, world, "", "", "", -1, List.of(),
							resolveSwitchTarget(storage, world, null)));
		}

		if (!world.modpackId().equals(active.modpackId)) {
			return Decision.warn(
					new Mismatch(
							MismatchKind.DIFFERENT_MODPACK, world, active.modpackId, resolveModpackName(active),
							active.contentToken, -1, List.of(), resolveSwitchTarget(storage, world, null)));
		}

		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackMirror mirror = new PackMirror(storage);
		long currentSeq = findPackSeq(mirror, active.modpackId, active.contentToken);

		if (!world.contentToken().equals(active.contentToken)) {
			boolean forward = world.packSeq() >= 0 && currentSeq >= 0 && currentSeq > world.packSeq();
			if (!forward) {
				return Decision.warn(
						new Mismatch(
								MismatchKind.OLDER_GENERATION, world, active.modpackId, resolveModpackName(active),
								active.contentToken, currentSeq, List.of(), resolveSwitchTarget(storage, world, null)));
			}
		}

		List<String> missingGroups = missingOptionalGroups(generations, active, world);
		if (!missingGroups.isEmpty()) {
			PackDocument activeDocument = activeDocument(generations);
			return Decision.warn(
					new Mismatch(
							MismatchKind.MISSING_OPTIONAL_GROUPS, world, active.modpackId, resolveModpackName(active),
							active.contentToken, currentSeq, missingGroups, resolveSwitchTarget(
									storage, world, activeDocument == null ? List.of() : List.of(activeDocument))));
		}
		return Decision.ALLOW;
	}

	private static SwitchTarget resolveSwitchTarget(
			ClientStorage storage,
			WorldStamp world,
			List<PackDocument> explicitCandidates) {
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		List<PackDocument> candidates = explicitCandidates;
		if (candidates == null) {
			candidates = preferredCandidates(storage, generations, world);
		}
		for (PackDocument candidate : candidates) {
			if (candidate == null) continue;
			SwitchTarget target = tryTarget(storage, generations, world, candidate);
			if (target != null) return target;
		}
		return null;
	}

	private static List<PackDocument> preferredCandidates(
			ClientStorage storage,
			ClientGenerationStore generations,
			WorldStamp world) {
		List<PackDocument> candidates = new ArrayList<>();
		List<JournalEntry> entries;
		try {
			entries = new PackMirror(storage).journalEntries(world.modpackId());
		} catch (IOException | RuntimeException e) {
			LOGGER.warn(
					"Could not read the journal mirror of {} while resolving a world switch target; the world opens without one",
					world.modpackId(), e);
			return candidates;
		}
		if (entries.isEmpty()) return candidates;

		JournalEntry newest = entries.get(entries.size() - 1);
		boolean newestAllowed = newest.contentToken().equals(world.contentToken())
				|| world.packSeq() >= 0 && newest.seq() >= world.packSeq();
		if (newestAllowed) addCandidate(candidates, generations, world.modpackId(), newest);

		for (int index = entries.size() - 1; index >= 0; index--) {
			JournalEntry entry = entries.get(index);
			if (!entry.contentToken().equals(world.contentToken())) continue;
			addCandidate(candidates, generations, world.modpackId(), entry);
			break;
		}
		return candidates;
	}

	private static void addCandidate(
			List<PackDocument> candidates,
			ClientGenerationStore generations,
			String modpackId,
			JournalEntry entry) {
		try {
			PackDocument document = generations.document(modpackId, entry);
			for (PackDocument existing : candidates) {
				if (existing.contentToken().equals(document.contentToken())
						&& existing.policySha1().equals(document.policySha1())) {
					return;
				}
			}
			candidates.add(document);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn(
					"Generation {} of {} cannot be reconstructed for an offline world switch: {}", entry.contentToken(),
					modpackId, e.toString());
		}
	}

	private static SwitchTarget tryTarget(
			ClientStorage storage,
			ClientGenerationStore generations,
			WorldStamp world,
			PackDocument document) {
		try {
			SelectionIntent base = baseSelection(storage, generations, world.modpackId());
			SelectionIntent selection = reenable(base, world.enabledGroups(), document.manifest());
			SelectionIntent expectedPrior = generations.appliedSelection(world.modpackId()).orElse(null);
			SelectedModpackTarget target = SelectedModpackTarget
					.prepare(document, expectedPrior, selection, ClientPlatform.effective(selection));
			boolean available = ClientGenerationInventory.objects(storage, target, storage.clientConfig().current())
					.objects()
					.fetchItems()
					.isEmpty();
			if (!available) return null;
			String modpackName = document.manifest().modpackName().isBlank() ? world.modpackName()
					: document.manifest().modpackName();
			return new SwitchTarget(world.modpackId(), modpackName, document, selection);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn(
					"Generation {} of {} is not completely available for an offline switch: {}",
					document.contentToken(), world.modpackId(), e.toString());
			return null;
		}
	}

	private static SelectionIntent baseSelection(
			ClientStorage storage,
			ClientGenerationStore generations,
			String modpackId) throws IOException {
		Optional<SelectionIntent> stored = storage.selections().get(modpackId);
		if (stored.isPresent()) return stored.get();
		return generations.appliedSelection(modpackId).orElse(SelectionIntent.DEFAULTS);
	}

	private static SelectionIntent reenable(SelectionIntent base, List<String> worldEnabled, GroupManifest manifest) {
		SelectionIntent current = base;
		ClientPlatform platform = ClientPlatform.effective(base);
		for (String groupId : worldEnabled) {
			if (!manifest.groups().containsKey(groupId)) continue;
			GroupSelectionResolver.SelectionUpdate update = GroupSelectionResolver
					.activateGroup(manifest, current, groupId, platform);
			if (update.ok()) {
				current = update.intent();
			} else {
				TreeSet<String> enabled = new TreeSet<>(current.enabled());
				enabled.add(groupId);
				TreeSet<String> disabled = new TreeSet<>(current.disabled());
				disabled.remove(groupId);
				current = new SelectionIntent(enabled, disabled, current.platform());
			}
		}
		return current;
	}

	private static List<String> missingOptionalGroups(
			ClientGenerationStore generations,
			ClientStorageJsons.ClientGenerationStateFields active,
			WorldStamp world) {
		if (world.enabledGroups().isEmpty()) return List.of();
		Set<String> currentEnabled = new TreeSet<>(resolveEnabledGroups(generations, active));
		GroupManifest manifest = currentManifest(active);
		List<String> missing = new ArrayList<>();
		for (String groupId : world.enabledGroups()) {
			if (currentEnabled.contains(groupId)) continue;
			if (manifest == null || manifest.groups().containsKey(groupId)) missing.add(groupId);
		}
		return List.copyOf(missing);
	}

	private static GroupManifest currentManifest(ClientStorageJsons.ClientGenerationStateFields active) {
		if (active.manifest == null) return null;
		try {
			return GroupManifestValidator.validate(active.manifest);
		} catch (RuntimeException e) {
			LOGGER.warn("The active {} manifest cannot be validated: {}", active.modpackId, e.toString());
			return null;
		}
	}

	private static PackDocument activeDocument(ClientGenerationStore generations) {
		try {
			return generations.activeDocument().orElse(null);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The active pack document cannot be read for an offline switch: {}", e.toString());
			return null;
		}
	}

	private static String resolveModpackName(ClientStorageJsons.ClientGenerationStateFields active) {
		if (active.manifest != null && active.manifest.modpackName != null && !active.manifest.modpackName.isBlank()) {
			return active.manifest.modpackName;
		}
		return active.modpackId == null ? "" : active.modpackId;
	}

	private static long findPackSeq(PackMirror mirror, String modpackId, String contentToken) {
		if (modpackId == null || modpackId.isBlank() || contentToken == null) return -1;
		try {
			long seq = -1;
			for (JournalEntry entry : mirror.journalEntries(modpackId)) {
				if (entry.contentToken().equals(contentToken)) seq = Math.max(seq, entry.seq());
			}
			return seq;
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Could not read the journal mirror of {} for its world stamp: {}", modpackId, e.toString());
			return -1;
		}
	}

	private static List<String> resolveEnabledGroups(
			ClientGenerationStore generations,
			ClientStorageJsons.ClientGenerationStateFields active) {
		try {
			SelectionIntent selection = generations.appliedSelection(active.modpackId)
					.orElseGet(() -> active.selection == null ? SelectionIntent.DEFAULTS : active.selection.toIntent());
			GroupManifest manifest = currentManifest(active);
			if (manifest == null) return List.copyOf(new TreeSet<>(selection.enabled()));
			ResolvedSelection resolved = GroupSelectionResolver
					.resolve(manifest, selection, ClientPlatform.effective(selection));
			return List.copyOf(resolved.selectedGroups());
		} catch (IOException | RuntimeException e) {
			LOGGER.warn(
					"Could not read the applied selection of {} for its world stamp: {}", active.modpackId,
					e.toString());
			return List.of();
		}
	}

	private static void warnUnusable(Path stampFile, String reason, Exception cause) {
		if (cause == null) {
			LOGGER.warn(
					"World modpack stamp {} is unusable because {}; the world opens and the stamp is rebuilt",
					stampFile, reason);
		} else {
			LOGGER.warn(
					"World modpack stamp {} is unusable because {}; the world opens and the stamp is rebuilt",
					stampFile, reason, cause);
		}
	}
}
