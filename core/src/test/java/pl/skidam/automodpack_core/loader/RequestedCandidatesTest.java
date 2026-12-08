package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Which requested candidates survive: the selected roots keep their whole nested subtree and drop the rest. */
class RequestedCandidatesTest {
	private record Node(String id, boolean root, List<Path> paths, List<String> provides, Collection<Node> nested) {
		Node {
			paths = List.copyOf(paths);
			provides = List.copyOf(provides);
			nested = List.copyOf(nested);
		}
	}

	private static final RequestedCandidates.Accessor<Node> ACCESSOR = new RequestedCandidates.Accessor<>() {
		@Override
		public boolean isRoot(Node candidate) {
			return candidate.root;
		}

		@Override
		public List<Path> paths(Node candidate) {
			return candidate.paths;
		}

		@Override
		public Collection<Node> nestedMods(Node candidate) {
			return candidate.nested;
		}

		@Override
		public Set<String> ids(Node candidate) {
			Set<String> ids = new HashSet<>(candidate.provides);
			ids.add(candidate.id);
			return ids;
		}
	};

	private static Node root(String id, Path directory, Node... nested) {
		return new Node(id, true, List.of(directory.resolve(id + ".jar")), List.of(), List.of(nested));
	}

	private static Node nested(String id, Node... nested) {
		return new Node(id, false, List.of(), List.of(), List.of(nested));
	}

	private static Node nestedProviding(String id, String provided, Node... nested) {
		return new Node(id, false, List.of(), List.of(provided), List.of(nested));
	}

	private static ModpackLoadRequest request(Node... requested) {
		return new ModpackLoadRequest(
				Path.of("/pack/mods"), Arrays.stream(requested).flatMap(node -> node.paths.stream()).toList());
	}

	private static List<String> ids(Collection<Node> candidates) {
		return candidates.stream().map(node -> node.id).toList();
	}

	private record CandidateCase(
			String name,
			List<Node> candidates,
			List<String> requestedIds,
			Set<String> instanceProvides,
			List<String> expected) {}

	static Stream<CandidateCase> candidateCases() {
		Node shared = nested("shared");
		Node yumiCommonsCore = nested("yumi_commons_core");
		Node yumiEvent = nested("yumi_commons_event");
		Node yumiCore = nested("yumi_mc_core", yumiEvent, yumiCommonsCore);
		Node pinnedNested = nested("pinned_nested");
		Node requestedNested = nested("requested_nested");
		Node kotlin = nested("kotlin_stdlib");
		Node sidecarStdlib = nested("sidecar_stdlib");
		Node nestedKotlin = nestedProviding("kotlin_sidecar", "fabric-language-kotlin", sidecarStdlib);
		Node ownLibrary = nested("own_library");
		return Stream.of(
				new CandidateCase(
						"whole nested subtree",
						List.of(
								root("trinkets_updated", Path.of("/pack/mods"), yumiCore), yumiCore, yumiEvent,
								yumiCommonsCore),
						List.of("trinkets_updated"), Set.of(),
						List.of("trinkets_updated", "yumi_mc_core", "yumi_commons_core", "yumi_commons_event")),
				new CandidateCase(
						"does not invent dropped nested candidates",
						List.of(root("requested", Path.of("/pack/mods"), nested("client_only_nested"))),
						List.of("requested"), Set.of(), List.of("requested")),
				new CandidateCase(
						"drops unrequested roots with their subtree",
						List.of(
								root("pinned", Path.of("/pack/mods"), pinnedNested), pinnedNested,
								root("requested", Path.of("/pack/mods"), requestedNested), requestedNested),
						List.of("requested"), Set.of(), List.of("requested", "requested_nested")),
				new CandidateCase(
						"keeps a nested mod also nested under a dropped root",
						List.of(
								root("dropped", Path.of("/pack/mods"), shared),
								root("requested", Path.of("/pack/mods"), shared), shared),
						List.of("requested"), Set.of(), List.of("requested", "shared")),
				new CandidateCase(
						"keeps pathless roots", List.of(new Node("java", true, List.of(), List.of(), List.of())),
						List.of(), Set.of(), List.of("java")),
				new CandidateCase(
						"keeps the instance copies of the ids it provides",
						List.of(root("fabric-language-kotlin", Path.of("/instance/mods"), kotlin), kotlin), List.of(),
						Set.of("fabric-language-kotlin", "kotlin_stdlib"),
						List.of("fabric-language-kotlin", "kotlin_stdlib")),
				new CandidateCase(
						"drops the projection root the instance already provides",
						List.of(
								root("fabric-language-kotlin", Path.of("/pack/mods"), nested("pack_kotlin_stdlib")),
								nested("pack_kotlin_stdlib"), root("requested", Path.of("/pack/mods"))),
						List.of("fabric-language-kotlin", "requested"), Set.of("fabric-language-kotlin"),
						List.of("requested")),
				new CandidateCase(
						"drops the nested copy providing an id the instance already provides",
						List.of(
								root("carrier", Path.of("/pack/mods"), nestedKotlin, ownLibrary), nestedKotlin,
								sidecarStdlib, ownLibrary),
						List.of("carrier"), Set.of("fabric-language-kotlin"), List.of("carrier", "own_library")));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("candidateCases")
	void requestedCandidates(CandidateCase c) {
		Node[] requested = c.candidates()
				.stream()
				.filter(node -> node.root() && c.requestedIds().contains(node.id()))
				.toArray(Node[]::new);
		assertEquals(
				new HashSet<>(c.expected()),
				new HashSet<>(
						ids(
								RequestedCandidates
										.keep(c.candidates(), ACCESSOR, request(requested), c.instanceProvides()))));
	}
}
