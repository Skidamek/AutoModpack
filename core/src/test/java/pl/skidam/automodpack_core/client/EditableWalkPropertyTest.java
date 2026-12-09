package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.E;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.G;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientOverlaySnapshot;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Seeded random walks of installs, updates, switches, rollbacks, removals, edits and deletions of one editable path
 * across two packs, run through the real plan and commit pipeline and checked after every apply against the three rules
 * of editable files:
 * <ul>
 * <li>capture: the player's file is recorded as their answer to exactly the version installed under it;
 * <li>apply: the live file is the target pack's answer to the version it ships, or that version when there is none;
 * <li>lifetime: no switch, update, rollback or removal ever drops an answer.
 * </ul>
 * A failure names its seed and step, so it replays byte for byte.
 */
class EditableWalkPropertyTest {
	private static final List<String> PACKS = List.of("packaa1", "packbb1");
	private static final List<String> VERSIONS = List.of("v1", "v2", "v3");
	private static final String REMOVED = "<removed>";
	private static final int SEEDS = 24;
	private static final int STEPS = 24;

	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = ApplyScenariosFixtures.installEnvironment();
	}

	@AfterAll
	static void restoreEnvironment() {
		ApplyScenariosFixtures.restoreEnvironment(previousEnvironment);
	}

	/** One generation: what it ships at the editable path (null for nothing) and whether the player may edit it. */
	private record Generation(String pack, SelectedModpackTarget target, String shipped, boolean editable) {}

	@Test
	void everyWalkKeepsTheRulesOfEditableFiles() throws Exception {
		for (long seed = 1; seed <= SEEDS; seed++) walk(seed);
	}

	private void walk(long seed) throws Exception {
		SplittableRandom random = new SplittableRandom(seed);
		ClientScenario client = ClientScenario
				.open(Files.createDirectories(temporaryDirectory.resolve("walk-" + seed)));
		Map<String, List<Generation>> generations = new LinkedHashMap<>();
		// The model: each pack's answers by the version they answer, and what the live path holds.
		Map<String, Map<String, String>> answers = new TreeMap<>();
		for (String pack : PACKS) {
			generations.put(pack, new ArrayList<>());
			answers.put(pack, new TreeMap<>());
		}
		Generation installed = null;
		String live = null;
		int edits = 0;
		List<String> trace = new ArrayList<>();
		for (int step = 0; step < STEPS; step++) {
			boolean editing = installed != null && installed.editable() && installed.shipped() != null;
			int roll = random.nextInt(editing ? 10 : 6);
			Generation next = null;
			if (roll >= 6) {
				if (live != null && random.nextInt(4) == 0) {
					trace.add("delete");
					client.delete(E);
					live = null;
				} else {
					String content = random.nextInt(4) == 0 ? installed.shipped() : "edit-" + edits++;
					trace.add("write " + content);
					client.write(E, content);
					live = content;
				}
				continue;
			} else if (roll == 5 && installed != null) {
				trace.add("remove " + installed.pack());
				capture(answers, installed, live);
				client.remove();
				installed = null;
				live = null;
				continue;
			} else if (roll >= 3 && installed != null) {
				List<Generation> own = generations.get(installed.pack());
				next = own.get(random.nextInt(own.size()));
				trace.add("back to " + describe(next));
			} else {
				String pack = installed == null || roll == 2 ? PACKS.get(random.nextInt(PACKS.size()))
						: installed.pack();
				next = generation(client, generations.get(pack), pack, random);
				trace.add("apply " + describe(next));
			}
			if (installed != null) capture(answers, installed, live);
			client.apply(next.target());
			installed = next;
			live = expectedLive(answers, next);

			String where = "seed " + seed + " step " + step + " after " + trace;
			assertEquals(live, client.read(E), where);
			for (String pack : PACKS) {
				assertEquals(answers.get(pack), recorded(client, pack), where + " rows of " + pack);
			}
		}
	}

	/** Rule 1: the live file is the player's answer to the installed version; the version itself is no answer. */
	private static void capture(Map<String, Map<String, String>> answers, Generation installed, String live) {
		if (!installed.editable() || installed.shipped() == null) return;
		Map<String, String> pack = answers.get(installed.pack());
		if (installed.shipped().equals(live)) pack.remove(installed.shipped());
		else pack.put(installed.shipped(), live == null ? REMOVED : live);
	}

	/** Rule 2: the target's answer to the version it ships, else that version; nothing when it ships nothing. */
	private static String expectedLive(Map<String, Map<String, String>> answers, Generation target) {
		if (target.shipped() == null) return null;
		if (!target.editable()) return target.shipped();
		String answer = answers.get(target.pack()).get(target.shipped());
		if (answer == null) return target.shipped();
		return REMOVED.equals(answer) ? null : answer;
	}

	private static Generation generation(
			ClientScenario client,
			List<Generation> own,
			String pack,
			SplittableRandom random) throws Exception {
		String shipped = random.nextInt(5) == 0 ? null : VERSIONS.get(random.nextInt(VERSIONS.size()));
		boolean editable = shipped != null && random.nextInt(4) != 0;
		Map<String, String> files = new LinkedHashMap<>();
		files.put(G, pack + "-" + own.size());
		if (shipped != null) files.put(E, shipped);
		Set<String> editablePaths = editable ? Set.of(E) : Set.of();
		SelectedModpackTarget target = own.isEmpty() ? client.pack(pack, files, editablePaths)
				: client.next(own.get(own.size() - 1).target(), files, editablePaths);
		Generation generation = new Generation(pack, target, shipped, editable);
		own.add(generation);
		return generation;
	}

	/** The recorded rows of one pack, by the version content each answers. */
	private static Map<String, String> recorded(ClientScenario client, String pack) throws Exception {
		Map<String, String> byVersion = new TreeMap<>();
		Map<String, String> versionBySha = new TreeMap<>();
		for (String version : VERSIONS) versionBySha.put(sha1(version), version);
		for (ClientOverlaySnapshot.Row row : client.storage.readOverlayRows(pack)) {
			String version = versionBySha.get(row.baseSha1());
			String answer = row.removal() ? REMOVED
					: new String(
							Files.readAllBytes(client.storage.objectFile(row.state().sha1())), StandardCharsets.UTF_8);
			byVersion.put(version == null ? "unknown base " + row.baseSha1() : version, answer);
		}
		return byVersion;
	}

	private static String describe(Generation generation) {
		return generation.pack() + "{" + generation.shipped() + (generation.editable() ? " editable" : "") + "}";
	}

	private static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}
}
