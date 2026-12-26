package pl.skidam.automodpack_core.host;

import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_STAGING_DIR;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.host.ModpackExecutor.CandidateScan;
import pl.skidam.automodpack_core.host.ModpackExecutor.OwnedFiles;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.VersionRules;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.boot.BootRules;
import pl.skidam.automodpack_core.modpack.boot.GroupBootCheck;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.ExcludedCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.generation.GenerationPatchNotes;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.utils.Throwables;

/** Builds a pack candidate from the server's folders and its config: prepares the group folders, scans, and checks that the game would start with it. */
final class CandidateBuilder {
	private static final Logger LOGGER = LogManager.getLogger(CandidateBuilder.class);

	// Windows fits 259 characters unless long paths are on. The client's temporary name takes 25 of them and its
	// /automodpack/client/active/ folder 27. The rest is the instance folder a player reported, 'My Modded Server Season 1'
	// in Prism's default place, at 90.
	private static final int WINDOWS_PACK_PATH = 259 - 25 - 27 - 90;

	private final Path serverRoot;
	private final Path groupRoot;
	private final Path generationRoot;
	private final Path patchNotesFile;
	private final GenerationStore generationStore;
	private final DataRootResolver.Layout dataLayout;
	private final CandidateScan candidateScan;
	private final ThreadPoolExecutor creationExecutor;
	private final Supplier<VersionRules> versionRules;
	private final OwnedFiles ownedElsewhere;
	private final AtomicBoolean groupCheckSkipLogged = new AtomicBoolean();

	CandidateBuilder(Path serverRoot, Path groupRoot, Path generationRoot, Path patchNotesFile,
			DataRootResolver.Layout dataLayout, ModpackExecutor.Deps deps) {
		this.serverRoot = serverRoot;
		this.groupRoot = groupRoot;
		this.generationRoot = generationRoot;
		this.patchNotesFile = patchNotesFile;
		this.dataLayout = dataLayout;
		this.generationStore = Objects.requireNonNull(deps.generationStore());
		this.candidateScan = Objects.requireNonNull(deps.candidateScan());
		this.creationExecutor = Objects.requireNonNull(deps.creationExecutor());
		this.versionRules = Objects.requireNonNull(deps.versionRules());
		this.ownedElsewhere = Objects.requireNonNull(deps.ownedElsewhere());
	}

	ModpackCandidate build(
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig,
			GenerationStore.Current previous,
			boolean materializeMissingObjects,
			FileCache fileCache) throws IOException, CandidateBuildException {
		if (serverConfig == null) throw new CandidateBuildException("Server configuration is missing");
		ModpackCandidateScanner.validateDeclarations(serverConfig.modpack);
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
		warnAboutLongPaths(candidate);
		checkpointIdentity();
		return candidate;
	}

	/** Only the owner can shorten a path, and only the players on Windows would see that it does not fit. */
	private static void warnAboutLongPaths(ModpackCandidate candidate) {
		List<String> tooLong = candidate.manifest()
				.groups()
				.values()
				.stream()
				.flatMap(group -> group.files().keySet().stream())
				.filter(path -> path.length() > WINDOWS_PACK_PATH)
				.sorted(Comparator.comparingInt(String::length).reversed())
				.toList();
		if (tooLong.isEmpty()) return;
		LOGGER.warn(
				"Many players on Windows cannot install paths over {} characters, and the pack has {}. Shorten or exclude them; the longest has {}: {}",
				WINDOWS_PACK_PATH, tooLong.size(), tooLong.get(0).length(), tooLong.get(0));
	}

	/** Checks which group choices this candidate would let a player make that do not start the game; it only ever warns. */
	BootReport checkGroups(ModpackCandidate candidate, ServerConfigJsons.ServerConfigFieldsV3 serverConfig) {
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

	/** A publish that was killed leaves its staged copies behind. This one holds the publication lock, so none are in use. */
	void dropStagingLeftovers() {
		try {
			FileTrees.delete(stagingDirectory());
		} catch (IOException e) {
			LOGGER.warn("Could not delete the staged files an interrupted publish left in {}", stagingDirectory(), e);
		}
	}

	private Path stagingDirectory() {
		return generationRoot.resolve(SERVER_STAGING_DIR.getFileName());
	}

	private void checkpointIdentity() {
		try {
			Identity.of(dataLayout.root()).checkpoint();
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Could not checkpoint the host file identity cache; the next start rehashes", e);
		}
	}

	static boolean present(String value) {
		return value != null && !value.isBlank();
	}
}
