package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One decision table for every client apply policy that runs before bytes move: the review gate, the switch preview
 * gate, the launch gate, the restart demand and type, and the join verdict's silent correction. Every plan is built by
 * the real planner over real storage, so a row pins today's behavior instead of a re-implementation of it.
 */
class ApplyPolicyTest {
	private static final String PACK = "pack001";
	private static final String OTHER_PACK = "pack002";
	private static final String CONFIG = "config/base.toml";
	private static final String ADDED = "config/added.toml";
	private static final String JAR = "mods/extra.jar";
	private static final String LOCAL_JAR = "mods/local.jar";
	private static final String MOD_JAR = "mods/changed.jar";

	@TempDir
	Path temporaryDirectory;

	private static Environment previousEnvironment;
	private int worlds;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
	}

	@AfterAll
	static void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	private record World(ClientStorage storage, ModpackLoaderService loader) {}

	private World world() throws Exception {
		int index = worlds++;
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game-" + index), temporaryDirectory.resolve("data-" + index));
		return new World(storage, TestEnvironment.noopLoader());
	}

	private static SelectedModpackTarget target(
			World world,
			SelectedModpackTarget parent,
			Map<String, String> files,
			String mcVersion) throws Exception {
		return target(world, PACK, parent, files, mcVersion, false);
	}

	private static SelectedModpackTarget target(
			World world,
			String modpackId,
			SelectedModpackTarget parent,
			Map<String, String> files,
			String mcVersion) throws Exception {
		return target(world, modpackId, parent, files, mcVersion, false);
	}

	private static SelectedModpackTarget target(
			World world,
			SelectedModpackTarget parent,
			Map<String, String> files,
			String mcVersion,
			boolean editable) throws Exception {
		return target(world, PACK, parent, files, mcVersion, editable);
	}

	private static SelectedModpackTarget target(
			World world,
			String modpackId,
			SelectedModpackTarget parent,
			Map<String, String> files,
			String mcVersion,
			boolean editable) throws Exception {
		return TestPacks.generation(
				world.storage(), modpackId, "fabric", "0.16.0", mcVersion, files,
				editable ? Set.of(files.keySet().iterator().next()) : Set.of(), parent,
				parent == null ? TestPacks.CREATED : parent.document().createdAt().plusSeconds(1));
	}

	private static void install(World world, SelectedModpackTarget target) throws Exception {
		try (ModpackApply apply = ModpackApply.open(target, world.storage(), null, null, null, false, world.loader())) {
			ModpackApply.Prepared prepared = apply.planUpdate(null, ExistingMods.NONE, false, false);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
	}

	private static Map<String, String> files(String... pairs) {
		Map<String, String> files = new LinkedHashMap<>();
		for (int index = 0; index < pairs.length; index += 2) files.put(pairs[index], pairs[index + 1]);
		return files;
	}

	// --- needsReview: first install, unverified jars, mod removals, standard mods, no-op ---

	private enum ReviewScenario {
		FIRST_INSTALL, UNVERIFIED_JAR, REMOVED_PACK_MOD, CHANGED_PACK_MOD, PLAYER_STANDARD_MOD, NO_CHANGE
	}

	private record ReviewRow(String name, ReviewScenario scenario, boolean expected) {}

	static Stream<ReviewRow> reviewRows() {
		return Stream.of(
				new ReviewRow("a first install always asks for review", ReviewScenario.FIRST_INSTALL, true),
				new ReviewRow("a new unverified jar asks for review", ReviewScenario.UNVERIFIED_JAR, true),
				new ReviewRow("removing a mod the pack shipped asks for review", ReviewScenario.REMOVED_PACK_MOD, true),
				new ReviewRow("changing a mod the pack ships asks for review", ReviewScenario.CHANGED_PACK_MOD, true),
				new ReviewRow(
						"a standard mod the player added does not ask for review", ReviewScenario.PLAYER_STANDARD_MOD,
						false),
				new ReviewRow("an unchanged installed pack does not ask for review", ReviewScenario.NO_CHANGE, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("reviewRows")
	void needsReview(ReviewRow row) throws Exception {
		World world = world();
		SelectedModpackTarget target = switch (row.scenario()) {
			case FIRST_INSTALL -> target(world, null, files(CONFIG, "base"), "1.20.1");
			case UNVERIFIED_JAR -> target(
					world, installAndReturn(world, files(CONFIG, "base")), files(CONFIG, "base", JAR, "jar bytes"),
					"1.20.1");
			case REMOVED_PACK_MOD -> target(
					world, installAndReturn(world, files(CONFIG, "base", JAR, "jar bytes")), files(CONFIG, "base"),
					"1.20.1");
			case CHANGED_PACK_MOD -> target(
					world, installAndReturn(world, files(CONFIG, "base", JAR, "one")),
					files(CONFIG, "base", JAR, "two"), "1.20.1");
			case PLAYER_STANDARD_MOD -> {
				SelectedModpackTarget installed = installAndReturn(world, files(CONFIG, "base"));
				Files.writeString(world.storage().modsDirectory().resolve("player.jar"), "player");
				yield target(world, installed, files(CONFIG, "base"), "1.20.1");
			}
			case NO_CHANGE ->
				target(world, installAndReturn(world, files(CONFIG, "base")), files(CONFIG, "base"), "1.20.1");
		};

		try (ModpackUpdater updater = new ModpackUpdater(
				world.storage(), world.loader(), target, ModpackUpdater.Source.offline())) {
			ModpackApply.Prepared prepared = updater.decideLaunch(true, true, () -> true).prepared();
			assertNotNull(prepared, row.name());
			assertEquals(row.expected(), ApplyPolicy.needsReview(prepared), row.name());
		}
	}

	private static SelectedModpackTarget installAndReturn(World world, Map<String, String> files) throws Exception {
		SelectedModpackTarget installed = target(world, null, files, "1.20.1");
		install(world, installed);
		return installed;
	}

	// --- switchNeedsPreview: a fatal version switch, an unconsented jar write or an unowned local mod previews ---

	private enum SwitchScenario {
		UNVERIFIED_WITHOUT_CONSENT, UNVERIFIED_WITH_CONSENT, UNOWNED_LOCAL_MOD, MANUAL_VERSION, CLEAN_CHANGE, REMOVAL
	}

	private record SwitchRow(String name, SwitchScenario scenario, boolean expected) {}

	static Stream<SwitchRow> switchRows() {
		return Stream.of(
				new SwitchRow(
						"an unverified jar without launch consent previews", SwitchScenario.UNVERIFIED_WITHOUT_CONSENT,
						true),
				new SwitchRow(
						"an unverified jar with stored launch consent previews nothing",
						SwitchScenario.UNVERIFIED_WITH_CONSENT, false),
				new SwitchRow(
						"a local mod the switch would leave behind previews", SwitchScenario.UNOWNED_LOCAL_MOD, true),
				new SwitchRow("a manual version switch previews", SwitchScenario.MANUAL_VERSION, true),
				new SwitchRow("a clean file change previews nothing", SwitchScenario.CLEAN_CHANGE, false),
				new SwitchRow("a removal plan never previews a switch", SwitchScenario.REMOVAL, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("switchRows")
	void switchNeedsPreview(SwitchRow row) throws Exception {
		World world = world();
		SelectedModpackTarget installed = installAndReturn(world, files(CONFIG, "base"));
		if (row.scenario() == SwitchScenario.REMOVAL) {
			try (ModpackApply apply = ModpackApply
					.open(installed, world.storage(), null, null, null, false, world.loader())) {
				ModpackApply.Prepared prepared = apply.planRemoval(ModpackApply.RemovalKind.REMOVAL, "test");
				try (ModpackUpdater updater = new ModpackUpdater(
						world.storage(), world.loader(), installed, ModpackUpdater.Source.offline())) {
					assertEquals(row.expected(), updater.switchNeedsPreview(prepared), row.name());
				}
			}
			return;
		}

		SelectedModpackTarget target = switch (row.scenario()) {
			case UNVERIFIED_WITHOUT_CONSENT ->
				target(world, installed, files(CONFIG, "base", JAR, "jar bytes"), "1.20.1");
			case UNVERIFIED_WITH_CONSENT -> {
				SelectedModpackTarget next = target(
						world, installed, files(CONFIG, "base", JAR, "jar bytes"), "1.20.1");
				LaunchApplyState.setAllowsUnverifiedLaunchWrites(world.storage(), next.manifest().modpackId(), true);
				yield next;
			}
			case UNOWNED_LOCAL_MOD -> {
				Files.writeString(world.storage().gamePath(LOCAL_JAR), "local");
				yield target(world, OTHER_PACK, null, files(CONFIG, "base", ADDED, "added"), "1.20.1");
			}
			case MANUAL_VERSION -> target(world, installed, files(CONFIG, "base"), "1.20.2");
			case CLEAN_CHANGE -> target(world, installed, files(CONFIG, "base", ADDED, "added"), "1.20.1");
			case REMOVAL -> throw new AssertionError("removal handled above");
		};

		try (ModpackUpdater updater = new ModpackUpdater(
				world.storage(), world.loader(), target, ModpackUpdater.Source.offline())) {
			ModpackApply.Prepared prepared = updater.decideLaunch(true, true, () -> true).prepared();
			assertNotNull(prepared, row.name());
			assertEquals(row.expected(), updater.switchNeedsPreview(prepared), row.name());
		}
	}

	// --- fatal version switches preview even without unverified jars or local mods ---

	private record VersionSwitchRow(String name, Set<UpdatePlan.RestartReason> reasons, boolean expected) {}

	static Stream<VersionSwitchRow> versionSwitchRows() {
		return Stream.of(
				new VersionSwitchRow(
						"a game version switch previews", Set.of(UpdatePlan.RestartReason.CHANGED_GAME_VERSION), true),
				new VersionSwitchRow(
						"a loader type switch previews", Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_TYPE), true),
				new VersionSwitchRow(
						"a manual version switch previews", Set.of(UpdatePlan.RestartReason.MANUAL_VERSION_SWITCH),
						true),
				new VersionSwitchRow(
						"a loader version bump alone previews nothing",
						Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_VERSION), false),
				new VersionSwitchRow(
						"a loader version bump beside a non-version reason previews nothing",
						Set.of(
								UpdatePlan.RestartReason.CHANGED_LOADER_VERSION,
								UpdatePlan.RestartReason.SELECTED_MODPACK),
						false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("versionSwitchRows")
	void fatalVersionSwitchesPreview(VersionSwitchRow row) {
		boolean fatal = ApplyPolicy.hasFatalVersionSwitch(row.reasons());
		assertEquals(row.expected(), fatal, row.name());
		assertEquals(row.expected(), ApplyPolicy.switchNeedsPreview(true, fatal, 0, false, false), row.name());
		assertFalse(
				ApplyPolicy.switchNeedsPreview(false, fatal, 0, false, false),
				row.name() + ": an absent update never previews");
	}

	// --- launchDecision: wait, reuse, skip and apply ---

	private enum TargetKind {
		SAME, NEW_CONTENT, MANUAL_VERSION, UNVERIFIED_JAR
	}

	private enum Mutation {
		NONE {
			@Override
			void apply(World world) throws IOException {}
		},
		STANDARD_MODS_CHANGED {
			@Override
			void apply(World world) throws IOException {
				Files.writeString(world.storage().modsDirectory().resolve("player.jar"), "player");
			}
		},
		PENDING_PROJECTION {
			@Override
			void apply(World world) throws IOException {
				Files.writeString(world.storage().transactionFile(), "unusable pending transaction");
			}
		},
		DETACHED {
			@Override
			void apply(World world) throws IOException {
				world.storage().setDetached(PACK, true);
			}
		},
		OFFLINE {
			@Override
			void apply(World world) {}
		};

		abstract void apply(World world) throws IOException;
	}

	private record LaunchRow(
			String name,
			boolean installed,
			boolean trusted,
			boolean launchConsent,
			TargetKind target,
			Mutation mutation,
			ApplyPolicy.LaunchAction expectedAction,
			boolean expectedPlanned) {}

	static Stream<LaunchRow> launchRows() {
		return Stream.of(
				new LaunchRow(
						"first install waits for the welcome review", false, false, false, TargetKind.SAME,
						Mutation.NONE, ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW, false),
				new LaunchRow(
						"a trusted bootstrap applies a first install", false, true, false, TargetKind.SAME,
						Mutation.NONE, ApplyPolicy.LaunchAction.APPLY, true),
				new LaunchRow(
						"an unchanged installed pack reuses its projection", true, false, false, TargetKind.SAME,
						Mutation.NONE, ApplyPolicy.LaunchAction.REUSE_ACTIVE, false),
				new LaunchRow(
						"changed standard mods force a plan and then reuse", true, false, false, TargetKind.SAME,
						Mutation.STANDARD_MODS_CHANGED, ApplyPolicy.LaunchAction.REUSE_ACTIVE, true),
				new LaunchRow(
						"pending projection work forces a plan and then reuses", true, false, false, TargetKind.SAME,
						Mutation.PENDING_PROJECTION, ApplyPolicy.LaunchAction.REUSE_ACTIVE, true),
				new LaunchRow(
						"a detached pack forces a plan and then reuses", true, false, false, TargetKind.SAME,
						Mutation.DETACHED, ApplyPolicy.LaunchAction.REUSE_ACTIVE, true),
				new LaunchRow(
						"an installed advance applies as an update", true, false, false, TargetKind.NEW_CONTENT,
						Mutation.NONE, ApplyPolicy.LaunchAction.APPLY, true),
				new LaunchRow(
						"an offline installed advance applies as an update", true, false, false, TargetKind.NEW_CONTENT,
						Mutation.OFFLINE, ApplyPolicy.LaunchAction.APPLY, true),
				new LaunchRow(
						"a manual version switch is skipped at launch", true, false, false, TargetKind.MANUAL_VERSION,
						Mutation.NONE, ApplyPolicy.LaunchAction.SKIP_MANUAL_VERSION, true),
				new LaunchRow(
						"unverified jars without launch consent are skipped", true, false, false,
						TargetKind.UNVERIFIED_JAR, Mutation.NONE, ApplyPolicy.LaunchAction.SKIP_UNVERIFIED_JARS, true),
				new LaunchRow(
						"unverified jars with stored launch consent apply", true, false, true,
						TargetKind.UNVERIFIED_JAR, Mutation.NONE, ApplyPolicy.LaunchAction.APPLY, true),
				new LaunchRow(
						"unverified jars with a trusted bootstrap apply", false, true, false, TargetKind.UNVERIFIED_JAR,
						Mutation.NONE, ApplyPolicy.LaunchAction.APPLY, true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("launchRows")
	void launchDecision(LaunchRow row) throws Exception {
		World world = world();
		SelectedModpackTarget installed = row.installed() ? installAndReturn(world, files(CONFIG, "base")) : null;
		SelectedModpackTarget target = target(
				world, installed, targetFiles(row.target()),
				row.target() == TargetKind.MANUAL_VERSION ? "1.20.2" : "1.20.1");
		if (row.launchConsent()) {
			LaunchApplyState.setAllowsUnverifiedLaunchWrites(world.storage(), target.manifest().modpackId(), true);
		}
		boolean offline = row.mutation() == Mutation.OFFLINE;
		row.mutation().apply(world);
		ModpackSync sync = new ModpackSync(world.storage(), world.loader());

		try (ModpackUpdater updater = open(world, target, offline)) {
			PackSession.LaunchDecision decision = updater.decideLaunch(
					row.trusted(), offline, () -> sync.verdict(target, offline ? null : connection()).needsWork());
			assertEquals(row.expectedAction(), decision.action(), row.name());
			assertEquals(row.expectedPlanned(), decision.prepared() != null, row.name() + ": whether a plan was built");
		}
	}

	private static Map<String, String> targetFiles(TargetKind kind) {
		Map<String, String> files = files(CONFIG, "base");
		switch (kind) {
			case NEW_CONTENT -> files.put(ADDED, "added");
			case UNVERIFIED_JAR -> files.put(JAR, "jar bytes");
			default -> {
			}
		}
		return files;
	}

	@Test
	void noResolvedTargetSkipsTheLaunchApply() throws Exception {
		World world = world();
		try (ModpackUpdater updater = new ModpackUpdater(
				world.storage(), world.loader(), null, ModpackUpdater.Source.offline())) {
			assertEquals(
					ApplyPolicy.LaunchAction.SKIP_NO_TARGET, updater.decideLaunch(false, true, () -> false).action());
		}
	}

	// --- restartPlan: launch, in-game and silent correction ---

	private enum Mode {
		LAUNCH, IN_GAME, SILENT_CORRECTION
	}

	private record RestartRow(
			String name,
			Mode mode,
			InstallKind installKind,
			Set<UpdatePlan.RestartReason> reasons,
			Set<String> changedPaths,
			boolean touchedStandardEarlyServiceMod,
			RestartDemand expectedDemand,
			UpdateType expectedType,
			ApplyPolicy.RestartGuard expectedGuard) {}

	static Stream<RestartRow> restartRows() {
		return Stream.of(
				// A first install that also selects its pack is the load-bearing disagreement: launch names it FULL because
				// the fresh pack is a full download, while in-game names it SELECT because the player chose that pack.
				new RestartRow(
						"a launch selection change needs no restart but names the selection", Mode.LAUNCH,
						InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), Set.of(), false,
						RestartDemand.NONE, UpdateType.SELECT, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a launch first install that selects its pack names the full download", Mode.LAUNCH,
						InstallKind.FIRST_INSTALL, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), Set.of(), false,
						RestartDemand.NONE, UpdateType.FULL, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a launch loader switch requires the restart", Mode.LAUNCH, InstallKind.INSTALLED,
						Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_VERSION), Set.of(), false,
						RestartDemand.REQUIRED, UpdateType.UPDATE, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a launch first install with a loader switch is a full restart", Mode.LAUNCH,
						InstallKind.FIRST_INSTALL, Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_VERSION), Set.of(),
						false, RestartDemand.REQUIRED, UpdateType.FULL, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a launch standard mods mutation cannot be absorbed outside preload", Mode.LAUNCH,
						InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.REMOVED_STANDARD_MODS), Set.of(), false,
						RestartDemand.REQUIRED, UpdateType.UPDATE, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a launch standard mods mutation with a touched early service jar cannot be absorbed",
						Mode.LAUNCH, InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.REMOVED_STANDARD_MODS),
						Set.of(), true, RestartDemand.REQUIRED, UpdateType.UPDATE, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a launch config change needs no restart", Mode.LAUNCH, InstallKind.INSTALLED, Set.of(),
						Set.of(CONFIG), false, RestartDemand.NONE, UpdateType.UPDATE, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"an in-game first install that selects its pack names the selection", Mode.IN_GAME,
						InstallKind.FIRST_INSTALL, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), Set.of(), false,
						RestartDemand.NONE, UpdateType.SELECT, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"an in-game selection change needs no restart but names the selection", Mode.IN_GAME,
						InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), Set.of(), false,
						RestartDemand.NONE, UpdateType.SELECT, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"an in-game mod change requires the restart", Mode.IN_GAME, InstallKind.INSTALLED, Set.of(),
						Set.of(MOD_JAR), false, RestartDemand.REQUIRED, UpdateType.UPDATE,
						ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"an in-game config change offers the restart", Mode.IN_GAME, InstallKind.INSTALLED, Set.of(),
						Set.of(CONFIG), false, RestartDemand.OFFERED, UpdateType.UPDATE,
						ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"an in-game no-op needs no restart", Mode.IN_GAME, InstallKind.INSTALLED, Set.of(), Set.of(),
						false, RestartDemand.NONE, UpdateType.UPDATE, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"an in-game selection change with a config change offers the restart", Mode.IN_GAME,
						InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), Set.of(CONFIG), false,
						RestartDemand.OFFERED, UpdateType.SELECT, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"an in-game first install loader switch is a full restart", Mode.IN_GAME,
						InstallKind.FIRST_INSTALL, Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_VERSION), Set.of(),
						false, RestartDemand.REQUIRED, UpdateType.FULL, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a silent correction downgrades an offered config restart", Mode.SILENT_CORRECTION,
						InstallKind.INSTALLED, Set.of(), Set.of(CONFIG), false, RestartDemand.NONE, UpdateType.UPDATE,
						ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a silent correction keeps a required mod restart", Mode.SILENT_CORRECTION,
						InstallKind.INSTALLED, Set.of(), Set.of(MOD_JAR), false, RestartDemand.REQUIRED,
						UpdateType.UPDATE, ApplyPolicy.RestartGuard.ALLOW),
				new RestartRow(
						"a silent correction with no changes needs no restart", Mode.SILENT_CORRECTION,
						InstallKind.INSTALLED, Set.of(), Set.of(), false, RestartDemand.NONE, UpdateType.UPDATE,
						ApplyPolicy.RestartGuard.ALLOW));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("restartRows")
	void restartPlan(RestartRow row) throws Exception {
		World world = world();
		ModpackApply.Applied applied = applied(
				row.installKind(), row.reasons(), row.changedPaths(), row.touchedStandardEarlyServiceMod());
		try (ModpackUpdater updater = new ModpackUpdater(
				world.storage(), world.loader(), null, ModpackUpdater.Source.offline())) {
			ApplyPolicy.RestartPlan plan = row.mode() == Mode.LAUNCH ? updater.launchRestartPlan(applied)
					: updater.restartPlan(applied, row.mode() == Mode.SILENT_CORRECTION);
			assertEquals(row.expectedDemand(), plan.demand(), row.name());
			assertEquals(row.expectedType(), plan.type(), row.name());
			assertEquals(row.expectedGuard(), plan.guard(), row.name());
		}
	}

	private static ModpackApply.Applied applied(
			InstallKind kind,
			Set<UpdatePlan.RestartReason> reasons,
			Set<String> changedPaths,
			boolean touchedStandardEarlyServiceMod) {
		Changelogs changelogs = new Changelogs();
		changelogs.replaceWith(changes(changedPaths));
		return new ModpackApply.Applied(changelogs, kind, reasons, touchedStandardEarlyServiceMod);
	}

	private static ChangeSet changes(Set<String> paths) {
		List<ChangeSet.Change> changes = new ArrayList<>();
		for (String path : paths) {
			byte[] bytes = path.getBytes(StandardCharsets.UTF_8);
			changes.add(
					new ChangeSet.Change(
							path, ChangeSet.Kind.ADDED,
							List.of(
									new ChangeSet.Occurrence(
											"test", path, bytes.length, null, null, HashUtils.sha1(bytes), null,
											List.of(), List.of()))));
		}
		return ChangeSet.of(changes);
	}

	@Test
	void repeatedIdenticalLaunchRestartsAreSuppressedAfterTwoAllowedOnes() throws Exception {
		World world = world();
		ModpackApply.Applied applied = applied(
				InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_VERSION), Set.of(), false);
		try (ModpackUpdater updater = new ModpackUpdater(
				world.storage(), world.loader(), null, ModpackUpdater.Source.offline())) {
			assertEquals(ApplyPolicy.RestartGuard.ALLOW, updater.launchRestartPlan(applied).guard());
			assertEquals(ApplyPolicy.RestartGuard.ALLOW, updater.launchRestartPlan(applied).guard());
			ApplyPolicy.RestartPlan suppressed = updater.launchRestartPlan(applied);
			assertEquals(RestartDemand.REQUIRED, suppressed.demand());
			assertEquals(
					ApplyPolicy.RestartGuard.SUPPRESSED, suppressed.guard(),
					"the third identical restart is suppressed");
		}
	}

	@Test
	void aLaunchRestartFailsClosedWhenTheLoopGuardCannotRecordState() throws Exception {
		World world = world();
		Files.deleteIfExists(world.storage().runtimeFile());
		Files.createDirectory(world.storage().runtimeFile());
		ModpackApply.Applied applied = applied(
				InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_VERSION), Set.of(), false);
		try (ModpackUpdater updater = new ModpackUpdater(
				world.storage(), world.loader(), null, ModpackUpdater.Source.offline())) {
			ApplyPolicy.RestartPlan plan = updater.launchRestartPlan(applied);
			assertEquals(RestartDemand.REQUIRED, plan.demand());
			assertEquals(ApplyPolicy.RestartGuard.FAILED, plan.guard());
		}
	}

	// --- launch vs in-game restart type: the two opposite orderings ---

	private record RestartTypeRow(
			String name,
			InstallKind installKind,
			Set<UpdatePlan.RestartReason> reasons,
			UpdateType expectedLaunch,
			UpdateType expectedInGame) {}

	static Stream<RestartTypeRow> restartTypeRows() {
		return Stream.of(
				// A first install that also carries SELECTED_MODPACK is the one row where the two orderings disagree: launch
				// names the fresh pack FULL, in-game lets the player's explicit selection outrank it and names it SELECT. Both
				// rows below are load-bearing; changing either ordering breaks one of the two flows.
				new RestartTypeRow(
						"a first install that selects its pack is a full launch restart but an in-game selection",
						InstallKind.FIRST_INSTALL, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), UpdateType.FULL,
						UpdateType.SELECT),
				new RestartTypeRow(
						"an installed selection change is a selection in both flows", InstallKind.INSTALLED,
						Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), UpdateType.SELECT, UpdateType.SELECT),
				new RestartTypeRow(
						"a first install without a selection is a full download in both flows",
						InstallKind.FIRST_INSTALL, Set.of(), UpdateType.FULL, UpdateType.FULL),
				new RestartTypeRow(
						"an ordinary installed update is an update in both flows", InstallKind.INSTALLED, Set.of(),
						UpdateType.UPDATE, UpdateType.UPDATE),
				new RestartTypeRow(
						"a launcher switch does not change the restart type", InstallKind.INSTALLED,
						Set.of(UpdatePlan.RestartReason.CHANGED_LOADER_VERSION), UpdateType.UPDATE, UpdateType.UPDATE));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("restartTypeRows")
	void restartType(RestartTypeRow row) {
		assertEquals(row.expectedLaunch(), ApplyPolicy.launchRestartType(row.installKind(), row.reasons()), row.name());
		assertEquals(row.expectedInGame(), ApplyPolicy.inGameRestartType(row.installKind(), row.reasons()), row.name());
	}

	// --- ModpackSync.Verdict.silentCorrection: only a drifted projection corrects silently ---

	private enum VerdictScenario {
		FRESH, UNCHANGED, PROJECTION_DRIFT, NEW_GENERATION, POLICY_ONLY_GENERATION, MISSING_PROJECTION, EDITABLE_DRIFT
	}

	private record VerdictRow(
			String name,
			VerdictScenario scenario,
			boolean needsWork,
			boolean firstInstall,
			boolean activeProjectionMissing,
			boolean silentCorrection) {}

	static Stream<VerdictRow> verdictRows() {
		return Stream.of(
				new VerdictRow(
						"a fresh instance needs the first install and is not silent", VerdictScenario.FRESH, true, true,
						true, false),
				new VerdictRow(
						"an unchanged installed pack needs nothing and is not silent", VerdictScenario.UNCHANGED, false,
						false, false, false),
				new VerdictRow(
						"a drifted projection is a silent correction", VerdictScenario.PROJECTION_DRIFT, true, false,
						false, true),
				new VerdictRow(
						"a new generation is not a silent correction", VerdictScenario.NEW_GENERATION, true, false,
						false, false),
				new VerdictRow(
						"a republish that changes none of this client's files commits silently",
						VerdictScenario.POLICY_ONLY_GENERATION, true, false, false, true),
				new VerdictRow(
						"a missing projection is not a silent correction", VerdictScenario.MISSING_PROJECTION, true,
						false, true, false),
				new VerdictRow(
						"an editable drift needs no work and is not silent", VerdictScenario.EDITABLE_DRIFT, false,
						false, false, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("verdictRows")
	void verdict(VerdictRow row) throws Exception {
		World world = world();
		SelectedModpackTarget base = target(world, null, files(CONFIG, "base"), "1.20.1");
		SelectedModpackTarget target = base;
		switch (row.scenario()) {
			case FRESH -> {
			}
			case UNCHANGED -> install(world, base);
			case PROJECTION_DRIFT -> {
				install(world, base);
				Path file = world.storage().activeDirectory().resolve(CONFIG);
				ImmutableFiles.deleteIfExists(file);
				Files.writeString(file, "damaged", StandardCharsets.UTF_8);
			}
			case NEW_GENERATION -> {
				install(world, base);
				target = target(world, base, files(CONFIG, "base", ADDED, "added"), "1.20.1");
			}
			case POLICY_ONLY_GENERATION -> {
				install(world, base);
				target = TestPacks.generation(
						world.storage(), PACK, "fabric", "0.16.0", "1.20.1", files(CONFIG, "base"), Set.of(), base,
						base.document().createdAt().plusSeconds(1), "renamed");
				assertNotEquals(base.document().policySha1(), target.document().policySha1());
			}
			case MISSING_PROJECTION -> {
				install(world, base);
				deleteTree(world.storage().activeDirectory());
			}
			case EDITABLE_DRIFT -> {
				SelectedModpackTarget editable = target(world, null, files(CONFIG, "editable"), "1.20.1", true);
				install(world, editable);
				target = editable;
				Files.writeString(world.storage().gamePath(CONFIG), "player edit", StandardCharsets.UTF_8);
			}
		}

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(target, null);

		assertEquals(row.needsWork(), verdict.needsWork(), row.name());
		assertEquals(row.firstInstall(), verdict.firstInstall(), row.name());
		assertEquals(row.activeProjectionMissing(), verdict.activeProjectionMissing(), row.name());
		assertEquals(row.silentCorrection(), verdict.silentCorrection(), row.name());
	}

	private static void deleteTree(Path directory) throws IOException {
		try (Stream<Path> walk = Files.walk(directory)) {
			for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) ImmutableFiles.deleteIfExists(path);
		}
	}

	// --- shared plumbing ---

	private static ModpackUpdater open(World world, SelectedModpackTarget target, boolean offline) {
		if (offline) {
			return new ModpackUpdater(world.storage(), world.loader(), target, ModpackUpdater.Source.offline());
		}
		return new ModpackUpdater(
				world.storage(), world.loader(), target, ModpackUpdater.Source.live(connection(), new NoopTransport()));
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		InetSocketAddress address = InetSocketAddress.createUnresolved("127.0.0.1", 25565);
		return new ConnectionJsons.ConnectionInfo(address, address, ModpackConnectionMode.HTTP, null);
	}

	/** Never reached: every object the launch plans need is already in the local store. */
	private static final class NoopTransport implements PackTransport {
		@Override
		public CompletableFuture<Path> downloadObject(
				byte[] sha1Hex,
				Path destination,
				long fileSize,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("No wire in the apply policy test"));
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(
				byte[] sha1Hex,
				Path destination,
				long maxBytes,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("No wire in the apply policy test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				DocumentConditional conditional,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("No wire in the apply policy test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				DocumentConditional conditional,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("No wire in the apply policy test"));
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
