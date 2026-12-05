package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.*;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The planner is one pure decision table: every row is an input and the exact plan it must produce. The fixture builders
 * keep the manifests, ledgers and observations small enough that a row reads as the rule it pins.
 */
class PlannerTableTest {
	static final String T = "1111111111111111111111111111111111111111";
	static final String O = "2222222222222222222222222222222222222222";
	static final String X = "3333333333333333333333333333333333333333";
	static final String PACK = "abc1234";

	@TempDir
	Path temporaryDirectory;

	@FunctionalInterface
	interface Action {
		UpdatePlan run() throws Exception;
	}

	@FunctionalInterface
	interface Check {
		void verify(UpdatePlan plan) throws Exception;
	}

	record Case(String name, Action action, Check check) {}

	@ParameterizedTest(name = "{0}")
	@MethodSource("cases")
	void plans(Case row) throws Exception {
		row.check().verify(row.action().run());
	}

	static Stream<Case> cases() {
		return Stream.of(
				// ---- install shape and restart demand ----
				new Case("initial install requests restart", () -> UpdatePlanner.plan(input(with("mods/new.jar", item("mods/new.jar", T, 9, false), present("mods/new.jar", T, 9)), Map.of())),
						plan -> assertTrue(plan.restartReasons().contains(RestartReason.SELECTED_MODPACK))),
				new Case("a config-only group change requests no restart", () -> {
					ModpackJsons.ModpackContentFields installed = with("config/example.toml", item("config/example.toml", T, 9, false), present("config/example.toml", T, 9));
					installed.selectedGroups = Set.of("group-a");
					ModpackJsons.ModpackContentFields target = with("config/example.toml", item("config/example.toml", T, 9, false), present("config/example.toml", T, 9));
					target.selectedGroups = Set.of("group-b");
					return UpdatePlanner.plan(input(installed, target, Map.of()));
				}, plan -> assertEquals(Set.of(RestartReason.CHANGED_GROUP_SELECTION), plan.restartReasons())),
				new Case("a mod-shaped file outside mods installs at its declared path", () -> UpdatePlanner.plan(input(
						with("resourcepacks/mod-shaped-pack.jar", item("resourcepacks/mod-shaped-pack.jar", T, 9, false), present("resourcepacks/mod-shaped-pack.jar", T, 9)), Map.of())), plan -> {
							assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("resourcepacks/mod-shaped-pack.jar")
									&& op.operation() == OperationType.INSTALL_OBJECT && T.equals(op.expectedHash())));
							assertFalse(plan.restartReasons().contains(RestartReason.CORRECTED_FILE_LOCATIONS));
						}),
				new Case("a generic file inside mods installs at its declared path", () -> UpdatePlanner.plan(
						input(with("mods/README.txt", item("mods/README.txt", T, 9, false), present("mods/README.txt", T, 9)), Map.of())),
						plan -> assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR
								&& op.relativePath().equals("mods/README.txt") && op.operation() == OperationType.INSTALL_OBJECT && T.equals(op.expectedHash())))),

				// ---- local mod consent ----
				new Case("first-install consent preserves and removes an observed local mod", () -> {
					String path = "mods/local.jar";
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, withNoItems(), files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(), List.of(), List.of(),
							List.of(), List.of(), null, config(), ExistingMods.archive(Set.of(path))));
				}, plan -> {
					assertEquals(List.of(PlanRows.preservation(Root.GAME_DIR, "mods/local.jar", O, 8, PreservationProof.PLAYER_CONSENT)), PlanRows.preservations(plan));
					assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/local.jar")
							&& op.operation() == OperationType.DELETE && O.equals(op.expectedExistingHash())));
					assertTrue(plan.restartReasons().contains(RestartReason.REMOVED_LOCAL_MODS));
				}),
				new Case("archive consent for a path that vanished plans nothing", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null, withNoItems(), Map.of(), Set.of(), List.of(), List.of(),
						List.of(), List.of(), null, config(), ExistingMods.archive(Set.of("mods/local.jar")))), plan -> {
							assertTrue(plan.operations().isEmpty());
							assertTrue(PlanRows.preservations(plan).isEmpty());
						}),
				new Case("first-install consent removes a local jar the pack claims", () -> {
					String path = "mods/shared.jar";
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, with(path, item(path, T, 9, false), present(path, T, 9)),
							files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(), ExistingMods.archive(Set.of(path))));
				}, plan -> {
					FileEdit live = plan.operations().stream().filter(value -> value.root() == Root.GAME_DIR && value.relativePath().equals("mods/shared.jar")).findFirst().orElseThrow();
					assertEquals(OperationType.DELETE, live.operation());
					assertEquals(O, live.expectedExistingHash());
					assertTrue(plan.files().stream().anyMatch(value -> value.root() == Root.PROJECTION && value.relativePath().equals("mods/shared.jar")
							&& value.operation() == OperationType.INSTALL_OBJECT && T.equals(value.expectedHash())));
					assertEquals(PreservationProof.PLAYER_CONSENT, PlanRows.preservations(plan).get(0).preservation());
				}),
				new Case("pack-switch consent preserves and removes an observed local mod", () -> {
					String path = "mods/local.jar";
					return UpdatePlanner.plan(new UpdatePlanner.Input(packManifest("oldpack", Map.of()), packManifest("newpack", Map.of()),
							files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(), ExistingMods.archive(Set.of(path))));
				}, plan -> {
					assertEquals(List.of(PlanRows.preservation(Root.GAME_DIR, "mods/local.jar", O, 8, PreservationProof.PLAYER_CONSENT)), PlanRows.preservations(plan));
					assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/local.jar")
							&& op.operation() == OperationType.DELETE && O.equals(op.expectedExistingHash())));
				}),
				new Case("first-install consent skips a pinned live mod", () -> {
					ClientConfigJsons.ClientConfigFieldsV3 pinned = config();
					pinned.pinnedModIds = List.of("controlify");
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, withNoItems(), files(Map.of(new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))), Set.of(), List.of(),
							List.of(mod("mods/local.jar", O, "controlify")), List.of(), List.of(), null, pinned, ExistingMods.archive(Set.of("mods/local.jar"))));
				}, plan -> {
					assertTrue(PlanRows.preservations(plan).isEmpty());
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/local.jar")));
				}),

				// ---- pins and duplicate resolution ----
				new Case("a pinned live jar is not deleted on a same-id duplicate", () -> {
					ClientConfigJsons.ClientConfigFieldsV3 pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					ModpackJsons.ModpackContentFields target = with("mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9));
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, target, files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9),
							new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))), Set.of(),
							List.of(mod("mods/server.jar", T, "sodium")), List.of(mod("mods/local.jar", O, "sodium")), List.of(), List.of(), null, pinned));
				}, plan -> {
					assertTrue(plan.conflicts().isEmpty());
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR
							&& (op.relativePath().equals("mods/local.jar") || op.relativePath().equals("mods/server.jar"))));
				}),
				new Case("a pinned live jar survives the pack dropping the mod", () -> {
					ClientConfigJsons.ClientConfigFieldsV3 pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					return UpdatePlanner.plan(new UpdatePlanner.Input(
							with("mods/server.jar", item("mods/server.jar", O, 8, false), present("mods/server.jar", O, 8)),
							withNoItems(tombstone("mods/server.jar", O, 8)),
							files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(O, 8), new FileKey(Root.GAME_DIR, "mods/server.jar"), state(O, 8))), Set.of(),
							List.of(), List.of(mod("mods/server.jar", O, "sodium")), List.of(), List.of(), null, pinned));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/server.jar")));
					assertTrue(plan.files().stream().anyMatch(file -> file.root() == Root.PROJECTION && file.relativePath().equals("mods/server.jar") && file.after() == null));
					assertTrue(plan.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals("mods/server.jar") && file.after() != null));
				}),
				new Case("a pinned edited live jar survives the pack dropping the mod", () -> {
					ClientConfigJsons.ClientConfigFieldsV3 pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					ModpackJsons.ModpackContentFields installed = with("mods/server.jar", item("mods/server.jar", O, 8, true), present("mods/server.jar", O, 8));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, withNoItems(tombstone("mods/server.jar", O, 8)),
							files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(O, 8), new FileKey(Root.GAME_DIR, "mods/server.jar"), state(X, 8),
									new FileKey(Root.OVERLAY, "mods/server.jar"), state(X, 8))),
							Set.of(), List.of(), List.of(mod("mods/server.jar", X, "sodium")), List.of(), List.of(),
							new UpdatePlanner.SelectionContext(installed.modpackId, installed, Map.of("mods/server.jar", state(X, 8))), pinned));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/server.jar")));
					assertTrue(plan.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals("mods/server.jar") && X.equals(file.expectedHash())));
				}),
				new Case("an unpinned edited live copy still follows the pack off mods", () -> {
					ModpackJsons.ModpackContentFields installed = with("mods/server.jar", item("mods/server.jar", O, 8, true), present("mods/server.jar", O, 8));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, withNoItems(tombstone("mods/server.jar", O, 8)),
							files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(O, 8), new FileKey(Root.GAME_DIR, "mods/server.jar"), state(X, 8),
									new FileKey(Root.OVERLAY, "mods/server.jar"), state(X, 8))),
							Set.of(), List.of(), List.of(mod("mods/server.jar", X, "sodium")), List.of(), List.of(),
							new UpdatePlanner.SelectionContext(installed.modpackId, installed, Map.of("mods/server.jar", state(X, 8))), config()));
				}, plan -> assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/server.jar")
						&& op.operation() == OperationType.DELETE && X.equals(op.expectedExistingHash())))),
				new Case("a fresh client keeps a pinned jar that matches a server tombstone", () -> {
					ClientConfigJsons.ClientConfigFieldsV3 pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, withNoItems(tombstone("mods/removed.jar", O, 8)),
							files(Map.of(new FileKey(Root.GAME_DIR, "mods/removed.jar"), state(O, 8))), Set.of(), List.of(),
							List.of(mod("mods/removed.jar", O, "sodium")), List.of(), List.of(), null, pinned));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/removed.jar")));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}),
				new Case("first install preserves an unowned same-id mod", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9)),
						files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))), Set.of(),
						List.of(mod("mods/server.jar", T, "sodium")), List.of(mod("mods/local.jar", O, "sodium")), List.of(), List.of(), null, config())),
						plan -> {
							assertEquals(1, plan.conflicts().size());
							assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/local.jar")
									&& op.operation() == OperationType.DELETE && O.equals(op.expectedExistingHash())));
						}),
				new Case("a byte-identical live copy is deleted without conflict or vault", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9)),
						files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "mods/server.jar"), state(T, 9))), Set.of(),
						List.of(mod("mods/server.jar", T, "sodium")), List.of(mod("mods/server.jar", T, "sodium")), List.of(), List.of(), null, config())),
						plan -> {
							assertTrue(plan.conflicts().isEmpty());
							assertTrue(PlanRows.preservations(plan).isEmpty());
							assertTrue(plan.restartReasons().contains(RestartReason.REMOVED_DUPLICATE_MODS));
							FileEdit delete = plan.operations().stream().filter(op -> op.root() == Root.GAME_DIR).findFirst().orElseThrow();
							assertEquals(OperationType.DELETE, delete.operation());
							assertEquals(T, delete.expectedExistingHash());
						}),
				// The rule pinned by this row: byte-identical at the same path exempts the duplicate only when no dependency keeps it.
				new Case("a kept byte-identical duplicate still raises its conflict when the target does not match", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/shared.jar", item("mods/shared.jar", T, 9, false), present("mods/shared.jar", T, 9)),
						files(Map.of(new FileKey(Root.PROJECTION, "mods/shared.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "mods/shared.jar"), state(X, 9),
								new FileKey(Root.GAME_DIR, "mods/provider.jar"), state(X, 8))),
						Set.of(), List.of(mod("mods/shared.jar", T, "shared")),
						List.of(mod("mods/shared.jar", T, "shared"), mod("mods/provider.jar", X, "provider", "shared")), List.of(), List.of(), null, config())),
						plan -> {
							assertEquals(1, plan.conflicts().size());
							assertEquals("mods/shared.jar", plan.conflicts().get(0).sourcePath());
							assertEquals("mods/shared.jar", plan.conflicts().get(0).targetPath());
							assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR
									&& op.relativePath().equals("mods/shared.jar") && op.operation() == OperationType.DELETE));
						}),
				new Case("duplicate resolution picks the higher-version pack mod per source file", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/old-pack.jar", item("mods/old-pack.jar", O, 8, false), present("mods/old-pack.jar", O, 8), "mods/new-pack.jar", item("mods/new-pack.jar", T, 9, false),
								present("mods/new-pack.jar", T, 9)),
						files(Map.of(new FileKey(Root.PROJECTION, "mods/old-pack.jar"), state(O, 8), new FileKey(Root.PROJECTION, "mods/new-pack.jar"), state(T, 9),
								new FileKey(Root.GAME_DIR, "mods/local.jar"), state(X, 7))),
						Set.of(), List.of(modVersion("mods/old-pack.jar", O, "sodium", "1.0.0"), modVersion("mods/new-pack.jar", T, "sodium", "2.0.0")), List.of(mod("mods/local.jar", X, "sodium")),
						List.of(), List.of(), null, config())), plan -> {
							assertEquals(1, plan.conflicts().size());
							assertEquals("mods/local.jar", plan.conflicts().get(0).sourcePath());
							assertEquals("mods/new-pack.jar", plan.conflicts().get(0).targetPath());
						}),
				new Case("pack content never installs an automodpack jar", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/automodpack-from-pack.jar", item("mods/automodpack-from-pack.jar", T, 9, false), present("mods/automodpack-from-pack.jar", T, 9),
								"mods/other.jar", item("mods/other.jar", X, 7, false), present("mods/other.jar", X, 7)),
						files(Map.of(new FileKey(Root.GAME_DIR, "mods/automodpack-running.jar"), state(O, 8))), Set.of("mods/automodpack-from-pack.jar"),
						List.of(mod("mods/automodpack-from-pack.jar", T, "automodpack"), mod("mods/other.jar", X, "other")), List.of(mod("mods/automodpack-running.jar", O, "automodpack")),
						List.of(), List.of(), null, config())), plan -> {
							assertTrue(plan.files().stream().noneMatch(op -> op.relativePath().equals("mods/automodpack-from-pack.jar")));
							assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/automodpack-running.jar")));
							assertTrue(plan.files().stream().anyMatch(op -> op.relativePath().equals("mods/other.jar") && op.operation() == OperationType.INSTALL_OBJECT));
							assertTrue(plan.conflicts().isEmpty());
						}),
				new Case("an already projected automodpack jar is removed", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/automodpack-from-pack.jar", item("mods/automodpack-from-pack.jar", T, 9, false), present("mods/automodpack-from-pack.jar", T, 9)),
						files(Map.of(new FileKey(Root.PROJECTION, "mods/automodpack-from-pack.jar"), state(T, 9))), Set.of(),
						List.of(mod("mods/automodpack-from-pack.jar", T, "automodpack_mod")), List.of(), List.of(), List.of(), null, config())), plan -> {
							assertTrue(plan.files().stream().anyMatch(op -> op.root() == Root.PROJECTION && op.relativePath().equals("mods/automodpack-from-pack.jar")
									&& op.operation() == OperationType.DELETE));
							assertTrue(plan.restartReasons().contains(RestartReason.REMOVED_DUPLICATE_MODS));
						}),

				// ---- projection cleanup and tombstones ----
				new Case("unlisted projection files that were never installed are deleted", () -> {
					Map<FileKey, FileState> files = new LinkedHashMap<>();
					files.put(new FileKey(Root.PROJECTION, "mods/existing.jar"), state(T, 9));
					files.put(new FileKey(Root.PROJECTION, "shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt"), state(O, 8));
					ModpackJsons.ModpackContentFields manifest = with("mods/existing.jar", item("mods/existing.jar", T, 9, false), present("mods/existing.jar", T, 9));
					return UpdatePlanner.plan(input(manifest, manifest, files));
				}, plan -> {
					assertTrue(plan.files().stream().anyMatch(op -> op.root() == Root.PROJECTION && op.relativePath().equals("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt")
							&& op.operation() == OperationType.DELETE));
					assertFalse(plan.files().stream().anyMatch(file -> file.root() == Root.PROJECTION
							&& file.relativePath().equals("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt") && file.after() != null));
				}),
				new Case("cleanup uses the historical hash and size for managed files", () -> {
					ModpackJsons.ModpackContentFields target = with("mods/new.jar", item("mods/new.jar", T, 9, false), present("mods/new.jar", T, 9),
							"config/kept.json", item("config/kept.json", X, 4, false), present("config/kept.json", X, 4));
					target.ownershipLedger = ledger(tombstone("mods/old.jar", O, 8), present("mods/new.jar", T, 9), present("config/kept.json", X, 4));
					ModpackJsons.ModpackContentFields installed = with("mods/old.jar", item("mods/old.jar", O, 8, false), present("mods/old.jar", O, 8));
					return UpdatePlanner.plan(input(installed, target, files(Map.of(new FileKey(Root.GAME_DIR, "mods/old.jar"), state(O, 8),
							new FileKey(Root.PROJECTION, "mods/new.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "config/kept.json"), state(X, 4)))));
				}, plan -> {
					assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/old.jar")
							&& op.operation() == OperationType.DELETE && O.equals(op.expectedExistingHash())));
					assertTrue(plan.restartReasons().contains(RestartReason.REMOVED_STANDARD_MODS));
					assertEquals(1, plan.restartReasons().size());
					FileEdit preserved = PlanRows.preservations(plan).get(0);
					assertEquals("mods/old.jar", preserved.relativePath());
					assertEquals(O, preserved.expectedExistingHash());
					assertEquals(PreservationProof.ACTIVE_LEDGER, preserved.preservation());
					FileEdit capture = PlanRows.baselineCaptures(plan).get(0);
					assertEquals("mods/old.jar", capture.relativePath());
					assertEquals(O, capture.expectedExistingHash());
				}),
				new Case("installed packs do not delete an edited replacement", () -> {
					ModpackJsons.ModpackContentFields installed = with("mods/sodium.jar", item("mods/sodium.jar", O, 8, false), present("mods/sodium.jar", O, 8));
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone("mods/sodium.jar", O, 8));
					return UpdatePlanner.plan(input(installed, target, files(Map.of(new FileKey(Root.GAME_DIR, "mods/sodium.jar"), state(X, 8)))));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/sodium.jar") && op.operation() == OperationType.DELETE));
					assertTrue(plan.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals("mods/sodium.jar") && file.after() != null));
				}),
				new Case("a disabled group file is outside client cleanup scope", () -> {
					ModpackJsons.ModpackContentFields installed = withNoItems(present("config/connector.json", O, 8));
					ModpackJsons.ModpackContentFields target = withNoItems(present("config/connector.json", O, 8));
					return UpdatePlanner.plan(input(installed, target, files(Map.of(new FileKey(Root.GAME_DIR, "config/connector.json"), state(O, 8)))));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("config/connector.json")));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}),
				new Case("a fresh client may remove only exact server-known tombstone bytes", () -> {
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone("mods/removed.jar", O, 8));
					return UpdatePlanner.plan(input(target, files(Map.of(new FileKey(Root.GAME_DIR, "mods/removed.jar"), state(O, 8),
							new FileKey(Root.GAME_DIR, "mods/unrelated.jar"), state(X, 8)))));
				}, plan -> {
					assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/removed.jar") && op.operation() == OperationType.DELETE));
					assertEquals(PreservationProof.SERVER_LEDGER, PlanRows.preservations(plan).get(0).preservation());
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/unrelated.jar")));
				}),
				new Case("a tombstone deletes the live copy it observes and nothing else", () -> {
					String path = "config/example-client.toml";
					ModpackJsons.ModpackContentFields target = with(path, item(path, T, 4, true), new OwnershipLedger.Entry[0]);
					FileKey tombstone = new FileKey(Root.OVERLAY, path);
					Map<FileKey, FileState> files = Map.of(tombstone, new FileState(null, -1, false), new FileKey(Root.GAME_DIR, path), state(X, 4));
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(), ExistingMods.NONE));
				}, plan -> {
					assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.operation() == OperationType.DELETE && X.equals(op.expectedExistingHash())));
					UpdatePlan withoutLive = UpdatePlanner.plan(new UpdatePlanner.Input(null, with("config/example-client.toml", item("config/example-client.toml", T, 4, true),
							new OwnershipLedger.Entry[0]), Map.of(new FileKey(Root.OVERLAY, "config/example-client.toml"), new FileState(null, -1, false)), Set.of(), List.of(), List.of(),
							List.of(), List.of(), null, config(), ExistingMods.NONE));
					assertTrue(withoutLive.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR));
				}),
				new Case("edited editable files become lineage overlays", () -> {
					String path = "config/settings.json";
					String editedOld = "5".repeat(40), editedTarget = "6".repeat(40);
					ModpackJsons.ModpackContentFields target = packManifest(PACK, Map.of(path, item(path, T, 7, true)), present(path, T, 7));
					ModpackJsons.ModpackContentFields previous = packManifest("old1234", Map.of(path, item(path, O, 6, true)), present(path, O, 6));
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, target, files(Map.of(new FileKey(Root.GAME_DIR, path), state(editedTarget, 7),
							new FileKey(Root.PROJECTION, path), state(editedTarget, 7), new FileKey(Root.OVERLAY, path), state(editedOld, 6))), Set.of(), List.of(), List.of(), List.of(),
							List.of(), new UpdatePlanner.SelectionContext("old1234", previous), config()));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.OVERLAY));
					assertTrue(plan.files().stream().anyMatch(file -> file.root() == Root.OVERLAY && file.relativePath().equals("config/settings.json")
							&& "5".repeat(40).equals(file.expectedHash())));
					assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/settings.json")
							&& op.expectedHash().equals("5".repeat(40))));
					assertTrue(plan.restartReasons().contains(RestartReason.SELECTED_MODPACK));
				}),
				new Case("editable mods materialize in the working directory on first install", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/edit.jar", item("mods/edit.jar", T, 9, true), present("mods/edit.jar", T, 9), "mods/locked.jar", item("mods/locked.jar", X, 9, false),
								present("mods/locked.jar", X, 9)),
						Map.of(), Set.of(), List.of(mod("mods/edit.jar", T, "edit"), mod("mods/locked.jar", X, "locked")), List.of(), List.of(), List.of(), null, config())),
						plan -> {
							assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/edit.jar")
									&& op.operation() == OperationType.INSTALL_OBJECT));
							assertFalse(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/locked.jar")));
						}),
				new Case("edited editable mods are not duplicate-resolved", () -> {
					String path = "mods/edit.jar";
					ModpackJsons.ModpackContentFields installed = packManifest(PACK, Map.of(path, item(path, O, 9, true)), present(path, O, 9));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, installed, files(Map.of(new FileKey(Root.PROJECTION, path), state(O, 9),
							new FileKey(Root.GAME_DIR, path), state(X, 9), new FileKey(Root.OVERLAY, path), state(X, 9))), Set.of(),
							List.of(mod(path, O, "edit")), List.of(mod(path, X, "edit")), List.of(), List.of(), new UpdatePlanner.SelectionContext(PACK, installed, Map.of()), config()));
				}, plan -> {
					assertTrue(plan.conflicts().isEmpty());
					assertFalse(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/edit.jar")
							&& op.operation() == OperationType.DELETE));
					assertTrue(plan.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals("mods/edit.jar") && X.equals(file.expectedHash())));
				}),

				// ---- generated copies ----
				new Case("generated copies are removed only when their owned bytes still match", () -> {
					Map<FileKey, FileState> files = files(Map.of(new FileKey(Root.GAME_DIR, "mods/nested-old.jar"), state(O, 8),
							new FileKey(Root.GAME_DIR, "mods/nested-edited.jar"), state(X, 8), new FileKey(Root.GAME_DIR, "mods/local.jar"), state(T, 9)));
					return planWithGeneratedCopies(withNoItems(), files, List.of(new NestedCopy("mods/nested-old.jar", O, 8), new NestedCopy("mods/nested-edited.jar", O, 8)), List.of());
				}, plan -> {
					assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/nested-old.jar")
							&& op.operation() == OperationType.DELETE && O.equals(op.expectedExistingHash())));
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/nested-edited.jar")));
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/local.jar")));
				}),
				new Case("generated copy replacement is pinned to the previously owned bytes", () -> {
					Map<FileKey, FileState> files = files(Map.of(new FileKey(Root.GAME_DIR, "mods/nested.jar"), state(O, 8)));
					return planWithGeneratedCopies(withNoItems(), files, List.of(new NestedCopy("mods/nested.jar", O, 8)), List.of(new NestedCopy("mods/nested.jar", T, 9)));
				}, plan -> {
					FileEdit operation = plan.operations().stream().filter(value -> value.root() == Root.GAME_DIR && value.relativePath().equals("mods/nested.jar")).findFirst().orElseThrow();
					assertEquals(OperationType.INSTALL_OBJECT, operation.operation());
					assertEquals(T, operation.expectedHash());
					assertEquals(O, operation.expectedExistingHash());
				}),
				new Case("a generated copy does not overwrite an unowned local file", () -> {
					Map<FileKey, FileState> files = files(Map.of(new FileKey(Root.GAME_DIR, "mods/nested.jar"), state(X, 8)));
					return planWithGeneratedCopies(withNoItems(), files, List.of(), List.of(new NestedCopy("mods/nested.jar", T, 9)));
				}, plan -> assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/nested.jar")))),
				new Case("an absent previous copy installs without expecting the recorded bytes", () -> planWithGeneratedCopies(withNoItems(), Map.of(),
						List.of(new NestedCopy("mods/nested.jar", O, 8)), List.of(new NestedCopy("mods/nested.jar", T, 9))), plan -> {
							FileEdit operation = plan.operations().stream().filter(value -> value.root() == Root.GAME_DIR && value.relativePath().equals("mods/nested.jar")).findFirst().orElseThrow();
							assertEquals(OperationType.INSTALL_OBJECT, operation.operation());
							assertNull(operation.expectedExistingHash());
						}),
				new Case("previous-state candidates carry no collision knowledge and plan zero operations on the live bundle", () -> {
					NestedCopy bundle = new NestedCopy("mods/automodpack-generated.jar", T, 9);
					return planWithGeneratedCopies(withNoItems(), files(Map.of(new FileKey(Root.GAME_DIR, "mods/automodpack-generated.jar"), state(T, 9))), List.of(bundle), List.of(bundle));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/automodpack-generated.jar")));
					assertEquals(1, plan.generatedCopies().size());
					assertEquals("mods/automodpack-generated.jar", plan.generatedCopies().get(0).relativePath());
					assertEquals(T, plan.generatedCopies().get(0).sha1());
				}),
				new Case("a candidate without a surviving collider is dropped", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9)),
						files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))), Set.of(),
						List.of(modVersion("mods/server.jar", T, "sodium", "2.0.0")), List.of(modVersion("mods/local.jar", O, "sodium", "1.0.0")), List.of(),
						List.of(new UpdatePlanner.NestedCandidate(new NestedCopy("mods/nested.jar", T, 9), Set.of(new NestedConflicts.Collider("mods/local.jar", O)))), null, config())),
						plan -> {
							assertTrue(plan.conflicts().stream().anyMatch(conflict -> conflict.sourcePath().equals("mods/local.jar")));
							assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/nested.jar")));
							assertTrue(plan.generatedCopies().isEmpty());
						}),
				new Case("a candidate with one surviving collider is kept", () -> UpdatePlanner.plan(new UpdatePlanner.Input(null,
						with("mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9)),
						files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8),
								new FileKey(Root.GAME_DIR, "mods/other.jar"), state(X, 7))),
						Set.of(), List.of(modVersion("mods/server.jar", T, "sodium", "2.0.0")),
						List.of(modVersion("mods/local.jar", O, "sodium", "1.0.0"), modVersion("mods/other.jar", X, "unrelated", "1.0.0")), List.of(),
						List.of(new UpdatePlanner.NestedCandidate(new NestedCopy("mods/nested.jar", T, 9),
								Set.of(new NestedConflicts.Collider("mods/local.jar", O), new NestedConflicts.Collider("mods/other.jar", X)))),
						null, config())),
						plan -> {
							FileEdit install = plan.operations().stream().filter(value -> value.relativePath().equals("mods/nested.jar")).findFirst().orElseThrow();
							assertEquals(OperationType.INSTALL_OBJECT, install.operation());
							assertEquals(T, install.expectedHash());
							assertEquals(1, plan.generatedCopies().size());
							assertEquals("mods/nested.jar", plan.generatedCopies().get(0).relativePath());
							assertTrue(plan.restartReasons().contains(RestartReason.FIXED_NESTED_MODS));
						}),

				// ---- removal ----
				new Case("removal retires the reserved bundle path even when its bytes drifted", () -> {
					ModpackJsons.ModpackContentFields installed = with("mods/root.jar", item("mods/root.jar", T, 9, false), present("mods/root.jar", T, 9));
					return UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(installed, Map.of(), files(Map.of(
							new FileKey(Root.PROJECTION, "mods/root.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "mods/root.jar"), state(T, 9),
							new FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath()), state(X, 8), new FileKey(Root.GAME_DIR, "mods/local.jar"), state(T, 9))),
							Set.of(), config()));
				}, plan -> {
					FileEdit bundle = plan.operations().stream().filter(op -> op.root() == Root.GAME_DIR && op.relativePath().equals(ModpackPathPolicy.generatedBundlePath())).findFirst().orElseThrow();
					assertEquals(OperationType.DELETE, bundle.operation());
					assertEquals(X, bundle.expectedExistingHash());
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/local.jar")));
					assertTrue(plan.files().stream().noneMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals(ModpackPathPolicy.generatedBundlePath()) && file.after() != null));
					assertTrue(plan.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals("mods/local.jar") && file.after() != null));
					assertTrue(plan.restartReasons().contains(RestartReason.SELECTED_MODPACK));
				}),
				new Case("removal without a copy-state doc still retires the reserved bundle path", () -> {
					ModpackJsons.ModpackContentFields installed = with("mods/root.jar", item("mods/root.jar", T, 9, false), present("mods/root.jar", T, 9));
					return UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(installed, Map.of(), files(Map.of(
							new FileKey(Root.PROJECTION, "mods/root.jar"), state(T, 9), new FileKey(Root.GAME_DIR, "mods/root.jar"), state(T, 9),
							new FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath()), state(O, 8))), Set.of(), config()));
				}, plan -> {
					FileEdit operation = plan.operations().stream().filter(value -> value.root() == Root.GAME_DIR && value.relativePath().equals(ModpackPathPolicy.generatedBundlePath())).findFirst().orElseThrow();
					assertEquals(OperationType.DELETE, operation.operation());
					assertEquals(O, operation.expectedExistingHash());
				}),
				new Case("removal deletes an exact installed live copy when its baseline is missing", () -> {
					String path = "test/server-owned.mp4";
					ModpackJsons.ModpackContentFields installed = with(path, item(path, T, 9, false), present(path, T, 9));
					return UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(installed, Map.of(), files(Map.of(
							new FileKey(Root.PROJECTION, path), state(T, 9), new FileKey(Root.GAME_DIR, path), state(T, 9))), Set.of(), config()));
				}, plan -> assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("test/server-owned.mp4")
						&& op.operation() == OperationType.DELETE && T.equals(op.expectedExistingHash())))),

				// ---- player originals ----
				new Case("removal keeps an edited editable copy when the original cannot be restored", () -> {
					String path = "config/editable.toml";
					ModpackJsons.ModpackContentFields installed = with(path, item(path, T, 9, true), present(path, T, 9));
					Map<String, InstanceTree.TrackedFile> baseline = Map.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, "4".repeat(40), 6));
					return UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(installed, baseline,
							files(Map.of(new FileKey(Root.PROJECTION, path), state(T, 9), new FileKey(Root.OVERLAY, path), state("5".repeat(40), 6),
									new FileKey(Root.GAME_DIR, path), state("5".repeat(40), 6))),
							Set.of(), config()));
				}, plan -> assertEquals(List.of(), plan.operations().stream().filter(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/editable.toml")).toList())),
				new Case("a deselected group file already matching baseline is left alone", () -> {
					String path = "config/connector.json";
					ModpackJsons.ModpackContentFields installed = with(path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("connector");
					Map<String, InstanceTree.TrackedFile> baseline = Map.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, O, 8));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, withNoItems(present(path, O, 8)), files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(),
							List.of(), List.of(), List.of(), List.of(), new UpdatePlanner.SelectionContext(installed.modpackId, installed, Map.of(), baseline, Set.of(O), Set.of(path)), config()));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/connector.json")));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}),
				new Case("a deselected group file restored from baseline is not also preserved", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("connector");
					Map<String, InstanceTree.TrackedFile> baseline = Map.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, withNoItems(present(path, O, 8)), files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(),
							List.of(), List.of(), List.of(), List.of(), new UpdatePlanner.SelectionContext(installed.modpackId, installed, Map.of(), baseline, Set.of(baselineHash), Set.of(path)), config()));
				}, plan -> {
					assertEquals(List.of(), PlanRows.preservations(plan));
					assertEquals("4".repeat(40), plan.operations().stream().filter(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/connector.json")).findFirst().orElseThrow().expectedHash());
				}),
				new Case("a file dropped by an update of the same pack and selection is deleted not given back", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(path, item(path, O, 8, false), present(path, O, 8));
					Map<String, InstanceTree.TrackedFile> baseline = Map.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, withNoItems(tombstone(path, O, 8)), files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(),
							List.of(), List.of(), List.of(), List.of(), new UpdatePlanner.SelectionContext(installed.modpackId, installed, Map.of(), baseline, Set.of(baselineHash), Set.of()), config()));
				}, plan -> {
					assertEquals(OperationType.DELETE, plan.operations().stream().filter(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/connector.json")).findFirst().orElseThrow().operation());
					assertEquals(PreservationProof.ACTIVE_LEDGER, PlanRows.preservations(plan).get(0).preservation());
				}),
				new Case("a file an update drops is deleted even when the update also adds a group", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("main");
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone(path, O, 8));
					target.selectedGroups = Set.of("main", "extras");
					Map<String, InstanceTree.TrackedFile> baseline = Map.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, target, files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(),
							List.of(), List.of(), List.of(), List.of(), new UpdatePlanner.SelectionContext(installed.modpackId, installed, Map.of(), baseline, Set.of(baselineHash), Set.of()), config()));
				}, plan -> assertEquals(OperationType.DELETE, plan.operations().stream().filter(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/connector.json"))
						.findFirst().orElseThrow().operation())),
				new Case("a path an update moves into an unselected group is dropped not given back", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("main");
					ModpackJsons.ModpackContentFields target = withNoItems(present(path, O, 8));
					target.selectedGroups = Set.of("main");
					Map<String, InstanceTree.TrackedFile> baseline = Map.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(new UpdatePlanner.Input(installed, target, files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))), Set.of(),
							List.of(), List.of(), List.of(), List.of(), new UpdatePlanner.SelectionContext(installed.modpackId, installed, Map.of(), baseline, Set.of(baselineHash), Set.of()), config()));
				}, plan -> assertEquals(OperationType.DELETE, plan.operations().stream().filter(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/connector.json"))
						.findFirst().orElseThrow().operation())),

				// ---- server tombstones ----
				new Case("first install cleans tombstones from long ago", () -> UpdatePlanner.plan(input(pack("abc1234", tombstone("mods/old.jar", O, 8), tombstone("config/old.toml", O, 8)),
						files(Map.of(new FileKey(Root.GAME_DIR, "mods/old.jar"), state(O, 8), new FileKey(Root.GAME_DIR, "config/old.toml"), state(O, 8))))), plan -> {
							assertDelete(plan, "mods/old.jar");
							assertDelete(plan, "config/old.toml");
							assertTrue(PlanRows.preservations(plan).stream().allMatch(preservation -> preservation.preservation() == PreservationProof.SERVER_LEDGER));
						}),
				new Case("an update cleans only tombstones new since the installed version", () -> {
					ModpackJsons.ModpackContentFields installed = pack("abc1234", present("mods/kept.jar", "7".repeat(40), 8), present("mods/dropped.jar", "6".repeat(40), 8));
					installed.list = Set.of(item("mods/kept.jar", "7".repeat(40), 8, false), item("mods/dropped.jar", "6".repeat(40), 8, false));
					ModpackJsons.ModpackContentFields target = pack("abc1234", present("mods/kept.jar", "7".repeat(40), 8), tombstone("mods/dropped.jar", "6".repeat(40), 8),
							tombstone("mods/away.jar", O, 8));
					target.list = Set.of(item("mods/kept.jar", "7".repeat(40), 8, false));
					return UpdatePlanner.plan(input(installed, target, files(Map.of(new FileKey(Root.GAME_DIR, "mods/kept.jar"), state("7".repeat(40), 8),
							new FileKey(Root.GAME_DIR, "mods/away.jar"), state(O, 8), new FileKey(Root.GAME_DIR, "mods/dropped.jar"), state("6".repeat(40), 8)))));
				}, plan -> {
					assertDelete(plan, "mods/away.jar");
					assertDelete(plan, "mods/dropped.jar");
					assertTrue(op(plan, "mods/kept.jar").filter(operation -> operation.operation() == OperationType.DELETE).isEmpty());
				}),
				new Case("an update cleans a hand-dropped copy of a newly deleted version", () -> {
					ModpackJsons.ModpackContentFields installed = pack("abc1234", present("mods/lib.jar", "7".repeat(40), 8));
					installed.list = Set.of(item("mods/lib.jar", "7".repeat(40), 8, false));
					return UpdatePlanner.plan(input(installed, pack("abc1234", tombstone("mods/lib.jar", O, 8, "7".repeat(40))),
							files(Map.of(new FileKey(Root.GAME_DIR, "mods/lib.jar"), state(O, 8)))));
				}, plan -> assertDelete(plan, "mods/lib.jar")),
				new Case("an update never reapplies an old tombstone so a config the player put back stays", () -> {
					ModpackJsons.ModpackContentFields installed = pack("abc1234", tombstone("config/needed.toml", O, 8));
					return UpdatePlanner.plan(input(installed, pack("abc1234", tombstone("config/needed.toml", O, 8), present("config/new.toml", "7".repeat(40), 8)),
							files(Map.of(new FileKey(Root.GAME_DIR, "config/needed.toml"), state(O, 8)))));
				}, plan -> assertTrue(op(plan, "config/needed.toml").isEmpty())),
				new Case("a path shipped again and deleted again while away is new again", () -> {
					ModpackJsons.ModpackContentFields installed = pack("abc1234", tombstone("config/back.toml", O, 8));
					return UpdatePlanner.plan(input(installed, pack("abc1234", tombstone("config/back.toml", "6".repeat(40), 8, O)),
							files(Map.of(new FileKey(Root.GAME_DIR, "config/back.toml"), state("6".repeat(40), 8)))));
				}, plan -> assertDelete(plan, "config/back.toml")),
				new Case("a switch applies every tombstone of the new pack like a fresh install", () -> {
					ModpackJsons.ModpackContentFields a = pack("aaa1111", present("config/a.toml", "7".repeat(40), 8));
					ModpackJsons.ModpackContentFields b = pack("bbb2222", tombstone("mods/old.jar", O, 8));
					return UpdatePlanner.plan(input(a, b, files(Map.of(new FileKey(Root.GAME_DIR, "mods/old.jar"), state(O, 8)))));
				}, plan -> assertDelete(plan, "mods/old.jar")),
				new Case("an original given back by leaving A is deleted only when it is exactly B's bytes", () -> {
					ModpackJsons.ModpackContentFields a = pack("aaa1111", present("mods/shared.jar", "7".repeat(40), 8), present("mods/own.jar", "7".repeat(40), 8));
					a.list = Set.of(item("mods/shared.jar", "7".repeat(40), 8, false), item("mods/own.jar", "7".repeat(40), 8, false));
					ModpackJsons.ModpackContentFields b = pack("bbb2222", tombstone("mods/shared.jar", O, 8), tombstone("mods/own.jar", "6".repeat(40), 8));
					Map<String, InstanceTree.TrackedFile> originals = Map.of("mods/shared.jar", new InstanceTree.TrackedFile(Root.GAME_DIR, "", "mods/shared.jar", O, 8),
							"mods/own.jar", new InstanceTree.TrackedFile(Root.GAME_DIR, "", "mods/own.jar", "8".repeat(40), 8));
					Map<FileKey, FileState> files = files(Map.of(new FileKey(Root.GAME_DIR, "mods/shared.jar"), state("7".repeat(40), 8),
							new FileKey(Root.GAME_DIR, "mods/own.jar"), state("7".repeat(40), 8), new FileKey(Root.PROJECTION, "mods/shared.jar"), state("7".repeat(40), 8),
							new FileKey(Root.PROJECTION, "mods/own.jar"), state("7".repeat(40), 8)));
					return UpdatePlanner.plan(new UpdatePlanner.Input(a, b, files, Set.of(), List.of(), List.of(), List.of(), List.of(),
							new UpdatePlanner.SelectionContext("aaa1111", a, Map.of(), originals, Set.of(O, "8".repeat(40)), Set.of()), config()));
				}, plan -> {
					assertDelete(plan, "mods/shared.jar");
					assertEquals("8".repeat(40), op(plan, "mods/own.jar").orElseThrow().expectedHash());
				}),
				new Case("a case-only tombstone rename never deletes the shipped file on an insensitive disk", () -> {
					ModpackJsons.ModpackContentFields target = pack("abc1234", tombstone("config/Foo.toml", O, 8), present("config/foo.toml", O, 8));
					target.list = Set.of(item("config/foo.toml", O, 8, false));
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, target, files(Map.of(new FileKey(Root.GAME_DIR, "config/Foo.toml"), state(O, 8),
							new FileKey(Root.GAME_DIR, "config/foo.toml"), state(O, 8))), Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(), ExistingMods.NONE,
							UpdatePlanner.Owed.NOTHING, Map.of(new FileKey(Root.GAME_DIR, "config/Foo.toml"), new FileKey(Root.GAME_DIR, "config/foo.toml"))));
				}, plan -> {
					assertTrue(plan.operations().stream().noneMatch(operation -> operation.operation() == OperationType.DELETE));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}),
				new Case("pinned jars are kept on every sync", () -> {
					ModpackJsons.ModpackContentFields target = pack("abc1234", tombstone("mods/sodium.jar", O, 8));
					ClientConfigJsons.ClientConfigFieldsV3 pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					List<ModInfo> standard = List.of(mod("mods/sodium.jar", O, "sodium"));
					UpdatePlan fresh = UpdatePlanner.plan(new UpdatePlanner.Input(null, target, files(Map.of(new FileKey(Root.GAME_DIR, "mods/sodium.jar"), state(O, 8))), Set.of(),
							List.of(), standard, List.of(), List.of(), null, pinned));
					UpdatePlan installed = UpdatePlanner.plan(new UpdatePlanner.Input(pack("abc1234", present("mods/sodium.jar", O, 8)), target,
							files(Map.of(new FileKey(Root.GAME_DIR, "mods/sodium.jar"), state(O, 8))), Set.of(), List.of(), standard, List.of(), List.of(), null, pinned));
					return installed;
				}, plan -> assertTrue(op(plan, "mods/sodium.jar").isEmpty())),
				new Case("crash reports and automodpack files are never cleaned", () -> UpdatePlanner.plan(input(pack("abc1234", tombstone("crash-reports/crash.txt", O, 8),
						tombstone("mods/automodpack-generated.jar", O, 8), tombstone("saves/world/level.dat", O, 8), tombstone("automodpack-content.json", O, 8)),
						files(Map.of(new FileKey(Root.GAME_DIR, "crash-reports/crash.txt"), state(O, 8), new FileKey(Root.GAME_DIR, "mods/automodpack-generated.jar"), state(O, 8),
								new FileKey(Root.GAME_DIR, "saves/world/level.dat"), state(O, 8), new FileKey(Root.GAME_DIR, "automodpack-content.json"), state(O, 8))))),
						plan -> {
							assertTrue(plan.operations().stream().noneMatch(operation -> operation.root() == Root.GAME_DIR));
							assertTrue(UpdatePlanner.managedCleanupKey("crash-reports/crash.txt").isEmpty());
							assertTrue(UpdatePlanner.managedCleanupKey("mods/automodpack-generated.jar").isEmpty());
						}),
				new Case("first install cleans a tombstone folding onto a path in an unpicked group", () -> {
					ModpackJsons.ModpackContentFields target = pack("abc1234", tombstone("config/Old.toml", O, 8), present("config/old.toml", "7".repeat(40), 8));
					target.list = Set.of();
					return UpdatePlanner.plan(input(target, files(Map.of(new FileKey(Root.GAME_DIR, "config/Old.toml"), state(O, 8)))));
				}, plan -> assertDelete(plan, "config/Old.toml")),

				// ---- preview ----
				new Case("planning produces the canonical preview consequences", () -> {
					ModpackJsons.ModpackContentFields target = with("config/new.json", item("config/new.json", T, 4, false), "config/changed.json", item("config/changed.json", T, 8, false),
							present("config/new.json", T, 4), present("config/changed.json", T, 8), tombstone("config/old.json", O, 7));
					return UpdatePlanner.plan(input(target, files(Map.of(new FileKey(Root.GAME_DIR, "config/changed.json"), state(X, 8),
							new FileKey(Root.GAME_DIR, "config/old.json"), state(O, 7)))));
				}, decision -> {
					UpdatePreview preview = UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE);
					assertSame(decision.consequences(), preview.changeSet());
					assertEquals(ChangeSet.Kind.ADDED, change(preview, "config/new.json").kind());
					assertEquals(ChangeSet.Kind.MODIFIED, change(preview, "config/changed.json").kind());
					assertEquals(ChangeSet.Kind.REMOVED, change(preview, "config/old.json").kind());
					ChangeSet.Occurrence changed = change(preview, "config/changed.json").occurrences().get(0);
					assertEquals("config", changed.contentKind());
					assertEquals(X, changed.beforeHash());
					assertEquals(T, changed.afterHash());
					assertEquals(List.of("main"), changed.featureIds());
					assertEquals(4, preview.addedBytes());
					assertEquals(8, preview.changedBytes());
					assertEquals(12, preview.uncachedAcquisitionBytes());
					assertEquals(0, preview.withRemainingWireBytes(0).uncachedAcquisitionBytes());
				}),
				new Case("one logical disposition keeps every physical occurrence", () -> {
					ModpackJsons.ModpackContentFields target = with("test/video.mp4", item("test/video.mp4", T, 9, false), present("test/video.mp4", T, 9));
					return UpdatePlanner.plan(input(target, Map.of()));
				}, decision -> {
					UpdatePreview preview = UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE);
					ChangeSet.Change change = change(preview, "test/video.mp4");
					assertEquals(ChangeSet.Kind.ADDED, change.kind());
					assertEquals(List.of("GAME_DIR", "PROJECTION"), change.occurrences().stream().map(ChangeSet.Occurrence::location).toList());
					assertEquals(9, preview.addedBytes());
					assertEquals(1, preview.changeSet().summary().addedFiles());
				}),
				new Case("unavailable owned content is decided during planning", () -> {
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone("config/unknown.json", O, 12));
					return UpdatePlanner.plan(input(target, files(Map.of(new FileKey(Root.GAME_DIR, "config/unknown.json"), state(null, 12)))));
				}, decision -> assertEquals(ChangeSet.Kind.PRESERVED_UNAVAILABLE,
						change(UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE), "config/unknown.json").kind())),
				new Case("removal does not report a live file already matching baseline", () -> {
					ModpackJsons.ModpackContentFields installed = with("config/kept.json", item("config/kept.json", O, 7, false), present("config/kept.json", O, 7));
					Map<String, InstanceTree.TrackedFile> baseline = Map.of("config/kept.json", new InstanceTree.TrackedFile(Root.GAME_DIR, "", "config/kept.json", O, 7));
					return UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(installed, baseline, files(Map.of(new FileKey(Root.PROJECTION, "config/kept.json"), state(O, 7),
							new FileKey(Root.GAME_DIR, "config/kept.json"), state(O, 7))), Set.of(O), config()));
				}, decision -> {
					ChangeSet.Change change = change(UpdatePreview.create(decision, null, UpdatePreview.Mode.REMOVAL), "config/kept.json");
					assertEquals(ChangeSet.Kind.REMOVED, change.kind());
					assertEquals(List.of("PROJECTION"), change.occurrences().stream().map(ChangeSet.Occurrence::location).toList());
				}),
				new Case("presentation names do not reclassify the decision", () -> UpdatePlanner.plan(input(
						with("mods/example.jar", item("mods/example.jar", T, 9, false), present("mods/example.jar", T, 9)), Map.of())), decision -> {
							GroupManifest.Group feature = new GroupManifest.Group("Main feature", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
									new TreeMap<>(Map.of("mods/example.jar", new GroupManifest.GroupFile(9, false, T, "0"))));
							UpdatePreview preview = UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE);
							UpdatePreview named = preview.withFeatureManifest(new GroupManifest("abc1234", "", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", feature))));
							assertEquals(change(preview, "mods/example.jar").kind(), change(named, "mods/example.jar").kind());
							assertEquals(List.of("main"), change(named, "mods/example.jar").occurrences().get(0).featureIds());
							assertEquals("Main feature", named.featureNames().get("main"));
						}),
				new Case("unnamed groups present their id", () -> UpdatePlanner.plan(input(
						with("mods/example.jar", item("mods/example.jar", T, 9, false), present("mods/example.jar", T, 9)), Map.of())), decision -> {
							GroupManifest.Group feature = new GroupManifest.Group("", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
									new TreeMap<>(Map.of("mods/example.jar", new GroupManifest.GroupFile(9, false, T, "0"))));
							UpdatePreview preview = UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE);
							assertEquals("main", preview.withFeatureManifest(new GroupManifest("abc1234", "", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", feature)))).featureNames().get("main"));
						}),
				new Case("adding a restart reason updates the decision and its consequences together", () -> UpdatePlanner.plan(input(withNoItems(), Map.of()))
						.withRestartReason(RestartReason.CHANGED_LOADER_VERSION), plan -> {
							assertTrue(plan.restartReasons().contains(RestartReason.CHANGED_LOADER_VERSION));
							assertTrue(plan.consequences().effects().contains(new ChangeSet.Effect("restart", "CHANGED_LOADER_VERSION")));
						}),

				// ---- case-folded spellings ----
				new Case("a case-only rename replaces the one file in place", () -> caseFoldPlan(T, true), plan -> {
					assertEquals(List.of(PlanRows.operation(Root.GAME_DIR, "config/foo.toml", OperationType.INSTALL_OBJECT, T, 9, O)), gameOps(plan));
					assertEquals(List.of(PlanRows.projected(Root.GAME_DIR, "config/foo.toml", true, T, 9)), rows(plan, Root.GAME_DIR));
					assertEquals(List.of(PlanRows.projected(Root.PROJECTION, "config/Foo.toml", false, null, -1), PlanRows.projected(Root.PROJECTION, "config/foo.toml", true, T, 9)),
							rows(plan, Root.PROJECTION));
				}),
				new Case("a case-only rename of the same bytes keeps the file", () -> caseFoldPlan(O, true), plan -> {
					assertEquals(List.of(), gameOps(plan));
					assertEquals(List.of(PlanRows.projected(Root.GAME_DIR, "config/foo.toml", true, O, 9)), rows(plan, Root.GAME_DIR));
				}),
				new Case("a case-sensitive filesystem moves the file to its new name", () -> caseFoldPlan(T, false), plan -> {
					assertEquals(List.of(PlanRows.operation(Root.GAME_DIR, "config/foo.toml", OperationType.INSTALL_OBJECT, T, 9, null),
							PlanRows.operation(Root.GAME_DIR, "config/Foo.toml", OperationType.DELETE, null, -1, O)), gameOps(plan));
					assertEquals(List.of(PlanRows.preservation(Root.GAME_DIR, "config/Foo.toml", O, 9, PreservationProof.ACTIVE_LEDGER)), PlanRows.preservations(plan));
				}),
				new Case("a normalization-only rename on a volume that keeps both names apart retires the old name", () -> {
					UpdatePlan plan = caseFoldPlan("config/caf\u00e9.toml", "config/cafe\u0301.toml", T, false);
					assertTrue(gameOps(plan).stream().anyMatch(operation -> operation.operation() == OperationType.DELETE && operation.relativePath().equals("config/caf\u00e9.toml")));
					return plan;
				}, plan -> {}),
				new Case("a case-only rename in a directory that tells cases apart retires the old name", () -> {
					UpdatePlan plan = caseFoldPlan("config/Foo.toml", "config/foo.toml", T, false);
					assertTrue(gameOps(plan).stream().anyMatch(operation -> operation.operation() == OperationType.DELETE && operation.relativePath().equals("config/Foo.toml")));
					return plan;
				}, plan -> {}),
				new Case("a Greek case-only rename on a case-insensitive filesystem never deletes the file", () -> {
					UpdatePlan plan = caseFoldPlan("config/\u039F\u0394\u039F\u03A3/a.toml", "config/\u03BF\u03B4\u03BF\u03C3/a.toml", T, true);
					assertEquals(List.of(), gameOps(plan).stream().filter(operation -> operation.operation() == OperationType.DELETE).toList());
					return plan;
				}, plan -> {}),
				new Case("a normalization-only rename on case-sensitive APFS never deletes the file", () -> {
					UpdatePlan plan = caseFoldPlan("config/caf\u00e9.toml", "config/cafe\u0301.toml", T, true);
					assertEquals(List.of(), gameOps(plan).stream().filter(operation -> operation.operation() == OperationType.DELETE).toList());
					return plan;
				}, plan -> {}),
				new Case("an NFC pack file next to the player's NFD file on NTFS is a new file", () -> {
					ModpackJsons.ModpackContentFields target = with("config/caf\u00e9.toml", item("config/caf\u00e9.toml", T, 9, false), present("config/caf\u00e9.toml", T, 9));
					Map<FileKey, FileState> files = new TreeMap<>(FileKey.ORDER);
					files.put(new FileKey(Root.GAME_DIR, "config/cafe\u0301.toml"), state(O, 9));
					return UpdatePlanner.plan(new UpdatePlanner.Input(null, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(), ExistingMods.NONE,
							UpdatePlanner.Owed.NOTHING, Map.of()));
				}, plan -> assertEquals(List.of(PlanRows.operation(Root.GAME_DIR, "config/caf\u00e9.toml", OperationType.INSTALL_OBJECT, T, 9, null)), gameOps(plan))),
				new Case("a removal after a case-only rename gives the player's file back under either spelling", () -> {
					String player = "3".repeat(40);
					ModpackJsons.ModpackContentFields installed = with("config/foo.toml", item("config/foo.toml", O, 9, false), tombstone("config/Foo.toml", O, 9), present("config/foo.toml", O, 9));
					Map<FileKey, FileState> files = new TreeMap<>(FileKey.ORDER);
					files.put(new FileKey(Root.PROJECTION, "config/foo.toml"), state(O, 9));
					files.put(new FileKey(Root.GAME_DIR, "config/Foo.toml"), state(O, 9));
					files.put(new FileKey(Root.GAME_DIR, "config/foo.toml"), state(O, 9));
					return UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(installed, Map.of("config/foo.toml", new InstanceTree.TrackedFile(Root.GAME_DIR, "", "config/foo.toml", player, 9)),
							files, Set.of(player), config(), UpdatePlanner.Owed.NOTHING, Map.of(new FileKey(Root.GAME_DIR, "config/foo.toml"), new FileKey(Root.GAME_DIR, "config/Foo.toml"))));
				}, plan -> assertEquals(List.of(PlanRows.projected(Root.GAME_DIR, "config/Foo.toml", true, "3".repeat(40), 9)), rows(plan, Root.GAME_DIR))),

				// ---- restart policy ----
				new Case("preload requires only hot-load blockers", () -> UpdatePlanner.plan(input(withNoItems(), Map.of())), plan -> {
					assertEquals(RestartDemand.NONE, RestartPolicy.atPreload(Set.of(), false));
					assertEquals(RestartDemand.NONE, RestartPolicy.atPreload(Set.of(RestartReason.CHANGED_GROUP_SELECTION, RestartReason.SELECTED_MODPACK), false));
					assertEquals(RestartDemand.REQUIRED, RestartPolicy.atPreload(Set.of(RestartReason.CHANGED_LOADER_VERSION), false));
					assertEquals(RestartDemand.REQUIRED, RestartPolicy.atPreload(Set.of(RestartReason.CHANGED_GROUP_SELECTION, RestartReason.REMOVED_STANDARD_MODS), false));
				}),
				new Case("preload absorbs standard-mod mutations only when the loader runs before discovery", () -> UpdatePlanner.plan(input(withNoItems(), Map.of())), plan -> {
					for (RestartReason reason : RestartReason.values()) {
						RestartDemand withoutPreDiscovery = switch (reason) {
							case CHANGED_GROUP_SELECTION, SELECTED_MODPACK -> RestartDemand.NONE;
							case REMOVED_LOCAL_MODS, CORRECTED_FILE_LOCATIONS, FIXED_NESTED_MODS, REMOVED_DUPLICATE_MODS, REMOVED_STANDARD_MODS,
									CHANGED_LOADER_VERSION, CHANGED_LOADER_TYPE, CHANGED_GAME_VERSION, MANUAL_VERSION_SWITCH ->
								RestartDemand.REQUIRED;
						};
						RestartDemand withPreDiscovery = switch (reason) {
							case CHANGED_GROUP_SELECTION, SELECTED_MODPACK, REMOVED_LOCAL_MODS, CORRECTED_FILE_LOCATIONS, FIXED_NESTED_MODS,
									REMOVED_DUPLICATE_MODS, REMOVED_STANDARD_MODS ->
								RestartDemand.NONE;
							case CHANGED_LOADER_VERSION, CHANGED_LOADER_TYPE, CHANGED_GAME_VERSION, MANUAL_VERSION_SWITCH -> RestartDemand.REQUIRED;
						};
						assertEquals(withoutPreDiscovery, RestartPolicy.atPreload(Set.of(reason), false), reason.name() + " without pre-discovery");
						assertEquals(withPreDiscovery, RestartPolicy.atPreload(Set.of(reason), true), reason.name() + " with pre-discovery");
					}
					assertEquals(RestartDemand.REQUIRED, RestartPolicy.atPreload(Set.of(RestartReason.REMOVED_STANDARD_MODS, RestartReason.CHANGED_LOADER_VERSION), true));
				}),
				new Case("in-game forces mods and offers other files", () -> UpdatePlanner.plan(input(withNoItems(), Map.of())), plan -> {
					assertEquals(RestartDemand.NONE, RestartPolicy.inGame(Set.of(), List.of()));
					assertEquals(RestartDemand.NONE, RestartPolicy.inGame(Set.of(RestartReason.SELECTED_MODPACK), List.of()));
					assertEquals(RestartDemand.REQUIRED, RestartPolicy.inGame(Set.of(RestartReason.CORRECTED_FILE_LOCATIONS), List.of("config/a.toml")));
					assertEquals(RestartDemand.REQUIRED, RestartPolicy.inGame(Set.of(), List.of("mods/new.jar")));
					assertEquals(RestartDemand.OFFERED, RestartPolicy.inGame(Set.of(), List.of("config/a.toml")));
					assertEquals(RestartDemand.OFFERED, RestartPolicy.inGame(Set.of(RestartReason.CHANGED_GROUP_SELECTION), List.of("resourcepacks/pack.zip")));
				}));
	}

	// ---- multi-plan and process-level cases the one-row shape cannot express ----

	@Test
	void existingModsRejectsKeepingAndArchivingAtOnce() {
		assertThrows(IllegalArgumentException.class, () -> new ExistingMods(true, Set.of("mods/local.jar")));
		assertTrue(ExistingMods.NONE.archived().isEmpty());
		assertTrue(ExistingMods.keep().keepExisting());
	}

	@Test
	void consentForTheInstalledPacksOwnUpdateIsRejected() {
		ModpackJsons.ModpackContentFields installed = packManifest(PACK, Map.of());
		ModpackJsons.ModpackContentFields target = packManifest(PACK, Map.of());
		assertThrows(IllegalArgumentException.class, () -> new UpdatePlanner.Input(installed, target,
				files(Map.of(new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))), Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(),
				ExistingMods.archive(Set.of("mods/local.jar"))));
	}

	@Test
	void switchingAtoBtoARetainsOnlyTheActivePackAndLocalMods() {
		String sharedA = "4".repeat(40), sharedB = "5".repeat(40), aOnly = "6".repeat(40), bOnly = "7".repeat(40), baseA = "8".repeat(40), baseB = "9".repeat(40);
		String editedA = "a".repeat(40), local = "b".repeat(40);
		ModpackJsons.ModpackContentFields a = packManifest("packaa1", Map.of("mods/shared.jar", item("mods/shared.jar", sharedA, 1, false), "mods/a.jar", item("mods/a.jar", aOnly, 1, false),
				"config/shared.json", item("config/shared.json", baseA, 1, true)), present("mods/shared.jar", sharedA, 1), present("mods/a.jar", aOnly, 1), present("config/shared.json", baseA, 1));
		ModpackJsons.ModpackContentFields b = packManifest("packbb1", Map.of("mods/shared.jar", item("mods/shared.jar", sharedB, 1, false), "mods/b.jar", item("mods/b.jar", bOnly, 1, false),
				"config/shared.json", item("config/shared.json", baseB, 1, true)), present("mods/shared.jar", sharedB, 1), present("mods/b.jar", bOnly, 1), present("config/shared.json", baseB, 1));
		Map<FileKey, FileState> initial = files(Map.of(new FileKey(Root.GAME_DIR, "mods/local.jar"), state(local, 1)));
		Map<String, FileState> aOverlay = Map.of("config/shared.json", state(editedA, 1));
		UpdatePlan first = UpdatePlanner.plan(new UpdatePlanner.Input(null, a, initial, Set.of(), List.of(mod("mods/shared.jar", sharedA, "shared"), mod("mods/a.jar", aOnly, "a")),
				List.of(mod("mods/local.jar", local, "local")), List.of(), List.of(), null, config()));
		Map<FileKey, FileState> afterA = projectedFiles(first);
		UpdatePlan second = UpdatePlanner.plan(new UpdatePlanner.Input(a, b, withoutOverlays(afterA), Set.of(), List.of(mod("mods/shared.jar", sharedB, "shared"), mod("mods/b.jar", bOnly, "b")),
				List.of(mod("mods/local.jar", local, "local")), List.of(), List.of(), new UpdatePlanner.SelectionContext("packaa1", a, aOverlay), config()));
		UpdatePlan third = UpdatePlanner.plan(new UpdatePlanner.Input(b, a, withoutOverlays(projectedFiles(second)), Set.of(),
				List.of(mod("mods/shared.jar", sharedA, "shared"), mod("mods/a.jar", aOnly, "a")), List.of(mod("mods/local.jar", local, "local")), List.of(), List.of(),
				new UpdatePlanner.SelectionContext("packbb1", b, Map.of()), config()));

		assertTrue(second.files().stream().anyMatch(op -> op.root() == Root.PROJECTION && op.relativePath().equals("mods/a.jar") && op.operation() == OperationType.DELETE));
		assertFalse(second.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/local.jar")));
		assertTrue(second.files().stream().anyMatch(file -> file.root() == Root.PROJECTION && file.relativePath().equals("mods/b.jar") && file.after() != null));
		assertFalse(third.files().stream().anyMatch(file -> file.root() == Root.PROJECTION && file.relativePath().equals("mods/b.jar") && file.after() != null));
		assertTrue(third.operations().stream().noneMatch(op -> op.root() == Root.OVERLAY));
		assertTrue(third.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals("mods/local.jar") && file.after() != null));
	}

	@Test
	void cleanupPreservesMismatchesUnsafeTypesAndReservedPaths() {
		String localHash = "4".repeat(40);
		ModpackJsons.ModpackContentFields target = withNoItems(tombstone("config/changed.json", O, 8), tombstone("config/size.json", O, 8),
				tombstone("config/link.json", O, 8), tombstone("saves/world.dat", localHash, 8));
		UpdatePlan plan = UpdatePlanner.plan(input(target, files(Map.of(new FileKey(Root.GAME_DIR, "config/changed.json"), state(X, 8),
				new FileKey(Root.GAME_DIR, "config/size.json"), state(O, 9), new FileKey(Root.GAME_DIR, "config/link.json"), new FileState(O, 8, false),
				new FileKey(Root.GAME_DIR, "saves/world.dat"), state(localHash, 8)))));
		assertTrue(plan.operations().stream().noneMatch(op -> op.operation() == OperationType.DELETE));
		assertTrue(UpdatePlanner.managedCleanupKey("config/changed.json").isPresent());
		assertTrue(UpdatePlanner.managedCleanupKey("config/size.json").isPresent());
		assertTrue(UpdatePlanner.managedCleanupKey("saves/world.dat").isEmpty());
		assertEquals(Optional.of(new FileKey(Root.GAME_DIR, "mods")), UpdatePlanner.managedCleanupKey("mods"));
		assertEquals(Optional.of(new FileKey(Root.GAME_DIR, "mods/nested/old.jar")), UpdatePlanner.managedCleanupKey("mods/nested/old.jar"));
	}

	@Test
	void dependencyDrivenCopyLivesAndDiesWithTheDependentRoot() {
		ModpackJsons.ModpackContentFields targetWithDuplicate = with("mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9));
		ModpackJsons.ModpackContentFields targetWithoutDuplicate = with("mods/other.jar", item("mods/other.jar", X, 9, false), present("mods/other.jar", X, 9));
		Map<FileKey, FileState> files = files(Map.of(new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9), new FileKey(Root.PROJECTION, "mods/other.jar"), state(X, 9),
				new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8)));
		UpdatePlanner.NestedCandidate candidate = new UpdatePlanner.NestedCandidate(new NestedCopy("mods/provider.jar", T, 9),
				Set.of(new NestedConflicts.Collider("mods/local.jar", O)));

		UpdatePlan dropped = UpdatePlanner.plan(new UpdatePlanner.Input(null, targetWithDuplicate, files, Set.of(),
				List.of(mod("mods/server.jar", T, "r")), List.of(mod("mods/local.jar", O, "r")), List.of(), List.of(candidate), null, config()));
		assertTrue(dropped.conflicts().stream().anyMatch(conflict -> conflict.sourcePath().equals("mods/local.jar")));
		assertTrue(dropped.operations().stream().noneMatch(op -> op.relativePath().equals("mods/provider.jar")));
		assertTrue(dropped.generatedCopies().isEmpty());

		UpdatePlan kept = UpdatePlanner.plan(new UpdatePlanner.Input(null, targetWithoutDuplicate, files, Set.of(),
				List.of(mod("mods/other.jar", X, "unrelated")), List.of(mod("mods/local.jar", O, "r")), List.of(), List.of(candidate), null, config()));
		FileEdit install = kept.operations().stream().filter(value -> value.relativePath().equals("mods/provider.jar")).findFirst().orElseThrow();
		assertEquals(OperationType.INSTALL_OBJECT, install.operation());
		assertEquals(T, install.expectedHash());
		assertEquals(1, kept.generatedCopies().size());
	}

	@Test
	void aSpentTombstoneNeverPlansABaselineFreeDelete() {
		String removed = "config/example-client.toml", demoted = "config/demoted.toml", kept = "config/kept.toml";
		ModpackJsons.ModpackContentFields installed = with(removed, item(removed, O, 4, true), demoted, item(demoted, O, 4, true), kept, item(kept, O, 4, true));
		installed.ownershipLedger = ledger();
		ModpackJsons.ModpackContentFields target = with(demoted, item(demoted, T, 4, false), kept, item(kept, O, 4, true));
		target.ownershipLedger = ledger();
		Map<FileKey, FileState> files = new LinkedHashMap<>();
		for (String path : List.of(removed, demoted, kept)) {
			files.put(new FileKey(Root.PROJECTION, path), state(O, 4));
			files.put(new FileKey(Root.OVERLAY, path), new FileState(null, -1, false));
		}
		UpdatePlan plan = UpdatePlanner.plan(new UpdatePlanner.Input(installed, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(),
				new UpdatePlanner.SelectionContext(installed.modpackId, installed), config(), ExistingMods.NONE));
		assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.OVERLAY));
		assertTrue(plan.operations().stream().noneMatch(op -> op.operation() == OperationType.DELETE && op.root() != Root.PROJECTION && op.expectedExistingHash() == null));
		assertEquals(Set.of(kept), UpdatePlanner.retainedTombstones(List.of(removed, demoted, kept), target));
		assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals(demoted)));
		assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals(kept)));
	}

	@Test
	void onlyAPathAbsentBeforeThePlanLosesItsBaselineFreeDelete() {
		FileKey tombstone = new FileKey(Root.OVERLAY, "config/a.toml");
		FileKey missing = new FileKey(Root.GAME_DIR, "config/b.toml");
		FileKey unhashed = new FileKey(Root.GAME_DIR, "config/c.toml");
		UpdatePlanner.PlanningSession session = new UpdatePlanner.PlanningSession(Map.of(tombstone, new FileState(null, -1, false), unhashed, new FileState(null, 4, true)), Map.of());
		for (FileKey key : List.of(tombstone, missing, unhashed)) session.delete(key, null);
		assertEquals(List.of(PlanRows.operation(Root.GAME_DIR, "config/c.toml", OperationType.DELETE, null, -1, null)), session.work());
	}

	@Test
	void everyPlanOnTopOfAnOwedOneInheritsTheDeletesOnlyItsJournalStillNames() {
		String kept = "config/kept.toml", duplicate = "mods/duplicate.jar", foreignOverlay = "config/other-pack.toml";
		ModpackJsons.ModpackContentFields previous = with(kept, item(kept, T, 4, false), present(kept, T, 4));
		ModpackJsons.ModpackContentFields target = with(kept, item(kept, T, 4, false), present(kept, T, 4));
		UpdatePlanner.Owed owed = new UpdatePlanner.Owed(target.modpackId, List.of(PlanRows.operation(Root.GAME_DIR, duplicate, OperationType.DELETE, null, -1, X)));
		UpdatePlanner.Owed foreign = new UpdatePlanner.Owed("other99", List.of(PlanRows.operation(Root.OVERLAY, foreignOverlay, OperationType.DELETE, null, -1, X)));
		Map<FileKey, FileState> files = new LinkedHashMap<>(Map.of(new FileKey(Root.PROJECTION, kept), state(T, 4), new FileKey(Root.GAME_DIR, kept), state(T, 4),
				new FileKey(Root.OVERLAY, foreignOverlay), state(X, 4)));
		files.put(new FileKey(Root.GAME_DIR, duplicate), state(X, 4));
		UpdatePlan update = UpdatePlanner.plan(stackedInput(previous, target, files, owed));
		UpdatePlan removal = UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(previous, Map.of(), files, Set.of(), config(), owed, Map.of()));
		UpdatePlan otherPack = UpdatePlanner.plan(stackedInput(previous, target, files, foreign));
		files.put(new FileKey(Root.GAME_DIR, duplicate), state(T, 4));
		UpdatePlan playerReplacedIt = UpdatePlanner.plan(stackedInput(previous, target, files, owed));
		for (UpdatePlan plan : List.of(update, removal))
			assertTrue(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals(duplicate) && op.operation() == OperationType.DELETE
					&& X.equals(op.expectedExistingHash())));
		assertTrue(otherPack.operations().stream().noneMatch(op -> op.relativePath().equals(foreignOverlay)), "an overlay path means nothing to another pack");
		assertTrue(playerReplacedIt.operations().stream().noneMatch(op -> op.relativePath().equals(duplicate)));
	}

	@Test
	void aChangedGenerationPlansExactlyTheChangedAndRemovedPaths() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget first = target(storage, Map.of("config/keep.toml", "keep", "config/change.toml", "one", "config/drop.toml", "drop", "mods/model.jar", "mod-one"), null);
		install(storage, first);
		SelectedModpackTarget next = target(storage, Map.of("config/keep.toml", "keep", "config/change.toml", "two", "config/add.toml", "add", "mods/model.jar", "mod-two"), first);

		UpdatePlan plan;
		ClientGenerationDiff.Result observed;
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			observed = read(storage, next, cache, mods);
			plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE));
		}
		assertTrue(plan.files().stream().filter(FileEdit::hasWork).anyMatch(op -> op.root() == Root.PROJECTION && op.relativePath().equals("config/change.toml")
				&& op.operation() == OperationType.INSTALL_OBJECT && op.expectedHash().equals(hashOf("two"))));
		assertTrue(plan.files().stream().filter(FileEdit::hasWork).anyMatch(op -> op.root() == Root.PROJECTION && op.relativePath().equals("config/add.toml")
				&& op.operation() == OperationType.INSTALL_OBJECT));
		assertTrue(plan.files().stream().filter(FileEdit::hasWork).anyMatch(op -> op.root() == Root.PROJECTION && op.relativePath().equals("config/drop.toml")
				&& op.operation() == OperationType.DELETE));
		assertTrue(plan.files().stream().filter(FileEdit::hasWork).anyMatch(op -> op.root() == Root.PROJECTION && op.relativePath().equals("mods/model.jar")
				&& op.operation() == OperationType.INSTALL_OBJECT));
		assertFalse(plan.files().stream().anyMatch(op -> op.relativePath().equals("config/keep.toml") && op.hasWork()));
		assertFalse(plan.operations().stream().anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/model.jar")));

		UpdateCommit.Outcome outcome = new UpdateCommit(storage).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(UpdateTransaction.create(plan, next,
				observed.overlay().digest(), new PlannedAgainst(observed.expectedConfig(), observed.installed() == null ? null : observed.installed().ownershipLedger)), next), null));
		assertEquals(UpdateCommit.Applied.class, outcome.getClass(), String.valueOf(outcome));
		assertEquals("two", Files.readString(storage.gamePath("config/change.toml"), StandardCharsets.UTF_8));
		assertEquals("keep", Files.readString(storage.gamePath("config/keep.toml"), StandardCharsets.UTF_8));
		assertFalse(Files.exists(storage.gamePath("config/drop.toml")));
		assertEquals("add", Files.readString(storage.gamePath("config/add.toml"), StandardCharsets.UTF_8));
		assertEquals("mod-two", Files.readString(storage.activePath("mods/model.jar"), StandardCharsets.UTF_8));

		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result current = read(storage, next, cache, mods);
			assertTrue(UpdatePlanner.plan(current.plannerInput(current.plannedConfig(), ExistingMods.NONE)).operations().isEmpty());
		}
	}

	@Test
	void anUnchangedRejoinPlansNothing() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget target = target(storage, Map.of("config/keep.toml", "keep", "config/change.toml", "one"), null);
		install(storage, target);
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			read(storage, target, cache, mods);
			FileCache.resetComputedHashCount();
			ClientGenerationDiff.Result observed = read(storage, target, cache, mods);
			assertTrue(UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE)).operations().isEmpty());
			assertEquals(0, FileCache.computedHashCount());
		}
	}

	// ---- builders ----

	static ModpackJsons.ModpackContentFields withNoItems(OwnershipLedger.Entry... entries) {
		return with(Map.of(), entries);
	}

	static ModpackJsons.ModpackContentFields with(String path, ModpackJsons.ModpackContentFields.ModpackContentItem item, OwnershipLedger.Entry... entries) {
		return with(Map.of(path, item), entries);
	}

	static ModpackJsons.ModpackContentFields with(String pathA, ModpackJsons.ModpackContentFields.ModpackContentItem a, String pathB, ModpackJsons.ModpackContentFields.ModpackContentItem b,
			OwnershipLedger.Entry... entries) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		return with(items, entries);
	}

	static ModpackJsons.ModpackContentFields withNoItems(OwnershipLedger.Entry e1, OwnershipLedger.Entry e2) {
		return with(Map.of(), e1, e2);
	}

	static ModpackJsons.ModpackContentFields with(String path, ModpackJsons.ModpackContentFields.ModpackContentItem item, OwnershipLedger.Entry e1, OwnershipLedger.Entry e2) {
		return with(Map.of(path, item), e1, e2);
	}

	static ModpackJsons.ModpackContentFields with(String pathA, ModpackJsons.ModpackContentFields.ModpackContentItem a, String pathB,
			ModpackJsons.ModpackContentFields.ModpackContentItem b, String pathC, ModpackJsons.ModpackContentFields.ModpackContentItem c, OwnershipLedger.Entry... entries) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		items.put(pathC, c);
		return with(items, entries);
	}

	static ModpackJsons.ModpackContentFields with(String pathA, ModpackJsons.ModpackContentFields.ModpackContentItem a, OwnershipLedger.Entry entryA, String pathB,
			ModpackJsons.ModpackContentFields.ModpackContentItem b, OwnershipLedger.Entry entryB) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		return with(items, entryA, entryB);
	}

	static ModpackJsons.ModpackContentFields with(String pathA, ModpackJsons.ModpackContentFields.ModpackContentItem a, OwnershipLedger.Entry entryA, String pathB,
			ModpackJsons.ModpackContentFields.ModpackContentItem b, OwnershipLedger.Entry entryB, String pathC, ModpackJsons.ModpackContentFields.ModpackContentItem c, OwnershipLedger.Entry entryC) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		items.put(pathC, c);
		return with(items, entryA, entryB, entryC);
	}

	static ModpackJsons.ModpackContentFields with(Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items, OwnershipLedger.Entry... entries) {
		ModpackJsons.ModpackContentFields manifest = new ModpackJsons.ModpackContentFields(new LinkedHashSet<>(items.values()));
		manifest.modpackId = PACK;
		manifest.contentToken = "1".repeat(40);
		manifest.policySha1 = "2".repeat(40);
		manifest.ownershipLedger = ledger(entries);
		return manifest;
	}

	static ModpackJsons.ModpackContentFields pack(String modpackId, OwnershipLedger.Entry... entries) {
		ModpackJsons.ModpackContentFields pack = withNoItems();
		pack.modpackId = modpackId;
		Map<String, OwnershipLedger.Entry> values = new TreeMap<>();
		for (OwnershipLedger.Entry entry : entries) values.put(entry.logicalPath(), entry);
		pack.ownershipLedger = new OwnershipLedger(modpackId, values).toFields();
		return pack;
	}

	static ModpackJsons.ModpackContentFields packManifest(String modpackId, Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items, OwnershipLedger.Entry... entries) {
		ModpackJsons.ModpackContentFields manifest = new ModpackJsons.ModpackContentFields(new LinkedHashSet<>(items.values()));
		manifest.modpackId = modpackId;
		manifest.contentToken = "1".repeat(40);
		manifest.policySha1 = "2".repeat(40);
		Map<String, OwnershipLedger.Entry> values = new TreeMap<>();
		for (OwnershipLedger.Entry entry : entries) values.put(entry.logicalPath(), entry);
		manifest.ownershipLedger = new OwnershipLedger(modpackId, values).toFields();
		return manifest;
	}

	static ModpackJsons.ModpackContentFields.ModpackContentItem item(String path, String hash, long size, boolean editable) {
		return new ModpackJsons.ModpackContentFields.ModpackContentItem(path, size, editable, hash, "0");
	}

	static ModInfo mod(String path, String hash, String id) {
		return new ModInfo(path, hash, 1, "1.0.0", Set.of(id), Set.of());
	}

	static ModInfo mod(String path, String hash, String id, String... dependencies) {
		return new ModInfo(path, hash, 1, "1.0.0", Set.of(id), Set.of(dependencies));
	}

	static ModInfo modVersion(String path, String hash, String id, String version) {
		return new ModInfo(path, hash, 1, version, Set.of(id), Set.of());
	}

	static FileState state(String hash, long size) {
		return new FileState(hash, size, true);
	}

	static Map<FileKey, FileState> files(Map<FileKey, FileState> values) {
		return new LinkedHashMap<>(values);
	}

	static ClientConfigJsons.ClientConfigFieldsV3 config() {
		return new ClientConfigJsons.ClientConfigFieldsV3();
	}

	static UpdatePlanner.Input input(ModpackJsons.ModpackContentFields target, Map<FileKey, FileState> files) {
		return input(null, target, files);
	}

	static UpdatePlanner.Input input(ModpackJsons.ModpackContentFields installed, ModpackJsons.ModpackContentFields target, Map<FileKey, FileState> files) {
		return new UpdatePlanner.Input(installed, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(), null, config());
	}

	static UpdatePlan planWithGeneratedCopies(ModpackJsons.ModpackContentFields target, Map<FileKey, FileState> files, List<NestedCopy> previous, List<NestedCopy> generated) {
		return UpdatePlanner.plan(new UpdatePlanner.Input(null, target, files, Set.of(), List.of(), List.of(), previous, generated.stream().map(UpdatePlanner.NestedCandidate::previous).toList(),
				null, config()));
	}

	static UpdatePlanner.Input stackedInput(ModpackJsons.ModpackContentFields previous, ModpackJsons.ModpackContentFields target, Map<FileKey, FileState> files, UpdatePlanner.Owed owed) {
		return new UpdatePlanner.Input(previous, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(), new UpdatePlanner.SelectionContext(target.modpackId, previous),
				config(), ExistingMods.NONE, owed);
	}

	static UpdatePlan caseFoldPlan(String targetHash, boolean oneFile) {
		return caseFoldPlan("config/Foo.toml", "config/foo.toml", targetHash, oneFile);
	}

	static UpdatePlan caseFoldPlan(String before, String after, String targetHash, boolean oneFile) {
		ModpackJsons.ModpackContentFields installed = with(before, item(before, O, 9, false), present(before, O, 9));
		ModpackJsons.ModpackContentFields target = with(after, item(after, targetHash, 9, false), tombstone(before, O, 9), present(after, targetHash, 9));
		Map<FileKey, FileState> files = new TreeMap<>(FileKey.ORDER);
		files.put(new FileKey(Root.PROJECTION, before), state(O, 9));
		files.put(new FileKey(Root.GAME_DIR, before), state(O, 9));
		if (oneFile) files.put(new FileKey(Root.GAME_DIR, after), state(O, 9));
		Map<FileKey, FileKey> sameFiles = oneFile ? Map.of(new FileKey(Root.GAME_DIR, after), new FileKey(Root.GAME_DIR, before)) : Map.of();
		return UpdatePlanner.plan(new UpdatePlanner.Input(installed, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(), ExistingMods.NONE,
				UpdatePlanner.Owed.NOTHING, sameFiles));
	}

	static List<FileEdit> gameOps(UpdatePlan plan) {
		return plan.operations().stream().filter(operation -> operation.root() == Root.GAME_DIR).toList();
	}

	static List<FileEdit> rows(UpdatePlan plan, Root root) {
		return plan.files().stream().filter(file -> file.root() == root).toList();
	}

	static Optional<FileEdit> op(UpdatePlan plan, String path) {
		return plan.operations().stream().filter(operation -> operation.root() == Root.GAME_DIR && operation.relativePath().equals(path)).findFirst();
	}

	static void assertDelete(UpdatePlan plan, String path) {
		assertEquals(OperationType.DELETE, op(plan, path).orElseThrow(() -> new AssertionError("no operation for " + path)).operation());
	}

	static GenerationJsons.OwnershipLedgerFields ledger(OwnershipLedger.Entry... entries) {
		Map<String, OwnershipLedger.Entry> values = new TreeMap<>();
		for (OwnershipLedger.Entry entry : entries) values.put(entry.logicalPath(), entry);
		return new OwnershipLedger(PACK, values).toFields();
	}

	static OwnershipLedger.Entry present(String path, String hash, long size) {
		return entry(path, hash, size, OwnershipLedger.Status.PRESENT);
	}

	static OwnershipLedger.Entry tombstone(String path, String hash, long size, String... historical) {
		NavigableSet<ContentRef> hashes = new TreeSet<>();
		for (String value : historical) hashes.add(new ContentRef(value, size));
		hashes.add(new ContentRef(hash, size));
		return new OwnershipLedger.Entry(path, hashes, new TreeSet<>(Set.of("main")), OwnershipLedger.Status.TOMBSTONE);
	}

	static OwnershipLedger.Entry entry(String path, String hash, long size, OwnershipLedger.Status status) {
		NavigableSet<ContentRef> hashes = new TreeSet<>();
		hashes.add(new ContentRef(hash, size));
		return new OwnershipLedger.Entry(path, hashes, new TreeSet<>(Set.of("main")), status);
	}

	static ChangeSet.Change change(UpdatePreview preview, String path) {
		return preview.changeSet().changes().stream().filter(change -> change.logicalPath().equals(path)).findFirst().orElseThrow();
	}

	static Map<FileKey, FileState> projectedFiles(UpdatePlan plan) {
		Map<FileKey, FileState> files = new LinkedHashMap<>();
		for (FileEdit file : plan.files())
			if (file.after() != null) files.put(new FileKey(file.root(), file.relativePath()), new FileState(file.expectedHash(), file.expectedSize(), true));
		return files;
	}

	static Map<FileKey, FileState> withoutOverlays(Map<FileKey, FileState> files) {
		Map<FileKey, FileState> filtered = new LinkedHashMap<>();
		files.forEach((key, value) -> {
			if (key.root() != Root.OVERLAY) filtered.put(key, value);
		});
		return filtered;
	}

	static SelectedModpackTarget target(ClientStorage storage, Map<String, String> files, SelectedModpackTarget parent) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			String hash = HashUtils.sha1(content);
			ClientObjectStore.storeObject(storage, hash, content);
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length), false, hash, "0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "model01";
		fields.modpackName = "model01";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		PackDocument document = parent == null
				? TestPacks.document(GroupManifestValidator.validate(fields))
				: TestPacks.document(GroupManifestValidator.validate(fields), parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, parent == null ? null : parent.selection().intent(), SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	static void install(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		List<FileEdit> operations = new ArrayList<>();
		List<FileEdit> projected = new ArrayList<>();
		for (var item : target.flatTarget().list) {
			String relative = LogicalPath.normalize(item.file);
			operations.add(PlanRows.operation(Root.PROJECTION, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(PlanRows.projected(Root.PROJECTION, relative, true, item.sha1, item.size));
			if (ModpackPathPolicy.isActiveCanonicalMod(relative)) continue;
			operations.add(PlanRows.operation(Root.GAME_DIR, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(PlanRows.projected(Root.GAME_DIR, relative, true, item.sha1, item.size));
		}
		operations.sort(FileEdit.ORDER);
		projected.sort(Comparator.comparing((FileEdit file) -> file.root().ordinal()).thenComparing(FileEdit::relativePath));
		assertTrue(UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(target, operations, projected), target) instanceof UpdateCommit.Applied);
	}

	static ClientGenerationDiff.Result read(ClientStorage storage, SelectedModpackTarget target, FileCache cache, ModFileCache mods) throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
				new ClientGenerationDiff.Request(target, new ClientConfigJsons.ClientConfigFieldsV3(), ClientGenerationDiff.Scope.PLAN), cache, mods, request -> {});
		observed = ClientGenerationDiff.reconcile(storage, observed, cache);
		return ClientGenerationDiff.afterAcquisition(storage, observed, cache, mods, request -> {});
	}

	static String hashOf(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}
}
