package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.loader.NestedConflicts.Candidate;
import pl.skidam.automodpack_core.loader.NestedConflicts.Collider;
import pl.skidam.automodpack_core.loader.NestedConflicts.StandardRoot;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;

/** What nested mods conflict: which nested jars a pack root copies, drags or suppresses, and which id is reserved. */
class NestedConflictsTest {
	private static final String ROOT_HASH = "1111111111111111111111111111111111111111";

	private record Expectation(String entry, List<Collider> colliders) {}

	private record ConflictCase(
			String name,
			List<NestedConflicts.PackRoot> roots,
			List<StandardRoot> standards,
			Set<String> ids,
			Set<String> previous,
			Set<String> forceCopy,
			List<Expectation> expected) {}

	private static Expectation expected(String entry, Collider... colliders) {
		return new Expectation(entry, List.of(colliders));
	}

	private static Expectation entry(String entry) {
		return new Expectation(entry, null);
	}

	private static ConflictCase conflict(
			String name,
			List<NestedConflicts.PackRoot> roots,
			List<StandardRoot> standards,
			List<Expectation> expected) {
		return new ConflictCase(name, roots, standards, Set.of(), Set.of(), Set.of(), expected);
	}

	private static ConflictCase conflict(
			String name,
			List<NestedConflicts.PackRoot> roots,
			List<StandardRoot> standards,
			Set<String> ids,
			Set<String> previous,
			Set<String> forceCopy,
			List<Expectation> expected) {
		return new ConflictCase(name, roots, standards, ids, previous, forceCopy, expected);
	}

