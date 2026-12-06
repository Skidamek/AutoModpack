package pl.skidam.automodpack_core.architecture;

import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/**
 * Architecture tripwires: the dependency ratchet between core domains and the process seams engine code may read.
 * Each check has a checked-in baseline; a new edge or seam read fails until it is added on purpose. A baseline line
 * that no longer matches only over-permits one entry, which the next deliberate change can drop.
 */

class ArchitectureTest {

	private static final String CORE = "pl.skidam.automodpack_core";

	private static final String ROOT_DOMAIN = "<root>";

	private static final String PACKAGE_EDGES = "/architecture/package-edges.txt";

	private static final String CYCLE_BUDGET = "/architecture/cycle-budget.txt";

	private static final String SEAM_READS = "/architecture/seam-reads.txt";

	private static final Pattern PACKAGE = Pattern.compile("^package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);

	private static final Pattern IMPORT = Pattern.compile("^import\\s+(?:static\\s+)?pl\\.skidam\\.automodpack_core\\.([\\w.]+?)(?:\\.\\*)?\\s*;", Pattern.MULTILINE);

	private static final Map<String, Pattern> SEAMS = seams();

	@Test
	void coreMainHasNoNewCrossDomainEdges() throws IOException {
		Set<String> added = new TreeSet<>(currentEdges());
		added.removeAll(lines(PACKAGE_EDGES));
		if (!added.isEmpty())
			fail("New cross-domain import edge(s) in core main: " + String.join(", ", added) + "\nIf deliberate, add them to core/src/test/resources" + PACKAGE_EDGES + ": "
					+ String.join("\n", added));
	}

	/** A pair of domains that import each other; the number may only go down, so a new cycle needs a deliberate budget change. */

	@Test
	void crossDomainCyclesDoNotGrow() throws IOException {
		Set<String> edges = currentEdges();
		int cycles = 0;
		for (String edge : edges) {
			String[] ends = edge.split(" -> ");
			if (edges.contains(ends[1] + " -> " + ends[0])) cycles++;
		}
		cycles /= 2;
		int budget = Integer.parseInt(lines(CYCLE_BUDGET).iterator().next());
		if (cycles <= budget) return;
		fail("core main has " + cycles + " mutually importing domain pairs, the budget is " + budget + ". Remove an edge instead of raising the budget: " + String.join(", ", cycles(edges)));
	}

	@Test
	void packageStronglyConnectedComponentsDoNotGrow() throws IOException {
		Map<String, List<String>> graph = new TreeMap<>();
		for (String edge : currentEdges()) {
			String[] ends = edge.split(" -> ");
			graph.computeIfAbsent(ends[0], key -> new ArrayList<>()).add(ends[1]);
			graph.computeIfAbsent(ends[1], key -> new ArrayList<>());
		}
		List<Set<String>> components = stronglyConnected(graph);
		Set<String> found = components.stream().filter(component -> component.size() > 1).map(component -> String.join(", ", component))
				.collect(Collectors.toCollection(TreeSet::new));
		String expected = "auth, change, identity, launchers, platforms, protocol, update";
		if (found.equals(Set.of(expected))) return;
		fail("core main package strongly connected components changed. Found " + found + " among all components " + components + ", expected exactly one component with more than one package: "
				+ expected + ". Break an edge instead of changing this test.");
	}

	private static List<Set<String>> stronglyConnected(Map<String, List<String>> graph) {
		Map<String, Integer> index = new HashMap<>();
		Map<String, Integer> low = new HashMap<>();
		Deque<String> stack = new ArrayDeque<>();
		Set<String> onStack = new HashSet<>();
		List<Set<String>> components = new ArrayList<>();
		int[] counter = {0};
		for (String node : graph.keySet()) if (!index.containsKey(node)) stronglyConnected(node, graph, index, low, stack, onStack, components, counter);
		return components;
	}

	private static void stronglyConnected(String node, Map<String, List<String>> graph, Map<String, Integer> index, Map<String, Integer> low, Deque<String> stack, Set<String> onStack,
			List<Set<String>> components, int[] counter) {
		index.put(node, counter[0]);
		low.put(node, counter[0]++);
		stack.push(node);
		onStack.add(node);
		for (String next : graph.get(node)) {
			if (!index.containsKey(next)) {
				stronglyConnected(next, graph, index, low, stack, onStack, components, counter);
				low.put(node, Math.min(low.get(node), low.get(next)));
			} else if (onStack.contains(next)) {
				low.put(node, Math.min(low.get(node), index.get(next)));
			}
		}
		if (!low.get(node).equals(index.get(node))) return;
		Set<String> component = new TreeSet<>();
		String member;
		do {
			member = stack.pop();
			onStack.remove(member);
			component.add(member);
		} while (!member.equals(node));
		components.add(component);
	}

	private static List<String> cycles(Set<String> edges) {
		List<String> cycles = new ArrayList<>();
		for (String edge : edges) {
			String[] ends = edge.split(" -> ");
			if (ends[0].compareTo(ends[1]) < 0 && edges.contains(ends[1] + " -> " + ends[0])) cycles.add(edge + " and " + ends[1] + " -> " + ends[0]);
		}
		return cycles;
	}

	@Test
	void coreMainReadsProcessSeamsOnlyWhereAllowed() throws IOException {
		Set<String> added = new TreeSet<>(currentSeamReads());
		added.removeAll(lines(SEAM_READS));
		if (!added.isEmpty())
			fail("New read of a process seam inside core main: " + String.join(", ", added) + "\nTake the collaborator as a parameter, or add the line to core/src/test/resources" + SEAM_READS
					+ " when this is a composition root or a platform boundary: " + String.join("\n", added));
	}

	private static Map<String, Pattern> seams() {
		Map<String, Pattern> seams = new LinkedHashMap<>();
		seams.put("Hosting", Pattern.compile("\\bHosting\\s*\\.\\s*[A-Za-z_]"));
		seams.put("LoaderServices", Pattern.compile("\\bLoaderServices\\s*\\.\\s*[A-Za-z_]"));
		seams.put("ClientStorage.current", Pattern.compile("\\bClientStorage\\s*\\.\\s*current\\s*\\("));
		return seams;
	}

	private static Set<String> currentSeamReads() throws IOException {
		Path main = CoreSources.main();
		Set<String> reads = new TreeSet<>();
		for (Path file : CoreSources.javaFiles()) {
			String text = Files.readString(file, StandardCharsets.UTF_8);
			String path = main.relativize(file).toString().replace('\\', '/');
			for (Map.Entry<String, Pattern> seam : SEAMS.entrySet()) if (seam.getValue().matcher(text).find()) reads.add(seam.getKey() + " " + path);
		}
		return reads;
	}

	private static Set<String> currentEdges() throws IOException {
		List<String> texts = new ArrayList<>();
		for (Path source : CoreSources.javaFiles()) texts.add(Files.readString(source, StandardCharsets.UTF_8));
		Set<String> domains = new HashSet<>();
		for (String text : texts) {
			Matcher matcher = PACKAGE.matcher(text);
			if (matcher.find()) domains.add(domain(matcher.group(1)));
		}
		Set<String> edges = new TreeSet<>();
		for (String text : texts) {
			Matcher own = PACKAGE.matcher(text);
			if (!own.find()) continue;
			String from = domain(own.group(1));
			Matcher imported = IMPORT.matcher(text);
			while (imported.find()) {
				String first = imported.group(1).split("\\.")[0];
				String to = domains.contains(first) ? first : ROOT_DOMAIN;
				if (!from.equals(to)) edges.add(from + " -> " + to);
			}
		}
		return edges;
	}

	private static String domain(String pkg) {
		String rest = pkg.equals(CORE) ? "" : pkg.startsWith(CORE + ".") ? pkg.substring(CORE.length() + 1) : pkg;
		return rest.isEmpty() ? ROOT_DOMAIN : rest.split("\\.")[0];
	}

	private static Set<String> lines(String resource) throws IOException {
		try (InputStream stream = ArchitectureTest.class.getResourceAsStream(resource)) {
			if (stream == null) throw new IllegalStateException("Missing architecture resource " + resource);
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().map(String::strip).filter(line -> !line.isEmpty() && !line.startsWith("#"))
					.collect(Collectors.toCollection(TreeSet::new));
		}
	}
}
