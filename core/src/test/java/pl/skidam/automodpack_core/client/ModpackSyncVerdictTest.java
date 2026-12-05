package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** The cheap verdict table: real storage and real plans decide every input, no mock re-implements a decision. */
class ModpackSyncVerdictTest {
	private static final String PACK = "verdict";
	private static final String BASE = "config/base.toml";
	private static final String ADDED = "config/added.toml";

	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;
	private int worlds;

	@BeforeEach
	void installEnvironment() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
	}

	@AfterEach
	void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	static Stream<Arguments> verdicts() {
		return Stream.of(
				Arguments.of("a fresh instance needs the first install", false, State.UNCHANGED, true, true, true),
				Arguments.of("an unchanged installed pack needs nothing", true, State.UNCHANGED, false, false, false),
				Arguments.of("a damaged projection file needs work", true, State.DAMAGED_FILE, true, false, false),
				Arguments.of("a missing projection needs work", true, State.MISSING_PROJECTION, true, false, true),
				Arguments.of("a new generation needs work", true, State.NEW_GENERATION, true, false, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("verdicts")
	void verdict(String name, boolean installed, State state, boolean needsWork, boolean firstInstall, boolean projectionMissing) throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, Map.of(BASE, "base"));
		if (installed) install(world, target);
		state.apply(world, target);
		if (state == State.NEW_GENERATION) target = target(world, Map.of(BASE, "base", ADDED, "added"));

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(target, connection());

		assertEquals(needsWork, verdict.needsWork(), name);
		assertEquals(firstInstall, verdict.firstInstall(), name);
		assertEquals(projectionMissing, verdict.activeProjectionMissing(), name);
	}

	@Test
	void aWarmNoOpLaunchAndJoinHashNoUnchangedFiles() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, Map.of(BASE, "base"));
		install(world, target);
		ModpackSync sync = new ModpackSync(world.storage(), world.loader());
		try (ModpackUpdater updater = new ModpackUpdater(world.storage(), world.loader(), target, ModpackUpdater.Source.offline())) {
			updater.launchDecision(false, true, () -> sync.verdict(target, connection()).needsWork());
			FileCache.resetComputedHashCount();
			ModpackUpdater.LaunchDecision decision = updater.launchDecision(false, true, () -> sync.verdict(target, connection()).needsWork());
			assertEquals(ModpackUpdater.LaunchAction.REUSE_ACTIVE, decision.action());
			assertEquals(0, FileCache.computedHashCount(), "a warm no-op launch reads no unchanged file bytes");
		}
		FileCache.resetComputedHashCount();
		ModpackSync.Verdict join = sync.verdict(target, connection());
		assertFalse(join.needsWork());
		assertEquals(0, FileCache.computedHashCount(), "a warm no-op join reads no unchanged file bytes");
	}

	@Test
	void projectionDriftAtJoinIsASilentCorrection() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, Map.of(BASE, "base"));
		install(world, target);
		Path file = world.storage().activeDirectory().resolve(BASE);
		ImmutableFiles.deleteIfExists(file);
		Files.writeString(file, "damaged", StandardCharsets.UTF_8);

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(target, connection());

		assertTrue(verdict.needsWork());
		assertTrue(verdict.silentCorrection(), "a projection the committed generation no longer matches is written back silently");
	}

	@Test
	void aSilentJoinWritesTheDriftedProjectionBackWithoutAnUpdateScreen() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, Map.of(BASE, "base"));
		install(world, target);
		Path file = world.storage().activeDirectory().resolve(BASE);
		ImmutableFiles.deleteIfExists(file);
		Files.writeString(file, "damaged", StandardCharsets.UTF_8);
		ModpackSync sync = new ModpackSync(world.storage(), world.loader());
		assertTrue(sync.verdict(target, connection()).silentCorrection());

		try (ModpackUpdater updater = new ModpackUpdater(world.storage(), world.loader(), target, ModpackUpdater.Source.offline())) {
			updater.processSilentUpdate();
		}

		assertEquals("base", Files.readString(file, StandardCharsets.UTF_8));
	}

	@Test
	void aNewGenerationAtJoinIsNotSilent() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, Map.of(BASE, "base"));
		install(world, installed);
		SelectedModpackTarget next = target(world, Map.of(BASE, "base", ADDED, "added"));

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(next, connection());

		assertTrue(verdict.needsWork());
		assertFalse(verdict.silentCorrection());
	}

	@Test
	void anUnchangedPackWithADamagedEditableFileStillNeedsNoWork() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, Map.of("config/editable.toml", "editable"));
		install(world, target);
		Files.writeString(world.storage().gamePath("config/editable.toml"), "changed by the player", StandardCharsets.UTF_8);

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(target, connection());

		assertFalse(verdict.needsWork());
	}

	private enum State {
		UNCHANGED {
			@Override
			void apply(World world, SelectedModpackTarget target) {}
		},
		DAMAGED_FILE {
			@Override
			void apply(World world, SelectedModpackTarget target) throws IOException {
				Path file = world.storage().activeDirectory().resolve(BASE);
				Files.delete(file);
				Files.writeString(file, "damaged", StandardCharsets.UTF_8);
			}
		},
		MISSING_PROJECTION {
			@Override
			void apply(World world, SelectedModpackTarget target) throws IOException {
				try (var stream = Files.walk(world.storage().activeDirectory())) {
					for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
				}
			}
		},
		NEW_GENERATION {
			@Override
			void apply(World world, SelectedModpackTarget target) {}
		};

		abstract void apply(World world, SelectedModpackTarget target) throws IOException;
	}

	private record World(ClientStorage storage, ModpackLoaderService loader) {}

	private World world() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game" + worlds), temporaryDirectory.resolve("data" + worlds));
		worlds++;
		Files.createDirectories(storage.modsDirectory());
		storage.clientConfig().adopt(new ClientConfigJsons.ClientConfigFieldsV3());
		return new World(storage, TestEnvironment.noopLoader());
	}

	private void install(World world, SelectedModpackTarget target) throws Exception {
		try (ModpackApply apply = ModpackApply.open(target, world.storage(), null, null, null, false, world.loader())) {
			ModpackApply.Prepared prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
	}

	private SelectedModpackTarget target(World world, Map<String, String> files) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(content);
			ClientObjectStore.storeObject(world.storage(), sha1, content);
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length), false, sha1, "0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = PACK;
		fields.loader = "fabric";
		fields.loaderVersion = "0.16.0";
		fields.mcVersion = "1.20.1";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = TestPacks.document(manifest);
		TestPacks.stageGeneration(world.storage(), document);
		return SelectedModpackTarget.prepareDefault(document, ClientPlatform.LINUX);
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		return new ConnectionJsons.ConnectionInfo(InetSocketAddress.createUnresolved("127.0.0.1", 25565),
				InetSocketAddress.createUnresolved("127.0.0.1", 25565), ModpackConnectionMode.HTTP, null);
	}
}