	static Stream<ConflictCase> conflicts() {
		JarFacts packApi = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/api.jar", "2.0.0", Set.of("fabric-api"), Set.of()));
		JarFacts equalPack = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/a.jar", "1.0.0", Set.of("a"), Set.of()));
		JarFacts winner = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/old.jar", "1.0.0", Set.of("a"), Set.of()),
				tree("/META-INF/jars/z.jar", "3.0.0", Set.of("a"), Set.of()),
				tree("/META-INF/jars/b.jar", "3.0.0", Set.of("a"), Set.of()));
		JarFacts covered = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/shared.jar", "2.0.0", Set.of("a", "b"), Set.of()));
		JarFacts colliders = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/winner.jar", "2.0.0", Set.of("a", "b"), Set.of()));
		JarFacts parseablePack = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/a.jar", "2.0.0", Set.of("a"), Set.of()));
		JarFacts missingPack = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/a.jar", null, Set.of("a"), Set.of()));
		JarFacts drag = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("sib")),
				tree("/META-INF/jars/sib.jar", "1.0.0", Set.of("sib"), Set.of()));
		return Stream.of(
				conflict(
						"newer nested id becomes a copy", List.of(root(packApi)),
						List.of(standard("mods/local.jar", nested(Set.of("fabric-api"), "1.0.0"))),
						List.of(
								expected(
										"mods/pack.jar/META-INF/jars/api.jar",
										new Collider("mods/local.jar", ROOT_HASH)))),
				conflict(
						"equal nesting never copies", List.of(root(equalPack)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))), List.of()),
				conflict(
						"older nesting never copies", List.of(root(equalPack)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "2.0.0"))), List.of()),
				conflict(
						"highest version then smaller path wins per id", List.of(root(winner)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "2.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/b.jar"))),
				conflict(
						"a jar covered by a pack root id is never copied", List.of(root(covered)),
						List.of(standard("mods/local.jar", nested(Set.of("b"), "1.0.0"))), Set.of("A"), Set.of(),
						Set.of(), List.of()),
				conflict(
						"a jar for an unrelated id is copied", List.of(root(covered)),
						List.of(standard("mods/local.jar", nested(Set.of("b"), "1.0.0"))), Set.of("other"), Set.of(),
						Set.of(), List.of(entry("mods/pack.jar/META-INF/jars/shared.jar"))),
				conflict(
						"colliders carry only the roots that nest a beaten version", List.of(root(colliders)),
						List.of(
								standard("mods/old.jar", nested(Set.of("a"), "1.0.0"), nested(Set.of("b"), "1.5.0")),
								standard("mods/mixed.jar", nested(Set.of("a"), "3.0.0"), nested(Set.of("b"), "1.0.0")),
								standard("mods/new.jar", nested(Set.of("a"), "9.0.0"))),
						List.of(
								expected(
										"mods/pack.jar/META-INF/jars/winner.jar",
										new Collider("mods/old.jar", ROOT_HASH),
										new Collider("mods/mixed.jar", ROOT_HASH)))),
				conflict(
						"a missing version is never beaten", List.of(root(parseablePack)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), null))), List.of()),
				conflict(
						"a missing version never beats", List.of(root(missingPack)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))), List.of()),
				conflict(
						"two parseable versions compare", List.of(root(parseablePack)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/a.jar"))),
				conflict(
						"a winner drags the sibling providing its dependency", List.of(root(drag)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(
								entry("mods/pack.jar/META-INF/jars/sib.jar"),
								entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict(
						"a dependency already served by a standard root is never bundled", List.of(root(drag)),
						List.of(
								standard("mods/local.jar", nested(Set.of("a"), "1.0.0")),
								standard("mods/provider.jar", Set.of("sib"), Set.of())),
						List.of(entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict(
						"a drag excluded when its id is claimed by an emitted winner or a pack root",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("x", "px")),
												tree("/META-INF/jars/e.jar", "2.0.0", Set.of("x"), Set.of()),
												tree("/META-INF/jars/old-x.jar", "1.0.0", Set.of("x"), Set.of()),
												tree("/META-INF/jars/px.jar", "1.0.0", Set.of("px"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"), nested(Set.of("x"), "1.0.0"))),
						Set.of("PX"), Set.of(), Set.of(),
						List.of(
								entry("mods/pack.jar/META-INF/jars/e.jar"),
								entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict(
						"a winner sharing an id with an emitted winner is not emitted again",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/a.jar", "2.0.0", Set.of("x"), Set.of()),
												tree("/META-INF/jars/b.jar", "1.0.0", Set.of("x", "y"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("x"), "1.0.0"), nested(Set.of("y"), "0.5.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/a.jar"))),
				conflict(
						"a bundled pack root drags another pack root providing its dependency",
						List.of(
								root("mods/a.jar", tree("a.jar", "1.0.0", Set.of("a"), Set.of("b"))),
								root("mods/b.jar", tree("b.jar", "1.0.0", Set.of("b"), Set.of()))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("a"))),
						List.of(
								expected("mods/a.jar", new Collider("mods/one.jar", ROOT_HASH)),
								expected("mods/b.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict(
						"a nested provider drags a provider from another pack root",
						List.of(
								root(
										"mods/a.jar",
										tree(
												"a.jar", "1.0.0", Set.of("a"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of("e")))),
								root(
										"mods/b.jar",
										tree(
												"b.jar", "1.0.0", Set.of("b"), Set.of(),
												tree("/META-INF/jars/e.jar", "1.0.0", Set.of("e"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(
								expected("mods/a.jar/META-INF/jars/p.jar", new Collider("mods/one.jar", ROOT_HASH)),
								expected("mods/b.jar/META-INF/jars/e.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict(
						"a dependency of a dragged sibling is dragged too",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("d1")),
												tree("/META-INF/jars/d1.jar", "1.0.0", Set.of("d1"), Set.of("d2")),
												tree("/META-INF/jars/d2.jar", "1.0.0", Set.of("d2"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(
								entry("mods/pack.jar/META-INF/jars/d1.jar"),
								entry("mods/pack.jar/META-INF/jars/d2.jar"),
								entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict(
						"an unmet standard dependency emits the pack provider with its dependents",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/one.jar", Set.of("one"), Set.of("d")),
								standard("mods/two.jar", Set.of("two"), Set.of("d"))),
						List.of(
								expected(
										"mods/pack.jar/META-INF/jars/p.jar", new Collider("mods/one.jar", ROOT_HASH),
										new Collider("mods/two.jar", ROOT_HASH)))),
				conflict(
						"a standard top-level provider suppresses the copy",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/one.jar", Set.of("one"), Set.of("d")),
								standard("mods/provider.jar", Set.of("d"), Set.of())),
						List.of()),
				conflict(
						"a standard nested provider suppresses the copy",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/one.jar", Set.of("one"), Set.of("d")),
								standard("mods/provider.jar", Set.of("other"), Set.of(), nested(Set.of("d"), "9.0.0"))),
						List.of()),
				conflict(
						"a claimed dependency does not emit another copy",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("d")),
												tree("/META-INF/jars/d.jar", "1.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/old.jar", nested(Set.of("a"), "1.0.0")),
								standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(
								entry("mods/pack.jar/META-INF/jars/d.jar"),
								entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict(
						"a dependent on an already emitted jar joins its colliders",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("d")),
												tree("/META-INF/jars/d.jar", "1.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/old.jar", nested(Set.of("a"), "1.0.0")),
								standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(
								expected(
										"mods/pack.jar/META-INF/jars/d.jar", new Collider("mods/old.jar", ROOT_HASH),
										new Collider("mods/one.jar", ROOT_HASH)),
								entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict(
						"two pack roots sharing an id emit only one of them",
						List.of(
								root("mods/r1.jar", tree("r1.jar", "1.0.0", Set.of("lib", "a"), Set.of())),
								root("mods/r2.jar", tree("r2.jar", "1.0.0", Set.of("lib", "b"), Set.of()))),
						List.of(
								standard("mods/one.jar", Set.of("one"), Set.of("lib", "b")),
								standard("mods/two.jar", Set.of("two"), Set.of("lib"))),
						Set.of("lib", "a", "b"), Set.of(), Set.of(), List.of(entry("mods/r2.jar"))),
				conflict(
						"same named nests at different depths stay distinct",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/lib.jar", "2.0.0", Set.of("p"), Set.of()),
												tree(
														"/META-INF/jars/b.jar", "1.0.0", Set.of("b"), Set.of(),
														tree(
																"/META-INF/jars/b.jar/META-INF/jars/lib.jar", "2.0.0",
																Set.of("q"), Set.of()))))),
						List.of(
								standard("mods/old-p.jar", nested(Set.of("p"), "1.0.0")),
								standard("mods/old-q.jar", nested(Set.of("q"), "1.0.0"))),
						List.of(
								entry("mods/pack.jar/META-INF/jars/b.jar/META-INF/jars/lib.jar"),
								entry("mods/pack.jar/META-INF/jars/lib.jar"))),
				conflict(
						"an emitted jar ships its nests so their dependencies are dragged too",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree(
														"/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of(),
														tree(
																"/META-INF/jars/inner.jar", "1.0.0", Set.of("inner"),
																Set.of("lib"))),
												tree("/META-INF/jars/lib.jar", "1.0.0", Set.of("lib"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(
								entry("mods/pack.jar/META-INF/jars/lib.jar"),
								entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict(
						"a previously copied jar does not provision its own dependency",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/one.jar", Set.of("one"), Set.of("d")),
								standard("mods/d-1.0.0.jar", Set.of("d"), Set.of())),
						List.of()),
				conflict(
						"knowing the copy keeps it emitted while its dependent lives",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/one.jar", Set.of("one"), Set.of("d")),
								standard("mods/d-1.0.0.jar", Set.of("d"), Set.of())),
						Set.of(), Set.of("mods/d-1.0.0.jar"), Set.of(),
						List.of(
								expected(
										"mods/pack.jar/META-INF/jars/p.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict(
						"an unmet dependency is served by the pack root itself",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack", "d"), Set.of()))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("d"), Set.of(), Set.of(),
						List.of(expected("mods/pack.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict(
						"a pack root provider beats a nested provider of the same id",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack", "d"), Set.of(),
												tree("/META-INF/jars/nested.jar", "9.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("d"), Set.of(), Set.of(),
						List.of(entry("mods/pack.jar"))),
				conflict(
						"a force copy pack root suppresses the dependency copy",
						List.of(root("mods/pack.jar", tree("pack.jar", "1.0.0", Set.of("pack", "d"), Set.of()))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("d"), Set.of(),
						Set.of("MODS/Pack.jar"), List.of()),
				conflict(
						"a force copy pack root also provides its nested ids",
						List.of(
								root(
										"mods/pack.jar",
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/d.jar", "1.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("pack"), Set.of(),
						Set.of("mods/pack.jar"), List.of()),
				conflict(
						"a previously generated bundle does not provision its contents dependencies",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(
								standard("mods/one.jar", Set.of("one"), Set.of("d")),
								standard(
										"mods/" + ModpackPathPolicy.GENERATED_BUNDLE_NAME,
										Set.of("automodpack_generated", "d"), Set.of())),
						Set.of("pack"), Set.of(), Set.of(), List.of(entry("mods/pack.jar/META-INF/jars/p.jar"))),
				conflict(
						"a dependency-driven provider drags its own dependencies",
						List.of(
								root(
										tree(
												"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
												tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of("d2")),
												tree("/META-INF/jars/d2.jar", "1.0.0", Set.of("d2"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(
								entry("mods/pack.jar/META-INF/jars/d2.jar"),
								entry("mods/pack.jar/META-INF/jars/p.jar"))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("conflicts")
	void nestedConflict(ConflictCase c) {
		List<Candidate> candidates = NestedConflicts
				.detect(c.roots(), c.standards(), c.ids(), c.previous(), c.forceCopy());

		assertEquals(c.expected().size(), candidates.size(), c.name());
		for (int index = 0; index < candidates.size(); index++) {
			Expectation expectation = c.expected().get(index);
			assertEquals(expectation.entry(), candidates.get(index).entryName(), c.name());
			if (expectation.colliders() != null) {
				assertEquals(expectation.colliders(), candidates.get(index).colliders(), c.name());
			}
		}
	}

	@Test
	void aPackRootClaimingTheReservedBundleIdIsRejected() {
		JarFacts impostor = tree("impostor.jar", "1.0.0", Set.of(GeneratedBundle.MOD_ID), Set.of());

		assertThrows(
				IllegalArgumentException.class,
				() -> NestedConflicts.detect(List.of(root(impostor)), List.of(), Set.of(), Set.of(), Set.of()));
	}

	@Test
	void aNestedJarClaimingTheReservedBundleIdIsRejectedToo() {
		JarFacts packRoot = tree(
				"pack.jar", "1.0.0", Set.of("pack"), Set.of(),
				tree("/META-INF/jars/impostor.jar", "1.0.0", Set.of("other", GeneratedBundle.MOD_ID), Set.of()));

		assertThrows(
				IllegalArgumentException.class,
				() -> NestedConflicts.detect(
						List.of(root(packRoot)), List.of(standard("mods/local.jar", nested(Set.of("other"), "1.0.0"))),
						Set.of(), Set.of(), Set.of()));
	}

	private static NestedConflicts.PackRoot root(JarFacts tree) {
		return root("mods/pack.jar", tree);
	}

	private static NestedConflicts.PackRoot root(String logicalPath, JarFacts tree) {
		return new NestedConflicts.PackRoot(logicalPath, tree);
	}

	private static JarFacts nested(Set<String> ids, String version) {
		return new JarFacts(ids, null, version, Path.of("/META-INF/jars/nested.jar"), Set.of(), Set.of());
	}

	private static JarFacts tree(String path, String version, Set<String> ids, Set<String> deps, JarFacts... nested) {
		return new JarFacts(ids, null, version, Path.of(path), deps, Set.of(nested));
	}

	private static StandardRoot standard(String logicalPath, JarFacts... nested) {
		return standard(logicalPath, Set.of("root"), Set.of(), nested);
	}

	private static StandardRoot standard(String logicalPath, Set<String> ids, Set<String> deps, JarFacts... nested) {
		return new StandardRoot(
				logicalPath, new JarFacts(ids, ROOT_HASH, "1.0.0", Path.of(logicalPath), deps, Set.of(nested)));
	}
}
