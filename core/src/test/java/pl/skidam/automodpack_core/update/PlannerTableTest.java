package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.O;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.PACK;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.T;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.X;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.assertDelete;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.caseFoldPlan;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.change;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.config;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.files;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.gameOps;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.input;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.install;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.item;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.ledger;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.mod;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.modVersion;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.op;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.overlay;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.pack;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.packManifest;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.planWithGeneratedCopies;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.present;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.rows;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.state;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.target;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.tombstone;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.with;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.withNoItems;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.ModInfo;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.PreservationProof;
import pl.skidam.automodpack_core.update.UpdatePlan.RestartReason;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * The planner is one pure decision table: every row is an input and the exact plan it must produce. The fixture builders
 * keep the manifests, ledgers and observations small enough that a row reads as the rule it pins.
 */
class PlannerTableTest {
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

	@Test
	void contentIdentityIsStrictAndTheUnknownSizeWildcardIsExplicit() {
		String sha1 = "0123456789abcdef0123456789abcdef01234567";
		Content sized = new Content(sha1, 42);
		Content unknownSize = new Content(sha1, -1);

		assertFalse(sized.equals(unknownSize));
		assertTrue(sized.matches(unknownSize));
		assertTrue(unknownSize.matches(sized));
		assertTrue(sized.hashCode() != unknownSize.hashCode());

		Set<Content> contents = new HashSet<>();
		contents.add(sized);
		contents.add(unknownSize);
		assertTrue(contents.contains(new Content(sha1, 42)));
		assertEquals(2, contents.size());
	}

