package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;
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
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The launch decision table: the real engine decides every launch input and names the restart type the launch flow
 * would execute. Plans come from the real planner over real storage; no decision is re-implemented here.
 */
class LaunchDecisionTableTest {
	private static final String PACK = "launch1";
	private static final String CONFIG = "config/base.toml";
	private static final String ADDED = "config/added.toml";
	private static final String JAR = "mods/extra.jar";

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

	static Stream<Arguments> launchInputs() {
		return Stream.of(
				Arguments.of("first install waits for the welcome review", false, false, false, Target.SAME, Mutation.NONE, ModpackApply.LaunchAction.WAIT_FOR_REVIEW, null, false),
				Arguments.of("trusted bootstrap applies a first install", false, true, false, Target.SAME, Mutation.NONE, ModpackApply.LaunchAction.APPLY, UpdateType.FULL, true),
				Arguments.of("an unchanged installed pack reuses its projection", true, false, false, Target.SAME, Mutation.NONE, ModpackApply.LaunchAction.REUSE_ACTIVE, null, false),
				Arguments.of("changed standard mods force a plan and then reuse", true, false, false, Target.SAME, Mutation.STANDARD_MODS_CHANGED, ModpackApply.LaunchAction.REUSE_ACTIVE, null, true),
				Arguments.of("pending projection work forces a plan and then reuses", true, false, false, Target.SAME, Mutation.PENDING_PROJECTION, ModpackApply.LaunchAction.REUSE_ACTIVE, null, true),
				Arguments.of("a detached pack forces a plan and then reuses", true, false, false, Target.SAME, Mutation.DETACHED, ModpackApply.LaunchAction.REUSE_ACTIVE, null, true),
				Arguments.of("an installed advance applies as an update", true, false, false, Target.NEW_CONTENT, Mutation.NONE, ModpackApply.LaunchAction.APPLY, UpdateType.UPDATE, true),
				Arguments.of("an offline installed advance applies as an update", true, false, false, Target.NEW_CONTENT, Mutation.OFFLINE, ModpackApply.LaunchAction.APPLY, UpdateType.UPDATE, true),
				Arguments.of("a manual version switch is skipped at launch", true, false, false, Target.MANUAL_VERSION, Mutation.NONE, ModpackApply.LaunchAction.SKIP_MANUAL_VERSION, null, true),
				Arguments.of("unverified jars without launch consent are skipped", true, false, false, Target.UNVERIFIED_JAR, Mutation.NONE, ModpackApply.LaunchAction.SKIP_UNVERIFIED_JARS, null, true),
				Arguments.of("unverified jars with launch consent apply", true, false, true, Target.UNVERIFIED_JAR, Mutation.NONE, ModpackApply.LaunchAction.APPLY, UpdateType.UPDATE, true),
				Arguments.of("trusted bootstrap writes unverified jars on a first install", false, true, false, Target.UNVERIFIED_JAR, Mutation.NONE, ModpackApply.LaunchAction.APPLY, UpdateType.FULL, true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("launchInputs")
	void launchDecision(String name, boolean installed, boolean trusted, boolean launchConsent, Target targetKind, Mutation mutation, ModpackApply.LaunchAction expectedAction,
			UpdateType expectedType, boolean expectedPlanned) throws Exception {
		World world = world();
		SelectedModpackTarget installedTarget = installed ? install(world) : null;
		SelectedModpackTarget target = target(world, installedTarget, targetKind);
		if (launchConsent) LaunchApplyState.setAllowsUnverifiedLaunchWrites(world.storage(), target.manifest().modpackId(), true);
		boolean offline = mutation == Mutation.OFFLINE;
		mutation.apply(world, installedTarget);

		try (ModpackApply apply = open(world, target, offline)) {
			ModpackSync sync = new ModpackSync(world.storage(), world.loader());
			ModpackApply.LaunchDecision gate = apply.gateLaunch(trusted, offline, () -> sync.verdict(target, offline ? null : connection()).needsWork());
			if (!expectedPlanned) {
				assertEquals(expectedAction, gate.action(), "gate");
			} else if (expectedAction != ModpackApply.LaunchAction.WAIT_FOR_REVIEW) {
				assertEquals(ModpackApply.LaunchAction.NEEDS_PLAN, gate.action(), "gate");
			}
			ModpackApply.LaunchDecision decision;
			if (gate.action() == ModpackApply.LaunchAction.NEEDS_PLAN) {
				decision = apply.decideLaunch(apply.planUpdate(null, ExistingMods.NONE, false, false), trusted);
			} else {
				decision = gate;
			}
			assertEquals(expectedAction, decision.action(), name);
			assertEquals(expectedPlanned, decision.planned(), "whether a plan was built");
			assertEquals(expectedType, decision.restartType(), "restart type");
		}
	}

	@Test
	void noResolvedTargetSkipsTheLaunchApply() throws Exception {
		World world = world();
		try (ModpackApply apply = ModpackApply.open(null, world.storage(), null, null, null, null, world.loader())) {
			ModpackApply.LaunchDecision decision = apply.gateLaunch(false, true, () -> false);
			assertEquals(ModpackApply.LaunchAction.SKIP_NO_TARGET, decision.action());
			assertNull(decision.restartType());
		}
	}

	@Test
	void launchConsentIsWrittenOnlyByTheCommit() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, Target.SAME);
		try (ModpackApply apply = open(world, target, true)) {
			ModpackApply.Prepared prepared = apply.planUpdate(InstallKind.FIRST_INSTALL, ExistingMods.NONE, false, false);
			ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(false, true));
			assertFalse(LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK), "the dialog answer is not consent before the commit");

			apply.apply(approved);

			assertTrue(LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK));
		}
	}

	@Test
	void launchRestartTypeNamesASelectionChangeAsSelect() {
		assertEquals(UpdateType.SELECT, ModpackApply.launchRestartType(InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK)));
		assertEquals(UpdateType.UPDATE, ModpackApply.launchRestartType(InstallKind.INSTALLED, Set.of()));
	}

	private enum Target {
		SAME, NEW_CONTENT, MANUAL_VERSION, UNVERIFIED_JAR
	}

	private enum Mutation {
		NONE {
			@Override
			void apply(World world, SelectedModpackTarget installed) {}
		},
		STANDARD_MODS_CHANGED {
			@Override
			void apply(World world, SelectedModpackTarget installed) throws IOException {
				Files.writeString(world.storage().modsDirectory().resolve("player.jar"), "player");
			}
		},
		PENDING_PROJECTION {
			@Override
			void apply(World world, SelectedModpackTarget installed) throws IOException {
				Files.writeString(world.storage().transactionFile(), "unusable pending transaction");
			}
		},
		DETACHED {
			@Override
			void apply(World world, SelectedModpackTarget installed) throws IOException {
				world.storage().setDetached(installed.manifest().modpackId(), true);
			}
		},
		OFFLINE {
			@Override
			void apply(World world, SelectedModpackTarget installed) {}
		};

		abstract void apply(World world, SelectedModpackTarget installed) throws IOException;
	}

	private record World(ClientStorage storage, ModpackLoaderService loader) {}

	private World world() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game" + worlds), temporaryDirectory.resolve("data" + worlds));
		worlds++;
		Files.createDirectories(storage.modsDirectory());
		storage.clientConfig().adopt(new ClientConfigJsons.ClientConfigFieldsV3());
		return new World(storage, TestEnvironment.noopLoader());
	}

	private SelectedModpackTarget install(World world) throws Exception {
		SelectedModpackTarget target = target(world, null, Target.SAME);
		try (ModpackApply apply = open(world, target, false)) {
			ModpackApply.Prepared prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
		return target;
	}

	private static ModpackApply open(World world, SelectedModpackTarget target, boolean offline) {
		if (offline) return ModpackApply.open(target, world.storage(), null, null, null, null, world.loader());
		return ModpackApply.open(target, world.storage(), connection(), null, new NoopTransport(), null, world.loader());
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		return new ConnectionJsons.ConnectionInfo(InetSocketAddress.createUnresolved("127.0.0.1", 25565),
				InetSocketAddress.createUnresolved("127.0.0.1", 25565), ModpackConnectionMode.HTTP, null);
	}

	private SelectedModpackTarget target(World world, SelectedModpackTarget installed, Target kind) throws Exception {
		Map<String, String> files = new LinkedHashMap<>();
		files.put(CONFIG, "base");
		switch (kind) {
			case NEW_CONTENT -> files.put(ADDED, "added");
			case UNVERIFIED_JAR -> files.put(JAR, "jar bytes");
			default -> {
			}
		}
		String mcVersion = kind == Target.MANUAL_VERSION ? "1.20.2" : "1.20.1";
		return target(world, installed, PACK, files, mcVersion);
	}

	private static SelectedModpackTarget target(World world, SelectedModpackTarget installed, String modpackId, Map<String, String> files, String mcVersion) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(content);
			ClientObjectStore.storeObject(world.storage(), sha1, content);
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length), false, sha1, "0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = modpackId;
		fields.modpackName = modpackId;
		fields.loader = "fabric";
		fields.loaderVersion = "0.16.0";
		fields.mcVersion = mcVersion;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = installed == null
				? TestPacks.document(manifest)
				: TestPacks.document(manifest, installed.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(world.storage(), document);
		return SelectedModpackTarget.prepareDefault(document, ClientPlatform.LINUX);
	}

	/** Never reached: every object the plans need is already in the local store. */
	private static final class NoopTransport implements PackTransport {
		@Override
		public CompletableFuture<Path> downloadObject(byte[] sha1Hex, Path destination, long fileSize, IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("No wire in the launch decision test"));
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(byte[] sha1Hex, Path destination, long maxBytes, OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("No wire in the launch decision test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(byte[] key, Path destination, PackTransport.DocumentConditional conditional, IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("No wire in the launch decision test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(byte[] key, Path destination, PackTransport.DocumentConditional conditional, OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("No wire in the launch decision test"));
		}

		@Override
		public String windowSummary() {
			return "";
		}

		@Override
		public void abortTransfers() {}

		@Override
		public void close() {}
	}
}