	static Stream<Case> cases() {
		return Stream.of(
				// ---- install shape and restart demand ----
				new Case(
						"initial install requests restart",
						() -> UpdatePlanner.plan(
								input(
										with(
												"mods/new.jar", item("mods/new.jar", T, 9, false),
												present("mods/new.jar", T, 9)),
										Map.of())),
						plan -> assertTrue(plan.restartReasons().contains(RestartReason.SELECTED_MODPACK))),
				new Case("a config-only group change requests no restart", () -> {
					ModpackJsons.ModpackContentFields installed = with(
							"config/example.toml", item("config/example.toml", T, 9, false),
							present("config/example.toml", T, 9));
					installed.selectedGroups = Set.of("group-a");
					ModpackJsons.ModpackContentFields target = with(
							"config/example.toml", item("config/example.toml", T, 9, false),
							present("config/example.toml", T, 9));
					target.selectedGroups = Set.of("group-b");
					return UpdatePlanner.plan(input(installed, target, Map.of()));
				}, plan -> assertEquals(
						Set.of(RestartReason.CHANGED_GROUP_SELECTION), plan.restartReasons())),
				new Case(
						"a mod-shaped file outside mods installs at its declared path",
						() -> UpdatePlanner.plan(
								input(
										with(
												"resourcepacks/mod-shaped-pack.jar",
												item("resourcepacks/mod-shaped-pack.jar", T, 9, false),
												present("resourcepacks/mod-shaped-pack.jar", T, 9)),
										Map.of())),
						plan -> {
							assertTrue(
									plan.operations()
											.stream()
											.anyMatch(
													op -> op.root() == Root.GAME_DIR
															&& op.relativePath()
																	.equals("resourcepacks/mod-shaped-pack.jar")
															&& op.operation() == OperationType.INSTALL_OBJECT
															&& T.equals(op.expectedHash())));
							assertFalse(plan.restartReasons().contains(RestartReason.CORRECTED_FILE_LOCATIONS));
						}),
				new Case(
						"a generic file inside mods installs at its declared path",
						() -> UpdatePlanner.plan(
								input(
										with(
												"mods/README.txt", item("mods/README.txt", T, 9, false),
												present("mods/README.txt", T, 9)),
										Map.of())),
						plan -> assertTrue(
								plan.operations()
										.stream()
										.anyMatch(
												op -> op.root() == Root.GAME_DIR
														&& op.relativePath().equals("mods/README.txt")
														&& op.operation() == OperationType.INSTALL_OBJECT
														&& T.equals(op.expectedHash())))),

				// ---- local mod consent ----
				new Case("first-install consent preserves and removes an observed local mod", () -> {
					String path = "mods/local.jar";
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, withNoItems(),
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.planInputs(config())
									.existingMods(ExistingMods.archive(Set.of(path)))
									.build());
				}, plan -> {
					assertEquals(
							List.of(
									PlanRows.preservation(
											Root.GAME_DIR, "mods/local.jar", O, 8, PreservationProof.PLAYER_CONSENT)),
							PlanRows.preservations(plan));
					assertTrue(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/local.jar")
													&& op.operation() == OperationType.DELETE
													&& O.equals(op.expectedExistingHash())));
					assertTrue(plan.restartReasons().contains(RestartReason.REMOVED_LOCAL_MODS));
				}),
				new Case(
						"archive consent for a path that vanished plans nothing",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(null, withNoItems(), Map.of())
										.planInputs(config())
										.existingMods(ExistingMods.archive(Set.of("mods/local.jar")))
										.build()),
						plan -> {
							assertTrue(plan.operations().isEmpty());
							assertTrue(PlanRows.preservations(plan).isEmpty());
						}),
				new Case("first-install consent removes a local jar the pack claims", () -> {
					String path = "mods/shared.jar";
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, with(path, item(path, T, 9, false), present(path, T, 9)),
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.planInputs(config())
									.existingMods(ExistingMods.archive(Set.of(path)))
									.build());
				}, plan -> {
					FileEdit live = plan.operations()
							.stream()
							.filter(
									value -> value.root() == Root.GAME_DIR
											&& value.relativePath().equals("mods/shared.jar"))
							.findFirst()
							.orElseThrow();
					assertEquals(OperationType.DELETE, live.operation());
					assertEquals(O, live.expectedExistingHash());
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											value -> value.root() == Root.PROJECTION
													&& value.relativePath().equals("mods/shared.jar")
													&& value.operation() == OperationType.INSTALL_OBJECT
													&& T.equals(value.expectedHash())));
					assertEquals(PreservationProof.PLAYER_CONSENT, PlanRows.preservations(plan).get(0).preservation());
				}), new Case("pack-switch consent preserves and removes an observed local mod", () -> {
					String path = "mods/local.jar";
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											packManifest("oldpack", Map.of()), packManifest("newpack", Map.of()),
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.planInputs(config())
									.existingMods(ExistingMods.archive(Set.of(path)))
									.build());
				}, plan -> {
					assertEquals(
							List.of(
									PlanRows.preservation(
											Root.GAME_DIR, "mods/local.jar", O, 8, PreservationProof.PLAYER_CONSENT)),
							PlanRows.preservations(plan));
					assertTrue(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/local.jar")
													&& op.operation() == OperationType.DELETE
													&& O.equals(op.expectedExistingHash())));
				}), new Case("first-install consent skips a pinned live mod", () -> {
					PlanInputs pinned = config();
					pinned.pinnedModIds = List.of("controlify");
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, withNoItems(),
											files(Map.of(new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))))
									.standardMods(List.of(mod("mods/local.jar", O, "controlify")))
									.planInputs(pinned)
									.existingMods(ExistingMods.archive(Set.of("mods/local.jar")))
									.build());
				}, plan -> {
					assertTrue(PlanRows.preservations(plan).isEmpty());
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/local.jar")));
				}),

				// ---- pins and duplicate resolution ----
				new Case("a pinned live jar is not deleted on a same-id duplicate", () -> {
					PlanInputs pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					ModpackJsons.ModpackContentFields target = with(
							"mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, target,
											files(
													Map.of(
															new FileKey(Root.PROJECTION, "mods/server.jar"),
															state(T, 9), new FileKey(Root.GAME_DIR, "mods/local.jar"),
															state(O, 8))))
									.targetMods(List.of(mod("mods/server.jar", T, "sodium")))
									.standardMods(List.of(mod("mods/local.jar", O, "sodium")))
									.planInputs(pinned)
									.build());
				}, plan -> {
					assertTrue(plan.conflicts().isEmpty());
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(
											op -> op.root() == Root.GAME_DIR
													&& (op.relativePath().equals("mods/local.jar")
															|| op.relativePath().equals("mods/server.jar"))));
				}), new Case("a pinned live jar keeps the player's copy of what it depends on", () -> {
					PlanInputs pinned = config();
					pinned.pinnedModIds = List.of("hotwire");
					String api = "4444444444444444444444444444444444444444";
					ModpackJsons.ModpackContentFields target = with(
							"mods/hotwire.jar", item("mods/hotwire.jar", T, 9, false), "mods/fabric-api.jar",
							item("mods/fabric-api.jar", X, 7, false), present("mods/hotwire.jar", T, 9),
							present("mods/fabric-api.jar", X, 7));
					return UpdatePlanner.plan(
							UpdatePlanner.Input.builder(
									null, target,
									files(
											Map.of(
													new FileKey(Root.PROJECTION, "mods/hotwire.jar"), state(T, 9),
													new FileKey(Root.PROJECTION, "mods/fabric-api.jar"), state(X, 7),
													new FileKey(Root.GAME_DIR, "mods/local-hotwire.jar"), state(O, 8),
													new FileKey(Root.GAME_DIR, "mods/local-fabric-api.jar"),
													state(api, 6))))
									.targetMods(
											List.of(
													mod("mods/hotwire.jar", T, "hotwire", "fabric-api"),
													mod("mods/fabric-api.jar", X, "fabric-api")))
									.standardMods(
											List.of(
													mod("mods/local-hotwire.jar", O, "hotwire", "fabric-api"),
													mod("mods/local-fabric-api.jar", api, "fabric-api")))
									.planInputs(pinned)
									.build());
				}, plan -> {
					Set<String> standard = new HashSet<>(Set.of("mods/local-hotwire.jar", "mods/local-fabric-api.jar"));
					for (var file : plan.files()) {
						if (file.root() != Root.GAME_DIR || !file.hasWork()) continue;
						if (file.after() == null) {
							standard.remove(file.relativePath());
						} else {
							standard.add(file.relativePath());
						}
					}
					assertTrue(standard.contains("mods/local-hotwire.jar"), "the pinned jar stays: " + standard);
					assertTrue(
							standard.stream().anyMatch(path -> path.contains("fabric-api")),
							"the pinned jar's dependency stays in the mods folder: " + standard);
				}), new Case("a pinned live jar survives the pack dropping the mod", () -> {
					PlanInputs pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											with(
													"mods/server.jar", item("mods/server.jar", O, 8, false),
													present("mods/server.jar", O, 8)),
											withNoItems(tombstone("mods/server.jar", O, 8)),
											files(
													Map.of(
															new FileKey(Root.PROJECTION, "mods/server.jar"),
															state(O, 8), new FileKey(Root.GAME_DIR, "mods/server.jar"),
															state(O, 8))))
									.standardMods(List.of(mod("mods/server.jar", O, "sodium")))
									.planInputs(pinned)
									.build());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/server.jar")));
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											file -> file.root() == Root.PROJECTION
													&& file.relativePath().equals("mods/server.jar")
													&& file.after() == null));
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											file -> file.root() == Root.GAME_DIR
													&& file.relativePath().equals("mods/server.jar")
													&& file.after() != null));
				}), new Case("a pinned edited live jar survives the pack dropping the mod", () -> {
					PlanInputs pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					ModpackJsons.ModpackContentFields installed = with(
							"mods/server.jar", item("mods/server.jar", O, 8, true), present("mods/server.jar", O, 8));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, withNoItems(tombstone("mods/server.jar", O, 8)),
											files(
													Map.of(
															new FileKey(Root.PROJECTION, "mods/server.jar"),
															state(O, 8), new FileKey(Root.GAME_DIR, "mods/server.jar"),
															state(X, 8))))
									.standardMods(List.of(mod("mods/server.jar", X, "sodium")))
									.selection(
											new UpdatePlanner.SelectionContext(
													installed.modpackId, installed,
													overlay(installed, Map.of("mods/server.jar", state(X, 8)))))
									.planInputs(pinned)
									.build());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/server.jar")));
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											file -> file.root() == Root.GAME_DIR
													&& file.relativePath().equals("mods/server.jar")
													&& X.equals(file.expectedHash())));
				}), new Case("an unpinned edited live copy still follows the pack off mods", () -> {
					ModpackJsons.ModpackContentFields installed = with(
							"mods/server.jar", item("mods/server.jar", O, 8, true), present("mods/server.jar", O, 8));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, withNoItems(tombstone("mods/server.jar", O, 8)),
											files(
													Map.of(
															new FileKey(Root.PROJECTION, "mods/server.jar"),
															state(O, 8), new FileKey(Root.GAME_DIR, "mods/server.jar"),
															state(X, 8))))
									.standardMods(List.of(mod("mods/server.jar", X, "sodium")))
									.selection(
											new UpdatePlanner.SelectionContext(
													installed.modpackId, installed,
													overlay(installed, Map.of("mods/server.jar", state(X, 8)))))
									.planInputs(config())
									.build());
				}, plan -> assertTrue(
						plan.operations()
								.stream()
								.anyMatch(
										op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/server.jar")
												&& op.operation() == OperationType.DELETE
												&& X.equals(op.expectedExistingHash())))),
				new Case("a fresh client keeps a pinned jar that matches a server tombstone", () -> {
					PlanInputs pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, withNoItems(tombstone("mods/removed.jar", O, 8)),
											files(Map.of(new FileKey(Root.GAME_DIR, "mods/removed.jar"), state(O, 8))))
									.standardMods(List.of(mod("mods/removed.jar", O, "sodium")))
									.planInputs(pinned)
									.build());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/removed.jar")));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}),
				new Case(
						"first install preserves an unowned same-id mod",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(
										null,
										with(
												"mods/server.jar", item("mods/server.jar", T, 9, false),
												present("mods/server.jar", T, 9)),
										files(
												Map.of(
														new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9),
														new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))))
										.targetMods(List.of(mod("mods/server.jar", T, "sodium")))
										.standardMods(List.of(mod("mods/local.jar", O, "sodium")))
										.planInputs(config())
										.build()),
						plan -> {
							assertEquals(1, plan.conflicts().size());
							assertTrue(
									plan.operations()
											.stream()
											.anyMatch(
													op -> op.root() == Root.GAME_DIR
															&& op.relativePath().equals("mods/local.jar")
															&& op.operation() == OperationType.DELETE
															&& O.equals(op.expectedExistingHash())));
						}),
				new Case(
						"the player's own copy of the pack's jar stays under any name, with what it needs",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(
										null,
										with(
												"mods/server.jar", item("mods/server.jar", T, 9, false),
												present("mods/server.jar", T, 9), "mods/library-2.jar",
												item("mods/library-2.jar", X, 7, false),
												present("mods/library-2.jar", X, 7)),
										files(
												Map.of(
														new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9),
														new FileKey(Root.PROJECTION, "mods/library-2.jar"), state(X, 7),
														new FileKey(Root.GAME_DIR, "mods/renamed.jar"), state(T, 9),
														new FileKey(Root.GAME_DIR, "mods/library-1.jar"), state(O, 8))))
										.targetMods(
												List.of(
														mod("mods/server.jar", T, "sodium"),
														mod("mods/library-2.jar", X, "library")))
										.standardMods(
												List.of(
														new UpdatePlan.ModInfo(
																"mods/renamed.jar", T, 9, "1.0.0", Set.of("sodium"),
																Set.of("library")),
														mod("mods/library-1.jar", O, "library")))
										.planInputs(config())
										.build()),
						plan -> {
							assertTrue(
									plan.operations()
											.stream()
											.noneMatch(op -> op.relativePath().equals("mods/renamed.jar")));
							// The jar that stays loads before the pack, so the pack's library takes the old one's place beside it.
							assertEquals(
									Map.of(
											"mods/library-1.jar", OperationType.DELETE, "mods/library-2.jar",
											OperationType.INSTALL_OBJECT),
									plan.operations()
											.stream()
											.filter(op -> op.root() == Root.GAME_DIR)
											.collect(Collectors.toMap(FileEdit::relativePath, FileEdit::operation)));
							assertEquals(1, plan.conflicts().size());
						}),
				new Case(
						"a byte-identical live copy needs no work and no restart",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(
										null,
										with(
												"mods/server.jar", item("mods/server.jar", T, 9, false),
												present("mods/server.jar", T, 9)),
										files(
												Map.of(
														new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9),
														new FileKey(Root.GAME_DIR, "mods/server.jar"), state(T, 9))))
										.targetMods(List.of(mod("mods/server.jar", T, "sodium")))
										.standardMods(List.of(mod("mods/server.jar", T, "sodium")))
										.planInputs(config())
										.build()),
						plan -> {
							assertTrue(plan.conflicts().isEmpty());
							assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR));
							assertFalse(plan.restartReasons().contains(RestartReason.REMOVED_DUPLICATE_MODS));
						}),
				// The bytes on disk decide, not the scan: a jar replaced since then is a different version.
				new Case(
						"a kept byte-identical duplicate still raises its conflict when the target does not match",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(
										null,
										with(
												"mods/shared.jar", item("mods/shared.jar", T, 9, false),
												present("mods/shared.jar", T, 9)),
										files(
												Map.of(
														new FileKey(Root.PROJECTION, "mods/shared.jar"), state(T, 9),
														new FileKey(Root.GAME_DIR, "mods/shared.jar"), state(X, 9),
														new FileKey(Root.GAME_DIR, "mods/provider.jar"), state(X, 8))))
										.targetMods(List.of(mod("mods/shared.jar", T, "shared")))
										.standardMods(
												List.of(
														mod("mods/shared.jar", T, "shared"),
														mod("mods/provider.jar", X, "provider", "shared")))
										.planInputs(config())
										.build()),
						plan -> {
							assertEquals(1, plan.conflicts().size());
							assertEquals("mods/shared.jar", plan.conflicts().get(0).sourcePath());
							assertEquals("mods/shared.jar", plan.conflicts().get(0).targetPath());
							assertTrue(
									plan.operations()
											.stream()
											.noneMatch(
													op -> op.root() == Root.GAME_DIR
															&& op.relativePath().equals("mods/shared.jar")
															&& op.operation() == OperationType.DELETE));
						}),
				new Case(
						"duplicate resolution picks the higher-version pack mod per source file",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(
										null,
										with(
												"mods/old-pack.jar", item("mods/old-pack.jar", O, 8, false),
												present("mods/old-pack.jar", O, 8), "mods/new-pack.jar",
												item("mods/new-pack.jar", T, 9, false),
												present("mods/new-pack.jar", T, 9)),
										files(
												Map.of(
														new FileKey(Root.PROJECTION, "mods/old-pack.jar"), state(O, 8),
														new FileKey(Root.PROJECTION, "mods/new-pack.jar"), state(T, 9),
														new FileKey(Root.GAME_DIR, "mods/local.jar"), state(X, 7))))
										.targetMods(
												List.of(
														modVersion("mods/old-pack.jar", O, "sodium", "1.0.0"),
														modVersion("mods/new-pack.jar", T, "sodium", "2.0.0")))
										.standardMods(List.of(mod("mods/local.jar", X, "sodium")))
										.planInputs(config())
										.build()),
						plan -> {
							assertEquals(1, plan.conflicts().size());
							assertEquals("mods/local.jar", plan.conflicts().get(0).sourcePath());
							assertEquals("mods/new-pack.jar", plan.conflicts().get(0).targetPath());
						}),
				new Case(
						"pack content never installs an automodpack jar",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input
										.builder(
												null,
												with(
														"mods/automodpack-from-pack.jar",
														item("mods/automodpack-from-pack.jar", T, 9, false),
														present("mods/automodpack-from-pack.jar", T, 9),
														"mods/other.jar", item("mods/other.jar", X, 7, false),
														present("mods/other.jar", X, 7)),
												files(
														Map.of(
																new FileKey(
																		Root.GAME_DIR, "mods/automodpack-running.jar"),
																state(O, 8))))
										.forceCopyServicePaths(Set.of("mods/automodpack-from-pack.jar"))
										.targetMods(
												List.of(
														mod("mods/automodpack-from-pack.jar", T, "automodpack"),
														mod("mods/other.jar", X, "other")))
										.standardMods(List.of(mod("mods/automodpack-running.jar", O, "automodpack")))
										.planInputs(config())
										.build()),
						plan -> {
							assertTrue(
									plan.files()
											.stream()
											.noneMatch(
													op -> op.relativePath().equals("mods/automodpack-from-pack.jar")));
							assertTrue(
									plan.operations()
											.stream()
											.noneMatch(op -> op.relativePath().equals("mods/automodpack-running.jar")));
							assertTrue(
									plan.files()
											.stream()
											.anyMatch(
													op -> op.relativePath().equals("mods/other.jar")
															&& op.operation() == OperationType.INSTALL_OBJECT));
							assertTrue(plan.conflicts().isEmpty());
						}),
				new Case(
						"an already projected automodpack jar is removed",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input
										.builder(
												null, with(
														"mods/automodpack-from-pack.jar", item(
																"mods/automodpack-from-pack.jar", T, 9, false),
														present("mods/automodpack-from-pack.jar", T, 9)),
												files(
														Map.of(
																new FileKey(
																		Root.PROJECTION,
																		"mods/automodpack-from-pack.jar"),
																state(T, 9))))
										.targetMods(
												List.of(mod("mods/automodpack-from-pack.jar", T, "automodpack_mod")))
										.planInputs(config())
										.build()),
						plan -> {
							assertTrue(
									plan.files()
											.stream()
											.anyMatch(
													op -> op.root() == Root.PROJECTION
															&& op.relativePath()
																	.equals("mods/automodpack-from-pack.jar")
															&& op.operation() == OperationType.DELETE));
							assertTrue(plan.restartReasons().contains(RestartReason.REMOVED_DUPLICATE_MODS));
						}),

				// ---- projection cleanup and tombstones ----
				new Case("unlisted projection files that were never installed are deleted", () -> {
					Map<FileKey, FileState> files = new LinkedHashMap<>();
					files.put(new FileKey(Root.PROJECTION, "mods/existing.jar"), state(T, 9));
					files.put(
							new FileKey(Root.PROJECTION, "shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt"),
							state(O, 8));
					ModpackJsons.ModpackContentFields manifest = with(
							"mods/existing.jar", item("mods/existing.jar", T, 9, false),
							present("mods/existing.jar", T, 9));
					return UpdatePlanner.plan(input(manifest, manifest, files));
				}, plan -> {
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											op -> op.root() == Root.PROJECTION && op.relativePath()
													.equals("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt")
													&& op.operation() == OperationType.DELETE));
					assertFalse(
							plan.files()
									.stream()
									.anyMatch(
											file -> file.root() == Root.PROJECTION && file.relativePath()
													.equals("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt")
													&& file.after() != null));
				}), new Case("cleanup uses the historical hash and size for managed files", () -> {
					ModpackJsons.ModpackContentFields target = with(
							"mods/new.jar", item("mods/new.jar", T, 9, false), present("mods/new.jar", T, 9),
							"config/kept.json", item("config/kept.json", X, 4, false),
							present("config/kept.json", X, 4));
					target.ownershipLedger = ledger(
							tombstone("mods/old.jar", O, 8), present("mods/new.jar", T, 9),
							present("config/kept.json", X, 4));
					ModpackJsons.ModpackContentFields installed = with(
							"mods/old.jar", item("mods/old.jar", O, 8, false), present("mods/old.jar", O, 8));
					return UpdatePlanner.plan(
							input(
									installed, target,
									files(
											Map.of(
													new FileKey(Root.GAME_DIR, "mods/old.jar"), state(O, 8),
													new FileKey(Root.PROJECTION, "mods/new.jar"), state(T, 9),
													new FileKey(Root.GAME_DIR, "config/kept.json"), state(X, 4)))));
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/old.jar")
													&& op.operation() == OperationType.DELETE
													&& O.equals(op.expectedExistingHash())));
					assertTrue(plan.restartReasons().contains(RestartReason.REMOVED_STANDARD_MODS));
					assertEquals(1, plan.restartReasons().size());
					FileEdit preserved = PlanRows.preservations(plan).get(0);
					assertEquals("mods/old.jar", preserved.relativePath());
					assertEquals(O, preserved.expectedExistingHash());
					assertEquals(PreservationProof.ACTIVE_LEDGER, preserved.preservation());
					FileEdit capture = PlanRows.baselineCaptures(plan).get(0);
					assertEquals("mods/old.jar", capture.relativePath());
					assertEquals(O, capture.expectedExistingHash());
				}), new Case("installed packs do not delete an edited replacement", () -> {
					ModpackJsons.ModpackContentFields installed = with(
							"mods/sodium.jar", item("mods/sodium.jar", O, 8, false), present("mods/sodium.jar", O, 8));
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone("mods/sodium.jar", O, 8));
					return UpdatePlanner.plan(
							input(
									installed, target,
									files(Map.of(new FileKey(Root.GAME_DIR, "mods/sodium.jar"), state(X, 8)))));
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/sodium.jar")
													&& op.operation() == OperationType.DELETE));
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											file -> file.root() == Root.GAME_DIR
													&& file.relativePath().equals("mods/sodium.jar")
													&& file.after() != null));
				}), new Case("a disabled group file is outside client cleanup scope", () -> {
					ModpackJsons.ModpackContentFields installed = withNoItems(present("config/connector.json", O, 8));
					ModpackJsons.ModpackContentFields target = withNoItems(present("config/connector.json", O, 8));
					return UpdatePlanner.plan(
							input(
									installed, target,
									files(Map.of(new FileKey(Root.GAME_DIR, "config/connector.json"), state(O, 8)))));
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(op -> op.relativePath().equals("config/connector.json")));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}), new Case("a fresh client may remove only exact server-known tombstone bytes", () -> {
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone("mods/removed.jar", O, 8));
					return UpdatePlanner.plan(
							input(
									target,
									files(
											Map.of(
													new FileKey(Root.GAME_DIR, "mods/removed.jar"), state(O, 8),
													new FileKey(Root.GAME_DIR, "mods/unrelated.jar"), state(X, 8)))));
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/removed.jar")
													&& op.operation() == OperationType.DELETE));
					assertEquals(PreservationProof.SERVER_LEDGER, PlanRows.preservations(plan).get(0).preservation());
					assertTrue(
							plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/unrelated.jar")));
				}), new Case("a tombstone deletes the live copy it observes and nothing else", () -> {
					String path = "config/example-client.toml";
					ModpackJsons.ModpackContentFields target = with(
							path, item(path, T, 4, true), new OwnershipLedger.Entry[0]);
					Map<FileKey, FileState> files = Map.of(new FileKey(Root.GAME_DIR, path), state(X, 4));
					return UpdatePlanner.plan(
							UpdatePlanner.Input.builder(null, target, files)
									.planInputs(config())
									.targetOverlay(overlay(target, Map.of(path, ClientOverlaySnapshot.REMOVED)))
									.build());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR && op.operation() == OperationType.DELETE
													&& X.equals(op.expectedExistingHash())));
					ModpackJsons.ModpackContentFields target = with(
							"config/example-client.toml", item("config/example-client.toml", T, 4, true),
							new OwnershipLedger.Entry[0]);
					UpdatePlan withoutLive = UpdatePlanner.plan(
							UpdatePlanner.Input.builder(null, target, Map.of())
									.planInputs(config())
									.targetOverlay(
											overlay(
													target,
													Map.of(
															"config/example-client.toml",
															ClientOverlaySnapshot.REMOVED)))
									.build());
					assertTrue(withoutLive.operations().stream().noneMatch(op -> op.root() == Root.GAME_DIR));
				}), new Case("a switch applies the target pack's edit of the version it ships", () -> {
					String path = "config/settings.json";
					String editedOld = "5".repeat(40), editedTarget = "6".repeat(40);
					ModpackJsons.ModpackContentFields target = packManifest(
							PACK, Map.of(path, item(path, T, 7, true)), present(path, T, 7));
					ModpackJsons.ModpackContentFields previous = packManifest(
							"old1234", Map.of(path, item(path, O, 6, true)), present(path, O, 6));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, target,
											files(
													Map.of(
															new FileKey(Root.GAME_DIR, path), state(editedTarget, 7),
															new FileKey(Root.PROJECTION, path),
															state(editedTarget, 7))))
									.selection(new UpdatePlanner.SelectionContext("old1234", previous))
									.planInputs(config())
									.targetOverlay(overlay(target, Map.of(path, state(editedOld, 6))))
									.build());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("config/settings.json")
													&& op.expectedHash().equals("5".repeat(40))));
					assertTrue(plan.restartReasons().contains(RestartReason.SELECTED_MODPACK));
				}),
				new Case(
						"editable mods materialize in the working directory on first install",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input
										.builder(
												null,
												with(
														"mods/edit.jar", item("mods/edit.jar", T, 9, true),
														present("mods/edit.jar", T, 9), "mods/locked.jar",
														item("mods/locked.jar", X, 9, false),
														present("mods/locked.jar", X, 9)),
												Map.of())
										.targetMods(
												List.of(
														mod("mods/edit.jar", T, "edit"),
														mod("mods/locked.jar", X, "locked")))
										.planInputs(config())
										.build()),
						plan -> {
							assertTrue(
									plan.operations()
											.stream()
											.anyMatch(
													op -> op.root() == Root.GAME_DIR
															&& op.relativePath().equals("mods/edit.jar")
															&& op.operation() == OperationType.INSTALL_OBJECT));
							assertFalse(
									plan.operations()
											.stream()
											.anyMatch(
													op -> op.root() == Root.GAME_DIR
															&& op.relativePath().equals("mods/locked.jar")));
						}),
				new Case("edited editable mods are not duplicate-resolved", () -> {
					String path = "mods/edit.jar";
					ModpackJsons.ModpackContentFields installed = packManifest(
							PACK, Map.of(path, item(path, O, 9, true)), present(path, O, 9));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, installed,
											files(
													Map.of(
															new FileKey(Root.PROJECTION, path), state(O, 9),
															new FileKey(Root.GAME_DIR, path), state(X, 9))))
									.targetMods(List.of(mod(path, O, "edit")))
									.standardMods(List.of(mod(path, X, "edit")))
									.selection(new UpdatePlanner.SelectionContext(PACK, installed))
									.planInputs(config())
									.targetOverlay(overlay(installed, Map.of(path, state(X, 9))))
									.build());
				}, plan -> {
					assertTrue(plan.conflicts().isEmpty());
					assertFalse(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/edit.jar")
													&& op.operation() == OperationType.DELETE));
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											file -> file.root() == Root.GAME_DIR
													&& file.relativePath().equals("mods/edit.jar")
													&& X.equals(file.expectedHash())));
				}),

				// ---- generated copies ----
				new Case("generated copies are removed only when their owned bytes still match", () -> {
					Map<FileKey, FileState> files = files(
							Map.of(
									new FileKey(Root.GAME_DIR, "mods/nested-old.jar"), state(O, 8),
									new FileKey(Root.GAME_DIR, "mods/nested-edited.jar"), state(X, 8),
									new FileKey(Root.GAME_DIR, "mods/local.jar"), state(T, 9)));
					return planWithGeneratedCopies(
							withNoItems(), files,
							List.of(
									new NestedCopy("mods/nested-old.jar", O, 8),
									new NestedCopy("mods/nested-edited.jar", O, 8)),
							List.of());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.anyMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("mods/nested-old.jar")
													&& op.operation() == OperationType.DELETE
													&& O.equals(op.expectedExistingHash())));
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(op -> op.relativePath().equals("mods/nested-edited.jar")));
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/local.jar")));
				}), new Case("generated copy replacement is pinned to the previously owned bytes", () -> {
					Map<FileKey, FileState> files = files(
							Map.of(new FileKey(Root.GAME_DIR, "mods/nested.jar"), state(O, 8)));
					return planWithGeneratedCopies(
							withNoItems(), files, List.of(new NestedCopy("mods/nested.jar", O, 8)),
							List.of(new NestedCopy("mods/nested.jar", T, 9)));
				}, plan -> {
					FileEdit operation = plan.operations()
							.stream()
							.filter(
									value -> value.root() == Root.GAME_DIR
											&& value.relativePath().equals("mods/nested.jar"))
							.findFirst()
							.orElseThrow();
					assertEquals(OperationType.INSTALL_OBJECT, operation.operation());
					assertEquals(T, operation.expectedHash());
					assertEquals(O, operation.expectedExistingHash());
				}), new Case("a generated copy does not overwrite an unowned local file", () -> {
					Map<FileKey, FileState> files = files(
							Map.of(new FileKey(Root.GAME_DIR, "mods/nested.jar"), state(X, 8)));
					return planWithGeneratedCopies(
							withNoItems(), files, List.of(), List.of(new NestedCopy("mods/nested.jar", T, 9)));
				}, plan -> assertTrue(
						plan.operations()
								.stream()
								.noneMatch(
										op -> op.root() == Root.GAME_DIR
												&& op.relativePath().equals("mods/nested.jar")))),
				new Case(
						"an absent previous copy installs without expecting the recorded bytes",
						() -> planWithGeneratedCopies(
								withNoItems(), Map.of(), List.of(new NestedCopy("mods/nested.jar", O, 8)),
								List.of(new NestedCopy("mods/nested.jar", T, 9))),
						plan -> {
							FileEdit operation = plan.operations()
									.stream()
									.filter(
											value -> value.root() == Root.GAME_DIR
													&& value.relativePath().equals("mods/nested.jar"))
									.findFirst()
									.orElseThrow();
							assertEquals(OperationType.INSTALL_OBJECT, operation.operation());
							assertNull(operation.expectedExistingHash());
						}),
				new Case(
						"previous-state candidates carry no collision knowledge and plan zero operations on the live bundle",
						() -> {
							NestedCopy bundle = new NestedCopy("mods/automodpack-generated.jar", T, 9);
							return planWithGeneratedCopies(
									withNoItems(),
									files(
											Map.of(
													new FileKey(Root.GAME_DIR, "mods/automodpack-generated.jar"),
													state(T, 9))),
									List.of(bundle), List.of(bundle));
						}, plan -> {
							assertTrue(
									plan.operations()
											.stream()
											.noneMatch(
													op -> op.relativePath().equals("mods/automodpack-generated.jar")));
							assertEquals(1, plan.generatedCopies().size());
							assertEquals(
									"mods/automodpack-generated.jar", plan.generatedCopies().get(0).relativePath());
							assertEquals(T, plan.generatedCopies().get(0).sha1());
						}),
				new Case(
						"a candidate without a surviving collider is dropped",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(
										null,
										with(
												"mods/server.jar", item("mods/server.jar", T, 9, false),
												present("mods/server.jar", T, 9)),
										files(
												Map.of(
														new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9),
														new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))))
										.targetMods(List.of(modVersion("mods/server.jar", T, "sodium", "2.0.0")))
										.standardMods(List.of(modVersion("mods/local.jar", O, "sodium", "1.0.0")))
										.nestedCandidates(
												List.of(
														new UpdatePlanner.NestedCandidate(
																new NestedCopy("mods/nested.jar", T, 9),
																Set.of(
																		new NestedConflicts.Collider(
																				"mods/local.jar", O)))))
										.planInputs(config())
										.build()),
						plan -> {
							assertTrue(
									plan.conflicts()
											.stream()
											.anyMatch(conflict -> conflict.sourcePath().equals("mods/local.jar")));
							assertTrue(
									plan.operations()
											.stream()
											.noneMatch(op -> op.relativePath().equals("mods/nested.jar")));
							assertTrue(plan.generatedCopies().isEmpty());
						}),
				new Case(
						"a candidate with one surviving collider is kept",
						() -> UpdatePlanner.plan(
								UpdatePlanner.Input.builder(
										null,
										with(
												"mods/server.jar", item("mods/server.jar", T, 9, false),
												present("mods/server.jar", T, 9)),
										files(
												Map.of(
														new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9),
														new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8),
														new FileKey(Root.GAME_DIR, "mods/other.jar"), state(X, 7))))
										.targetMods(List.of(modVersion("mods/server.jar", T, "sodium", "2.0.0")))
										.standardMods(
												List.of(
														modVersion("mods/local.jar", O, "sodium", "1.0.0"),
														modVersion("mods/other.jar", X, "unrelated", "1.0.0")))
										.nestedCandidates(
												List.of(
														new UpdatePlanner.NestedCandidate(
																new NestedCopy("mods/nested.jar", T, 9),
																Set.of(
																		new NestedConflicts.Collider(
																				"mods/local.jar", O),
																		new NestedConflicts.Collider(
																				"mods/other.jar", X)))))
										.planInputs(config())
										.build()),
						plan -> {
							FileEdit install = plan.operations()
									.stream()
									.filter(value -> value.relativePath().equals("mods/nested.jar"))
									.findFirst()
									.orElseThrow();
							assertEquals(OperationType.INSTALL_OBJECT, install.operation());
							assertEquals(T, install.expectedHash());
							assertEquals(1, plan.generatedCopies().size());
							assertEquals("mods/nested.jar", plan.generatedCopies().get(0).relativePath());
							assertTrue(plan.restartReasons().contains(RestartReason.FIXED_NESTED_MODS));
						}),

				// ---- removal ----
				new Case(
						"removal keeps a pinned live jar and what it depends on, even with the pack's own bytes",
						() -> {
							String api = "4444444444444444444444444444444444444444";
							ModpackJsons.ModpackContentFields installed = with(
									"mods/hotwire.jar", item("mods/hotwire.jar", T, 9, false), "mods/fabric-api.jar",
									item("mods/fabric-api.jar", api, 6, false), "mods/other.jar",
									item("mods/other.jar", X, 7, false), present("mods/hotwire.jar", T, 9),
									present("mods/fabric-api.jar", api, 6), present("mods/other.jar", X, 7));
							return UpdatePlanner.planRemoval(
									UpdatePlanner.RemovalInput.builder(
											installed,
											files(
													Map.of(
															new FileKey(Root.GAME_DIR, "mods/hotwire.jar"), state(T, 9),
															new FileKey(Root.GAME_DIR, "mods/fabric-api.jar"),
															state(api, 6), new FileKey(Root.GAME_DIR, "mods/other.jar"),
															state(X, 7))))
											.pins(
													List.of(
															mod("mods/hotwire.jar", T, "hotwire", "fabric-api"),
															mod("mods/fabric-api.jar", api, "fabric-api"),
															mod("mods/other.jar", X, "other")),
													List.of("hotwire"))
											.build());
						}, plan -> {
							Set<String> deleted = new HashSet<>();
							for (FileEdit op : plan.operations()) {
								if (op.root() == Root.GAME_DIR && op.operation() == OperationType.DELETE) {
									deleted.add(op.relativePath());
								}
							}
							assertEquals(
									Set.of("mods/other.jar"), deleted,
									"only the unpinned pack jar leaves with the pack");
						}),
				new Case("removal retires the reserved bundle path even when its bytes drifted", () -> {
					ModpackJsons.ModpackContentFields installed = with(
							"mods/root.jar", item("mods/root.jar", T, 9, false), present("mods/root.jar", T, 9));
					return UpdatePlanner.planRemoval(
							UpdatePlanner.RemovalInput.builder(
									installed,
									files(
											Map.of(
													new FileKey(Root.PROJECTION, "mods/root.jar"), state(T, 9),
													new FileKey(Root.GAME_DIR, "mods/root.jar"), state(T, 9),
													new FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath()),
													state(X, 8), new FileKey(Root.GAME_DIR, "mods/local.jar"),
													state(T, 9))))
									.build());
				}, plan -> {
					FileEdit bundle = plan.operations()
							.stream()
							.filter(
									op -> op.root() == Root.GAME_DIR
											&& op.relativePath().equals(ModpackPathPolicy.generatedBundlePath()))
							.findFirst()
							.orElseThrow();
					assertEquals(OperationType.DELETE, bundle.operation());
					assertEquals(X, bundle.expectedExistingHash());
					assertTrue(plan.operations().stream().noneMatch(op -> op.relativePath().equals("mods/local.jar")));
					assertTrue(
							plan.files()
									.stream()
									.noneMatch(
											file -> file.root() == Root.GAME_DIR
													&& file.relativePath()
															.equals(ModpackPathPolicy.generatedBundlePath())
													&& file.after() != null));
					assertTrue(
							plan.files()
									.stream()
									.anyMatch(
											file -> file.root() == Root.GAME_DIR
													&& file.relativePath().equals("mods/local.jar")
													&& file.after() != null));
					assertTrue(plan.restartReasons().contains(RestartReason.SELECTED_MODPACK));
				}), new Case("removal without a copy-state doc still retires the reserved bundle path", () -> {
					ModpackJsons.ModpackContentFields installed = with(
							"mods/root.jar", item("mods/root.jar", T, 9, false), present("mods/root.jar", T, 9));
					return UpdatePlanner.planRemoval(
							UpdatePlanner.RemovalInput.builder(
									installed,
									files(
											Map.of(
													new FileKey(Root.PROJECTION, "mods/root.jar"), state(T, 9),
													new FileKey(Root.GAME_DIR, "mods/root.jar"), state(T, 9),
													new FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath()),
													state(O, 8))))
									.build());
				}, plan -> {
					FileEdit operation = plan.operations()
							.stream()
							.filter(
									value -> value.root() == Root.GAME_DIR
											&& value.relativePath().equals(ModpackPathPolicy.generatedBundlePath()))
							.findFirst()
							.orElseThrow();
					assertEquals(OperationType.DELETE, operation.operation());
					assertEquals(O, operation.expectedExistingHash());
				}), new Case("removal deletes an exact installed live copy when its baseline is missing", () -> {
					String path = "test/server-owned.mp4";
					ModpackJsons.ModpackContentFields installed = with(
							path, item(path, T, 9, false), present(path, T, 9));
					return UpdatePlanner.planRemoval(
							UpdatePlanner.RemovalInput
									.builder(
											installed,
											files(
													Map.of(
															new FileKey(Root.PROJECTION, path), state(T, 9),
															new FileKey(Root.GAME_DIR, path), state(T, 9))))
									.build());
				}, plan -> assertTrue(
						plan.operations()
								.stream()
								.anyMatch(
										op -> op.root() == Root.GAME_DIR
												&& op.relativePath().equals("test/server-owned.mp4")
												&& op.operation() == OperationType.DELETE
												&& T.equals(op.expectedExistingHash())))),

				// ---- player originals ----
				new Case("removal keeps an edited editable copy when the original cannot be restored", () -> {
					String path = "config/editable.toml";
					ModpackJsons.ModpackContentFields installed = with(
							path, item(path, T, 9, true), present(path, T, 9));
					Map<String, InstanceTree.TrackedFile> baseline = Map
							.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, "4".repeat(40), 6));
					return UpdatePlanner.planRemoval(
							UpdatePlanner.RemovalInput
									.builder(
											installed,
											files(
													Map.of(
															new FileKey(Root.PROJECTION, path), state(T, 9),
															new FileKey(Root.GAME_DIR, path),
															state("5".repeat(40), 6))))
									.baseline(baseline, Set.of())
									.installedOverlay(overlay(installed, Map.of(path, state("5".repeat(40), 6))))
									.build());
				}, plan -> assertEquals(
						List.of(),
						plan.operations()
								.stream()
								.filter(
										op -> op.root() == Root.GAME_DIR
												&& op.relativePath().equals("config/editable.toml"))
								.toList())),
				new Case("a deselected group file already matching baseline is left alone", () -> {
					String path = "config/connector.json";
					ModpackJsons.ModpackContentFields installed = with(
							path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("connector");
					Map<String, InstanceTree.TrackedFile> baseline = Map
							.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, O, 8));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, withNoItems(present(path, O, 8)),
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.selection(
											new UpdatePlanner.SelectionContext(
													installed.modpackId, installed, ClientOverlaySnapshot.EMPTY,
													baseline, Set.of(O), Set.of(path)))
									.planInputs(config())
									.build());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("config/connector.json")));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}), new Case("a deselected group file restored from baseline is not also preserved", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(
							path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("connector");
					Map<String, InstanceTree.TrackedFile> baseline = Map
							.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, withNoItems(present(path, O, 8)),
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.selection(
											new UpdatePlanner.SelectionContext(
													installed.modpackId, installed, ClientOverlaySnapshot.EMPTY,
													baseline, Set.of(baselineHash), Set.of(path)))
									.planInputs(config())
									.build());
				}, plan -> {
					assertEquals(List.of(), PlanRows.preservations(plan));
					assertEquals(
							"4".repeat(40),
							plan.operations()
									.stream()
									.filter(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("config/connector.json"))
									.findFirst()
									.orElseThrow()
									.expectedHash());
				}),
				new Case("a file dropped by an update of the same pack and selection is deleted not given back", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(
							path, item(path, O, 8, false), present(path, O, 8));
					Map<String, InstanceTree.TrackedFile> baseline = Map
							.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, withNoItems(tombstone(path, O, 8)),
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.selection(
											new UpdatePlanner.SelectionContext(
													installed.modpackId, installed, ClientOverlaySnapshot.EMPTY,
													baseline, Set.of(baselineHash), Set.of()))
									.planInputs(config())
									.build());
				}, plan -> {
					assertEquals(
							OperationType.DELETE,
							plan.operations()
									.stream()
									.filter(
											op -> op.root() == Root.GAME_DIR
													&& op.relativePath().equals("config/connector.json"))
									.findFirst()
									.orElseThrow()
									.operation());
					assertEquals(PreservationProof.ACTIVE_LEDGER, PlanRows.preservations(plan).get(0).preservation());
				}), new Case("a file an update drops is deleted even when the update also adds a group", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(
							path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("main");
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone(path, O, 8));
					target.selectedGroups = Set.of("main", "extras");
					Map<String, InstanceTree.TrackedFile> baseline = Map
							.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, target,
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.selection(
											new UpdatePlanner.SelectionContext(
													installed.modpackId, installed, ClientOverlaySnapshot.EMPTY,
													baseline, Set.of(baselineHash), Set.of()))
									.planInputs(config())
									.build());
				}, plan -> assertEquals(
						OperationType.DELETE,
						plan.operations()
								.stream()
								.filter(
										op -> op.root() == Root.GAME_DIR
												&& op.relativePath().equals("config/connector.json"))
								.findFirst()
								.orElseThrow()
								.operation())),
				new Case("a path an update moves into an unselected group is dropped not given back", () -> {
					String path = "config/connector.json";
					String baselineHash = "4".repeat(40);
					ModpackJsons.ModpackContentFields installed = with(
							path, item(path, O, 8, false), present(path, O, 8));
					installed.selectedGroups = Set.of("main");
					ModpackJsons.ModpackContentFields target = withNoItems(present(path, O, 8));
					target.selectedGroups = Set.of("main");
					Map<String, InstanceTree.TrackedFile> baseline = Map
							.of(path, new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, baselineHash, 8));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											installed, target,
											files(Map.of(new FileKey(Root.GAME_DIR, path), state(O, 8))))
									.selection(
											new UpdatePlanner.SelectionContext(
													installed.modpackId, installed, ClientOverlaySnapshot.EMPTY,
													baseline, Set.of(baselineHash), Set.of()))
									.planInputs(config())
									.build());
				}, plan -> assertEquals(
						OperationType.DELETE,
						plan.operations()
								.stream()
								.filter(
										op -> op.root() == Root.GAME_DIR
												&& op.relativePath().equals("config/connector.json"))
								.findFirst()
								.orElseThrow()
								.operation())),

				// ---- server tombstones ----
				new Case(
						"first install cleans tombstones from long ago",
						() -> UpdatePlanner.plan(
								input(
										pack(
												"abc1234", tombstone("mods/old.jar", O, 8),
												tombstone("config/old.toml", O, 8)),
										files(
												Map.of(
														new FileKey(Root.GAME_DIR, "mods/old.jar"), state(O, 8),
														new FileKey(Root.GAME_DIR, "config/old.toml"), state(O, 8))))),
						plan -> {
							assertDelete(plan, "mods/old.jar");
							assertDelete(plan, "config/old.toml");
							assertTrue(
									PlanRows.preservations(plan)
											.stream()
											.allMatch(
													preservation -> preservation
															.preservation() == PreservationProof.SERVER_LEDGER));
						}),
				new Case("an update cleans only tombstones new since the installed version", () -> {
					ModpackJsons.ModpackContentFields installed = pack(
							"abc1234", present("mods/kept.jar", "7".repeat(40), 8),
							present("mods/dropped.jar", "6".repeat(40), 8));
					installed.list = Set.of(
							item("mods/kept.jar", "7".repeat(40), 8, false),
							item("mods/dropped.jar", "6".repeat(40), 8, false));
					ModpackJsons.ModpackContentFields target = pack(
							"abc1234", present("mods/kept.jar", "7".repeat(40), 8),
							tombstone("mods/dropped.jar", "6".repeat(40), 8), tombstone("mods/away.jar", O, 8));
					target.list = Set.of(item("mods/kept.jar", "7".repeat(40), 8, false));
					return UpdatePlanner.plan(
							input(
									installed, target,
									files(
											Map.of(
													new FileKey(Root.GAME_DIR, "mods/kept.jar"),
													state("7".repeat(40), 8),
													new FileKey(Root.GAME_DIR, "mods/away.jar"), state(O, 8),
													new FileKey(Root.GAME_DIR, "mods/dropped.jar"),
													state("6".repeat(40), 8)))));
				}, plan -> {
					assertDelete(plan, "mods/away.jar");
					assertDelete(plan, "mods/dropped.jar");
					assertTrue(
							op(plan, "mods/kept.jar").filter(operation -> operation.operation() == OperationType.DELETE)
									.isEmpty());
				}), new Case("an update cleans a hand-dropped copy of a newly deleted version", () -> {
					ModpackJsons.ModpackContentFields installed = pack(
							"abc1234", present("mods/lib.jar", "7".repeat(40), 8));
					installed.list = Set.of(item("mods/lib.jar", "7".repeat(40), 8, false));
					return UpdatePlanner.plan(
							input(
									installed, pack("abc1234", tombstone("mods/lib.jar", O, 8, "7".repeat(40))),
									files(Map.of(new FileKey(Root.GAME_DIR, "mods/lib.jar"), state(O, 8)))));
				}, plan -> assertDelete(plan, "mods/lib.jar")),
				new Case("an update never reapplies an old tombstone so a config the player put back stays", () -> {
					ModpackJsons.ModpackContentFields installed = pack(
							"abc1234", tombstone("config/needed.toml", O, 8));
					return UpdatePlanner.plan(
							input(
									installed,
									pack(
											"abc1234", tombstone("config/needed.toml", O, 8),
											present("config/new.toml", "7".repeat(40), 8)),
									files(Map.of(new FileKey(Root.GAME_DIR, "config/needed.toml"), state(O, 8)))));
				}, plan -> assertTrue(op(plan, "config/needed.toml").isEmpty())),
				new Case("a path shipped again and deleted again while away is new again", () -> {
					ModpackJsons.ModpackContentFields installed = pack("abc1234", tombstone("config/back.toml", O, 8));
					return UpdatePlanner.plan(
							input(
									installed, pack("abc1234", tombstone("config/back.toml", "6".repeat(40), 8, O)),
									files(
											Map.of(
													new FileKey(Root.GAME_DIR, "config/back.toml"),
													state("6".repeat(40), 8)))));
				}, plan -> assertDelete(plan, "config/back.toml")),
				new Case("a switch applies every tombstone of the new pack like a fresh install", () -> {
					ModpackJsons.ModpackContentFields a = pack("aaa1111", present("config/a.toml", "7".repeat(40), 8));
					ModpackJsons.ModpackContentFields b = pack("bbb2222", tombstone("mods/old.jar", O, 8));
					return UpdatePlanner
							.plan(input(a, b, files(Map.of(new FileKey(Root.GAME_DIR, "mods/old.jar"), state(O, 8)))));
				}, plan -> assertDelete(plan, "mods/old.jar")),
				new Case("an original given back by leaving A is deleted only when it is exactly B's bytes", () -> {
					ModpackJsons.ModpackContentFields a = pack(
							"aaa1111", present("mods/shared.jar", "7".repeat(40), 8),
							present("mods/own.jar", "7".repeat(40), 8));
					a.list = Set.of(
							item("mods/shared.jar", "7".repeat(40), 8, false),
							item("mods/own.jar", "7".repeat(40), 8, false));
					ModpackJsons.ModpackContentFields b = pack(
							"bbb2222", tombstone("mods/shared.jar", O, 8),
							tombstone("mods/own.jar", "6".repeat(40), 8));
					Map<String, InstanceTree.TrackedFile> originals = Map.of(
							"mods/shared.jar", new InstanceTree.TrackedFile(Root.GAME_DIR, "", "mods/shared.jar", O, 8),
							"mods/own.jar",
							new InstanceTree.TrackedFile(Root.GAME_DIR, "", "mods/own.jar", "8".repeat(40), 8));
					Map<FileKey, FileState> files = files(
							Map.of(
									new FileKey(Root.GAME_DIR, "mods/shared.jar"), state("7".repeat(40), 8),
									new FileKey(Root.GAME_DIR, "mods/own.jar"), state("7".repeat(40), 8),
									new FileKey(Root.PROJECTION, "mods/shared.jar"), state("7".repeat(40), 8),
									new FileKey(Root.PROJECTION, "mods/own.jar"), state("7".repeat(40), 8)));
					return UpdatePlanner.plan(
							UpdatePlanner.Input.builder(a, b, files)
									.selection(
											new UpdatePlanner.SelectionContext(
													"aaa1111", a, ClientOverlaySnapshot.EMPTY, originals,
													Set.of(O, "8".repeat(40)), Set.of()))
									.planInputs(config())
									.build());
				}, plan -> {
					assertDelete(plan, "mods/shared.jar");
					assertEquals("8".repeat(40), op(plan, "mods/own.jar").orElseThrow().expectedHash());
				}),
				new Case("a case-only tombstone rename never deletes the shipped file on an insensitive disk", () -> {
					ModpackJsons.ModpackContentFields target = pack(
							"abc1234", tombstone("config/Foo.toml", O, 8), present("config/foo.toml", O, 8));
					target.list = Set.of(item("config/foo.toml", O, 8, false));
					return UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, target,
											files(
													Map.of(
															new FileKey(Root.GAME_DIR, "config/Foo.toml"), state(O, 8),
															new FileKey(Root.GAME_DIR, "config/foo.toml"),
															state(O, 8))))
									.planInputs(config())
									.sameFiles(
											Map.of(
													new FileKey(Root.GAME_DIR, "config/Foo.toml"),
													new FileKey(Root.GAME_DIR, "config/foo.toml")))
									.build());
				}, plan -> {
					assertTrue(
							plan.operations()
									.stream()
									.noneMatch(operation -> operation.operation() == OperationType.DELETE));
					assertTrue(PlanRows.preservations(plan).isEmpty());
				}), new Case("pinned jars are kept on every sync", () -> {
					ModpackJsons.ModpackContentFields target = pack("abc1234", tombstone("mods/sodium.jar", O, 8));
					PlanInputs pinned = config();
					pinned.pinnedModIds = List.of("sodium");
					List<ModInfo> standard = List.of(mod("mods/sodium.jar", O, "sodium"));
					UpdatePlan fresh = UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											null, target,
											files(Map.of(new FileKey(Root.GAME_DIR, "mods/sodium.jar"), state(O, 8))))
									.standardMods(standard)
									.planInputs(pinned)
									.build());
					UpdatePlan installed = UpdatePlanner.plan(
							UpdatePlanner.Input
									.builder(
											pack("abc1234", present("mods/sodium.jar", O, 8)), target,
											files(Map.of(new FileKey(Root.GAME_DIR, "mods/sodium.jar"), state(O, 8))))
									.standardMods(standard)
									.planInputs(pinned)
									.build());
					return installed;
				}, plan -> assertTrue(op(plan, "mods/sodium.jar").isEmpty())),
				new Case(
						"crash reports and automodpack files are never cleaned",
						() -> UpdatePlanner.plan(
								input(
										pack(
												"abc1234", tombstone("crash-reports/crash.txt", O, 8),
												tombstone("mods/automodpack-generated.jar", O, 8),
												tombstone("saves/world/level.dat", O, 8),
												tombstone("automodpack-content.json", O, 8)),
										files(
												Map.of(
														new FileKey(Root.GAME_DIR, "crash-reports/crash.txt"),
														state(O, 8),
														new FileKey(Root.GAME_DIR, "mods/automodpack-generated.jar"),
														state(O, 8),
														new FileKey(Root.GAME_DIR, "saves/world/level.dat"),
														state(O, 8),
														new FileKey(Root.GAME_DIR, "automodpack-content.json"),
														state(O, 8))))),
						plan -> {
							assertTrue(
									plan.operations()
											.stream()
											.noneMatch(operation -> operation.root() == Root.GAME_DIR));
							assertTrue(UpdatePlanner.managedCleanupKey("crash-reports/crash.txt").isEmpty());
							assertTrue(UpdatePlanner.managedCleanupKey("mods/automodpack-generated.jar").isEmpty());
						}),
				new Case("first install cleans a tombstone folding onto a path in an unpicked group", () -> {
					ModpackJsons.ModpackContentFields target = pack(
							"abc1234", tombstone("config/Old.toml", O, 8),
							present("config/old.toml", "7".repeat(40), 8));
					target.list = Set.of();
					return UpdatePlanner.plan(
							input(target, files(Map.of(new FileKey(Root.GAME_DIR, "config/Old.toml"), state(O, 8)))));
				}, plan -> assertDelete(plan, "config/Old.toml")),

				// ---- preview ----
				new Case("planning produces the canonical preview consequences", () -> {
					ModpackJsons.ModpackContentFields target = with(
							"config/new.json", item("config/new.json", T, 4, false), "config/changed.json",
							item("config/changed.json", T, 8, false), present("config/new.json", T, 4),
							present("config/changed.json", T, 8), tombstone("config/old.json", O, 7));
					return UpdatePlanner.plan(
							input(
									target,
									files(
											Map.of(
													new FileKey(Root.GAME_DIR, "config/changed.json"), state(X, 8),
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
				}), new Case("one logical disposition keeps every physical occurrence", () -> {
					ModpackJsons.ModpackContentFields target = with(
							"test/video.mp4", item("test/video.mp4", T, 9, false), present("test/video.mp4", T, 9));
					return UpdatePlanner.plan(input(target, Map.of()));
				}, decision -> {
					UpdatePreview preview = UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE);
					ChangeSet.Change change = change(preview, "test/video.mp4");
					assertEquals(ChangeSet.Kind.ADDED, change.kind());
					assertEquals(
							List.of("GAME_DIR", "PROJECTION"),
							change.occurrences().stream().map(ChangeSet.Occurrence::location).toList());
					assertEquals(9, preview.addedBytes());
					assertEquals(1, preview.changeSet().summary().addedFiles());
				}), new Case("unavailable owned content is decided during planning", () -> {
					ModpackJsons.ModpackContentFields target = withNoItems(tombstone("config/unknown.json", O, 12));
					return UpdatePlanner.plan(
							input(
									target,
									files(Map.of(new FileKey(Root.GAME_DIR, "config/unknown.json"), state(null, 12)))));
				}, decision -> assertEquals(
						ChangeSet.Kind.PRESERVED_UNAVAILABLE,
						change(UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE), "config/unknown.json")
								.kind())),
				new Case("removal does not report a live file already matching baseline", () -> {
					ModpackJsons.ModpackContentFields installed = with(
							"config/kept.json", item("config/kept.json", O, 7, false),
							present("config/kept.json", O, 7));
					Map<String, InstanceTree.TrackedFile> baseline = Map.of(
							"config/kept.json",
							new InstanceTree.TrackedFile(Root.GAME_DIR, "", "config/kept.json", O, 7));
					return UpdatePlanner.planRemoval(
							UpdatePlanner.RemovalInput
									.builder(
											installed,
											files(
													Map.of(
															new FileKey(Root.PROJECTION, "config/kept.json"),
															state(O, 7), new FileKey(Root.GAME_DIR, "config/kept.json"),
															state(O, 7))))
									.baseline(baseline, Set.of(O))
									.build());
				}, decision -> {
					ChangeSet.Change change = change(
							UpdatePreview.create(decision, null, UpdatePreview.Mode.REMOVAL), "config/kept.json");
					assertEquals(ChangeSet.Kind.REMOVED, change.kind());
					assertEquals(
							List.of("PROJECTION"),
							change.occurrences().stream().map(ChangeSet.Occurrence::location).toList());
				}),
				new Case(
						"presentation names do not reclassify the decision",
						() -> UpdatePlanner.plan(
								input(
										with(
												"mods/example.jar", item("mods/example.jar", T, 9, false),
												present("mods/example.jar", T, 9)),
										Map.of())),
						decision -> {
							GroupManifest.Group feature = new GroupManifest.Group(
									"Main feature", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
									new TreeMap<>(
											Map.of("mods/example.jar", new GroupManifest.GroupFile(9, false, T, "0"))));
							UpdatePreview preview = UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE);
							UpdatePreview named = preview.withFeatureManifest(
									new GroupManifest(
											"abc1234", "", "", "", "", "", Map.of(),
											new TreeMap<>(Map.of("main", feature))));
							assertEquals(
									change(preview, "mods/example.jar").kind(),
									change(named, "mods/example.jar").kind());
							assertEquals(
									List.of("main"),
									change(named, "mods/example.jar").occurrences().get(0).featureIds());
							assertEquals("Main feature", named.featureNames().get("main"));
						}),
				new Case(
						"unnamed groups present their id",
						() -> UpdatePlanner.plan(
								input(
										with(
												"mods/example.jar", item("mods/example.jar", T, 9, false),
												present("mods/example.jar", T, 9)),
										Map.of())),
						decision -> {
							GroupManifest.Group feature = new GroupManifest.Group(
									"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(), new TreeMap<>(
											Map.of("mods/example.jar", new GroupManifest.GroupFile(9, false, T, "0"))));
							UpdatePreview preview = UpdatePreview.create(decision, null, UpdatePreview.Mode.UPDATE);
							assertEquals(
									"main", preview
											.withFeatureManifest(
													new GroupManifest(
															"abc1234", "", "", "", "", "", Map.of(),
															new TreeMap<>(Map.of("main", feature))))
											.featureNames()
											.get("main"));
						}),
				new Case(
						"adding a restart reason updates the decision and its consequences together",
						() -> UpdatePlanner.plan(input(withNoItems(), Map.of()))
								.withRestartReason(RestartReason.CHANGED_LOADER_VERSION),
						plan -> {
							assertTrue(plan.restartReasons().contains(RestartReason.CHANGED_LOADER_VERSION));
							assertTrue(
									plan.consequences()
											.effects()
											.contains(new ChangeSet.Effect("restart", "CHANGED_LOADER_VERSION")));
						}),

				// ---- case-folded spellings ----
				new Case("a case-only rename replaces the one file in place", () -> caseFoldPlan(T, true), plan -> {
					assertEquals(
							List.of(
									PlanRows.operation(
											Root.GAME_DIR, "config/foo.toml", OperationType.INSTALL_OBJECT, T, 9, O)),
							gameOps(plan));
					assertEquals(
							List.of(PlanRows.projected(Root.GAME_DIR, "config/foo.toml", true, T, 9)),
							rows(plan, Root.GAME_DIR));
					assertEquals(
							List.of(
									PlanRows.projected(Root.PROJECTION, "config/Foo.toml", false, null, -1),
									PlanRows.projected(Root.PROJECTION, "config/foo.toml", true, T, 9)),
							rows(plan, Root.PROJECTION));
				}),
				new Case("a case-only rename of the same bytes keeps the file", () -> caseFoldPlan(O, true), plan -> {
					assertEquals(List.of(), gameOps(plan));
					assertEquals(
							List.of(PlanRows.projected(Root.GAME_DIR, "config/foo.toml", true, O, 9)),
							rows(plan, Root.GAME_DIR));
				}),
				new Case(
						"a case-sensitive filesystem moves the file to its new name", () -> caseFoldPlan(T, false),
						plan -> {
							assertEquals(
									List.of(
											PlanRows.operation(
													Root.GAME_DIR, "config/foo.toml", OperationType.INSTALL_OBJECT, T,
													9, null),
											PlanRows.operation(
													Root.GAME_DIR, "config/Foo.toml", OperationType.DELETE, null, -1,
													O)),
									gameOps(plan));
							assertEquals(
									List.of(
											PlanRows.preservation(
													Root.GAME_DIR, "config/Foo.toml", O, 9,
													PreservationProof.ACTIVE_LEDGER)),
									PlanRows.preservations(plan));
						}),
				new Case(
						"a normalization-only rename on a volume that keeps both names apart retires the old name",
						() -> {
							UpdatePlan plan = caseFoldPlan("config/caf\u00e9.toml", "config/cafe\u0301.toml", T, false);
							assertTrue(
									gameOps(plan).stream()
											.anyMatch(
													operation -> operation.operation() == OperationType.DELETE
															&& operation.relativePath()
																	.equals("config/caf\u00e9.toml")));
							return plan;
						}, plan -> {}),
				new Case("a case-only rename in a directory that tells cases apart retires the old name", () -> {
					UpdatePlan plan = caseFoldPlan("config/Foo.toml", "config/foo.toml", T, false);
					assertTrue(
							gameOps(plan).stream()
									.anyMatch(
											operation -> operation.operation() == OperationType.DELETE
													&& operation.relativePath().equals("config/Foo.toml")));
					return plan;
				}, plan -> {}),
				new Case("a Greek case-only rename on a case-insensitive filesystem never deletes the file", () -> {
					UpdatePlan plan = caseFoldPlan(
							"config/\u039F\u0394\u039F\u03A3/a.toml", "config/\u03BF\u03B4\u03BF\u03C3/a.toml", T,
							true);
					assertEquals(
							List.of(),
							gameOps(plan).stream()
									.filter(operation -> operation.operation() == OperationType.DELETE)
									.toList());
					return plan;
				}, plan -> {}),
				new Case("a normalization-only rename on case-sensitive APFS never deletes the file", () -> {
					UpdatePlan plan = caseFoldPlan("config/caf\u00e9.toml", "config/cafe\u0301.toml", T, true);
					assertEquals(
							List.of(),
							gameOps(plan).stream()
									.filter(operation -> operation.operation() == OperationType.DELETE)
									.toList());
					return plan;
				}, plan -> {}), new Case("an NFC pack file next to the player's NFD file on NTFS is a new file", () -> {
					ModpackJsons.ModpackContentFields target = with(
							"config/caf\u00e9.toml", item("config/caf\u00e9.toml", T, 9, false),
							present("config/caf\u00e9.toml", T, 9));
					Map<FileKey, FileState> files = new TreeMap<>(FileKey.ORDER);
					files.put(new FileKey(Root.GAME_DIR, "config/cafe\u0301.toml"), state(O, 9));
					return UpdatePlanner
							.plan(UpdatePlanner.Input.builder(null, target, files).planInputs(config()).build());
				}, plan -> assertEquals(
						List.of(
								PlanRows.operation(
										Root.GAME_DIR, "config/caf\u00e9.toml", OperationType.INSTALL_OBJECT, T, 9,
										null)),
						gameOps(plan))),
				new Case(
						"a removal after a case-only rename gives the player's file back under either spelling", () -> {
							String player = "3".repeat(40);
							ModpackJsons.ModpackContentFields installed = with(
									"config/foo.toml", item("config/foo.toml", O, 9, false),
									tombstone("config/Foo.toml", O, 9), present("config/foo.toml", O, 9));
							Map<FileKey, FileState> files = new TreeMap<>(FileKey.ORDER);
							files.put(new FileKey(Root.PROJECTION, "config/foo.toml"), state(O, 9));
							files.put(new FileKey(Root.GAME_DIR, "config/Foo.toml"), state(O, 9));
							files.put(new FileKey(Root.GAME_DIR, "config/foo.toml"), state(O, 9));
							return UpdatePlanner.planRemoval(
									UpdatePlanner.RemovalInput.builder(installed, files)
											.baseline(
													Map.of(
															"config/foo.toml",
															new InstanceTree.TrackedFile(
																	Root.GAME_DIR, "", "config/foo.toml", player, 9)),
													Set.of(player))
											.sameFiles(
													Map.of(
															new FileKey(Root.GAME_DIR, "config/foo.toml"),
															new FileKey(Root.GAME_DIR, "config/Foo.toml")))
											.build());
						},
						plan -> assertEquals(
								List.of(PlanRows.projected(Root.GAME_DIR, "config/Foo.toml", true, "3".repeat(40), 9)),
								rows(plan, Root.GAME_DIR))),

				// ---- restart policy ----
				new Case(
						"preload requires only hot-load blockers",
						() -> UpdatePlanner.plan(input(withNoItems(), Map.of())), plan -> {
							assertEquals(RestartDemand.NONE, RestartPolicy.atPreload(Set.of(), false));
							assertEquals(
									RestartDemand.NONE,
									RestartPolicy.atPreload(
											Set.of(
													RestartReason.CHANGED_GROUP_SELECTION,
													RestartReason.SELECTED_MODPACK),
											false));
							assertEquals(
									RestartDemand.REQUIRED,
									RestartPolicy.atPreload(Set.of(RestartReason.CHANGED_LOADER_VERSION), false));
							assertEquals(
									RestartDemand.REQUIRED,
									RestartPolicy.atPreload(
											Set.of(
													RestartReason.CHANGED_GROUP_SELECTION,
													RestartReason.REMOVED_STANDARD_MODS),
											false));
						}),
				new Case(
						"preload absorbs standard-mod mutations only when the loader runs before discovery",
						() -> UpdatePlanner.plan(input(withNoItems(), Map.of())), plan -> {
							for (RestartReason reason : RestartReason.values()) {
								RestartDemand withoutPreDiscovery = switch (reason) {
									case CHANGED_GROUP_SELECTION, SELECTED_MODPACK -> RestartDemand.NONE;
									case REMOVED_LOCAL_MODS, CORRECTED_FILE_LOCATIONS, FIXED_NESTED_MODS,
											REMOVED_DUPLICATE_MODS, REMOVED_STANDARD_MODS, CHANGED_LOADER_VERSION,
											CHANGED_LOADER_TYPE, CHANGED_GAME_VERSION, MANUAL_VERSION_SWITCH ->
										RestartDemand.REQUIRED;
								};
								RestartDemand withPreDiscovery = switch (reason) {
									case CHANGED_GROUP_SELECTION, SELECTED_MODPACK, REMOVED_LOCAL_MODS,
											CORRECTED_FILE_LOCATIONS, FIXED_NESTED_MODS, REMOVED_DUPLICATE_MODS,
											REMOVED_STANDARD_MODS ->
										RestartDemand.NONE;
									case CHANGED_LOADER_VERSION, CHANGED_LOADER_TYPE, CHANGED_GAME_VERSION,
											MANUAL_VERSION_SWITCH ->
										RestartDemand.REQUIRED;
								};
								assertEquals(
										withoutPreDiscovery, RestartPolicy.atPreload(Set.of(reason), false),
										reason.name() + " without pre-discovery");
								assertEquals(
										withPreDiscovery, RestartPolicy.atPreload(Set.of(reason), true),
										reason.name() + " with pre-discovery");
							}
							assertEquals(
									RestartDemand.REQUIRED,
									RestartPolicy.atPreload(
											Set.of(
													RestartReason.REMOVED_STANDARD_MODS,
													RestartReason.CHANGED_LOADER_VERSION),
											true));
						}),
				new Case(
						"in-game forces mods and offers other files",
						() -> UpdatePlanner.plan(input(withNoItems(), Map.of())), plan -> {
							assertEquals(RestartDemand.NONE, RestartPolicy.inGame(Set.of(), List.of()));
							assertEquals(
									RestartDemand.NONE,
									RestartPolicy.inGame(Set.of(RestartReason.SELECTED_MODPACK), List.of()));
							assertEquals(
									RestartDemand.REQUIRED, RestartPolicy.inGame(
											Set.of(RestartReason.CORRECTED_FILE_LOCATIONS), List.of("config/a.toml")));
							assertEquals(
									RestartDemand.REQUIRED, RestartPolicy.inGame(Set.of(), List.of("mods/new.jar")));
							assertEquals(
									RestartDemand.OFFERED, RestartPolicy.inGame(Set.of(), List.of("config/a.toml")));
							assertEquals(
									RestartDemand.OFFERED,
									RestartPolicy.inGame(
											Set.of(RestartReason.CHANGED_GROUP_SELECTION),
											List.of("resourcepacks/pack.zip")));
						}));
	}
}
